
# Pass a token from the isolated review deployment. Do not use this against a deployed hospital.
param(
    [Parameter(Mandatory)][string]$Token,
    [ValidatePattern('^http://127\.0\.0\.1:[0-9]+$')][string]$BaseUrl = 'http://127.0.0.1:28585'
)
$ErrorActionPreference = 'Stop'
$base="$BaseUrl/api"
$h=@{Authorization="Bearer $Token"}
$auditOperations=@{
 '/data-sources/{id}/status'=@('修改数据源状态','数据源管理','enabled=true')
 '/collect-tasks/{id}'=@('修改采集任务','数据源管理','任务配置已保存, enabled=false')
 '/medical-data/PATIENT/{id}'=@('修改医疗数据','医疗数据','类型=PATIENT, 已重新校验')
 '/report-specs/{id}'=@('修改上报规范','数据上报','规范配置已保存, enabled=')
 '/report-endpoints/{id}'=@('修改上报接收端','数据上报','enabled=false, TLS校验=true, 凭据状态=READY')
 '/storage-targets/{id}'=@('修改存储目标','文件管理','等级=TEST, 挂载=LEGACY, enabled=true')
 '/pathology-number-rules/{id}'=@('修改病理号规则','数字切片','流水号位数=6, enabled=0')
 '/system/users/{id}'=@('修改系统用户','系统管理','角色=OPERATOR -> VIEWER, enabled=false -> true, 密码已重置=true')
 '/system/configs/{id}'=@('修改系统配置','系统管理','配置值及说明已保存')
 '/system/roles/{id}/permissions'=@('修改角色权限','系统管理','新增=')
}
function Api($method,$path,$body=$null,$code=0) {
 $p=@{Uri="$base$path";Method=$method;Headers=$h;TimeoutSec=20;SkipHttpErrorCheck=$true}
 if($null -ne $body){$p.Body=$body|ConvertTo-Json -Depth 6;$p.ContentType='application/json'}
 $r=Invoke-RestMethod @p
 if($r.code -ne $code){throw "$method ${path}: expected $code, got $($r.code) $($r.message)"}
 $r.data
}
$tag='GATE-'+[guid]::NewGuid().ToString('N').Substring(0,8)
$dict=Api POST /governance/dictionaries @{dictType=$tag;name=$tag}
$item=Api POST /governance/dictionary-items @{dictionaryId=$dict.id;sourceValue='A';targetValue='old'}
$map=Api POST /governance/mapping-templates @{name=$tag;businessType='PATIENT';sourceSystem=$tag}
$field=Api POST /governance/mapping-fields @{templateId=$map.id;sourceField='name';targetField='name';ruleType='DIRECT'}
$rule=Api POST /governance/validation-rules @{businessType='PATIENT';fieldName='synthetic_gate';ruleType='NOT_NULL';errorMessage='synthetic';enabled=$false}
$case=Api POST /configuration/pathology-cases @{pathologyNo=$tag;specimenName='old';caseStatus='CREATED'}
$template=Api POST /configuration/report-templates @{name=$tag;reportType='PATHOLOGY';format='JSON';senderType='HTTP'}
$srcBody=@{name=$tag;code=$tag;connectorType='DATABASE';systemType='HIS';databaseType='MYSQL';enabled=$false}
$src=Api POST /data-sources $srcBody
$taskBody=@{taskName=$tag;dataSourceId=$src.id;businessType='PATIENT';executionContent='SELECT 1';enabled=$false}
$task=Api POST /collect-tasks $taskBody
$specBody=@{specCode=$tag;specName=$tag;businessType='PATIENT';version='1.0';fileFormat='CSV';demo=$false}
$spec=Api POST /report-specs $specBody
$planBody=@{name=$tag;specId=$spec.id;frequencyType='MANUAL';periodType='PREVIOUS_DAY';executionMode='GENERATE_ONLY';enabled=$false}
$plan=Api POST /report-plans $planBody
$endpoint=Api POST /report-endpoints @{name=$tag;endpointUrl='http://localhost:8080/fixture';enabled=$false}
$covered = [Collections.Generic.List[object]]::new()
$auditCursor=[long]((Api GET /system/operation-logs | Select-Object -First 1).id)
function Snapshot($readPath,$id) {
 $data=Api GET $readPath
 if($data -is [pscustomobject] -and $data.PSObject.Properties['items']){$data=$data.items}
 $record=$data | Where-Object id -eq $id | Select-Object -First 1
 if(!$record){throw "Missing snapshot $readPath/$id"}
 $record | ConvertTo-Json -Depth 8 -Compress
}
function VerifyRejection($path,$body,$readPath,$id) {
 $before=Snapshot $readPath $id
 $payload=$body | ConvertTo-Json -Depth 6
 $put=Invoke-WebRequest "$base$path" -Method Put -Headers $h -ContentType application/json -Body $payload -SkipHttpErrorCheck
 if($put.StatusCode -ne 405){throw "PUT $path was not rejected"}
 $anonymous=Invoke-WebRequest "$base$path" -Method Post -ContentType application/json -Body $payload -SkipHttpErrorCheck
 if($anonymous.StatusCode -ne 401){throw "Anonymous POST $path was not rejected"}
 $invalid=Invoke-WebRequest "$base$path" -Method Post -Headers $h -ContentType application/json -Body '{' -SkipHttpErrorCheck
 if($invalid.StatusCode -ne 400 -or ($invalid.Content | ConvertFrom-Json).code -ne 400){throw "Malformed body on $path returned HTTP $($invalid.StatusCode)"}
 if($before -cne (Snapshot $readPath $id)){throw "Rejected request changed $path"}
 $shape=$path -replace '/\d+(?=/|$)','/{id}'
 $covered.Add(@{Path=$path;Body=$body;ReadPath=$readPath;Id=$id;Audit=$auditOperations[$shape]})
}
function VerifyAudit($id,$operation,$detail=$null) {
 $audit=Api GET /system/operation-logs | Where-Object {
   $_.business_id -eq [string]$id -and $_.operation -eq $operation -and $_.result -eq 'SUCCESS' -and $_.username -ne 'SYSTEM' -and
   ($null -eq $detail -or $_.detail -eq $detail)
 } | Select-Object -First 1
 if(!$audit){throw "Expected operation log for $operation/$id"}
 "Audit $operation business=$id actor=$($audit.username)"
}
function Update($path,$list,$id,$body,$property,$expected){
 VerifyRejection "$path/$id" $body $list $id
 $null=Api POST "$path/$id" $body
 $record=@(Api GET $list|Where-Object {$_.id -eq $id})[0]
 if ($record.$property -ne $expected){throw "$path/$id persisted $($record.$property), expected $expected"}
 "POST $path/{id} persisted $property"
}
Update /governance/dictionaries /governance/dictionaries $dict.id @{name="$tag-updated"} name "$tag-updated"
Update /governance/dictionary-items /governance/dictionary-items $item.id @{targetValue='updated'} target_value updated
Update /governance/mapping-templates /governance/mapping-templates $map.id @{name="$tag-updated"} name "$tag-updated"
Update /governance/mapping-fields /governance/mapping-fields $field.id @{sortOrder=9} sort_order 9
Update /governance/validation-rules /governance/validation-rules $rule.id @{errorMessage='updated'} error_message updated
Update /configuration/pathology-cases /configuration/pathology-cases $case.id @{specimenName='updated'} specimen_name updated
Update /configuration/report-templates /configuration/report-templates $template.id @{format='XML'} format XML
foreach($entry in @(@($dict.id,'dictionaries'),@($item.id,'dictionary-items'),@($map.id,'mapping-templates'),@($field.id,'mapping-fields'),@($rule.id,'validation-rules'))){ VerifyAudit $entry[0] '修改治理配置' $entry[1] }
VerifyAudit $case.id '修改业务配置' 'pathology-cases'
VerifyAudit $template.id '修改业务配置' 'report-templates'
$srcBody.name="$tag-updated"
Update /data-sources /data-sources $src.id $srcBody name "$tag-updated"
VerifyAudit $src.id '修改数据源' $tag
VerifyRejection "/data-sources/$($src.id)/status" @{enabled=$true} /data-sources $src.id
if(Api GET /data-sources | Where-Object {$_.id -eq $src.id -and $_.enabled}){throw 'Rejected request enabled the fixture source'}
$null=Api POST "/data-sources/$($src.id)/status" @{enabled=$true}
if(!(Api GET /data-sources | Where-Object {$_.id -eq $src.id -and $_.enabled})){throw 'Data source status failed'}
'POST /data-sources/{id}/status persisted enabled'
$taskBody.taskName="$tag-updated"
Update /collect-tasks /collect-tasks $task.id $taskBody task_name "$tag-updated"
$specBody.specName="$tag-updated"
Update /report-specs /report-specs $spec.id $specBody spec_name "$tag-updated"
$planBody.name="$tag-updated"
Update /report-plans /report-plans $plan.id $planBody name "$tag-updated"
VerifyAudit $plan.id '修改上报计划' "$tag-updated"
Update /report-endpoints /report-endpoints $endpoint.id @{name="$tag-updated"} name "$tag-updated"
$null=Api POST "/governance/dictionaries/$($dict.id)" @{} 400
$null=Api POST "/configuration/pathology-cases/$($case.id)" @{} 400
$null=Api POST "/report-specs/$($spec.id)" @{} 400
'Empty-body validation confirmed on representative configuration routes'


