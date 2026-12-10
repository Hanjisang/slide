param(
    [Parameter(Mandatory)][string]$HistoricalCompose,
    [Parameter(Mandatory)][string]$HistoricalOverride,
    [Parameter(Mandatory)][string]$SyntheticSlide,
    [Parameter(Mandatory)][string]$LegacyAppSecret,
    [Parameter(Mandatory)][string]$DatabasePassword,
    [Parameter(Mandatory)][string]$DatabaseRootPassword,
    [ValidatePattern('^slide-v05-history[0-9]+$')][string]$Project='slide-v05-history05',
    [ValidateRange(28985,28999)][int]$Port=28985,
    [string]$ExpectedBackendImageId,
    [switch]$VerifyRollback
)
$ErrorActionPreference='Stop'
$hist=$Project
$old=$HistoricalCompose
$oldOv=$HistoricalOverride
$base="http://127.0.0.1:$Port/api"
if($ExpectedBackendImageId){
    $configured=docker image inspect $env:AT_BACKEND_IMAGE --format '{{.Id}}'
    if($LASTEXITCODE -ne 0 -or $configured -cne $ExpectedBackendImageId){throw 'Unexpected configured upgrade Backend image'}
}
function Login($password) {
    $token=(Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=$password}|ConvertTo-Json)).data.token
    if(!$token){throw 'Historical test login failed'}
    @{Authorization="Bearer $token"}
}
function Sql($query) {
    $out=$query | docker exec -i "$hist-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -Nr -u "$MYSQL_USER" "$MYSQL_DATABASE"'
    if($LASTEXITCODE -ne 0){throw 'Historical fixture query failed'}
    $out
}
$h=Login ('Admin'+'@123')
$case=(Invoke-RestMethod "$base/slides/cases" -Headers $h).data|Select-Object -First 1
$file=Get-Item -LiteralPath $SyntheticSlide
$upload=Invoke-RestMethod "$base/slides/upload" -Method Post -Headers $h -Form @{caseId=[string]$case.id;slideNo=('AT-HISTORY-'+[guid]::NewGuid().ToString('N').Substring(0,8));file=$file}
$slide=[long]$upload.data.id
if(!$slide){throw 'Original upload did not register an object'}
$batch=(Invoke-RestMethod "$base/report-batches" -Method Post -Headers $h -ContentType application/json -Body (@{reportType='PATHOLOGY';format='JSON';caseIds=@($case.id)}|ConvertTo-Json)).data.id
if(!$batch){throw 'Original report generation failed'}
$fixture=Join-Path $env:TEMP "$hist-report-before.json"
Invoke-WebRequest "$base/report-batches/$batch/download" -Headers $h -OutFile $fixture
Sql "INSERT INTO report_plan(name,template_id,frequency_type,enabled) VALUES ('AT legacy schedule',1,'MANUAL',1);" | Out-Null
docker compose -p $hist -f $old -f $oldOv stop backend
if($LASTEXITCODE -ne 0){throw 'Could not freeze historical writer'}
docker exec "$hist-mysql-1" sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction --databases medical_report mock_hospital > /tmp/at-original.sql'
if($LASTEXITCODE -ne 0){throw 'Snapshot failed'}
$snapshot=Join-Path $env:TEMP ($hist+'-original-'+[guid]::NewGuid().ToString('N')+'.sql')
docker cp ${hist}-mysql-1:/tmp/at-original.sql $snapshot
if($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $snapshot)){throw 'Historical snapshot export failed'}
$reportVolume="${hist}_report_data"
$reportSnapshot=Join-Path $env:TEMP "$hist-pre-migration-reports.tar"
if($VerifyRollback){
    $owner=docker volume inspect $reportVolume --format '{{index .Labels "com.docker.compose.project"}}'
    if($LASTEXITCODE -ne 0 -or $owner -cne $hist){throw 'Original reports volume is outside the isolated project'}
    docker run --rm --mount "type=volume,source=$reportVolume,target=/reports,readonly" --mount "type=bind,source=$env:TEMP,target=/snapshot" alpine:3.22 tar -cf "/snapshot/$hist-pre-migration-reports.tar" -C /reports .
    if($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $reportSnapshot)){throw 'Historical reports snapshot failed'}
}
$env:APP_SECRET=$LegacyAppSecret
$env:INSTITUTION_CODE='HISTORY05'
$env:MYSQL_PASSWORD=$DatabasePassword
$env:MYSQL_ROOT_PASSWORD=$DatabaseRootPassword
$env:BOOTSTRAP_ADMIN_PASSWORD=[guid]::NewGuid().ToString('N')
$ov=Join-Path $env:TEMP "$hist-upgrade.yml"
$env:AT_SLIDE_CACHE_VOLUME="${hist}_slide_cache"
(Get-Content docker-compose.acceptance.yml -Raw).Replace('28885', [string]$Port) | Set-Content $ov
$co=@('-p',$hist,'-f','docker-compose.yml','-f',$ov)
foreach($target in 1,2,3) {
    docker compose @co run --rm --no-deps -e LEGACY_STORAGE_READ=true backend --spring.main.web-application-type=none --app.scheduling-enabled=false --app.legacy-secret-migration=true "--migrate-storage-target=$target" --commit-storage-cutover 2>&1 | Select-String 'Storage migration|Caused by:'
    if($LASTEXITCODE -ne 0){throw "Migration failed for target $target"}
}
docker stop "$hist-minio-1" | Out-Null
$env:APP_SECRET=[guid]::NewGuid().ToString('N')+[guid]::NewGuid().ToString('N')
docker compose @co up -d --no-build --wait --wait-timeout 60 mysql go-parser slide-worker backend
if($LASTEXITCODE -ne 0){throw 'Final image did not start'}
foreach($component in @(@('backend',$env:AT_BACKEND_IMAGE),@('slide-worker',$env:AT_WORKER_IMAGE),@('go-parser',$env:AT_PARSER_IMAGE))){
    $expected=docker image inspect $component[1] --format '{{.Id}}'
    $actual=docker inspect "$hist-$($component[0])-1" --format '{{.Image}}'
    if($LASTEXITCODE -ne 0 -or !$expected -or $actual -cne $expected){throw "Unexpected upgraded $($component[0]) image"}
    "$($component[0]) $actual"
}
$h=Login $env:BOOTSTRAP_ADMIN_PASSWORD
$source=(Invoke-RestMethod "$base/data-sources" -Headers $h).data | Where-Object code -eq 'MOCK_HIS' | Select-Object -First 1
if($source.credential_status -ne 'RECONFIGURE_REQUIRED'){throw 'Legacy source was not classified after key rotation'}
$task=(Invoke-RestMethod "$base/collect-tasks" -Headers $h).data | Where-Object data_source_id -eq $source.id | Select-Object -First 1
if(!$task.id -or $task.enabled){throw 'Legacy demo collect task should remain disabled'}
$reconfigure=@{name=$source.name;code=$source.code;connectorType='DATABASE';systemType='HIS';databaseType='MYSQL';host='mysql';port=3306;databaseName='mock_hospital';username='medical';password=$DatabasePassword;jdbcUrl='jdbc:mysql://mysql:3306/mock_hospital?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai';enabled=$true}
$saved=Invoke-RestMethod "$base/data-sources/$($source.id)" -Method Post -Headers $h -ContentType application/json -Body ($reconfigure|ConvertTo-Json)
if($saved.code -ne 0){throw 'Reconfiguration failed'}
$tested=Invoke-RestMethod "$base/data-sources/$($source.id)/test" -Method Post -Headers $h
if($tested.code -ne 0){throw 'Historical source connection failed after reconfiguration'}
$collected=Invoke-RestMethod "$base/collect-tasks/$($task.id)/execute" -Method Post -Headers $h
$readySource=(Invoke-RestMethod "$base/data-sources" -Headers $h).data | Where-Object id -eq $source.id
if($collected.code -ne 0 -or $collected.data.successCount -lt 1 -or $collected.data.failedCount -ne 0 -or $readySource.credential_status -ne 'READY'){throw 'Historical collection failed after credential repair'}
'Historical source: RECONFIGURE_REQUIRED -> READY, real MySQL connection and collection succeeded.'
$remaining=Sql "SELECT COUNT(*) FROM file_asset a LEFT JOIN storage_target t ON t.id=a.storage_target_id WHERE a.deleted=0 AND (t.id IS NULL OR t.storage_type <> 'FILE');"
if($remaining -ne '0'){throw 'Active file references still use an invalid or legacy storage target'}
'Active asset references to non-FILE or missing targets: 0.'
$analyze=Invoke-RestMethod "$base/slides/$slide/analyze" -Method Post -Headers $h
$thumb=Invoke-WebRequest "$base/slides/$slide/thumbnail" -Headers $h
$after=Join-Path $env:TEMP "$hist-report-after.json"
Invoke-WebRequest "$base/report-batches/$batch/download" -Headers $h -OutFile $after
$denied=Invoke-WebRequest "$base/report-batches/$batch/send" -Method Post -Headers $h -SkipHttpErrorCheck
$asset=(Invoke-RestMethod "$base/files?fileType=SLIDE" -Headers $h).data | Where-Object business_id -eq $slide | Select-Object -First 1
$archive=(Invoke-RestMethod "$base/slides/$slide/archive" -Method Post -Headers $h -ContentType application/json -Body '{}').data
$backup=(Invoke-RestMethod "$base/backups/files/$($asset.id)" -Method Post -Headers $h -ContentType application/json -Body '{}').data
$recovered=Join-Path $env:TEMP "$hist-restored.svs"
Invoke-WebRequest "$base/backups/tasks/$($backup.id)/download" -Headers $h -OutFile $recovered
if($analyze.data.status -ne 'READY' -or !$thumb.RawContentLength -or $denied.StatusCode -ne 403 -or
    $archive.status -ne 'SUCCESS' -or $backup.status -ne 'SUCCESS' -or
    (Get-FileHash $after).Hash -ne (Get-FileHash $fixture).Hash -or
    (Get-FileHash $recovered).Hash -ne (Get-FileHash $file).Hash){throw 'Upgraded fixture verification failed'}
