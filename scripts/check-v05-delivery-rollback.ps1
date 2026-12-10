# Use the isolated review03 fixture only. The receiver should save the payload and reply 2xx.
param([Parameter(Mandatory)][string]$Token)
$ErrorActionPreference='Stop'
$base='http://127.0.0.1:28385/api'
$h=@{Authorization="Bearer $Token"}
function Api($method,$path,$body=$null) {
 $p=@{Uri="$base$path";Method=$method;Headers=$h;TimeoutSec=55;SkipHttpErrorCheck=$true}
 if ($null -ne $body){$p.ContentType='application/json';$p.Body=$body|ConvertTo-Json}
 Invoke-RestMethod @p
}
function Sql($query) {
 $result=$query | docker exec -i slide-v05-review03-mysql-1 sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -uroot "$MYSQL_DATABASE"'
 if($LASTEXITCODE -ne 0){throw 'Synthetic SQL failed'}
 $result
}
$case=Sql "INSERT INTO pathology_case(pathology_no,case_status) VALUES (CONCAT('SEND-',UUID()),'CREATED'); SELECT LAST_INSERT_ID();"
$batch=(Api Post /report-batches @{reportType='PATHOLOGY';caseIds=@([long]$case);format='JSON';senderType='HTTP';endpoint='http://slide-v05-review03-receiver:8080/receive'}).data.batch
if(!$batch.id){throw 'Report generation failed'}
$id=[long]$batch.id
$original=Join-Path ([IO.Path]::GetTempPath()) "review03-original-$id.json"
$check=Join-Path ([IO.Path]::GetTempPath()) "review03-verified-$id.json"
Invoke-WebRequest "$base/report-batches/$id/download" -Headers $h -OutFile $original
docker exec slide-v05-review03-backend-1 sh -c 'printf "changed local content" > "$1"' sh $batch.file_path
if($LASTEXITCODE -ne 0){throw 'Could not create isolated local file fixture'}
Invoke-WebRequest "$base/report-batches/$id/download" -Headers $h -OutFile $check
if ((Get-FileHash $original).Hash -ne (Get-FileHash $check).Hash){throw 'Download trusted modified temporary file'}
Sql "CREATE TRIGGER review03_fail_audit BEFORE INSERT ON operation_log FOR EACH ROW SET NEW.id=IF(NEW.business_id=$id AND NEW.result='SUCCESS',1,NEW.id);" | Out-Null
try {
 $send=Api POST "/report-batches/$id/send"
 if ($send.data.delivery -ne 'UNKNOWN'){throw "Transaction fault returned $($send.data.delivery)"}
 $state=Sql "SELECT status,send_execution_id IS NOT NULL,(SELECT COUNT(*) FROM report_record WHERE batch_id=$id AND status='SUCCESS') FROM report_batch WHERE id=$id"
 if ($state -notmatch '^REPORTING\s+1\s+0$'){throw "Rollback was not atomic: $state"}
 Sql "UPDATE report_batch SET updated_at=NOW()-INTERVAL 2 HOUR WHERE id=$id;" | Out-Null
 if ((Api POST "/report-batches/$id/delivery-review" @{outcome='NOT_RECEIVED';reason='Synthetic attempt'}).code -eq 0){throw 'Stale REPORTING incorrectly became reviewable'}
 if ((Api POST "/report-batches/$id/send").code -eq 0){throw 'Stale REPORTING incorrectly resendable'}
 $expected=(Get-FileHash $original).Hash
 $actual=(docker exec slide-v05-review03-receiver sha256sum /tmp/rx).Split(' ')[0]
 if ($expected -ne $actual){throw 'Receiver did not get verified original'}
 "Rollback visible at batch $id. Aged REPORTING blocked review and resend. Payload SHA-256 matched."
} finally { Sql 'DROP TRIGGER review03_fail_audit;' | Out-Null }
