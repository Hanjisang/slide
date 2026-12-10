param([Parameter(Mandatory)][string]$EnvFile)
$ErrorActionPreference='Stop'
$p='slide-v05-review05'
$base='http://127.0.0.1:28885/api'
function Login {
    $token=(Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=('Admin'+'@123')}|ConvertTo-Json)).data.token
    @{Authorization="Bearer $token"}
}
function Sql($q){
    $out=$q | docker exec -i "$p-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -uroot "$MYSQL_DATABASE"'
    if($LASTEXITCODE -ne 0){throw 'Fixture query failed'}
    $out
}
$headers=Login
$case=Sql "INSERT INTO pathology_case(pathology_no,case_status) VALUES (UUID(),'CREATED'); SELECT LAST_INSERT_ID();"
$receipt='hold-'+[guid]::NewGuid().ToString('N')
$body=@{reportType='PATHOLOGY';format='JSON';caseIds=@([long]$case);senderType='HTTP';endpoint="http://$p-receiver2:8080/$receipt"}
$batch=(Invoke-RestMethod "$base/report-batches" -Method Post -Headers $headers -ContentType application/json -Body ($body|ConvertTo-Json)).data.batch
$id=[long]$batch.id
if(!$id){throw 'Batch fixture was not generated'}
$thread=Start-ThreadJob -ArgumentList $base,$headers,$id -ScriptBlock {
    param($base,$headers,$id)
    try{Invoke-WebRequest "$base/report-batches/$id/send" -Method Post -Headers $headers -TimeoutSec 70|Out-Null}catch{}
}
try {
    $seen=$false
    for($i=0;$i -lt 30;$i++){
        docker exec "$p-receiver2" test -s "/tmp/accepted-$receipt" 2>$null
        if($LASTEXITCODE -eq 0){$seen=$true;break}
        Start-Sleep -Milliseconds 400
    }
    if(!$seen){throw 'Receiver did not save the payload'}
    $state=Sql "SELECT status,send_execution_id FROM report_batch WHERE id=$id"
    if($state -notmatch '^REPORTING\s+[-0-9a-f]+$'){throw "No in-flight claim: $state"}
    $execution=$state.Split("`t")[1]
    docker kill "$p-backend-1"|Out-Null
    if($LASTEXITCODE -ne 0){throw 'Backend kill failed'}
    $stateAfter=Sql "SELECT status,send_execution_id FROM report_batch WHERE id=$id"
    if($stateAfter -ne $state){throw 'Claim did not survive termination'}
    $env:AT_SLIDE_CACHE_VOLUME="${p}_slide_cache"
    docker compose --env-file $envFile -p $p -f docker-compose.yml -f docker-compose.demo.yml -f docker-compose.acceptance.yml run --rm --no-deps backend --spring.main.web-application-type=none --app.scheduling-enabled=false "--recover-stopped-delivery=$id" "--stopped-execution-id=$execution" '--stop-evidence=Isolated process stopped after receiver persistence' | Out-Null
    if($LASTEXITCODE -ne 0){throw 'Offline recovery failed'}
    docker start "$p-backend-1"|Out-Null
    for($i=0;$i -lt 30;$i++){
       try{if((Invoke-RestMethod "$base/system/ping" -TimeoutSec 2).code -eq 0){break}}catch{}
       Start-Sleep -Seconds 1
    }
    $headers=Login
    $evidence=@{outcome='RECEIVED';reason='Synthetic receiver persisted original before process termination'}
    $review=Invoke-RestMethod "$base/report-batches/$id/delivery-review" -Headers $headers -Method Post -ContentType application/json -Body ($evidence|ConvertTo-Json)
    if($review.code -ne 0){throw 'Manual reconciliation failed'}
    $final=Sql "SELECT status,send_execution_id IS NULL,(SELECT COUNT(*) FROM report_delivery_review WHERE batch_id=$id) FROM report_batch WHERE id=$id"
    $count=docker exec "$p-receiver2" node -e "fetch('http://localhost:8080/count/$receipt').then(r=>r.text()).then(console.log)"
    if($final -notmatch '^SUCCESS\s+1\s+1$' -or $count -ne '1'){throw "Unexpected recovery or dispatch count: $final / $count"}
    'Sender kill after receipt: claim preserved, offline recovery and one reconciliation passed; receiver count=1.'
} finally {Remove-Job $thread -Force}
