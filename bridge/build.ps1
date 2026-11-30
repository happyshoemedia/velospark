# Automates ESP32-S3 build on Windows PowerShell with the NimBLE-Arduino 2.5.2 MAX_CONNECTIONS patch.
# Usage: .\build.ps1 [arduino-cli upload args...]
# Example: .\build.ps1 -p COM5

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

# Initial compile downloads profile-pinned NimBLE-Arduino (2.5.2) before failing the #error guard if unpatched.
arduino-cli.exe compile --profile esp32s3 .
if ($LASTEXITCODE -ne 0) {
    $configs = Get-ChildItem "$env:LOCALAPPDATA\Arduino15\internal\NimBLE-Arduino_2.5.2_*\NimBLE-Arduino\src\nimconfig.h" -ErrorAction SilentlyContinue
    if (-not $configs) {
        Write-Error "Could not find NimBLE-Arduino 2.5.2 nimconfig.h to patch."
        exit 1
    }
    foreach ($cfg in $configs) {
        $s = Get-Content $cfg.FullName -Raw
        $s = $s -replace '#ifndef CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 3\r?\n#endif', "#undef CONFIG_BT_NIMBLE_MAX_CONNECTIONS`n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 8"
        $s = $s -replace '#ifndef CONFIG_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#endif', "#undef CONFIG_NIMBLE_MAX_CONNECTIONS`n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS"
        Set-Content $cfg.FullName $s -NoNewline
    }
    arduino-cli.exe compile --profile esp32s3 .
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}

if ($args.Count -gt 0) {
    arduino-cli.exe upload --profile esp32s3 @args .
    exit $LASTEXITCODE
}
