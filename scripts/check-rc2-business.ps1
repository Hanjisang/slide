param([Parameter(Mandatory)][string]$EnvFile)
$ErrorActionPreference='Stop'
$cfg=Get-Content $EnvFile -Raw | ConvertFrom-StringData
if($cfg.AT_SLIDE_CACHE_VOLUME -ne 'slide-rc230_cache' -or $cfg.INSTITUTION_CODE -ne 'CONTRACT46'){throw 'Only isolated slide-rc230 is supported'}
$base='http://127.0.0.1:29098/api'
function Invoke-FixtureApi($path,$body=$null){
    $params=@{Uri="$base$path";Method='Get';Headers=$headers}
    if($null -ne $body){$params.Method='Post';$params.ContentType='application/json';$params.Body=$body|ConvertTo-Json}
    $r=Invoke-RestMethod @params
    if($r.code -ne 0){throw "Failed fixture request $path"}
    $r.data
}
$headers=@{}
$token=(Invoke-FixtureApi /auth/login @{username='admin';password=$cfg.BOOTSTRAP_ADMIN_PASSWORD}).token
$headers=@{Authorization="Bearer $token"}
if((Invoke-FixtureApi /report-progress).institution -ne 'CONTRACT46'){throw 'Unexpected institution'}
$key=[guid]::NewGuid().ToString('N')
$patient=Invoke-FixtureApi /medical-data/PATIENT @{sourceSystem='SYN';sourceId=$key;patientNo=$key;name='Synthetic V05';gender='M';age=151}
$issue=Invoke-FixtureApi /validation-errors | Where-Object {$_.business_id -eq $patient.id -and $_.field_name -eq 'age'} | Select-Object -First 1
if(!$issue.id){throw 'Missing validation issue'}
$null=Invoke-FixtureApi "/validation-errors/$($issue.id)/value" @{value=35;note='Synthetic'}
if(!(Invoke-FixtureApi "/validation-errors/$($issue.id)/revalidate" @{}).passed){throw 'Revalidation failed'}
$null=Invoke-FixtureApi /configuration/pathology-cases @{pathologyNo=$key;specimenName='Synthetic';caseStatus='CREATED'}
'Quality correction and revalidation passed'
& "$PSScriptRoot/check-v05-transport-business.ps1" -Token $token -Rc2
foreach($test in 'check-rc2-jdbc','check-contract','check-contract-browser'){
    node "$PSScriptRoot/$test.cjs" $EnvFile
    if($LASTEXITCODE){throw "$test failed"}
}
'All synthetic business checks completed'
