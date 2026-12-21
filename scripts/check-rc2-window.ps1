# Authorized operator only. Never run on a shared or hospital deployment.
param([Parameter(Mandatory)][string]$EnvFile,
      [Parameter(Mandatory)][string]$TsharkImage,
      [switch]$PreflightOnly,[switch]$AuthorizedIsolatedCapture)
$ErrorActionPreference='Stop'
if(!$PreflightOnly -and !$AuthorizedIsolatedCapture){throw 'Explicit capture authorization required'}
$project='slide-rc230'
$window=[guid]::NewGuid().ToString('N').Substring(0,12)
$expected=@{
 'backend'='d100af09ae259498e0ba16fe97bae8edc466b4085f3a99e262c6f743bd273f2f'
 'frontend'='162ba4d596be2812e82fc0933d6d8c5395ae703e0971fef15e7164804772fa51'
 'nginx'='5616878291a2eed594aee8db4dade5878cf7edcb475e59193904b198d9b830de'
 'slide-worker'='651c21381c4b329bb6f72547ef69cd07e468f64a21c2f8c09b9efe05ccd799d4'
 'go-parser'='9ea58693d15650fdc330259fe3979131f85e32f9dde16b03979de84d2a8e0cee'
 'mysql'='b3b90af2a6552ae30c266fdb7d5dd55f3afb72404bb78d37fe8a23eb857fd3fb'
 'receiver'='f6b83a245483b0473b178d21174840f9077efb1f8f2de4a1bedcc28b7f361d45'
 'chunks'='f6b83a245483b0473b178d21174840f9077efb1f8f2de4a1bedcc28b7f361d45'
}
$cfg=Get-Content $EnvFile -Raw|ConvertFrom-StringData
if($cfg.AT_SLIDE_CACHE_VOLUME -ne 'slide-rc230_cache' -or $cfg.INSTITUTION_CODE -ne 'CONTRACT46'){throw 'Not the isolated fixture'}
$instances=@{}
foreach($service in $expected.Keys){
    $c=(docker inspect "$project-$service-1" | ConvertFrom-Json)[0]
    if($LASTEXITCODE -or !$c.State.Running -or $c.Config.Labels.'com.docker.compose.project' -cne $project -or
       $c.Image -cne "sha256:$($expected[$service])"){throw "Unexpected $service"}
    $instances[$service]=$c
}
if($instances.chunks.HostConfig.NetworkMode -ne "container:$($instances.receiver.Id)"){throw 'Chunk traffic outside receiver namespace'}
$null=docker image inspect $TsharkImage
if($LASTEXITCODE){throw 'Local TShark image with tshark entrypoint required'}
if($PreflightOnly){'Preflight only: eight images, receiver network and analyzer present. No capture.';return}
$captures=@{}
$required=@{
 'nginx'=@('/report-plans','/collect-tasks','/cleaning/rules','/retry','/report-progress/summary','/delivery-review','/download','/archive','/backups/','/revalidate')
 'backend'=@('/cleaning/rules','/retry','/receive','/resumable/','/analyze')
 'receiver'=@('/history','/receive','/normal','/resumable/')
 'slide-worker'=@('/analyze','/thumbnail','/tiles/')
 'go-parser'=@('/analyze','/thumbnail','/tiles/')
}
$issues=@()
$completed=$false
try {
    foreach($name in $required.Keys){
        $cap="$project-cap-$window-$name"
        docker run -d --name $cap --network "container:$($instances[$name].Id)" --cap-add NET_RAW --cap-add NET_ADMIN alpine:3.22 sh -ec 'apk add --no-cache tcpdump >/dev/null; exec tcpdump -p -U -i any -s 0 -w /tmp/window.pcap tcp' | Out-Null
        if($LASTEXITCODE){throw "Capture unavailable for $name"}
        $captures[$name]=$cap
        for($n=0;$n -lt 40;$n++){
            if((docker logs $cap 2>&1 | Out-String) -match 'listening on'){break}
            Start-Sleep 1
        }
        if($n -eq 40){throw "Not listening on $name"}
    }
    $start=[DateTimeOffset]::UtcNow
    "Window $window start UTC $($start.ToString('o'))"
    & "$PSScriptRoot/check-rc2-business.ps1" -EnvFile $EnvFile
    $completed=$true
    $end=[DateTimeOffset]::UtcNow
    "Window $window end UTC $($end.ToString('o'))"
} finally {
    foreach($cap in $captures.Values){
        docker stop -t 10 $cap | Out-Null
        if($LASTEXITCODE){$issues+="stop $cap"}
        if(!$completed){docker rm $cap | Out-Null}
    }
}
foreach($name in $captures.Keys){
    $cap=$captures[$name]
    $file=Join-Path ([IO.Path]::GetTempPath()) "$cap.pcap"
    try {
        $stats=docker logs --tail 4 $cap 2>&1 | Out-String
        "$name $stats"
        if($stats -notmatch '(?m)^0 packets dropped by kernel' -or $stats -notmatch '(?m)^[1-9][0-9]* packets captured'){$issues+="loss or empty $name"}
        docker cp "${cap}:/tmp/window.pcap" $file
        if($LASTEXITCODE){throw 'pcap export failed'}
        $from=$start.ToUnixTimeSeconds()
        $until=$end.ToUnixTimeSeconds()+1
        $filter="http.request && frame.time_epoch >= $from && frame.time_epoch < $until"
        "$name HTTP analysis UTC epoch [$from,$until)"
        $argsDecode=@('-n','-2','-r','/window.pcap','-o','tcp.desegment_tcp_streams:TRUE','-o','http.desegment_headers:TRUE',
          '-o','http.desegment_body:TRUE','-d','tcp.port==8000,http','-d','tcp.port==8100,http','-d','tcp.port==8080,http',
          '-d','tcp.port==8765,http','-Y',$filter,'-T','fields','-E','occurrence=a','-e','http.request.method','-e','http.request.uri')
        $lines=@(docker run --rm --mount "type=bind,source=$file,target=/window.pcap,readonly" $TsharkImage @argsDecode)
        if($LASTEXITCODE -or !$lines.Count){throw 'HTTP reassembly failed or empty'}
        $methods=@($lines|ForEach-Object {($_ -split "`t")[0] -split ','})
        $methods | Group-Object | ForEach-Object {"$name $($_.Name) $($_.Count)"}
        if('PUT' -in $methods){$issues+="PUT $name"}
        foreach($path in $required[$name]){
            if(!($lines -match [regex]::Escape($path))){$issues+="missing $name $path"}
        }
        $current=(docker inspect "$project-$name-1"|ConvertFrom-Json)[0]
        if($current.Id -ne $instances[$name].Id -or $current.State.StartedAt -ne $instances[$name].State.StartedAt){$issues+="restart $name"}
    } catch {
        $issues+="analysis failed $name"
    } finally {
        if(Test-Path -LiteralPath $file){Remove-Item -LiteralPath $file}
        docker rm $cap | Out-Null
    }
}
if($issues.Count){throw ($issues -join ', ')}
'Five components covered, no HTTP PUT observed.'
