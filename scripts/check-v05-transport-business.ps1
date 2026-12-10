param([Parameter(Mandatory)][string]$Token)
$ErrorActionPreference='Stop'
$base='http://127.0.0.1:28888/api'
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
    foreach($mode in @('HTTP','HTTP_RESUMABLE')){
        $path=if($mode -eq 'HTTP'){'normal'}else{'resumable'}
        $payload=@{reportType='PATHOLOGY';format='JSON';caseIds=@($case.id);senderType=$mode;endpoint="http://slide-v05-review05-receiver2:8080/$path"}
        $batch=(Invoke-RestMethod "$base/report-batches" -Headers $headers -Method Post -ContentType application/json -Body ($payload|ConvertTo-Json)).data.batch
        $sent=(Invoke-RestMethod "$base/report-batches/$($batch.id)/send" -Headers $headers -Method Post).data
        if(!$sent.success){throw "$mode send failed: $($sent.message)"}
        "$mode sent: $($sent.message)"
    }
} finally {if(Test-Path -LiteralPath $fixture){Remove-Item -LiteralPath $fixture}}
