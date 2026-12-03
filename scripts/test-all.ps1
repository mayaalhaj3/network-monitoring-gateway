$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $projectRoot
try {
    & mvn clean package
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed." }
    & java -jar "performance-tests/target/performance-tests.jar" self-test
    if ($LASTEXITCODE -ne 0) { throw "Functional tests failed. See results." }
}
finally {
    Pop-Location
}

