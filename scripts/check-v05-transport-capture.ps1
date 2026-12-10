param(
    [ValidateSet('Start','Stop')][string]$Action,
    [ValidatePattern('^[a-z0-9-]+$')][string]$Window='normal'
)
$ErrorActionPreference='Stop'
$project='slide-v05-review05'
$components=@('nginx','backend','slide-worker','go-parser')
"$Action capture window $Window at $([DateTime]::UtcNow.ToString('o')) UTC"
foreach($component in $components){
  $capture="$project-capture-$Window-$component"
  if($Action -eq 'Start'){
    docker run -d --name $capture --network "container:$project-$component-1" --cap-add NET_RAW --cap-add NET_ADMIN alpine:3.22 sh -ec 'apk add --no-cache tcpdump >/dev/null; exec tcpdump -U -i any -s 0 -w /tmp/trace.pcap tcp'|Out-Null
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
    docker run --rm --mount "type=bind,source=$file,target=/trace.pcap,readonly" alpine:3.22 sh -ec 'apk add --no-cache tcpdump >/dev/null; tcpdump -Annr /trace.pcap 2>/dev/null | sed -nE "s/.*(GET|POST|PUT|HEAD|DELETE|OPTIONS|PATCH) [^ ]+ HTTP\/1\.[01].*/\1/p" | sort | uniq -c'
    if($LASTEXITCODE -ne 0){throw "Capture read failed for $component"}
  }
}
