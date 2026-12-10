param([Parameter(Mandatory)][string]$EnvFile)
$ErrorActionPreference = 'Stop'
$project = 'slide-v05-review05'
$backend = "$project-backend-1"
$peer = "$project-plan-peer"
$base = 'http://127.0.0.1:28885/api'
$env:AT_SLIDE_CACHE_VOLUME = "${project}_slide_cache"
$compose = @('--env-file',$EnvFile,'-p',$project,'-f','docker-compose.yml','-f','docker-compose.demo.yml','-f','docker-compose.acceptance.yml')

function Sql($query) {
    $result = $query | docker exec -i "$project-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -uroot "$MYSQL_DATABASE"'
    if ($LASTEXITCODE -ne 0) { throw 'Fixture query failed' }
    $result
}
function Post($route,$body) {
    $response = Invoke-RestMethod "$base$route" -Method Post -Headers $headers -ContentType application/json -Body ($body | ConvertTo-Json)
    if ($response.code -ne 0) { throw "Fixture request $route failed" }
    $response.data
}
$token = (Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=('Admin'+'@123')} | ConvertTo-Json)).data.token
$headers = @{Authorization="Bearer $token"}
$tag = 'PLAN-STOP-' + [guid]::NewGuid().ToString('N').Substring(0,8)
$null = Sql "INSERT INTO patient(source_system,source_id,patient_no,name,age,quality_status,created_at) VALUES ('$tag','$tag','$tag','Synthetic',40,'PASSED',CURRENT_DATE - INTERVAL 1 DAY);"
$spec = Post /report-specs @{specCode=$tag;specName=$tag;businessType='PATIENT';version='1';fileFormat='CSV';demo=$false}
$null = Post "/report-specs/$($spec.id)/fields" @{datasetCode='PATIENT';fieldCode='code';fieldName='Code';sourceExpression='patient_no'}
$plan = Post /report-plans @{name=$tag;specId=$spec.id;executionMode='GENERATE_ONLY';frequencyType='HOURLY';periodType='PREVIOUS_DAY';enabled=$true}
$id = [long]$plan.id
$slot = Sql "SELECT DATE_FORMAT(NOW()-INTERVAL 1 MINUTE,'%Y-%m-%d %H:%i:%s');"
$null = Sql "UPDATE report_plan SET next_run_time='$slot' WHERE id=$id;"
$startedPeer = $false
try {
    $null = Sql "CREATE TRIGGER at_pause_plan BEFORE UPDATE ON report_plan FOR EACH ROW SET @at_pause=IF(OLD.id=$id AND NEW.last_run_time IS NOT NULL,SLEEP(45),0);"
    $hit = $false
    for ($i=0; $i -lt 80; $i++) {
        $snapshot = Sql "SELECT (SELECT COUNT(*) FROM report_job WHERE plan_id=$id),(SELECT next_run_time='$slot' FROM report_plan WHERE id=$id),(SELECT COUNT(*) FROM information_schema.processlist WHERE state='User sleep');"
        if ($snapshot -match '^1\s+1\s+1$') { $hit=$true; break }
        Start-Sleep -Milliseconds 750
    }
    if (!$hit) { throw "Did not reach committed job before plan update: $snapshot" }
    $connection = Sql "SELECT ID FROM information_schema.processlist WHERE state='User sleep';"
    if ($connection -notmatch '^\d+$') { throw 'Could not isolate the plan update connection' }
    docker kill $backend | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Backend kill failed' }
    # An autocommit statement can finish on MySQL after its client has died.
    # End this isolated fixture's paused connection to exercise the uncommitted branch.
    if ((Sql "SELECT COUNT(*) FROM information_schema.processlist WHERE ID=$connection AND state='User sleep';") -eq '1') {
        $null = Sql "KILL CONNECTION $connection;"
    }
    $null = Sql 'DROP TRIGGER at_pause_plan;'
    if ((Sql "SELECT next_run_time='$slot' FROM report_plan WHERE id=$id;") -ne '1') { throw 'Plan update survived the killed connection' }
    docker compose @compose run -d --rm --no-deps --name $peer backend | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not start competing Backend' }
    $startedPeer = $true
    docker start $backend | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not restore main Backend' }
    $passed = $false
    for ($i=0; $i -lt 120; $i++) {
        $snapshot = Sql "SELECT COUNT(*),SUM(j.status='GENERATED'),COUNT(DISTINCT j.batch_id),(SELECT next_run_time>'$slot' FROM report_plan WHERE id=$id) FROM report_job j WHERE j.plan_id=$id;"
        if ($snapshot -match '^1\s+1\s+1\s+1$') { $passed=$true; break }
        Start-Sleep -Seconds 1
    }
    if (!$passed) { throw "Plan did not recover exactly one generated job and batch: $snapshot" }
    "Backend kill and paused SQL connection termination before advance: one committed job, one generated batch, schedule advanced after two Backend instances started. SQL=$snapshot"
} finally {
    $null = Sql 'DROP TRIGGER IF EXISTS at_pause_plan;'
    $null = Sql "UPDATE report_plan SET enabled=0 WHERE id=$id;"
    if ($startedPeer) { docker stop $peer | Out-Null }
    if ((docker inspect --format '{{.State.Running}}' $backend) -eq 'false') { docker start $backend | Out-Null }
}
