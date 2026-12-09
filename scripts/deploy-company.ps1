[CmdletBinding()]
param(
    [string]$Tag = 'latest',
    [string]$ComposeFile = 'docker-compose.company.yml'
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

function Invoke-Docker([string[]]$Arguments) {
    & docker @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "Docker operation failed (exit code $LASTEXITCODE): docker $($Arguments -join ' ')"
    }
}

$repoRoot = Split-Path -Parent $PSScriptRoot
$composePath = Join-Path $repoRoot $ComposeFile
if (-not (Test-Path -LiteralPath $composePath -PathType Leaf)) {
    throw "Compose file does not exist: $composePath"
}

$previousTag = $env:APP_IMAGE_TAG
$env:APP_IMAGE_TAG = $Tag
$project = 'medical-report-mvp'
$services = @('backend', 'frontend', 'slide-worker', 'go-parser', 'go-parser-vendor')
$cacheServices = @('backend', 'slide-worker', 'go-parser', 'go-parser-vendor')

Push-Location $repoRoot
try {
    Write-Host "Deploying business image tag '$Tag'" -ForegroundColor Cyan
    Invoke-Docker (@('compose', '-p', $project, '-f', $composePath, 'config', '--quiet'))
    Invoke-Docker (@('compose', '-p', $project, '-f', $composePath, 'pull') + $services)
    Invoke-Docker (@('compose', '-p', $project, '-f', $composePath, 'up', '-d', '--force-recreate', '--no-deps') + $services)

    Write-Host "`nVerifying shared slide cache mounts" -ForegroundColor Cyan
    foreach ($service in $cacheServices) {
        $containerId = (& docker compose -p $project -f $composePath ps -q $service).Trim()
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($containerId)) {
            throw "No running container found for service '$service'."
        }
        $mountJson = & docker inspect $containerId --format '{{json .Mounts}}'
        if ($LASTEXITCODE -ne 0) {
            throw "Cannot inspect service '$service'."
        }
        $mount = @($mountJson | ConvertFrom-Json | Where-Object { $_.Destination -eq '/data/slides' })
        if ($mount.Count -ne 1) {
            throw "Service '$service' must have exactly one /data/slides mount; found $($mount.Count)."
        }
        $expectedWritable = $service -eq 'backend'
        if ($mount[0].Name -ne 'medical-report-mvp_slide_cache' -or [bool]$mount[0].RW -ne $expectedWritable) {
            throw "Invalid slide cache mount for '$service': name=$($mount[0].Name), rw=$($mount[0].RW)."
        }
        Write-Host "  $service -> $($mount[0].Name), rw=$($mount[0].RW)" -ForegroundColor Green
    }

    Write-Host "`nDeployment completed. Backend and all parsers share medical-report-mvp_slide_cache." -ForegroundColor Green
}
finally {
    Pop-Location
    if ($null -eq $previousTag) {
        Remove-Item Env:APP_IMAGE_TAG -ErrorAction SilentlyContinue
    } else {
        $env:APP_IMAGE_TAG = $previousTag
    }
}
