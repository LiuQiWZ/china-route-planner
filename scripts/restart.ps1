param(
    [string]$JavaExecutable = 'java',
    [ValidateRange(1, 65535)][int]$Port = 18080,
    [ValidatePattern('^\d+[mMgG]$')][string]$MaxHeap = '12g'
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$jar = (Resolve-Path -LiteralPath (Join-Path $projectRoot 'dist/route-planner.jar')).Path
$javaCommand = Get-Command $JavaExecutable -ErrorAction Stop
$version = (& $javaCommand.Source -version 2>&1 | Out-String)
if ($version -notmatch 'version "(\d+)' -or [int]$Matches[1] -lt 25) {
    throw 'Java 25+ is required. Pass -JavaExecutable with the full path to JDK 25/bin/java.exe.'
}

$listeners = @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue |
    Select-Object -ExpandProperty OwningProcess -Unique)
foreach ($processId in $listeners) {
    $running = Get-CimInstance Win32_Process -Filter "ProcessId = $processId"
    if ($running.Name -notmatch '^javaw?\.exe$' -or
        $running.CommandLine -notmatch ('-jar\s+"?' + [regex]::Escape($jar) + '(?:"|\s|$)')) {
        throw "Port $Port is occupied by another process ($processId). It was left running."
    }
    Stop-Process -Id $processId
    Wait-Process -Id $processId -Timeout 30 -ErrorAction SilentlyContinue
}

$logs = Join-Path $projectRoot 'dist/logs'
New-Item -ItemType Directory -Path $logs -Force | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$stdout = Join-Path $logs "service-$stamp.log"
$stderr = Join-Path $logs "service-$stamp.err.log"
$service = Start-Process -FilePath $javaCommand.Source -WorkingDirectory $projectRoot -WindowStyle Hidden `
    -ArgumentList @('-Xms1g', "-Xmx$MaxHeap", '-jar', "`"$jar`"", "--server.port=$Port") `
    -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
$service.Id | Set-Content -LiteralPath (Join-Path $projectRoot 'dist/route-planner.pid')
Write-Output "Starting PID $($service.Id); log: $stdout"
$deadline = (Get-Date).AddMinutes(3)
while ((Get-Date) -lt $deadline) {
    if ($service.HasExited) { throw "Service exited. See $stdout and $stderr" }
    try {
        $health = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/api/health" -TimeoutSec 3
        if ($health.nodes -gt 0) {
            Write-Output "Ready: http://localhost:$Port/ (PID $($service.Id), $($health.nodes) nodes)"
            return
        }
    } catch { }
    Start-Sleep -Seconds 2
}
throw "Readiness timed out; PID $($service.Id) is still running. Inspect $stdout"
