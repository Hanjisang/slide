param([Parameter(Mandatory)][string]$EnvFile,[switch]$Partial)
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
$diagnosis=if($Partial){"REPEAT('SYNTHETIC-',2000)"}else{'NULL'}
$case=Sql "INSERT INTO pathology_case(pathology_no,case_status,pathology_diagnosis) VALUES (UUID(),'CREATED',$diagnosis); SELECT LAST_INSERT_ID();"
$receipt=$(if($Partial){'partial-'}else{'hold-'})+[guid]::NewGuid().ToString('N')
$body=@{reportType='PATHOLOGY';format='JSON';caseIds=@([long]$case);senderType='HTTP';endpoint="http://$p-receiver2:8080/$receipt"}
$batch=(Invoke-RestMethod "$base/report-batches" -Method Post -Headers $headers -ContentType application/json -Body ($body|ConvertTo-Json)).data.batch
$id=[long]$batch.id
if(!$id){throw 'Batch fixture was not generated'}
$original=(Invoke-WebRequest "$base/report-batches/$id/download" -Headers $headers).Content
$originalHash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([byte[]]$original))
if($Partial -and $original.Length -le 4096){throw 'Partial fixture must exceed the receiver read bound'}
function ReceiverState {
    $state=docker exec "$p-receiver2" node -e "fetch('http://localhost:8080/state/$receipt').then(r=>r.text()).then(console.log)"
    if($LASTEXITCODE){throw 'Could not read receiver evidence'}
    $state | ConvertFrom-Json
}
$thread=Start-ThreadJob -ArgumentList $base,$headers,$id -ScriptBlock {
    param($base,$headers,$id)
    try{Invoke-WebRequest "$base/report-batches/$id/send" -Method Post -Headers $headers -TimeoutSec 70|Out-Null}catch{}
}
try {
    $seen=$false
    for($i=0;$i -lt 30;$i++){
        if($Partial){
            $received=ReceiverState
            if($received.bytes -gt 0 -and $received.bytes -lt $received.expected -and !$received.complete -and !$received.closed){$seen=$true;break}
        }else{
            docker exec "$p-receiver2" test -s "/tmp/accepted-$receipt" 2>$null
            if($LASTEXITCODE -eq 0){$seen=$true;break}
        }
        Start-Sleep -Milliseconds 400
    }
    if(!$seen){throw 'Receiver did not reach the selected interruption boundary'}
    $state=Sql "SELECT status,send_execution_id FROM report_batch WHERE id=$id"
    if($state -notmatch '^REPORTING\s+[-0-9a-f]+$'){throw "No in-flight claim: $state"}
    $execution=$state.Split("`t")[1]
    docker kill "$p-backend-1"|Out-Null
    if($LASTEXITCODE -ne 0){throw 'Backend kill failed'}
    $stateAfter=Sql "SELECT status,send_execution_id FROM report_batch WHERE id=$id"
    if($stateAfter -ne $state){throw 'Claim did not survive termination'}
    if($Partial){
        $closed=$false
        for($i=0;$i -lt 20;$i++){
            $received=ReceiverState
            if($received.complete -or $received.sha256){throw 'Receiver saved an unexpected complete file'}
            if($received.closed){$closed=$true;break}
            Start-Sleep -Milliseconds 500
        }
        if(!$closed){throw 'Original connection was not observed closed'}
    }
    $env:AT_SLIDE_CACHE_VOLUME="${p}_slide_cache"
    docker compose --env-file $envFile -p $p -f docker-compose.yml -f docker-compose.demo.yml -f docker-compose.acceptance.yml run --rm --no-deps backend --spring.main.web-application-type=none --app.scheduling-enabled=false "--recover-stopped-delivery=$id" "--stopped-execution-id=$execution" '--stop-evidence=Isolated sender process terminated and receiver evidence checked' | Out-Null
    if($LASTEXITCODE -ne 0){throw 'Offline recovery failed'}
    if((Sql "SELECT status FROM report_batch WHERE id=$id") -ne 'DELIVERY_UNKNOWN'){throw 'Offline recovery did not isolate the batch'}
    docker start "$p-backend-1"|Out-Null
    for($i=0;$i -lt 30;$i++){
       try{if((Invoke-RestMethod "$base/system/ping" -TimeoutSec 2).code -eq 0){break}}catch{}
       Start-Sleep -Seconds 1
    }
    $headers=Login
    $evidence=if($Partial){@{outcome='NOT_RECEIVED';reason='First connection closed with partial bytes and no complete file'}}else{@{outcome='RECEIVED';reason='Synthetic receiver persisted original before process termination'}}
    $review=Invoke-RestMethod "$base/report-batches/$id/delivery-review" -Headers $headers -Method Post -ContentType application/json -Body ($evidence|ConvertTo-Json)
    if($review.code -ne 0){throw 'Manual reconciliation failed'}
    if($Partial){
        if((Sql "SELECT status,next_retry_time IS NULL FROM report_batch WHERE id=$id") -notmatch '^FAILED\s+1$'){throw 'Manual reconciliation did not produce a manual-only retry state'}
        $replay=Invoke-RestMethod "$base/report-batches/$id/send" -Headers $headers -Method Post
        $received=ReceiverState
        if(!$replay.data.success -or $received.complete -ne 1 -or $received.sha256 -ne $originalHash){throw 'Explicit replay did not save exactly the original file once'}
        "Partial bytes=$($received.bytes)/$($received.expected), replay SHA-256=$originalHash"
    }
    $final=Sql "SELECT status,send_execution_id IS NULL,(SELECT COUNT(*) FROM report_delivery_review WHERE batch_id=$id) FROM report_batch WHERE id=$id"
    $count=docker exec "$p-receiver2" node -e "fetch('http://localhost:8080/count/$receipt').then(r=>r.text()).then(console.log)"
    if($final -notmatch '^SUCCESS\s+1\s+1$' -or $count -ne '1'){throw "Unexpected recovery or dispatch count: $final / $count"}
    'Sender kill: claim preserved, offline recovery and one reconciliation passed; receiver count=1.'
} finally {Remove-Job $thread -Force}
