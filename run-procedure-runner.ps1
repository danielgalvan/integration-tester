param(
    [ValidateRange(1024, 65535)]
    [int] $Port = 8765
)

$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
$jdbcJar = $env:ORACLE_JDBC_JAR
$runnerConfig = $env:OPS_RUNNER_CONFIG
if ([string]::IsNullOrWhiteSpace($jdbcJar)) {
    $jdbcJar = 'C:\oracle\instantclient_23_26\ojdbc11.jar'
}
if ([string]::IsNullOrWhiteSpace($runnerConfig)) {
    $localConfig = Join-Path $projectRoot '.env.ops.local'
    if (Test-Path -LiteralPath $localConfig -PathType Leaf) {
        $runnerConfig = $localConfig
    }
    else {
        $runnerConfig = 'C:\projetos\auditoria\backend\.env'
    }
}
if (-not (Test-Path -LiteralPath $jdbcJar -PathType Leaf)) {
    throw 'Oracle JDBC jar not found. Set ORACLE_JDBC_JAR to an ojdbc11.jar path.'
}

$buildDirectory = Join-Path $projectRoot 'build'
New-Item -ItemType Directory -Path $buildDirectory -Force | Out-Null
$classpath = $buildDirectory + [IO.Path]::PathSeparator + $jdbcJar

Push-Location $projectRoot
try {
    & javac '--add-modules' 'jdk.httpserver' '-encoding' 'UTF-8' '-cp' $jdbcJar '-d' $buildDirectory (Join-Path $projectRoot 'OpsProcedureRunner.java') (Join-Path $projectRoot 'OpsJdbc.java')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & java '--add-modules' 'jdk.httpserver' '-cp' $classpath 'OpsProcedureRunner' '--port' "$Port" '--config' $runnerConfig '--web' 'web'
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}
