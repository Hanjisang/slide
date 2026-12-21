param([int]$Port=29131)
$ErrorActionPreference='Stop'
$project='slide-bug31-'+[guid]::NewGuid().ToString('N').Substring(0,10)
$dir=Join-Path $env:TEMP $project
New-Item -ItemType Directory $dir|Out-Null
$e=Join-Path $dir 'test.env'
$admin=[guid]::NewGuid().ToString('N')
$fixed='slide-contract:dev-81846e28e725'
$base='slide-contract:dev-75ccb8a71dc9'
@("MYSQL_PASSWORD=$([guid]::NewGuid().ToString('N'))","MYSQL_ROOT_PASSWORD=$([guid]::NewGuid().ToString('N'))",
  "APP_SECRET=$([guid]::NewGuid().ToString('N'))","BOOTSTRAP_ADMIN_PASSWORD=$admin","INSTITUTION_CODE=BUG31",
  "AT_SLIDE_CACHE_VOLUME=${project}_cache","AT_WORKER_IMAGE=slide-at-worker:0.5.0-rc.1","AT_PARSER_IMAGE=slide-at-parser:0.5.0-rc.1",
  "AT_FRONTEND_IMAGE=slide-contract:frontend-dev","AT_BACKEND_IMAGE=$fixed")|Set-Content $e
