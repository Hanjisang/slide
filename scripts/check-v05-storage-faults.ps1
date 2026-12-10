param([Parameter(Mandatory)][string]$EnvFile)
$ErrorActionPreference='Stop'
$project='slide-v05-review05'
$container="$project-storage-fault"
$base='http://127.0.0.1:28886/api'
$env:AT_SLIDE_CACHE_VOLUME="${project}_slide_cache"
$override=New-TemporaryFile
@'
services:
  backend:
    tmpfs:
      - /at-backup:size=1048576,mode=1777
    environment:
      STORAGE_BACKUP_ROOT: /at-backup
      APP_SCHEDULING_ENABLED: 'false'
'@ | Set-Content -LiteralPath $override.FullName
$started=$false
try {
    docker compose --env-file $EnvFile -p $project -f docker-compose.yml -f docker-compose.demo.yml -f docker-compose.acceptance.yml -f $override.FullName run -d --rm --no-deps --name $container -p '127.0.0.1:28886:8080' backend | Out-Null
    if($LASTEXITCODE -ne 0){throw 'Could not start a Backend with a limited test mount'}
    $started=$true
    $ready=$false
    for($i=0;$i -lt 40;$i++){
        try{if((Invoke-RestMethod "$base/system/ping" -TimeoutSec 2).code -eq 0){$ready=$true;break}}catch{}
        Start-Sleep -Seconds 1
    }
    if(!$ready){throw 'Storage fault Backend did not become ready'}
    $token=(Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=('Admin'+'@123')}|ConvertTo-Json)).data.token
    $headers=@{Authorization="Bearer $token"}
    $asset=(Invoke-RestMethod "$base/files?fileType=REPORT" -Headers $headers).data | Where-Object { $_.file_size -gt 1048576 } | Select-Object -First 1
    if(!$asset.id){throw 'Create an isolated report asset larger than 1 MiB before the storage capacity test'}
    $url="$base/backups/files/$($asset.id)"
    $missing=Invoke-WebRequest $url -Method Post -Headers $headers -ContentType application/json -Body '{}' -SkipHttpErrorCheck
    if($missing.StatusCode -lt 400 -or $missing.Content -notmatch 'STORAGE_MOUNT_UNAVAILABLE'){throw 'Unmarked storage did not fail closed'}
    docker exec $container sh -ec 'printf BACKUP > /at-backup/.medreport-storage; df -k /at-backup'
    if($LASTEXITCODE -ne 0){throw 'Could not mark the constrained mount'}
    $full=Invoke-WebRequest $url -Method Post -Headers $headers -ContentType application/json -Body '{}' -SkipHttpErrorCheck
    if($full.StatusCode -lt 400 -or $full.Content -notmatch 'STORAGE_WRITE_FAILED'){throw 'Short write was not rejected'}
    $tasks=(Invoke-RestMethod "$base/backups/tasks" -Headers $headers).data | Where-Object { $_.file_id -eq $asset.id } | Select-Object -First 2
    if(@($tasks).Count -ne 2 -or @($tasks | Where-Object status -ne 'FAILED').Count){throw 'Database recorded an incorrect backup result'}
    $files=docker exec $container find /at-backup -type f
    if($LASTEXITCODE -ne 0 -or @($files).Count -ne 1 -or $files -ne '/at-backup/.medreport-storage'){throw 'Backup left a partial or final file'}
    'Unmarked mount and real ENOSPC: both backup tasks FAILED; no partial or final object was published.'
}finally{
    if($started){docker stop $container | Out-Null}
    Remove-Item -LiteralPath $override.FullName
}
