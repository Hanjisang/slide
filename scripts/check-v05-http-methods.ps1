param(
    [string[]]$BaseUrls = @('http://127.0.0.1:28085', 'http://127.0.0.1:28088'),
    [Parameter(Mandatory)][string]$Token,
    [string]$RestrictedToken,
    [switch]$SkipPutProbes,[switch]$RejectionOnly
)

$ErrorActionPreference = 'Stop'
$headers = @{ Authorization = "Bearer $Token" }

function Request($method, $url, $expected, $body = $null, $extra = @{}, $contentType = 'application/json') {
    $arguments = @{ Method = $method; Uri = $url; Headers = $headers + $extra; TimeoutSec = 20; SkipHttpErrorCheck = $true }
    if ($null -ne $body) { $arguments.Body = $body; $arguments.ContentType = $contentType }
    $response = Invoke-WebRequest @arguments
    if ([int]$response.StatusCode -ne $expected) {
        throw "$method $url returned $($response.StatusCode), expected $expected"
    }
    if ($expected -eq 200) {
        $data = $response.Content | ConvertFrom-Json
        if ($data.code -ne 0) { throw "$method $url returned an unsuccessful application response" }
        return $data.data
    }
}

$paths = @(
    '/api/data-sources/1', '/api/data-sources/1/status', '/api/collect-tasks/1',
    '/api/medical-data/PATIENT/1', '/api/validation-errors/1/value',
    '/api/report-specs/1', '/api/report-plans/1', '/api/report-endpoints/1',
    '/api/slides/1/rename', '/api/storage-targets/1', '/api/pathology-number-rules/1',
    '/api/system/users/1', '/api/system/configs/1', '/api/system/roles/1/permissions',
    '/api/mock-report/mode', '/api/mock-resumable/unknown/chunks/0'
)
$paths += @('validation-rules','dictionaries','dictionary-items','mapping-templates','mapping-fields') |
    ForEach-Object { "/api/governance/$_/1" }
$paths += @('pathology-cases','report-templates') | ForEach-Object { "/api/configuration/$_/1" }

if($RejectionOnly){
    if($SkipPutProbes -or $paths.Count -ne 23){throw 'Invalid rejection matrix'}
    foreach($base in $BaseUrls){
        foreach($path in $paths){Request PUT "$base$path" 405 '{"fail":true}'}
        Request PUT "$base/" 405
        "${base}: $($paths.Count) old route cases and root returned 405"
    }
    return
}
foreach ($base in $BaseUrls) {
    $before = Request GET "$base/api/mock-report/mode" 200
    $adminHeaders = $headers
    try {
        $headers = @{}
        Request GET "$base/api/mock-report/mode" 401
        Request POST "$base/api/mock-report/mode" 401 (@{fail=(-not $before.fail)} | ConvertTo-Json -Compress)
        if ($RestrictedToken) {
            $headers = @{ Authorization = "Bearer $RestrictedToken" }
            Request GET "$base/api/mock-report/mode" 403
            Request POST "$base/api/mock-report/mode" 403 (@{fail=(-not $before.fail)} | ConvertTo-Json -Compress)
        }
    } finally { $headers = $adminHeaders }
    if (!$SkipPutProbes) {
        foreach ($path in $paths) { Request PUT "$base$path" 405 '{"fail":true}' }
        Request PUT "$base/" 405
    }
    $after = Request GET "$base/api/mock-report/mode" 200
    if (($before | ConvertTo-Json -Compress) -ne ($after | ConvertTo-Json -Compress)) { throw 'Rejected request changed mock mode' }
    Request POST "$base/api/mock-report/mode" 400 '{'
    if ((Request GET "$base/api/mock-report/mode" 200).fail -ne $before.fail) { throw 'Malformed request changed mock mode' }
    $opposite = -not $before.fail
    try {
        $null = Request POST "$base/api/mock-report/mode" 200 (@{fail=$opposite} | ConvertTo-Json -Compress)
        if ((Request GET "$base/api/mock-report/mode" 200).fail -ne $opposite) { throw 'POST did not change mock mode' }
    } finally {
        $null = Request POST "$base/api/mock-report/mode" 200 (@{fail=$before.fail} | ConvertTo-Json -Compress)
    }
    if (!$SkipPutProbes) { Write-Output "${base}: $($paths.Count) old route cases and root returned 405" }
    Write-Output "${base}: demo receiver authorization, POST and side-effect checks passed"
}

$transfer = "$($BaseUrls[-1])/api/mock-resumable"
$upload = Request POST "$transfer/init" 200 '{"totalBytes":1048592,"chunkSize":1048576}'
$url = "$transfer/$($upload.uploadId)"
function Hash([byte[]]$bytes) { [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant() }
$first = [byte[]]::new(1048576)
$last = [byte[]](1..16)
$other = [byte[]](16..1)
$octets = 'application/octet-stream'
$adminHeaders=$headers
try {
    $headers=@{}
    Request POST "$url/chunks/0" 401 $first @{'X-Chunk-SHA256'=(Hash $first)} $octets
    if($RestrictedToken){
        $headers=@{Authorization="Bearer $RestrictedToken"}
        Request POST "$url/chunks/0" 403 $first @{'X-Chunk-SHA256'=(Hash $first)} $octets
    }
} finally { $headers=$adminHeaders }
if ((Request GET "$url/status" 200).uploadedBytes -ne 0) { throw 'Unauthorized POST changed chunk counters' }
if (!$SkipPutProbes) {
    Request PUT "$url/chunks/0" 405 $first @{'X-Chunk-SHA256'=(Hash $first)} $octets
    if ((Request GET "$url/status" 200).uploadedBytes -ne 0) { throw 'Rejected chunk modified counters' }
}
Request POST "$url/chunks/0" 400 $first @{'X-Chunk-SHA256'=('0' * 64)} $octets
$null = Request POST "$url/chunks/0" 200 $first @{'X-Chunk-SHA256'=(Hash $first)} $octets
Request POST "$url/complete" 409
$status = Request GET "$url/status" 200
if ($status.uploadedBytes -ne $first.Length -or @($status.uploadedChunks).Count -ne 1 -or $status.uploadedChunks[0] -ne 0) {
    throw 'Resume status did not retain exactly the first chunk'
}
$repeat = Request POST "$url/chunks/0" 200 $first @{'X-Chunk-SHA256'=(Hash $first)} $octets
if ($repeat.status -ne 'already_uploaded') { throw 'Duplicate chunk not detected' }
$null = Request POST "$url/chunks/1" 200 $last @{'X-Chunk-SHA256'=(Hash $last)} $octets
Request POST "$url/chunks/1" 409 $other @{'X-Chunk-SHA256'=(Hash $other)} $octets
$fin = Request POST "$url/complete" 200
$again = Request POST "$url/complete" 200
if ($fin.remoteSha256 -ne (Hash ($first + $last)) -or $again.remoteSha256 -ne $fin.remoteSha256) { throw 'Whole-file SHA-256 mismatch' }
if ((Request GET "$url/status" 200).uploadedBytes -ne 1048592) { throw 'Chunk counters incorrect' }
'POST transfer: size, SHA-256, interruption, resumed status, duplicate, conflict, and completion checks passed'