$override=Join-Path $dir 'test.yml'
(Get-Content docker-compose.acceptance.yml -Raw).Replace('28885',"$Port")|Set-Content $override
"networks:`n  default:`n    ipam:`n      config:`n        - subnet: 10.253.231.0/27"|Add-Content $override
$co=@('--env-file',$e,'-p',$project,'-f','docker-compose.yml','-f',$override)
$backend="$project-backend-1"
function Invoke-TestCompose {
    docker compose @co @args *> "$dir/compose.log"
    if($LASTEXITCODE){throw "Compose failed in $project"}
}
function Invoke-TestSql([string]$query){
    $output=$query|docker exec -i "$project-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -NB -umedical medical_report'
    if($LASTEXITCODE){throw 'SQL failed'}
    $output
}
function Assert-TestSql($query,$expected){
    if((Invoke-TestSql $query) -cne "$expected"){throw "Unexpected result for $query"}
}
function Start-TestBackend($image,[switch]$Blocked){
    (Get-Content $e) -replace '^AT_BACKEND_IMAGE=.*$',"AT_BACKEND_IMAGE=$image"|Set-Content $e
    Invoke-TestCompose up --no-build --no-deps --force-recreate -d backend
    $expected=docker image inspect $image -f '{{.Id}}'
    if(!$expected -or (docker inspect $backend -f '{{.Image}}') -ne $expected){throw 'Unexpected image'}
    for($i=0;$i -lt 100;$i++){
        $state=docker inspect $backend -f '{{.State.Status}} {{.State.Health.Status}}'
        if($state -like 'exited*'){
            if($Blocked -and (docker logs $backend 2>&1|Select-String 'Migrate referenced legacy storage target 1 before normal startup')){return}
            throw 'Unexpected backend exit'
        }
        if(!$Blocked -and $state -eq 'running healthy'){return}
        Start-Sleep 1
    }
    throw 'Unexpected startup state'
}
function Get-IdentityDigest {
    $rows=foreach($table in 'sys_user','sys_role','sys_role_permission','sys_permission','system_config'){
        Invoke-TestSql "SELECT * FROM $table" | Sort-Object
    }
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes(($rows -join "`n"))))
}
"Project $project UTC $([datetime]::UtcNow.ToString('o'))"
Invoke-TestCompose up -d --wait --no-build mysql slide-worker go-parser
Assert-TestSql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='medical_report'" 0
Start-TestBackend $fixed
Assert-TestSql "SELECT COUNT(*) FROM storage_target WHERE storage_type='FILE' AND enabled=1" 3
'A PASS fresh database healthy, three FILE targets'
Invoke-TestCompose stop backend
$before=Get-IdentityDigest
Invoke-TestSql "UPDATE storage_target SET storage_type='S3',bucket=CONCAT('fixture-',id),mount_alias='LEGACY';
INSERT INTO archive_policy(name,condition_type,condition_value,target_storage_id,enabled) VALUES ('fixture','UPLOAD_AGE_DAYS','90',2,1);
INSERT INTO backup_policy(name,source_storage_id,target_storage_id,frequency,enabled) VALUES ('fixture',1,3,'WEEKLY',1),('off',1,3,'DAILY',0);"
Start-TestBackend $base -Blocked
'B baseline reproduced Migrate referenced legacy storage target 1 before normal startup'
Start-TestBackend $fixed
Start-TestBackend $fixed
Assert-TestSql "SELECT COUNT(*) FROM storage_target WHERE enabled=0 AND storage_type='S3'" 3
Assert-TestSql "SELECT COUNT(*) FROM operation_log WHERE operation='RETIRE_UNUSED_S3'" 3
Assert-TestSql "SELECT COUNT(*) FROM archive_policy a JOIN storage_target t ON t.id=a.target_storage_id WHERE t.storage_type='FILE' AND t.storage_class='ARCHIVE' AND a.enabled=1" 1
Assert-TestSql "SELECT COUNT(*) FROM backup_policy b JOIN storage_target s ON s.id=b.source_storage_id JOIN storage_target t ON t.id=b.target_storage_id WHERE s.storage_type='FILE' AND s.storage_class='HOT' AND t.storage_type='FILE' AND t.storage_class='BACKUP' AND b.enabled=(b.name='fixture')" 2
if($before -ne (Get-IdentityDigest)){throw 'Identity or configuration changed'}
'B PASS policy destinations, source, flags, idempotent audit and account/role/permission/config equality'
$url="http://127.0.0.1:$Port/api"
$auth=Invoke-RestMethod "$url/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=$admin}|ConvertTo-Json)
$h=@{Authorization="Bearer $($auth.data.token)"}
function Invoke-TestPost($path,$body='{}'){
    $r=Invoke-RestMethod "$url/$path" -Method Post -Headers $h -ContentType application/json -Body $body
    if($r.code -ne 0){throw "Failed $path"}
    $r.data
}
$case=Invoke-TestPost 'configuration/pathology-cases' '{"pathologyNo":"BUG31","specimenName":"Fixture","caseStatus":"CREATED"}'
$file=Join-Path $dir 'sample.csp'
node scripts/v05-synthetic-csp.cjs $file
$hash=(Get-FileHash $file).Hash
$id=(Invoke-RestMethod "$url/slides/upload" -Method Post -Headers $h -Form @{caseId=[string]$case.id;slideNo='BUG31';file=(Get-Item $file)}).data.id
$asset=Invoke-TestSql "SELECT id FROM file_asset WHERE file_type='SLIDE' AND business_id=$id"
$archive=Invoke-TestPost "slides/$id/archive"
$backup=Invoke-TestPost "backups/files/$asset"
if($archive.status -ne 'SUCCESS' -or $backup.status -ne 'SUCCESS'){throw 'Copy failed'}
foreach($path in "slides/$id/download","backups/tasks/$($backup.id)/download"){
    $bytes=(Invoke-WebRequest "$url/$path" -Headers $h).Content
    if([Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([byte[]]$bytes)) -ne $hash){throw 'SHA mismatch'}
}
Start-Sleep 35
if((docker inspect $backend -f '{{.State.Health.Status}} {{.RestartCount}}') -ne 'healthy 0'){throw 'Unstable'}
"B PASS login, CSP upload, archive, backup, both downloads SHA256=$hash healthy 35s+ restarts=0"
Invoke-TestCompose stop backend
# Point an actual registered synthetic asset at the legacy target in this project only.
Invoke-TestSql "UPDATE storage_target SET enabled=1 WHERE id=1; UPDATE file_asset SET storage_target_id=1 WHERE id=$asset; UPDATE backup_policy SET source_storage_id=1 WHERE name='fixture';"
Start-TestBackend $fixed -Blocked
Assert-TestSql "SELECT COUNT(*) FROM file_asset WHERE id=$asset AND storage_target_id=1" 1
Assert-TestSql "SELECT COUNT(*) FROM backup_policy WHERE source_storage_id=1 AND enabled=1" 1
Assert-TestSql "SELECT COUNT(*) FROM storage_target WHERE id=1 AND enabled=1" 1
'C PASS legacy asset blocked startup, asset and policy unchanged'
