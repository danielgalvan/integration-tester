param(
    [string] $Connection,
    [string] $File,
    [switch] $Probe,
    [ValidateRange(1, 100000)]
    [int] $MaxRows = 500
)

$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
. (Join-Path $projectRoot 'oracle-settings.ps1')

if (-not (Test-Path -LiteralPath $jdbcJar -PathType Leaf)) {
    throw "Oracle JDBC jar not found. Set ORACLE_JDBC_JAR to an ojdbc11.jar path."
}

$sourceFile = Join-Path $projectRoot 'OracleQuery.java'
$buildDirectory = Join-Path $projectRoot 'build'
New-Item -ItemType Directory -Path $buildDirectory -Force | Out-Null

if ($Probe -eq -not [string]::IsNullOrWhiteSpace($File)) {
    throw 'Choose exactly one of -Probe or -File <query.sql>.'
}

$programArgs = @('--max-rows', "$MaxRows")
if ($PSBoundParameters.ContainsKey('Connection')) {
    if ([string]::IsNullOrWhiteSpace($Connection)) { throw 'Missing connection alias.' }
    $programArgs += @('--connection', $Connection)
}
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
    & javac -encoding UTF-8 -cp $jdbcJar -d $buildDirectory $sourceFile (Join-Path $projectRoot 'OracleJdbc.java') (Join-Path $projectRoot 'OracleConfig.java')
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }

    $classpath = $buildDirectory + [IO.Path]::PathSeparator + $jdbcJar
    & java '-Dfile.encoding=UTF-8' -cp $classpath OracleQuery @programArgs
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}
