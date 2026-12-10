$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $env:APP_SECRET = [guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N')
    $env:MYSQL_PASSWORD = [guid]::NewGuid().ToString('N')
    $env:MYSQL_ROOT_PASSWORD = [guid]::NewGuid().ToString('N')
    $env:INSTITUTION_CODE = 'CI_VALIDATION'
    foreach ($compose in @('docker-compose.yml', 'docker-compose.company.yml')) {
        docker compose -f $compose config --quiet
        if ($LASTEXITCODE -ne 0) { throw "Compose configuration failed for $compose" }
        $services = docker compose -f $compose config --services
        if ($LASTEXITCODE -ne 0 -or $services -contains 'minio') { throw "Unexpected formal services in $compose" }
    }
    $pattern = '@PutMapping|RequestMethod\.PUT|HttpMethod\.PUT|\b(api|axios)\.put\(|\bmethod\s*:\s*["'']PUT|\b(putObject|makeBucket|removeObject)\(|proxy_method'
    $matches = git grep -n -i -E $pattern -- backend/src/main frontend/src slide-worker/app go-parser deploy/nginx
    if ($LASTEXITCODE -eq 0) { throw "Unexpected application PUT or remote storage write: $matches" }
    if ($LASTEXITCODE -ne 1) { throw 'Source scan failed' }
    "Compose and application HTTP checks passed for $(git rev-parse HEAD)"
} finally { Pop-Location }
