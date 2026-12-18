param(
    [ValidateRange(1024, 65535)]
    [int] $Port = 8765,
    [switch] $OpenBrowser
)

$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
. (Join-Path $projectRoot 'scripts/oracle-settings.ps1')

if (-not (Test-Path -LiteralPath $jdbcJar -PathType Leaf)) {
    throw 'Oracle JDBC jar not found. Set ORACLE_JDBC_JAR to an ojdbc11.jar path.'
}

$buildDirectory = Join-Path $projectRoot 'build'
New-Item -ItemType Directory -Path $buildDirectory -Force | Out-Null
$classpath = $buildDirectory + [IO.Path]::PathSeparator + $jdbcJar

Push-Location $projectRoot
try {
    $sources = 'ProcedureRunner', 'ViewQuery', 'MacroQuery', 'OracleJdbc', 'OracleConfig',
        'ReservaDataset', 'ReservaMetrics', 'ReservaLoad', 'ReservaLoadCommand', 'ReservaLoadWeb' |
        ForEach-Object { Join-Path $sourceDirectory "$_.java" }
    & javac '--add-modules' 'jdk.httpserver' '-encoding' 'UTF-8' '-cp' $jdbcJar '-d' $buildDirectory @sources
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $runnerArgs = @('--port', "$Port", '--web', 'web')
    if ($OpenBrowser) { $runnerArgs += '--browser' }
    & java '--add-modules' 'jdk.httpserver' '-cp' $classpath 'ProcedureRunner' @runnerArgs
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}
