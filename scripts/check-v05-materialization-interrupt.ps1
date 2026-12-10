param([Parameter(Mandatory)][string]$ExpectedBackendImageId,[switch]$BackupWrite)
$ErrorActionPreference='Stop'
$p='slide-v05-review05'
$backend="$p-backend-1"
$base='http://127.0.0.1:28885/api'
$identity=docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}} {{.Image}}' $backend
if($LASTEXITCODE -ne 0 -or $identity -cne "$p $ExpectedBackendImageId"){throw 'Unexpected isolated Backend identity'}

function Login {
    $token=(Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=('Admin'+'@123')}|ConvertTo-Json)).data.token
    if(!$token){throw 'Isolated admin login failed'}
    @{Authorization="Bearer $token"}
}
function Sql($query) {
    $query | docker exec -i "$p-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -uroot "$MYSQL_DATABASE"'
    if($LASTEXITCODE){throw 'Fixture SQL failed'}
}
$headers=Login
$case=Sql "INSERT INTO pathology_case(pathology_no,pathology_diagnosis) VALUES (UUID(),REPEAT('SYNTHETIC-',2000)); SELECT LAST_INSERT_ID();"
$body=@{reportType='PATHOLOGY';format='JSON';caseIds=@([long]$case);senderType='HTTP';endpoint="http://$p-receiver2:8080/normal"}
$batch=(Invoke-RestMethod "$base/report-batches" -Method Post -Headers $headers -ContentType application/json -Body ($body|ConvertTo-Json)).data.batch
$id=[long]$batch.id
if(!$id){throw 'Fixture generation failed'}
$mapping=Sql "SELECT CONCAT(v.storage_target_id,'/',v.object_key) FROM file_asset a JOIN file_version v ON v.file_id=a.id AND v.version_no=1 JOIN storage_target t ON t.id=v.storage_target_id WHERE a.business_id=$id AND a.file_type='REPORT' AND t.mount_alias='LEGACY';"
if($mapping -cnotmatch '^\d+/files/report/\d+/[A-Za-z0-9_.-]+$'){throw 'Cannot isolate the synthetic original object'}
$object="/data/storage/$mapping"
$assetId=Sql "SELECT id FROM file_asset WHERE business_id=$id AND file_type='REPORT';"
if($assetId -notmatch '^\d+$'){throw 'Could not isolate the generated asset'}
$route=if($BackupWrite){"$base/backups/files/$assetId"}else{"$base/report-batches/$id/send"}
$mark=Sql "SELECT CONCAT(status,':',send_execution_id IS NULL) FROM report_batch WHERE id=$id;"
$thread=$null
$displaced=$false
try {
    docker exec $backend sh -ec 'test -f "$1"; test ! -e "$1.at-original"; mv "$1" "$1.at-original"; mkfifo "$1"' sh $object
    if($LASTEXITCODE){throw 'Could not throttle the synthetic original'}
    $displaced=$true
    $producer=if($BackupWrite){'cat "$1.at-original" >"$1"; sleep 2; exec 3>"$1"; head -c 16384 "$1.at-original" >&3; sleep 90'}else{'exec 3>"$1"; head -c 4096 "$1.at-original" >&3; sleep 90'}
    docker exec -d $backend sh -ec $producer sh $object
    if($LASTEXITCODE){throw 'Synthetic stream did not start'}
    $thread=Start-ThreadJob -ArgumentList $route,$headers -ScriptBlock {
        param($route,$headers)
        try{Invoke-WebRequest $route -Method Post -Headers $headers -ContentType application/json -Body '{}' -TimeoutSec 95|Out-Null}catch{Write-Output $_.Exception.Message}
    }
    $observed=@()
    for($i=0;$i -lt 25;$i++){
        if($BackupWrite){
            $observed=@(docker exec $backend sh -ec 'find /data/storage-backup -path "*/file-$1/*" -name ".upload-*.part" -size +0c -size -20466c' sh $assetId)
        }else{
            $observed=@(docker exec $backend sh -ec 'find /data/acceptance-tmp -maxdepth 2 -name "*.json" -path "*/medreport-send-*/*" -size 4096c')
        }
        if($observed.Count){break}
        Start-Sleep -Milliseconds 400
    }
    if($observed.Count -ne 1){throw "Did not observe exactly one partial write. $(Receive-Job $thread)"}
    docker kill $backend | Out-Null
    if($LASTEXITCODE){throw 'Backend did not terminate'}
    $after=Sql "SELECT CONCAT(status,':',send_execution_id IS NULL) FROM report_batch WHERE id=$id;"
    if($after -cne $mark){throw 'Interrupted copy changed batch status or claimed sending'}
    if($BackupWrite){
        $rows=Sql "SELECT status,target_md5 IS NULL FROM backup_task WHERE file_id=$assetId;"
        if($rows -notmatch '^COPYING\s+1$'){throw "Unexpected interrupted backup state: $rows"}
        $published=@(docker run --rm --mount "type=volume,source=${p}_backup_data,target=/check,readonly" alpine:3.22 find /check -path "*/file-$assetId/*" -type f)
        if($LASTEXITCODE -ne 0 -or $published.Count -ne 1 -or $published[0] -notmatch '/\.upload-[^/]+\.part$'){throw 'Interrupted backup published an effective object'}
        'Backup write SIGKILL: only an incomplete .part exists, no target checksum or successful backup.'
    }else{
        $candidates=@(& (Join-Path $PSScriptRoot 'check-v05-orphan-inventory.ps1') -Project $p -IncludeSendTemp)
        $partial=$observed[0].Substring('/data/acceptance-tmp/'.Length)
        if(-not ($candidates | Where-Object {$_.Path -ceq $partial -and $_.Action -eq 'inventory'})){throw 'Inventory missed partially materialized file'}
        'Materialization SIGKILL: 4096-byte partial identified by read-only inventory; batch and send claim unchanged.'
    }
}finally{
    if($thread){Remove-Job $thread -Force}
    if($displaced){
        docker run --rm --mount "type=volume,source=${p}_storage_data,target=/data/storage" alpine:3.22 sh -ec 'test -p "$1"; test -f "$1.at-original"; mv -f "$1.at-original" "$1"' sh $object
        if($LASTEXITCODE){throw 'Restore the isolated synthetic original before restarting Backend'}
    }
    docker start $backend|Out-Null
}
