param([Parameter(Mandatory)][string]$Token,[switch]$Rc2,[switch]$Fresh31)
$ErrorActionPreference='Stop'
if($Fresh31 -and !$Rc2){throw 'Fresh fixture requires Rc2 checks'}
$base=if($Fresh31){'http://127.0.0.1:29298/api'}elseif($Rc2){'http://127.0.0.1:29098/api'}else{'http://127.0.0.1:28888/api'}
$receiver=if($Rc2){'receiver'}else{'slide-v05-review05-receiver2'}
$headers=@{Authorization="Bearer $Token"}
$fixture=Join-Path $env:TEMP ('acceptance-'+[guid]::NewGuid().ToString('N')+'.csp')
try {
    node (Join-Path $PSScriptRoot 'v05-synthetic-csp.cjs') $fixture
    if($LASTEXITCODE){throw 'Synthetic CSP creation failed'}
    $case=(Invoke-RestMethod "$base/slides/cases" -Headers $headers).data | Select-Object -First 1
    $upload=Invoke-RestMethod "$base/slides/upload" -Headers $headers -Method Post -Form @{caseId=[string]$case.id;slideNo=[guid]::NewGuid().ToString('N');file=(Get-Item -LiteralPath $fixture)}
    $id=[long]$upload.data.id
    if(!$id){throw 'Synthetic CSP upload failed'}
    $parsed=Invoke-RestMethod "$base/slides/$id/analyze" -Headers $headers -Method Post
    $slide=(Invoke-RestMethod "$base/slides/$id" -Headers $headers).data
    if($parsed.data.status -ne 'READY' -or $slide.file_format -ne 'CSP' -or $slide.width -ne 512 -or $slide.height -ne 256 -or $slide.level_count -ne 2){throw ('Unexpected CSP result: '+($parsed.data|ConvertTo-Json -Compress))}
    foreach($resource in @('thumbnail','tiles/0/0/0')){
        $image=Invoke-WebRequest "$base/slides/$id/$resource" -Headers $headers
        $bytes=[byte[]]$image.Content
        if($bytes.Length -lt 4 -or $bytes[0] -ne 255 -or $bytes[1] -ne 216 -or $bytes[-2] -ne 255 -or $bytes[-1] -ne 217){throw "Invalid JPEG for $resource"}
        "Go Parser CSP $resource JPEG bytes=$($bytes.Length)"
    }
    if($Rc2){
        $asset=(Invoke-RestMethod "$base/files?fileType=SLIDE" -Headers $headers).data | Where-Object business_id -eq $id | Select-Object -First 1
        $archive=(Invoke-RestMethod "$base/slides/$id/archive" -Method Post -Headers $headers -ContentType application/json -Body '{}').data
        $backup=(Invoke-RestMethod "$base/backups/files/$($asset.id)" -Method Post -Headers $headers -ContentType application/json -Body '{}').data
        if($archive.status -ne 'SUCCESS' -or $backup.status -ne 'SUCCESS'){throw 'Archive or backup failed'}
        $restored=Invoke-WebRequest "$base/backups/tasks/$($backup.id)/download" -Headers $headers
        $hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([byte[]]$restored.Content))
        if($hash -ne (Get-FileHash $fixture).Hash){throw 'Recovery mismatch'}
        "Archive, backup and download verified SHA256=$hash"
    }
    foreach($mode in @('HTTP','HTTP_RESUMABLE')){
        $path=if($mode -eq 'HTTP'){'normal'}else{'resumable'}
        $payload=@{reportType='PATHOLOGY';format='JSON';caseIds=@($case.id);senderType=$mode;endpoint="http://${receiver}:8080/$path"}
        $batch=(Invoke-RestMethod "$base/report-batches" -Headers $headers -Method Post -ContentType application/json -Body ($payload|ConvertTo-Json)).data.batch
        $sent=(Invoke-RestMethod "$base/report-batches/$($batch.id)/send" -Headers $headers -Method Post).data
        if(!$sent.success){throw "$mode send failed: $($sent.message)"}
        "$mode sent: $($sent.message)"
    }
} finally {if(Test-Path -LiteralPath $fixture){Remove-Item -LiteralPath $fixture}}
