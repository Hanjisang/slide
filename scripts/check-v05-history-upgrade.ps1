param(
    [Parameter(Mandatory)][string]$HistoricalCompose,
    [Parameter(Mandatory)][string]$HistoricalOverride,
    [Parameter(Mandatory)][string]$SyntheticSlide,
    [Parameter(Mandatory)][string]$LegacyAppSecret,
    [Parameter(Mandatory)][string]$DatabasePassword,
    [Parameter(Mandatory)][string]$DatabaseRootPassword,
    [ValidatePattern('^slide-v05-history[0-9]+$')][string]$Project='slide-v05-history05',
    [ValidateRange(28985,28999)][int]$Port=28985
)
$ErrorActionPreference='Stop'
$hist=$Project
$old=$HistoricalCompose
$oldOv=$HistoricalOverride
$base="http://127.0.0.1:$Port/api"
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
$h=Login $env:BOOTSTRAP_ADMIN_PASSWORD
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
