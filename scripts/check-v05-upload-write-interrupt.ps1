param([Parameter(Mandatory)][string]$ExpectedBackendImageId)
$ErrorActionPreference='Stop'
$project='slide-v05-review05'
$backend="$project-backend-1"
$base='http://127.0.0.1:28885/api'
$identity=docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}} {{.Image}}' $backend
if($LASTEXITCODE -ne 0 -or $identity -cne "$project $ExpectedBackendImageId"){throw 'Unexpected isolated Backend identity'}
function CountSlide($slideNo){
    "SELECT COUNT(*) FROM slide_file WHERE slide_no='$slideNo';" | docker exec -i "$project-mysql-1" sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -u "$MYSQL_USER" "$MYSQL_DATABASE"'
    if($LASTEXITCODE){throw 'Could not verify slide registration'}
}
$token=(Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=('Admin'+'@123')}|ConvertTo-Json)).data.token
if(!$token){throw 'Isolated login failed'}
$case=(Invoke-RestMethod "$base/slides/cases" -Headers @{Authorization="Bearer $token"}).data|Select-Object -First 1
$slideNo='AT-WRITE-'+[guid]::NewGuid().ToString('N')
$path=Join-Path $env:TEMP "$slideNo.svs"
$stream=[IO.File]::Open($path,[IO.FileMode]::CreateNew)
try{$stream.SetLength(8MB)}finally{$stream.Dispose()}
$job=$null
$stopped=$false
try {
    $job=Start-ThreadJob -ArgumentList $base,$token,$case.id,$slideNo,$path -ScriptBlock {
        param($base,$token,$caseId,$slideNo,$path)
        curl.exe --silent --show-error --max-time 80 --limit-rate 128k -H 'Expect:' -H "Authorization: Bearer $token" -F "caseId=$caseId" -F "slideNo=$slideNo" -F "file=@$path" "$base/slides/upload"
    }
    $observed=$false
    for($i=0;$i -lt 30;$i++){
        $parts=@(docker exec $backend find /data/acceptance-tmp -name 'upload_*.tmp' -type f)
        if($LASTEXITCODE){throw 'Could not inspect isolated multipart temporary directory'}
        if($parts.Count -eq 1){
            $size=[long](docker exec $backend stat -c %s $parts[0])
            if($size -gt 0 -and $size -lt 8MB){$observed=$true;break}
        }
        Start-Sleep -Milliseconds 300
    }
    if(!$observed){throw "No active partial multipart disk write observed. $(Receive-Job $job)"}
    $size=docker exec $backend stat -c %s $parts[0]
    docker kill $backend | Out-Null
    if($LASTEXITCODE){throw 'Could not terminate Backend'}
    $stopped=$true
    if((CountSlide $slideNo) -ne '0'){throw 'Incomplete upload was registered as a slide'}
    $orphan=docker run --rm --mount "type=volume,source=${project}_acceptance_tmp,target=/files,readonly" alpine:3.22 find /files -name 'upload_*.tmp' -type f -size +0c
    if($LASTEXITCODE -ne 0 -or !$orphan){throw 'Incomplete upload was not preserved for verification'}
    "Multipart disk write SIGKILL: partial size observed=$size, registered slides=0."
}finally{
    if($job){Remove-Job $job -Force}
    if($stopped){docker start $backend | Out-Null}
    Remove-Item -LiteralPath $path
}
