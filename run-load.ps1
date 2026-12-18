param(
    [switch] $Execute,
    [ValidateRange(1,50)] [int] $Workers = 1,
    [ValidateRange(1,100000)] [int] $Iterations = 1,
    [ValidateRange(0,1000)] [int] $Warmup = 0,
    [ValidateRange(1,300)] [int] $TimeoutSeconds = 10
)
$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
Push-Location $projectRoot
try {
    New-Item -ItemType Directory -Force build | Out-Null
    $sources = 'ReservaDataset','ReservaMetrics','ReservaLoad','ReservaLoadCommand','OracleConfig','OracleJdbc' |
        ForEach-Object { "src/main/java/$_.java" }
    & javac -encoding UTF-8 -d build @sources
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
    $classpath = 'build'
    $options = @()
    if ($Execute) {
        . ./scripts/oracle-settings.ps1
        if (!(Test-Path -LiteralPath $jdbcJar -PathType Leaf)) { throw 'Driver JDBC ausente' }
        $classpath += [IO.Path]::PathSeparator + $jdbcJar
        $options = @('--execute', $Workers, $Iterations, $Warmup, $TimeoutSeconds)
    }
    & java -cp $classpath ReservaLoadCommand @options
    exit $LASTEXITCODE
} finally { Pop-Location }
