param([Parameter(Mandatory)][string]$Token,[string]$BaseUrl='http://127.0.0.1:28685')
$ErrorActionPreference='Stop'
if($BaseUrl -ne 'http://127.0.0.1:28685'){throw 'Run against isolated review04 only'}
$base="$BaseUrl/api"
$h=@{Authorization="Bearer $Token"}
function Sql($q) {
 $out=$q|docker exec -i slide-v05-review04-mysql-1 sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -u "$MYSQL_USER" "$MYSQL_DATABASE"'
 if($LASTEXITCODE -ne 0){throw 'Synthetic SQL failed'}
 $out
}
function Api($method,$path,$body=$null,$expected=0) {
 $a=@{Uri="$base$path";Headers=$h;Method=$method;SkipHttpErrorCheck=$true}
 if($null -ne $body){$a.ContentType='application/json';$a.Body=$body|ConvertTo-Json -Depth 8}
 $r=Invoke-RestMethod @a
 if($r.code -ne $expected){throw "$method ${path} returned $($r.code), expected $expected"}
 $r.data
}
$name='ISOLATION-'+[guid]::NewGuid().ToString('N').Substring(0,8)
Sql "INSERT INTO report_spec(spec_code,spec_name,version,demo,enabled) VALUES ('$name','$name','1',1,0);
SET @spec=LAST_INSERT_ID();
INSERT INTO report_batch(batch_no,report_type,format,status,sender_type,endpoint,report_spec_id,next_retry_time)
VALUES ('$name-READY','PATIENT','JSON','READY','HTTP','http://slide-v05-review04-receiver:8080/report',@spec,NULL),
('$name-FAILED','PATIENT','JSON','FAILED','HTTP_RESUMABLE','http://slide-v05-review04-receiver:8080/report',@spec,NOW()),
('$name-UNKNOWN','PATIENT','JSON','DELIVERY_UNKNOWN','HTTP','http://slide-v05-review04-receiver:8080/report',@spec,NULL),
('$name-UNCONFIRMED','PATIENT','JSON','READY','HTTP','http://slide-v05-review04-receiver:8080/report',NULL,NULL);"
$records=@(Api GET /report-batches | Where-Object {$_.batch_no -like "$name-*"})
if($records.Count -ne 4){throw 'Fixture rows missing'}
foreach($row in $records) {
 if($row.status -eq 'DELIVERY_UNKNOWN'){$null=Api Post "/report-batches/$($row.id)/delivery-review" @{outcome='NOT_RECEIVED';reason='Synthetic history'} 403}
 else {$null=Api Post "/report-batches/$($row.id)/send" $null 403}
}
$listed=@(Api GET /report-batches/historical-delivery-inventory | Where-Object {$_.batch_no -like "$name-*"})
if($listed.Count -ne 4 -or @($listed|Where-Object {$_.origin -eq 'DEMO'}).Count -ne 3){throw 'Inventory classification mismatch'}
Start-Sleep -Seconds 35
$requests=docker exec slide-v05-review04-receiver node -e "fetch('http://localhost:8080/count').then(r=>r.text()).then(console.log)"
if($requests -ne '0'){throw "Unexpected receiver traffic: $requests"}
'Three demo batches and one unconfirmed batch quarantined; external receiver requests=0 after scheduler interval'
