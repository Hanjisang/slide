param(
    [ValidateSet('Start','Stop')][string]$Action,
    [ValidatePattern('^[a-z0-9-]+$')][string]$Window='normal',
    [string]$Tshark='tshark',
    [string]$TsharkImage,
    [switch]$IncludeReceiver
)
$ErrorActionPreference='Stop'
$project='slide-v05-review05'
$targets=@('nginx-1','backend-1','slide-worker-1','go-parser-1')
if($IncludeReceiver){$targets+='receiver2'}
if($Action -eq 'Stop' -and !$TsharkImage){ $null=Get-Command $Tshark -ErrorAction Stop }
"$Action capture window $Window at $([DateTime]::UtcNow.ToString('o')) UTC"
foreach($component in $targets){
  $capture="$project-capture-$Window-$component"
  if($Action -eq 'Start'){
    docker run -d --name $capture --network "container:$project-$component" --cap-add NET_RAW --cap-add NET_ADMIN alpine:3.22 sh -ec 'apk add --no-cache tcpdump >/dev/null; exec tcpdump -U -i any -s 0 -w /tmp/trace.pcap tcp'|Out-Null
    if($LASTEXITCODE -ne 0){throw "Capture failed for $component"}
    $listening=$false
    for($i=0;$i -lt 20;$i++){
      if((docker logs $capture 2>&1|Out-String) -match 'listening on'){$listening=$true;break}
      Start-Sleep -Seconds 1
    }
    if(!$listening){throw "Capture did not become ready for $component"}
  }else{
    docker stop -t 3 $capture|Out-Null
    if($LASTEXITCODE -ne 0){throw "Capture stop failed for $component"}
    $file=Join-Path ([IO.Path]::GetTempPath()) "$capture.pcap"
    docker cp "${capture}:/tmp/trace.pcap" $file
    if($LASTEXITCODE -ne 0){throw "Capture export failed for $component"}
    "=== $component ==="
    docker logs --tail 4 $capture
    $capturePath=if($TsharkImage){'/trace.pcap'}else{$file}
    $decode=@('-n','-2','-r',$capturePath,'-o','tcp.desegment_tcp_streams:TRUE','-o','http.desegment_headers:TRUE',
      '-o','http.desegment_body:TRUE','-d','tcp.port==8000,http','-d','tcp.port==8100,http','-d','tcp.port==8080,http',
      '-Y','http.request','-T','fields','-E','occurrence=a','-e','http.request.method')
    $http=if($TsharkImage){ docker run --rm --mount "type=bind,source=$file,target=$capturePath,readonly" $TsharkImage @decode }else{ & $Tshark @decode }
    if($LASTEXITCODE -ne 0){throw "HTTP reassembly failed for $component"}
    $methods=@($http | ForEach-Object { $_ -split ',' } | Where-Object { $_ })
    $methods | Group-Object | Sort-Object Name | Select-Object Name,Count
    if('PUT' -in $methods){$putDetected=$true}
  }
}
if($putDetected){throw 'Normal business capture contains HTTP PUT'}
