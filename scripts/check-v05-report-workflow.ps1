param(
    [Parameter(Mandatory)][string]$Token,
    [string]$BaseUrl = 'http://127.0.0.1:28085',
    [string]$Project = 'slide-v05-check',
    [string]$OverridePath = 'deploy/docker-compose.v05-check.yml'
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$compose = @('-p', $Project, '-f', (Join-Path $repo 'docker-compose.yml'), '-f', (Join-Path $repo $OverridePath))
$base = $BaseUrl.TrimEnd('/') + '/api'
function Api($method, $path, $body) {
    $params = @{ Uri = "$base$path"; Method = $method; TimeoutSec = 15 }
    if ($script:headers) { $params.Headers = $script:headers }
    if ($null -ne $body) { $params.ContentType = 'application/json'; $params.Body = ($body | ConvertTo-Json -Depth 6) }
    $r = Invoke-RestMethod @params
    if ($r.code -ne 0) { throw "API $method $path failed: $($r.message)" }
    return $r.data
}
$script:headers = @{ Authorization = "Bearer $Token" }
$key = 'V05-' + [guid]::NewGuid().ToString('N').Substring(0,8)
$patient = Api POST '/medical-data/PATIENT' @{ sourceSystem='V05_DEMO'; sourceId=$key; patientNo=$key; name='Synthetic V05'; gender='M'; age=151 }
$id = $patient.id
$errorRow = @(Api GET '/validation-errors' $null | Where-Object { $_.business_id -eq $id -and $_.field_name -eq 'age' })[0]
if (!$errorRow) { throw 'Expected age validation error' }
$null = Api POST "/validation-errors/$($errorRow.id)/value" @{ value=35; note='Synthetic test correction' }
$result = Api POST "/validation-errors/$($errorRow.id)/revalidate" $null
if (!$result.passed) { throw 'Expected correction to pass' }
$events = @(Api GET "/validation-errors/$($errorRow.id)/logs" $null)
if ($events.Count -ne 2) { throw 'Expected correction and recheck events at the original error ID' }
$null = Api POST "/medical-data/PATIENT/$id" @{age=36}
'POST edit, correction, recheck and stable audit ID verified'
$spec = Api POST '/report-specs' @{specCode=$key;specName='DEMO V0.5 smoke';businessType='PATIENT';version='1.0';fileFormat='CSV';demo=$true}
$null = Api POST "/report-specs/$($spec.id)/fields" @{datasetCode='PATIENT';fieldCode='age';fieldName='Age';sourceExpression='age';dataType='INTEGER';required=$true}
$plan = Api POST '/report-plans' @{name=$key;specId=$spec.id;executionMode='GENERATE_ONLY';frequencyType='MANUAL';periodType='PREVIOUS_HOUR';enabled=$true}
Write-Output "Created template-free generate-only plan $($plan.id)"
$sql = "UPDATE patient SET created_at=DATE_FORMAT(NOW(),'%Y-%m-%d %H:00:00') - INTERVAL 5 MINUTE WHERE id=$([long]$id) AND source_system='V05_DEMO'"
$sql | docker compose @compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"'
if ($LASTEXITCODE -ne 0) { throw 'Failed to set test record timestamp in isolated MySQL' }
$run = Api POST "/report-plans/$($plan.id)/run" $null
$dup = Api POST "/report-plans/$($plan.id)/run" $null
if ($run.batchId -ne $dup.batchId) { throw 'Duplicate execution for same period' }
for ($poll = 0; $poll -lt 20; $poll++) {
    $job = Api GET "/report-jobs/$($run.batchId)" $null
    if ($job.status -eq 'GENERATED') { break }
    if ($job.status -in @('BLOCKED','FAILED')) { throw "Job status $($job.status): $($job.error_message)" }
    Start-Sleep -Seconds 2
}
if ($job.status -ne 'GENERATED') { throw "Job did not generate, status $($job.status)" }
$download = Invoke-WebRequest -Uri "$base/report-batches/$($job.batch_id)/download" -Headers $script:headers -TimeoutSec 15
$body = if ($download.Content -is [byte[]]) { [Text.Encoding]::UTF8.GetString($download.Content) } else { $download.Content }
$lines = $body.Trim() -split '\r?\n'
if ($lines.Count -lt 2 -or $lines[0] -ne 'age' -or @($lines | Select-Object -Skip 1 | Where-Object { $_ -ne '36' }).Count) {
    throw 'Generated CSV differs from expected mapping'
}
try {
    $null = Api POST "/report-jobs/$($job.id)/send" $null
    throw 'Generate-only send unexpectedly succeeded'
} catch {
    $message = if ($_.ErrorDetails.Message) { ($_.ErrorDetails.Message | ConvertFrom-Json).message } else { $_.Exception.Message }
    if ($message -notmatch '仅生成任务不能发送') { throw }
}
'Generate-only schedule, period deduplication and CSV download verified'
