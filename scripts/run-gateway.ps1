param(
    [ValidateSet("platform", "virtual", "nio")][string]$Model = "platform",
    [int]$Port = 6000,
    [int]$Workers = 64
)
$ErrorActionPreference = "Stop"
$modules = @{platform="gateway-platform-threads";virtual="gateway-virtual-threads";nio="gateway-nio"}
$module = $modules[$Model]
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $projectRoot
try {
    & java -jar "$module/target/$module.jar" --port $Port --workers $Workers
    if ($LASTEXITCODE -ne 0) { throw "Gateway stopped with an error." }
}
finally {
    Pop-Location
}

