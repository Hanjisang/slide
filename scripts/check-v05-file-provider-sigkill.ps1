$ErrorActionPreference='Stop'
$root=Join-Path ([IO.Path]::GetTempPath()) ('slide-v05-file-sigkill-'+[guid]::NewGuid().ToString('N'))
$null=New-Item -ItemType Directory -Path $root
$workspace=(Resolve-Path backend).Path
$containerImage='eclipse-temurin:21-jre'
$imageId=docker image inspect $containerImage --format '{{.Id}}'
if($LASTEXITCODE -ne 0 -or !$imageId){throw 'Test JVM image unavailable'}
$classes=Join-Path $workspace 'target/classes'
$testClasses=Join-Path $workspace 'target/test-classes'
$argsBase=@('--mount',"type=bind,source=$root,target=/fixture",'--mount',"type=bind,source=$classes,target=/classes,readonly",
  '--mount',"type=bind,source=$testClasses,target=/test-classes,readonly",$imageId,
  'java','-cp','/classes:/test-classes','com.medreport.slide.storage.FileStorageWriteProbe','/fixture')
$data=Join-Path $root '1'
$null=New-Item -ItemType Directory -Path $data
$original=Join-Path $data 'original.bin'
[IO.File]::WriteAllBytes($original,[byte[]](1,2,3))
$originalHash=(Get-FileHash -LiteralPath $original).Hash
$expectedBytes=[byte[]]::new(16384)
[Array]::Fill($expectedBytes,[byte]0x5a)
$expectedHash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($expectedBytes))
foreach($object in 'new.bin','original.bin'){
    $name='slide-at-jvm-'+[guid]::NewGuid().ToString('N')
    docker run -d --name $name @argsBase $object interrupt | Out-Null
    if($LASTEXITCODE){throw 'Test JVM did not start'}
    try {
        $part=$null
        for($i=0;$i -lt 30;$i++){
            $logs=docker logs $name 2>&1 | Out-String
            $part=@(docker exec $name find /fixture/1 -name '.upload-*.part' -size 4096c -type f)
            if($logs -match 'BLOCKED_AFTER_FIRST_CHUNK' -and $part.Count -eq 1){break}
            Start-Sleep -Milliseconds 250
        }
        if($part.Count -ne 1 -or $logs -notmatch 'BLOCKED_AFTER_FIRST_CHUNK'){throw "Partial write not observed externally. Count=$($part.Count) JVM=$logs"}
        docker kill --signal SIGKILL $name | Out-Null
        if($LASTEXITCODE){throw 'SIGKILL failed'}
        $exit=docker inspect $name --format '{{.State.ExitCode}}'
        if($exit -ne '137'){throw "Expected signal exit 137, got $exit"}
        if((Test-Path (Join-Path $root "$object.upload-completed")) -or (Test-Path (Join-Path $data 'new.bin')) -or
            (Get-FileHash -LiteralPath $original).Hash -ne $originalHash){throw 'Interrupted write published an incomplete object or changed the original'}
        $partName=($part[0] -split '/')[-1]
        $partPath=Join-Path $data $partName
        if((Get-Item -LiteralPath $partPath -Force).Length -ne 4096){throw 'Interrupted part changed'}
        Rename-Item -LiteralPath $partPath -NewName ($partName+'.held') -Force
        "SIGKILL 137 for $object after 4096/16384 bytes; no publication or success marker, original unchanged."
    } finally {
        docker rm -f $name | Out-Null
    }
}
foreach($object in 'new.bin','original.bin'){
    docker run --rm @argsBase $object complete
    if($LASTEXITCODE){throw 'Retry JVM failed'}
    $file=Get-Item -LiteralPath (Join-Path $data $object)
    if($file.Length -ne 16384 -or (Get-FileHash -LiteralPath $file.FullName).Hash -ne $expectedHash -or
        !(Test-Path (Join-Path $root "$object.upload-completed"))){throw 'Retry failed size, SHA-256 or completion verification'}
}
"Retry both objects: 16384 bytes, SHA-256=$expectedHash. Evidence directory: $root"