"Fresh ce9c29d fixture: READY, JPEG=$($thumb.RawContentLength), historical report hash matches, send=403, archive/backup/recovery matched."
"Synthetic SQL snapshot exported outside the container. Restore rehearsal is a separate check."
if($VerifyRollback){
    $rollbackProject="$hist-rollback"
    $rollbackPort=28999
    if($Port -eq $rollbackPort){throw 'Choose a different upgrade port than the rollback port'}
    $rollbackBase="http://127.0.0.1:$rollbackPort/api"
    $oldDb="$rollbackProject-mysql-1"
    $rollbackOverride=New-TemporaryFile
    @"
volumes:
  minio_data:
    external: true
    name: ${hist}_minio_data
"@ | Set-Content -LiteralPath $rollbackOverride.FullName
    $env:APP_SECRET=$LegacyAppSecret
    $env:AT_HISTORICAL_PORT=[string]$rollbackPort
    $rollback=@('-p',$rollbackProject,'-f',$old,'-f',$oldOv,'-f',$rollbackOverride.FullName)
    try {
        $source=docker volume inspect "${hist}_minio_data" --format '{{index .Labels "com.docker.compose.project"}}'
        if($LASTEXITCODE -ne 0 -or $source -cne $hist){throw 'Original MinIO volume is not owned by the isolated upgrade project'}
        $running=docker ps -q --filter "volume=${hist}_minio_data"
        if($LASTEXITCODE -ne 0 -or $running){throw 'Original MinIO volume has an active writer'}
        docker compose @rollback up -d --no-build --wait --wait-timeout 75 mysql minio
        if($LASTEXITCODE -ne 0){throw 'Could not start historical rollback infrastructure'}
        docker compose @rollback up -d --no-build --no-deps slide-worker
        if($LASTEXITCODE -ne 0){throw 'Could not start historical rollback Worker'}
        docker cp $snapshot "${oldDb}:/tmp/at-staged-rollback.sql"
        if($LASTEXITCODE -ne 0){throw 'Could not stage snapshot for restore'}
        docker exec $oldDb sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot </tmp/at-staged-rollback.sql'
        if($LASTEXITCODE -ne 0){throw 'Historical database snapshot restore failed'}
        $rollbackReportVolume="${rollbackProject}_report_data"
        docker volume create --label "com.docker.compose.project=$rollbackProject" --label 'com.docker.compose.volume=report_data' $rollbackReportVolume | Out-Null
        if($LASTEXITCODE -ne 0){throw 'Rollback reports volume creation failed'}
        docker run --rm --mount "type=volume,source=$rollbackReportVolume,target=/reports" --mount "type=bind,source=$reportSnapshot,target=/snapshot.tar,readonly" alpine:3.22 tar -xf /snapshot.tar -C /reports
        if($LASTEXITCODE -ne 0){throw 'Historical reports restore failed'}
        docker compose @rollback up -d --no-build --no-deps --wait --wait-timeout 75 backend
        if($LASTEXITCODE -ne 0){throw 'Could not start historical backend after restore'}
        $base=$rollbackBase
        $historical=Login ('Admin'+'@123')
        $reportCopy=Join-Path $env:TEMP "$hist-report-rollback.json"
        $slideCopy=Join-Path $env:TEMP "$hist-slide-rollback.svs"
        Invoke-WebRequest "$base/report-batches/$batch/download" -Headers $historical -OutFile $reportCopy
        Invoke-WebRequest "$base/slides/$slide/download" -Headers $historical -OutFile $slideCopy
        if((Get-FileHash $reportCopy).Hash -ne (Get-FileHash $fixture).Hash -or (Get-FileHash $slideCopy).Hash -ne (Get-FileHash $file).Hash){throw 'Rollback original content differs'}
        'Rollback: old Backend, original encryption key, restored pre-migration SQL and preserved MinIO volume. Both historical file SHA-256 values match.'
    }finally{
        docker compose @rollback stop backend slide-worker minio mysql
        Remove-Item -LiteralPath $rollbackOverride.FullName
    }
}
