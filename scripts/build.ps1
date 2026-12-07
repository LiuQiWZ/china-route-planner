$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location (Join-Path $projectRoot 'frontend')
try {
    & npm.cmd ci
    if ($LASTEXITCODE -ne 0) { throw 'npm ci failed' }
    & npm.cmd run build
    if ($LASTEXITCODE -ne 0) { throw 'Frontend build failed' }
} finally {
    Pop-Location
}

Push-Location $projectRoot
try {
    & mvn.cmd -B -f backend/pom.xml -Pwith-frontend clean package
    if ($LASTEXITCODE -ne 0) { throw 'Backend build or tests failed' }
    New-Item -ItemType Directory -Path dist -Force | Out-Null
    Copy-Item -LiteralPath backend/target/route-planner.jar -Destination dist/route-planner.jar -Force
    Write-Output (Join-Path $projectRoot 'dist/route-planner.jar')
} finally {
    Pop-Location
}
