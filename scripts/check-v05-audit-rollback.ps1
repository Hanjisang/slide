param([Parameter(Mandatory)][string]$Token)
$ErrorActionPreference='Stop'
$project='slide-v05-review05'
$mysql="$project-mysql-1"
$label=docker inspect $mysql --format '{{index .Config.Labels "com.docker.compose.project"}}'
if($LASTEXITCODE -ne 0 -or $label -cne $project){throw 'Expected isolated review MySQL'}
$base='http://127.0.0.1:28885/api/system'
$headers=@{Authorization="Bearer $Token"}
function Sql($query){
    $query | docker exec -i $mysql sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -uroot "$MYSQL_DATABASE"'
    if($LASTEXITCODE){throw 'Isolated MySQL statement failed'}
}
function Roles {
    @( (Invoke-RestMethod "$base/roles" -Headers $headers).data | Where-Object role_code -eq 'VIEWER' )[0]
}
$role=Roles
$id=[long]$role.id
if(!$id){throw 'Missing test role'}
$before=@($role.permissions)
$candidate=if('DATA_VIEW' -in $before){@()}else{@('DATA_VIEW')}
$successBefore=Sql "SELECT COUNT(*) FROM operation_log WHERE HEX(module)='E7B3BBE7BB9FE7AEA1E79086' AND business_id='$id' AND result='SUCCESS';"
$null=Sql @"
DELIMITER //
CREATE TRIGGER at_fail_audit BEFORE INSERT ON operation_log FOR EACH ROW
BEGIN
    IF NEW.business_id='$id' AND HEX(NEW.module)='E7B3BBE7BB9FE7AEA1E79086' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated acceptance audit failure';
    END IF;
END//
DELIMITER ;
"@
try{
    $reply=Invoke-WebRequest "$base/roles/$id/permissions" -Method Post -Headers $headers -ContentType application/json -Body (@{permissions=@($candidate)}|ConvertTo-Json) -SkipHttpErrorCheck
    if($reply.StatusCode -ne 500){throw "Audit failure did not propagate: $($reply.StatusCode)"}
    $after=@((Roles).permissions)
    if(($after -join ',') -cne ($before -join ',')){throw 'Audit failure left a changed permission set'}
    $successAfter=Sql "SELECT COUNT(*) FROM operation_log WHERE HEX(module)='E7B3BBE7BB9FE7AEA1E79086' AND business_id='$id' AND result='SUCCESS';"
    if($successAfter -ne $successBefore){throw 'Audit failure left a success event'}
    'Database audit insert failure: HTTP 500, full original role permission set retained, success audit count unchanged.'
} finally {
    $null=Sql 'DROP TRIGGER IF EXISTS at_fail_audit;'
}
