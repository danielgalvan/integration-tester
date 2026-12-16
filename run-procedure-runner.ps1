param(
    [ValidateRange(1024, 65535)]
    [int] $Port = 8765
)

$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
. (Join-Path $projectRoot 'oracle-settings.ps1')

if (-not (Test-Path -LiteralPath $jdbcJar -PathType Leaf)) {
    throw 'Oracle JDBC jar not found. Set ORACLE_JDBC_JAR to an ojdbc11.jar path.'
}

$buildDirectory = Join-Path $projectRoot 'build'
New-Item -ItemType Directory -Path $buildDirectory -Force | Out-Null
$classpath = $buildDirectory + [IO.Path]::PathSeparator + $jdbcJar

Push-Location $projectRoot
try {
    & javac '--add-modules' 'jdk.httpserver' '-encoding' 'UTF-8' '-cp' $jdbcJar '-d' $buildDirectory (Join-Path $projectRoot 'ProcedureRunner.java') (Join-Path $projectRoot 'OracleJdbc.java') (Join-Path $projectRoot 'OracleConfig.java')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & java '--add-modules' 'jdk.httpserver' '-cp' $classpath 'ProcedureRunner' '--port' "$Port" '--web' 'web'
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}
