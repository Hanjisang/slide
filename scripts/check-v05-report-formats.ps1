param(
    [Parameter(Mandatory)][string]$Token,
    [Parameter(Mandatory)][string]$Project,
    [string]$BaseUrl = 'http://127.0.0.1:28385',
    [ValidateRange(12001,250000)][int]$Count = 12001,
    [ValidateSet('CSV','JSON','XML','ZIP')][string[]]$Formats = @('CSV','JSON','XML','ZIP'),
    [string]$ExpectedBackendImageId
)
$ErrorActionPreference = 'Stop'
if ($Project -notmatch '^slide-v05-review[0-9]+$' -or $BaseUrl -notmatch '^http://127\.0\.0\.1:[0-9]+$') { throw 'Use only an isolated local review environment' }
$headers = @{ Authorization = "Bearer $Token" }
$base = "$BaseUrl/api"
$backend = "$Project-backend-1"
$imageId = docker inspect --format '{{.Image}}' $backend
$memoryLimit = docker inspect --format '{{.HostConfig.Memory}}' $backend
if ($LASTEXITCODE -ne 0 -or !$imageId) { throw 'Unable to identify the running Backend image' }
if ($ExpectedBackendImageId -and $imageId -cne $ExpectedBackendImageId) { throw 'Unexpected Backend image' }
function Api($method,$path,$body=$null) {
    $p=@{Uri="$base$path";Method=$method;Headers=$headers;TimeoutSec=45}
    if ($null -ne $body) { $p.Body=$body|ConvertTo-Json -Depth 6; $p.ContentType='application/json' }
    $r=Invoke-RestMethod @p
    if ($r.code -ne 0) { throw "$method ${path}: $($r.message)" }
    $r.data
}
$tag='GATE'+[guid]::NewGuid().ToString('N').Substring(0,10)
$sql="SET SESSION cte_max_recursion_depth=$($Count+1); INSERT INTO patient(source_system,source_id,patient_no,name,age,quality_status,created_at) WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<$Count) SELECT '$tag',x,CONCAT('$tag','-',x),'Synthetic',40,'PASSED',CURRENT_DATE - INTERVAL 1 DAY FROM n;"
# Place fixtures in the previous natural day, away from the hourly fixture windows.
$sql | docker exec -i "$Project-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"'
if ($LASTEXITCODE -ne 0) { throw 'Synthetic SQL fixture failed' }
# Isolate the selected synthetic cohort in the previous natural day before running all formats.
$other="SELECT COUNT(*) FROM patient WHERE created_at>=CURRENT_DATE-INTERVAL 1 DAY AND created_at<CURRENT_DATE AND source_system<>'$tag';"
$otherCount=$other | docker exec -i "$Project-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -u "$MYSQL_USER" "$MYSQL_DATABASE"'
if ($LASTEXITCODE -ne 0 -or [long]$otherCount -ne 0) { throw 'Use an empty prior-day fixture period for this performance run' }
foreach ($format in $Formats) {
    $spec=Api POST /report-specs @{specCode="$tag-$format";specName="Synthetic $format";businessType='PATIENT';version='1.0';fileFormat=$format;demo=$false}
    $null=Api POST "/report-specs/$($spec.id)/fields" @{datasetCode='PATIENT';fieldCode='patientCode';fieldName='Code';sourceExpression='patient_no';sortOrder=2;required=$true}
    $null=Api POST "/report-specs/$($spec.id)/fields" @{datasetCode='PATIENT';fieldCode='age';fieldName='Age';sourceExpression='age';dataType='INTEGER';sortOrder=1;required=$true}
    $plan=Api POST /report-plans @{name="$tag-$format";specId=$spec.id;executionMode='GENERATE_ONLY';frequencyType='HOURLY';periodType='PREVIOUS_DAY';enabled=$true}
    $watch=[Diagnostics.Stopwatch]::StartNew()
    $heapMax=0L
    $run=Api POST "/report-plans/$($plan.id)/run"
    $done=$false
    for($attempt=0;$attempt -lt 90;$attempt++){
        $job=Api GET "/report-jobs/$($run.batchId)"
        $snapshot=Api GET /system/metrics
        $heapMax=[math]::Max($heapMax,[long]$snapshot.jvmHeap.usedBytes)
        if ($job.status -in @('FAILED','BLOCKED')) { throw "$format job failed: $($job.error_message)" }
        if ($job.status -eq 'GENERATED') { $done=$true; break }
        Start-Sleep -Seconds 2
    }
    if (!$done) { throw "$format job timed out" }
    $watch.Stop()
    $response=Invoke-WebRequest "$base/report-batches/$($job.batch_id)/download" -Headers $headers -TimeoutSec 45
    $bytes=[byte[]]$response.Content
    $content=[Text.Encoding]::UTF8.GetString($bytes)
    if ($format -eq 'ZIP') {
        $memory=[IO.MemoryStream]::new($bytes)
        $zip=[IO.Compression.ZipArchive]::new($memory,[IO.Compression.ZipArchiveMode]::Read)
        try { $reader=[IO.StreamReader]::new($zip.Entries[0].Open()); try {$content=$reader.ReadToEnd()} finally {$reader.Dispose()} }
        finally { $zip.Dispose(); $memory.Dispose() }
    }
    $expectedColumns='age,patientCode'
    switch ($format) {
        'CSV' { $items=@($content | ConvertFrom-Csv); $columns=$items[0].PSObject.Properties.Name -join ','; $ids=@($items.patientCode) }
        'XML' { $items=@(([xml]$content).report.records.record); $columns=$items[0].field.name -join ','; $ids=@($items | ForEach-Object { $_.field[1].'#text' }) }
        default { $items=@(($content | ConvertFrom-Json).records); $columns=$items[0].PSObject.Properties.Name -join ','; $ids=@($items.patientCode) }
    }
    $unique=[Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    for ($row = 0; $row -lt $ids.Count; $row++) {
        if (!$unique.Add($ids[$row]) -or $ids[$row] -ne "$tag-$($row + 1)") { throw "$format duplicate, missing or out-of-order row" }
    }
    if ($items.Count -ne $Count -or $columns -ne $expectedColumns -or $ids[0] -ne "$tag-1" -or $ids[-1] -ne "$tag-$Count") {
        throw "$format record count, field order, or endpoint values mismatch"
    }
    $memoryPeak=docker exec "$Project-backend-1" sh -c 'cat /sys/fs/cgroup/memory.peak 2>/dev/null || cat /sys/fs/cgroup/memory/memory.max_usage_in_bytes'
    if($LASTEXITCODE -ne 0){throw "Kernel memory peak unavailable"}
    $jvmOptions=docker exec $backend printenv JAVA_TOOL_OPTIONS
    if($LASTEXITCODE -ne 0 -or $jvmOptions -notmatch '(?:^|\s)-Xmx(\S+)'){throw 'Explicit JVM heap limit is required'}
    $heapLimit=$Matches[1]
    $jobId=[long]$run.batchId
    $timing="SELECT TIMESTAMPDIFF(SECOND,created_at,started_at), TIMESTAMPDIFF(SECOND,started_at,finished_at) FROM report_job WHERE id=$jobId;"
    $timing=$timing | docker exec -i "$Project-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -u "$MYSQL_USER" "$MYSQL_DATABASE"'
    if ($LASTEXITCODE -ne 0 -or $timing -notmatch '^\d+\s+\d+$') { throw "Job timing unavailable for $format" }
    $queueSeconds,$executionSeconds=$timing -split '\s+'
    [pscustomobject]@{Format=$format;Records=$items.Count;Bytes=$bytes.Length;Seconds=[math]::Round($watch.Elapsed.TotalSeconds,2);
        QueueSeconds=[int]$queueSeconds;ExecutionSeconds=[int]$executionSeconds;ContainerLimitBytes=[long]$memoryLimit;JvmHeapLimit=$heapLimit;BackendImageId=$imageId;
        HeapSampledMaxBytes=$heapMax;ContainerLifetimePeakBytes=[long]$memoryPeak;
        SHA256=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes))} | ConvertTo-Json -Compress
}

