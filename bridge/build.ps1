# Automates ESP32-S3 build on Windows PowerShell with the NimBLE-Arduino 2.5.2 MAX_CONNECTIONS patch.
# Usage: .\build.ps1 [-Mode cps|csc] [arduino-cli upload args...]
# Example: .\build.ps1 -Mode cps -p COM5
#          .\build.ps1 -Mode csc -p COM6

$ErrorActionPreference = "Stop"
Push-Location $PSScriptRoot
try {
    $mode = "cps"
    $uploadArgs = @()
    for ($i = 0; $i -lt $args.Count; $i++) {
        $arg = [string]$args[$i]
        if ($arg -eq "-Mode" -or $arg -eq "--mode") {
            if ($i + 1 -ge $args.Count) {
                Write-Error "$arg requires an argument (cps or csc)"
                exit 1
            }
            $i++
            $mode = ([string]$args[$i]).ToLowerInvariant()
        } elseif ($arg -like "-Mode=*" -or $arg -like "--mode=*") {
            $mode = ($arg -split "=", 2)[1].ToLowerInvariant()
        } else {
            $uploadArgs += $args[$i]
        }
    }

    if ($mode -ne "cps" -and $mode -ne "csc") {
        Write-Error "Invalid mode '$mode'. Expected 'cps' or 'csc'."
        exit 1
    }

    $profileValue = if ($mode -eq "csc") { 2 } else { 1 }
    $extraFlags = "compiler.cpp.extra_flags=-DVELOSPARK_BRIDGE_PROFILE=$profileValue"
    Write-Host "Building VeloSpark Bridge profile: $mode (VELOSPARK_BRIDGE_PROFILE=$profileValue)"

    # Initial compile downloads profile-pinned NimBLE-Arduino (2.5.2) before failing the #error guard if unpatched.
    arduino-cli.exe compile --profile esp32s3 --build-property $extraFlags .
    if ($LASTEXITCODE -ne 0) {
        $compileExit = $LASTEXITCODE
        $configs = Get-ChildItem "$env:LOCALAPPDATA\Arduino15\internal\NimBLE-Arduino_2.5.2_*\NimBLE-Arduino\src\nimconfig.h" -ErrorAction SilentlyContinue
        if (-not $configs) {
            Write-Error "Could not find NimBLE-Arduino 2.5.2 nimconfig.h to patch."
            exit 1
        }
        $patchedAny = $false
        foreach ($cfg in $configs) {
            $s = Get-Content $cfg.FullName -Raw
            $updated = $s -replace '#ifndef CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 3\r?\n#endif', "#undef CONFIG_BT_NIMBLE_MAX_CONNECTIONS`n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 8"
            $updated = $updated -replace '#ifndef CONFIG_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#endif', "#undef CONFIG_NIMBLE_MAX_CONNECTIONS`n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS"
            if ($updated -ne $s) {
                Set-Content $cfg.FullName $updated -NoNewline
                $patchedAny = $true
            }
        }
        if (-not $patchedAny) {
            exit $compileExit
        }
        arduino-cli.exe compile --profile esp32s3 --build-property $extraFlags .
        if ($LASTEXITCODE -ne 0) {
            exit $LASTEXITCODE
        }
    }

    if ($uploadArgs.Count -gt 0) {
        arduino-cli.exe upload --profile esp32s3 @uploadArgs .
        exit $LASTEXITCODE
    }
} finally {
    Pop-Location
}
