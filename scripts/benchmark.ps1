param(
    [string]$Counts = "20,50",
    [int]$Seconds = 10,
    [int]$Warmup = 3,
    [int]$Repeats = 1
)
$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $projectRoot
try {
    if (-not (Test-Path -LiteralPath "performance-tests/target/performance-tests.jar")) {
        throw "Run mvn clean package first."
    }
    & java -jar "performance-tests/target/performance-tests.jar" benchmark --counts $Counts --seconds $Seconds --warmup $Warmup --repeats $Repeats
    if ($LASTEXITCODE -ne 0) { throw "Some benchmark runs require review. See results." }
}
finally {
    Pop-Location
}