$patient=Api POST /medical-data/PATIENT @{sourceSystem=$tag;sourceId=$tag;patientNo=$tag;name='Synthetic';gender='M';age=151}
$issue=@(Api GET /validation-errors|Where-Object {$_.business_id -eq $patient.id -and $_.field_name -eq 'age'})[0]
if (!$issue){throw 'Expected quality issue'}
VerifyRejection "/validation-errors/$($issue.id)/value" @{value=36;note='Synthetic gate'} /validation-errors $issue.id
$null=Api POST "/validation-errors/$($issue.id)/value" @{value=36;note='Synthetic gate'}
VerifyAudit $patient.id '修改异常数据' 'age'
$checked=Api POST "/validation-errors/$($issue.id)/revalidate"
if (!$checked.passed){throw 'Correction did not pass'}
VerifyRejection "/medical-data/PATIENT/$($patient.id)" @{age=37} /medical-data/PATIENT $patient.id
$null=Api POST "/medical-data/PATIENT/$($patient.id)" @{age=37}
$result=@((Api GET /medical-data/PATIENT).items | Where-Object {$_.id -eq $patient.id})[0]
if ($result.age -ne 37){throw 'Medical edit did not persist'}
'POST medical edit and quality correction persisted'
$storageBody=@{name=$tag;storageType='FILE';storageClass='TEST';mountAlias='LEGACY';enabled=$true}
$target=Api POST /storage-targets $storageBody
$storageBody.name="$tag-updated"
Update /storage-targets /storage-targets $target.id $storageBody name "$tag-updated"
$ruleBody=@{name=$tag;yearFormat='yyyy';prefix='X';enabled=$false}
$number=Api POST /pathology-number-rules $ruleBody
$ruleBody.prefix='Y'
Update /pathology-number-rules /pathology-number-rules $number.id $ruleBody prefix Y
$loginPassword=[guid]::NewGuid().ToString('N')
$user=Api POST /system/users @{username=$tag;password=$loginPassword;role='OPERATOR'}
$null=Api POST "/system/users/$($user.id)" @{displayName='Synthetic disabled';role='OPERATOR';enabled=$false}
Update /system/users /system/users $user.id @{displayName='Synthetic update';role='VIEWER';enabled=$true;password=$loginPassword;operator='untrusted-fixture'} display_name 'Synthetic update'
$cfg=@(Api GET /system/configs)[0]
VerifyRejection "/system/configs/$($cfg.id)" @{configValue=$cfg.config_value;description='Synthetic review config'} /system/configs $cfg.id
$null=Api POST "/system/configs/$($cfg.id)" @{configValue=$cfg.config_value;description='Synthetic review config'}
if (!(Api GET /system/configs | Where-Object {$_.id -eq $cfg.id -and $_.description -eq 'Synthetic review config'})){throw 'System config update did not persist'}
'POST system config persisted description'
$role=Api GET /system/roles | Where-Object {$_.role_code -eq 'VIEWER'} | Select-Object -First 1
VerifyRejection "/system/roles/$($role.id)/permissions" @{permissions=@('DATA_VIEW')} /system/roles $role.id
$null=Api POST "/system/roles/$($role.id)/permissions" @{permissions=@('DATA_VIEW')}
$newRole=Api GET /system/roles | Where-Object {$_.id -eq $role.id} | Select-Object -First 1
if (@($newRole.permissions).Count -ne 1 -or $newRole.permissions[0] -ne 'DATA_VIEW'){throw 'Role permissions did not persist'}
'POST system role permissions persisted exact list'
$addedPermissions=@($newRole.permissions | Where-Object { $_ -notin $role.permissions })
$removedPermissions=@($role.permissions | Where-Object { $_ -notin $newRole.permissions })
$roleSummary="新增=[$($addedPermissions -join ', ')], 移除=[$($removedPermissions -join ', ')]"
$slides=@(Api GET /slides)
if (!$slides.Count){throw 'Upload an isolated slide fixture before the route matrix'}
$fixture=$slides[0]
VerifyRejection "/slides/$($fixture.id)/rename" @{displayName="$tag.svs"} "/slides/$($fixture.id)" $fixture.id
$null=Api POST "/slides/$($fixture.id)/rename" @{displayName="$tag.svs"}
$renamed=Api GET "/slides/$($fixture.id)"
if ($renamed.display_name -ne "$tag.svs"){throw 'Slide rename failed'}
'POST slide rename persisted'
VerifyAudit $fixture.id '重命名切片' "$tag.svs"

