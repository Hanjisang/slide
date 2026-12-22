# Local synthetic deployment only. Use a new project, private volumes and loopback ports.
$ErrorActionPreference='Stop'
$w=Join-Path $env:TEMP 'bug31'
$co=@('--env-file','','-p','slide-fresh31','-f','docker-compose.yml','-f','docker-compose.acceptance.yml','-f','deploy/rc2-check.yml')
$proj='slide-fresh31'
$dir=Join-Path $w $proj
$co[1]="$dir/test.env";$co[3]=$proj;$co[9]="$dir/test.yml"
if(Test-Path $dir){throw 'existing test'}
if(docker volume ls -q --filter name=slide-fresh31){throw 'existing volume'}
New-Item -ItemType Directory $dir|Out-Null
@('AT_BACKEND_IMAGE=slide-contract:dev-81846e28e725','AT_FRONTEND_IMAGE=slide-contract:frontend-dev',
  'AT_PARSER_IMAGE=slide-at-parser:0.5.0-rc.1','AT_WORKER_IMAGE=slide-at-worker:0.5.0-rc.1',
  'INSTITUTION_CODE=FRESH31','AT_SLIDE_CACHE_VOLUME=slide-fresh31_cache'
  foreach($key in 'MYSQL_PASSWORD','MYSQL_ROOT_PASSWORD','APP_SECRET','BOOTSTRAP_ADMIN_PASSWORD'){
      "$key=$([guid]::NewGuid().ToString('N'))"
  })|Set-Content $co[1]
(Get-Content deploy/rc2-check.yml -Raw).Replace('2909','2929').Replace('10.253.230','10.253.232')|Set-Content $co[9]
docker compose @co up -d --no-build --wait mysql
if($LASTEXITCODE){throw 'mysql'}
$tables='SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE();'|docker exec -i slide-fresh31-mysql-1 sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -NB -umedical medical_report'
if($tables -ne '0'){throw 'not fresh'}
"UTC $([datetime]::UtcNow.ToString('o')) tables=$tables"|Set-Content "$dir/results.txt"
docker compose @co up -d --no-build --wait go-parser slide-worker receiver chunks backend frontend nginx
docker compose @co ps --format '{{.Name}} {{.Status}}'
if((docker inspect slide-fresh31-backend-1 --format '{{.Image}}') -ne 'sha256:c2c8a4a7cb53adbb3ac1a0c74ab2d5457486a47c9a7705baf4fe462205cd62ac'){throw 'Unexpected image'}
$cfg=Get-Content $co[1] -Raw|ConvertFrom-StringData
$base='http://127.0.0.1:29298/api'
$auth=(Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=$cfg.BOOTSTRAP_ADMIN_PASSWORD}|ConvertTo-Json)).data
$headers=@{Authorization="Bearer $($auth.token)"}
if((Invoke-RestMethod "$base/report-progress" -Headers $headers).data.institution -ne 'FRESH31'){throw 'wrong fixture'}
$case=(Invoke-RestMethod "$base/configuration/pathology-cases" -Method Post -Headers $headers -ContentType application/json -Body (@{pathologyNo=[guid]::NewGuid().ToString('N');specimenName='Fixture';caseStatus='CREATED'}|ConvertTo-Json)).data
if(!$case.id){throw 'no case'}
'login and synthetic case OK'|Add-Content "$dir/results.txt"
& ./scripts/check-v05-transport-business.ps1 -Token $auth.token -Rc2 -Fresh31 |Tee-Object -FilePath "$dir/results.txt" -Append
$id='SELECT MAX(id) FROM slide_file'|docker exec -i slide-fresh31-mysql-1 sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -NB -umedical medical_report'
$bytes=(Invoke-WebRequest "$base/slides/$id/download" -Headers $headers).Content
$hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([byte[]]$bytes))
if(!(Select-String -Path "$dir/results.txt" -SimpleMatch "SHA256=$hash")){throw 'download mismatch'}
"slide download SHA256=$hash"|Add-Content "$dir/results.txt"
'SELECT storage_type,storage_class,mount_alias,enabled FROM storage_target;SELECT sender_type,status,total_count,success_count FROM report_batch;SELECT status,source_md5=target_md5 AS hash_match FROM archive_task;SELECT status,source_md5=target_md5 AS hash_match FROM backup_task;'|docker exec -i slide-fresh31-mysql-1 sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -umedical medical_report'|Tee-Object -FilePath "$dir/results.txt" -Append
docker compose @co restart backend
if($LASTEXITCODE){throw 'restart'}
docker compose @co up --no-build --no-recreate --no-deps --wait -d backend
if($LASTEXITCODE){throw 'health'}
$cfg=Get-Content $co[1] -Raw|ConvertFrom-StringData
$base='http://127.0.0.1:29298/api'
$auth=(Invoke-RestMethod "$base/auth/login" -Method Post -ContentType application/json -Body (@{username='admin';password=$cfg.BOOTSTRAP_ADMIN_PASSWORD}|ConvertTo-Json)).data
$headers=@{Authorization="Bearer $($auth.token)"}
foreach($path in 'slides/1/download','backups/tasks/1/download'){
 $bytes=(Invoke-WebRequest "$base/$path" -Headers $headers).Content
 $hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([byte[]]$bytes))
 if(!(Select-String -Path "$dir/results.txt" -SimpleMatch "SHA256=$hash")){throw 'mismatch'}
 "post-restart $path SHA256=$hash"|Add-Content "$dir/results.txt"
}
$b=(Invoke-RestMethod "$base/report-batches" -Headers $headers).data
if(@($b|Where-Object status -eq 'SUCCESS').Count -ne 2){throw 'unexpected batch count'}
"UTC $([datetime]::UtcNow.ToString('o')) post-restart login, two confirmed batches"|Add-Content "$dir/results.txt"
Get-Content "$dir/results.txt"
