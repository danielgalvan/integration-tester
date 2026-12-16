param(
    [ValidateSet('OPSProjetos', 'OPS_Projetos', 'OPS')]
    [string] $Connection = 'OPSProjetos',
    [string] $File,
    [switch] $Probe,
    [ValidateRange(1, 100000)]
    [int] $MaxRows = 500
)

$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
$jdbcJar = $env:ORACLE_JDBC_JAR
if ([string]::IsNullOrWhiteSpace($jdbcJar)) {
    $jdbcJar = 'C:\oracle\instantclient_23_26\ojdbc11.jar'
}

if (-not (Test-Path -LiteralPath $jdbcJar -PathType Leaf)) {
    throw "Oracle JDBC jar not found. Set ORACLE_JDBC_JAR to an ojdbc11.jar path."
}

$sourceFile = Join-Path $projectRoot 'OpsOracle.java'
$buildDirectory = Join-Path $projectRoot 'build'
New-Item -ItemType Directory -Path $buildDirectory -Force | Out-Null

if ($Probe -eq -not [string]::IsNullOrWhiteSpace($File)) {
    throw 'Choose exactly one of -Probe or -File <query.sql>.'
}

$programArgs = @('--connection', $Connection, '--max-rows', "$MaxRows")
if ($Probe) {
    $programArgs += '--probe'
}
else {
    if ([string]::IsNullOrWhiteSpace($File)) {
        throw 'Provide -File <query.sql> or use -Probe.'
    }
    $programArgs += @('--file', $File)
}

Push-Location $projectRoot
try {
    & javac -encoding UTF-8 -cp $jdbcJar -d $buildDirectory $sourceFile (Join-Path $projectRoot 'OpsJdbc.java')
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }

    $classpath = $buildDirectory + [IO.Path]::PathSeparator + $jdbcJar
    & java '-Dfile.encoding=UTF-8' -cp $classpath OpsOracle @programArgs
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}