$viewer=Api POST /auth/login @{username=$tag;password=$loginPassword}
$adminHeaders=$h
foreach($test in $covered){
 $before=Snapshot $test.ReadPath $test.Id
 try {
  $h=@{Authorization="Bearer $($viewer.token)"}
  $null=Api POST $test.Path $test.Body 403
 }finally{$h=$adminHeaders}
 if($before -cne (Snapshot $test.ReadPath $test.Id)){throw "Unauthorized request changed $($test.Path)"}
}
$logs=@(Api GET /system/operation-logs | Where-Object { $_.id -gt $auditCursor -and $_.result -eq 'SUCCESS' })
foreach($test in $covered | Where-Object Audit){
 $op,$module,$summary=$test.Audit
 $matches=@($logs | Where-Object {
    $_.operation -eq $op -and $_.business_id -eq [string]$test.Id -and
       !($op -eq '修改系统用户' -and $_.detail -eq '角色=OPERATOR -> OPERATOR, enabled=true -> false, 密码已重置=false')
 })
 if($matches.Count -ne 1){throw "Expected exactly one successful audit for $($test.Path), got $($matches.Count)"}
 $event=$matches[0]
 if($event.username -ne 'admin' -or $event.module -ne $module -or !$event.created_at -or
    !$event.detail.StartsWith($summary) -or $event.detail.Contains($loginPassword) -or $event.detail.Contains('untrusted-fixture')){
   throw "Incorrect or sensitive audit for $($test.Path)"
 }
 if($op -eq '修改角色权限' -and $event.detail -cne $roleSummary){throw 'Role audit differs from persisted permission delta'}
 "Audit $op business=$($test.Id), actor=$($event.username), summary=$($event.detail)"
}
"$($covered.Count) business writes rejected malformed POST (400), unauthenticated POST (401), Viewer POST (403), and PUT (405)"
