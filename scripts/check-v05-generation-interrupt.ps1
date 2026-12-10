param([ValidateSet('DuringExport','AfterObjectWrite')][string]$Stage)
$ErrorActionPreference='Stop'
$project='slide-v05-review05'
$backend="$project-backend-1"
$base='http://127.0.0.1:28885/api'
function Login {
    $response=Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=('Admin'+'@123')}|ConvertTo-Json)
    if(!$response.data.token){throw 'Isolated demo login failed'}
    @{Authorization="Bearer $($response.data.token)"}
}
$headers=Login
function Sql($query){
    $r=$query | docker exec -i "$project-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -uroot "$MYSQL_DATABASE"'
    if($LASTEXITCODE -ne 0){throw 'Fixture SQL failed'}
    $r
}
function Api($route,$body){
    $r=Invoke-RestMethod "$base$route" -Method Post -Headers $headers -ContentType application/json -Body ($body|ConvertTo-Json)
    if($r.code -ne 0){throw "Fixture request $route failed"}
    $r.data
}
$tag='CRASH-'+[guid]::NewGuid().ToString('N').Substring(0,8)
$case=Sql "INSERT INTO pathology_case(pathology_no,case_status) VALUES ('$tag','CREATED'); SELECT LAST_INSERT_ID();"
$spec=Api /report-specs @{specCode=$tag;specName=$tag;businessType='PATHOLOGY';version='1';fileFormat='CSV';demo=$false}
$null=Api "/report-specs/$($spec.id)/fields" @{fieldCode='caseNo';fieldName='Case';sourceExpression='pathology_no'}
$job=Api /report-jobs @{specId=$spec.id;caseIds=@([long]$case);executionMode='GENERATE_ONLY';scheduledAt='2099-01-01T00:00:00'}
$id=[long]$job.id
$null=Api "/report-jobs/$id/precheck" @{}
$table=if($Stage -eq 'DuringExport'){'report_record'}else{'file_asset'}
$null=Sql "CREATE TRIGGER at_pause BEFORE INSERT ON $table FOR EACH ROW SET @at_pause=SLEEP(15);"
$thread=$null
try {
    $thread=Start-ThreadJob -ArgumentList $base,$headers,$id -ScriptBlock {
        param($base,$headers,$id)
        try {Invoke-WebRequest "$base/report-jobs/$id/generate" -Method Post -Headers $headers -TimeoutSec 70 | Out-Null} catch {}
    }
    $observed=$false
    for($attempt=0;$attempt -lt 35;$attempt++){
        $state=Sql "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE STATE='User sleep';"
        if([int]$state -gt 0){$observed=$true;break}
        Start-Sleep -Milliseconds 500
    }
    if(!$observed){throw 'Did not reach the selected write boundary'}
    docker kill $backend | Out-Null
    if($LASTEXITCODE -ne 0){throw 'Backend was not killed'}
} finally {
    $null=Sql 'DROP TRIGGER IF EXISTS at_pause;'
    if($thread){$null=Wait-Job $thread -Timeout 3; Remove-Job $thread -Force}
}
$row=Sql "SELECT status,batch_id IS NULL,(SELECT COUNT(*) FROM report_batch WHERE report_job_id=$id) FROM report_job WHERE id=$id;"
if($row -notmatch '^READY\s+1\s+0$'){throw "Unexpected recovery state: $row"}
docker start $backend | Out-Null
if($LASTEXITCODE -ne 0){throw 'Backend restart failed'}
for($i=0;$i -lt 25;$i++){
    try {if((Invoke-RestMethod "$base/system/ping" -TimeoutSec 2).code -eq 0){break}} catch {}
    Start-Sleep -Seconds 1
}
$headers=Login
$null=Api "/report-jobs/$id/generate" @{}
$row=Sql "SELECT status,(SELECT COUNT(*) FROM report_batch WHERE report_job_id=$id) FROM report_job WHERE id=$id;"
if($row -notmatch '^GENERATED\s+1$'){throw "Unexpected regenerated state: $row"}
"$Stage passed: actual kill, transaction rollback verified, existing task regenerated once"
