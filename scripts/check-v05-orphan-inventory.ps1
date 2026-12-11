param(
    [Parameter(Mandatory)][ValidatePattern('^slide-v05-review[0-9]+$')][string]$Project,
    [switch]$IncludeSendTemp,
    [switch]$IncludeStorageParts,
    [switch]$Quarantine,
    [string]$Confirmation
)
$ErrorActionPreference = 'Stop'
function RunDocker([string[]]$Arguments) {
    $result = & docker @Arguments
    if ($LASTEXITCODE -ne 0) { throw 'Docker operation failed' }
    $result
}
$running = @(RunDocker @('ps','-q','--filter',"label=com.docker.compose.project=$Project",'--filter','label=com.docker.compose.service=backend'))
if ($running.Count) { throw 'Stop all Backend writers for this project before inventory' }
if ($Quarantine -and $Confirmation -cne $Project) { throw 'Confirm the isolated Compose project name to quarantine candidates' }
$query = @"
SELECT CONCAT('R', CHAR(9), REPLACE(file_path,'/data/reports/','')) FROM report_batch WHERE file_path LIKE '/data/reports/%'
UNION SELECT CONCAT('S',CHAR(9),storage_target_id,'/',object_key) FROM file_asset
UNION SELECT CONCAT('S',CHAR(9),storage_target_id,'/',object_key) FROM file_version
UNION SELECT CONCAT('S',CHAR(9),storage_target_id,'/',object_key) FROM slide_file WHERE storage_target_id IS NOT NULL
UNION SELECT CONCAT('S',CHAR(9),archive_target_id,'/',archive_object_key) FROM slide_file WHERE archive_target_id IS NOT NULL
UNION SELECT CONCAT('S',CHAR(9),source_storage_id,'/',source_object_key) FROM archive_task
UNION SELECT CONCAT('S',CHAR(9),target_storage_id,'/',target_object_key) FROM archive_task
UNION SELECT CONCAT('S',CHAR(9),target_storage_id,'/',target_object_key) FROM backup_task
UNION SELECT CONCAT('T',CHAR(9),SUBSTRING(file_path,LENGTH('/data/acceptance-tmp/')+1)) FROM report_transfer_session WHERE file_path LIKE '/data/acceptance-tmp/%';
"@
$refs = $query | docker exec -i "$Project-mysql-1" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -Nr -u "$MYSQL_USER" "$MYSQL_DATABASE"'
if ($LASTEXITCODE -ne 0) { throw 'Unable to read reference inventory' }
$known = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
foreach ($ref in $refs) { [void]$known.Add($ref) }
$volumes=@('report_data','storage_data','archive_data','backup_data')
if($IncludeSendTemp){$volumes+='acceptance_tmp'}
foreach ($volume in $volumes) {
    $name = "${Project}_$volume"
    $label = RunDocker @('volume','inspect','--format','{{index .Labels "com.docker.compose.project"}}',$name)
    if($label -cne $Project){throw "Volume $name is outside isolated Compose project $Project"}
    $mount="type=volume,source=$name,target=/files,readonly"
    $paths=RunDocker @('run','--rm','--mount',$mount,'alpine:3.22','find','/files','-type','f')
    foreach ($path in $paths) {
        $rel=$path.Substring('/files/'.Length)
        $isReport=$volume -eq 'report_data'
        $isTemp=$volume -eq 'acceptance_tmp'
        $isStoragePart=$IncludeStorageParts -and !$isReport -and !$isTemp -and
            $rel -cmatch '^[0-9]+/(?:[^/\\\r\n]+/)*\.upload-[0-9]+\.part$'
        if ($isReport -and $rel -cnotmatch '^RP[0-9a-f]{32}/[A-Za-z0-9_.-]+$') { continue }
        if ($isTemp -and $rel -cnotmatch '^medreport-send-[0-9]+/[^/\\\r\n]+$') { continue }
        if (!$isReport -and !$isTemp -and !$isStoragePart -and $rel -cnotmatch '^[0-9]+/files/report/[0-9]+/[A-Za-z0-9_.-]+$') { continue }
        $prefix=if($isReport){'R'}elseif($isTemp){'T'}else{'S'}
        if ($known.Contains("$prefix`t$rel")) { continue }
        $action='inventory'
        if ($Quarantine) {
            $mount="type=volume,source=$name,target=/files"
            $null=RunDocker @('run','--rm','--mount',$mount,'alpine:3.22','sh','-ec',
                'src="/files/$1"; dst="/files/.acceptance-quarantine/$1"; test -f "$src"; test ! -e "$dst"; mkdir -p "${dst%/*}"; mv "$src" "$dst"',
                'sh',$rel)
            $action='quarantined'
        }
        [pscustomobject]@{Volume=$volume;Path=$rel;Action=$action}
    }
}
