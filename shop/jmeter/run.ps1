# Run from a PowerShell terminal against the isolated local shop (see README.md).
# The test resets the available quantity of SKU-2001.
param(
    [string]$JMeterHome = $env:JMETER_HOME,
    [string]$Java = 'java',
    [ValidatePattern('^[a-zA-Z0-9_-]+$')][string]$Name = (Get-Date -Format 'yyyyMMdd-HHmmss-fff'),
    [ValidateRange(1, 1000)][int]$Rate = 50,
    [ValidateRange(1, 86400)][int]$Seconds = 30,
    [ValidateRange(1, 1000000)][int]$Stock = 5000,
    [ValidateRange(1, 1000)][int]$Threads = 32,
    [ValidateRange(0, 1)][double]$DuplicateRate = 0,
    [ValidateRange(0, 1)][double]$DeclineRate = 0,
    [string]$MysqlContainer = 'flashcheck-mysql-1',
    [ValidateRange(0, 100)][decimal]$MinPaidPercent = 0
)
$ErrorActionPreference = 'Stop'
if (!$JMeterHome) { throw 'Set JMETER_HOME or pass -JMeterHome pointing to Apache JMeter 5.6.3.' }
$JMeterHome = (Resolve-Path -LiteralPath $JMeterHome).Path
$jar = (Resolve-Path -LiteralPath "$JMeterHome/bin/ApacheJMeter.jar").Path
Push-Location (Join-Path $PSScriptRoot '../..')
try {
    $lib = Join-Path (Get-Location).Path 'shop/load-generator/build/install/load-generator/lib'
    if (!(Test-Path -LiteralPath "$lib/load-generator.jar")) {
        throw 'Run gradlew :shop:load-generator:installDist first.'
    }
    foreach ($port in 28191,28192,28193) {
        $health = Invoke-RestMethod "http://127.0.0.1:$port/actuator/health" -TimeoutSec 5
        if ($health.status -ne 'UP') { throw "Service on port $port is not healthy." }
    }
    $dir = (New-Item -ItemType Directory -Path "runs/jmeter/$Name").FullName
    # Give the adapter's Jackson annotations precedence over JMeter's older bundled copy.
    $classpath = "$lib/*" + [IO.Path]::PathSeparator + $jar
    $options = @(
        '-Xmx512m', '-XX:ActiveProcessorCount=3', '-Dfile.encoding=UTF-8', "-Djmeter.home=$JMeterHome",
        '-cp', $classpath, 'org.apache.jmeter.NewDriver', '-n', '-t', "$PSScriptRoot/flash-sale.jmx",
        "-Jshop.mysql=$MysqlContainer", "-Jshop.report=$dir/check.json", "-Jshop.rpm=$($Rate * 60)",
        "-Jshop.seconds=$Seconds", "-Jshop.stock=$Stock", "-Jshop.threads=$Threads",
        "-Jshop.duplicate=$DuplicateRate", "-Jshop.decline=$DeclineRate",
        '-Jjmeter.reportgenerator.overall_granularity=1000',
        '-l', "$dir/samples.jtl", '-j', "$dir/jmeter.log", '-e', '-o', "$dir/html"
    )
    & $Java @options
    if ($LASTEXITCODE -ne 0) { throw "JMeter failed. See $dir/jmeter.log" }
    & "$PSScriptRoot/verify.ps1" -Directory $dir -MinPaidPercent $MinPaidPercent
} finally {
    Pop-Location
}
