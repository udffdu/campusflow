param(
    [ValidateSet('start','build','init','stop','stop-db','backup','check')]
    [string]$Action = 'start',
    [switch]$NoBuild
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
Push-Location $root
try {
    if (!$env:PG_BIN) {
        $registry = Get-ItemProperty 'HKLM:\SOFTWARE\PostgreSQL\Installations\*' -ErrorAction SilentlyContinue |
            Sort-Object 'Base Directory' -Descending | Select-Object -First 1
        if ($registry) { $env:PG_BIN = Join-Path $registry.'Base Directory' 'bin' }
    }
    if ($env:JAVA_HOME) { $env:Path = "$env:JAVA_HOME\bin;$env:Path" }
    $cache = Join-Path $root 'tmp\runtime'
    if (!$env:CF_MAVEN_EXECUTABLE -and (Test-Path "$cache\apache-maven-3.9.11\bin\mvn.cmd")) {
        $env:CF_MAVEN_EXECUTABLE = "$cache\apache-maven-3.9.11\bin\mvn.cmd"
        $env:MAVEN_OPTS = "$env:MAVEN_OPTS `"-Dmaven.repo.local=$cache\maven-repository`""
    }
    if ($Action -eq 'check') { python scripts/check_local_stack.py }
    elseif ($NoBuild) { python scripts/local_stack.py $Action --no-build }
    else { python scripts/local_stack.py $Action }
    if ($LASTEXITCODE -ne 0) { throw "CampusFlow $Action failed ($LASTEXITCODE)" }
} finally {
    Pop-Location
}
