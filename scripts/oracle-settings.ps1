$sourceDirectory = Join-Path $projectRoot 'src/main/java'
$configFile = $env:ORACLE_CONFIG_FILE
if ([string]::IsNullOrWhiteSpace($configFile)) { $configFile = '.env.local' }
if (-not [IO.Path]::IsPathRooted($configFile)) {
    $configFile = Join-Path $projectRoot $configFile
}
$jdbcJar = $env:ORACLE_JDBC_JAR
if ([string]::IsNullOrWhiteSpace($jdbcJar)) {
    $jdbcJar = Join-Path $projectRoot 'lib/ojdbc11.jar'
    foreach ($line in (Get-Content -LiteralPath $configFile -Encoding UTF8)) {
        if ($line -match '^ORACLE_JDBC_JAR=(.+)$') {
            $jdbcJar = $Matches[1].Trim()
        }
    }
}
if (-not [IO.Path]::IsPathRooted($jdbcJar)) {
    $jdbcJar = Join-Path $projectRoot $jdbcJar
}
