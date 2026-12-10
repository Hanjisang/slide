param([Parameter(Mandatory)][string]$Token)
$ErrorActionPreference='Stop'
$base='http://127.0.0.1:28685/api'
$headers=@{Authorization="Bearer $Token"}
function Query($query){
 $out=$query | docker exec -i slide-v05-review04-mysql-1 sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -u "$MYSQL_USER" "$MYSQL_DATABASE"'
 if($LASTEXITCODE -ne 0){throw 'Fixture query failed'}
 $out
}
function Request($method,$route,$data=$null,$expected=0){
 $params=@{Uri="$base$route";Method=$method;Headers=$headers;SkipHttpErrorCheck=$true}
 if($null -ne $data){$params.ContentType='application/json';$params.Body=$data|ConvertTo-Json}
 $result=Invoke-RestMethod @params
 if($result.code -ne $expected){throw "$method ${route} returned $($result.code), expected $expected"}
 $result.data
}
$name='KEY-'+[guid]::NewGuid().ToString('N').Substring(0,8)
$url='jdbc:mysql://mysql:3306/medical_report?allowPublicKeyRetrieval=true&useSSL=false'
$id=Query "INSERT INTO data_source_config(name,code,connector_type,system_type,database_type,username,password_encrypted,jdbc_url,enabled,credential_status) VALUES ('$name','$name','DATABASE','HIS','MYSQL','medical','legacy-fixture',$([char]39)$url$([char]39),1,'RECONFIGURE_REQUIRED'); SELECT LAST_INSERT_ID();"
$statement="SELECT '$name' AS source_id,'$name' AS patient_no,'Synthetic' AS name,'M' AS gender,32 AS age,NOW() AS updated_at WHERE NOW()>:lastSyncTime"
$task=Request Post /collect-tasks @{taskName=$name;dataSourceId=[long]$id;businessType='PATIENT';executionExpression='1h';executionContent=$statement;incrementalField='updated_at';enabled=$true}
$null=Request Post "/data-sources/$id/test" $null 409
$null=Request Post "/collect-tasks/$($task.id)/execute" $null 409
$visible=Request Get /system/credential-inventory | Where-Object {$_.config_type -eq 'DATA_SOURCE' -and "$($_.id)" -eq "$id"}
if($visible.credential_status -ne 'RECONFIGURE_REQUIRED'){throw 'Missing credential inventory'}
Start-Sleep -Seconds 16
if((Query "SELECT COUNT(*) FROM collect_log WHERE task_id=$($task.id);") -ne '0'){throw 'Scheduler attempted blocked source'}
$pw=((Get-Content "$env:TEMP/slide-review04.env"|Where-Object {$_ -like 'MYSQL_PASSWORD=*'}).Split('=',2))[1]
$null=Request Post "/data-sources/$id" @{name=$name;code=$name;connectorType='DATABASE';systemType='HIS';databaseType='MYSQL';username='medical';password=$pw;jdbcUrl=$url;enabled=$true}
$null=Request Post "/collect-tasks/$($task.id)/execute" $null 400
$verified=Request Post "/data-sources/$id/test"
if(!$verified.success){throw 'Connection did not verify'}
$collected=Request Post "/collect-tasks/$($task.id)/execute"
if($collected.failedCount -ne 0 -or (Query "SELECT COUNT(*) FROM patient WHERE source_id='$name';") -ne '1'){throw 'Collection did not persist one expected record'}
'Unreadable credential isolated; no scheduler attempts; data source tested and collected one record'
