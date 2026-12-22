# Authorized operator only. Never run on a shared or hospital deployment.
param([Parameter(Mandatory)][string]$EnvFile,
      [Parameter(Mandatory)][string]$TsharkImage,
      [switch]$PreflightOnly,[switch]$AuthorizedIsolatedCapture)
$ErrorActionPreference='Stop'
if(!$PreflightOnly -and !$AuthorizedIsolatedCapture){throw 'Explicit capture authorization required'}
$project='slide-rc230'
$window=[guid]::NewGuid().ToString('N').Substring(0,12)
$expected=@{
 'backend'='c2c8a4a7cb53adbb3ac1a0c74ab2d5457486a47c9a7705baf4fe462205cd62ac'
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
$net=(docker network inspect slide-rc230_default|ConvertFrom-Json -AsHashtable)
if($net.Containers.Count -ne 7 -or $net.IPAM.Config[0].Subnet -ne '10.253.230.0/27'){throw 'Unexpected network'}
$ip=@{}
foreach($service in $expected.Keys){
    if($service -eq 'chunks'){continue}
    $c=$instances[$service]
    if(!$net.Containers.Contains($c.Id) -or @($c.NetworkSettings.Networks.PSObject.Properties).Count -ne 1){throw 'Unexpected network member'}
    $ip[$service]=$net.Containers[$c.Id].IPv4Address.Split('/')[0]
    foreach($binding in $c.HostConfig.PortBindings.PSObject.Properties.Value){
        if($binding -and $binding.HostIp -ne '127.0.0.1'){throw 'Nonlocal binding'}
    }
}
$ports=@{nginx=80;backend=8080;receiver=8765;'slide-worker'=8000;'go-parser'=8100}
$null=docker image inspect slide-rc230-tools:tcpdump
if($LASTEXITCODE){throw 'Missing tcpdump image'}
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
        # Only this project's HTTP service sockets on its own interface. Exclude SQL, DNS and other networks.
        $listeners=@("host $($ip[$name]) and port $($ports[$name])")
        if($name -eq 'receiver'){$listeners+="host $($ip.receiver) and port 8080"}
        $peers=switch($name){
            'nginx' {'backend';'frontend'}
            'backend' {'receiver';'slide-worker'}
            'slide-worker' {'go-parser'}
        }
        foreach($peer in $peers){
            $port=if($peer -eq 'frontend'){80}else{$ports[$peer]}
            $listeners+="host $($ip[$peer]) and port $port"
            if($peer -eq 'receiver'){$listeners+="host $($ip.receiver) and port 8080"}
        }
        $bpf="tcp and (("+($listeners -join ') or (')+"))"
        docker run -d --name $cap --network "container:$($instances[$name].Id)" --cap-drop ALL --cap-add NET_RAW --security-opt no-new-privileges slide-rc230-tools:tcpdump --immediate-mode -p -U -i eth0 -s 0 -w /tmp/window.pcap $bpf | Out-Null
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
        if(($stats -match '(?m)^([0-9]+) packets captured') -and $Matches[1] -ne [regex]::Match($stats,'(?m)^([0-9]+) packets received by filter').Groups[1].Value){$issues+="counter gap $name"}
        docker cp "${cap}:/tmp/window.pcap" $file
        if($LASTEXITCODE){throw 'pcap export failed'}
        $from=$start.ToUnixTimeSeconds()
        $until=$end.ToUnixTimeSeconds()+1
        $filter="http.request && frame.time_epoch >= $from && frame.time_epoch < $until"
        "$name HTTP analysis UTC epoch [$from,$until)"
        $argsDecode=@('-n','-2','-r','/window.pcap','-o','tcp.desegment_tcp_streams:TRUE','-o','http.desegment_headers:TRUE',
          '-o','http.desegment_body:TRUE','-d','tcp.port==8000,http','-d','tcp.port==8100,http','-d','tcp.port==8080,http',
          '-d','tcp.port==8765,http','-Y',$filter,'-T','fields','-E','occurrence=a','-e','http.request.method','-e','http.request.uri')
        $lines=@(docker run --network none --rm --mount "type=bind,source=$file,target=/window.pcap,readonly" $TsharkImage @argsDecode)
        if($LASTEXITCODE -or !$lines.Count){throw 'HTTP reassembly failed or empty'}
        $methods=@($lines|ForEach-Object {($_ -split "`t")[0] -split ','})
        $methods | Group-Object | ForEach-Object {"$name $($_.Name) $($_.Count)"}
        "$name total=$($methods.Count) PUT=$(@($methods|Where-Object {$_ -eq 'PUT'}).Count)"
        if('PUT' -in $methods){$issues+="PUT $name"}
        foreach($path in $required[$name]){
            if(!($lines -match [regex]::Escape($path))){$issues+="missing $name $path"}
        }
        "$name required paths checked: $($required[$name] -join ',')"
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
