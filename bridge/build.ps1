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
    $buildPath = Join-Path $PSScriptRoot "arduino-build"
    Write-Host "Building VeloSpark Bridge profile: $mode (VELOSPARK_BRIDGE_PROFILE=$profileValue)"

    # Initial compile downloads profile-pinned NimBLE-Arduino (2.5.2) before failing the #error guard if unpatched.
    arduino-cli.exe compile --profile esp32s3 --build-path $buildPath --build-property $extraFlags .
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
        arduino-cli.exe compile --profile esp32s3 --build-path $buildPath --build-property $extraFlags .
        if ($LASTEXITCODE -ne 0) {
            exit $LASTEXITCODE
        }
    }

    # Remap arduino-cli's temporary sketch copy paths and expand @response files / -iprefix in compile_commands.json for IDE IntelliSense.
    $ccPath = Join-Path $buildPath "compile_commands.json"
    if (Test-Path $ccPath) {
        $sketchPrefix = (Join-Path $buildPath "sketch") + [IO.Path]::DirectorySeparatorChar
        $entries = Get-Content $ccPath -Raw | ConvertFrom-Json
        $changed = $false
        $rspCache = @{}
        foreach ($entry in $entries) {
            if ($entry.file -and $entry.file.StartsWith($sketchPrefix, [StringComparison]::OrdinalIgnoreCase)) {
                $rel = $entry.file.Substring($sketchPrefix.Length)
                $candidate = Join-Path $PSScriptRoot $rel
                if (-not (Test-Path $candidate) -and $rel.EndsWith(".ino.cpp", [StringComparison]::OrdinalIgnoreCase)) {
                    $candidate = Join-Path $PSScriptRoot ($rel.Substring(0, $rel.Length - 4))
                }
                if (Test-Path $candidate) {
                    $oldFile = $entry.file
                    $entry.file = $candidate
                    if ($entry.arguments) {
                        $rawArgs = [System.Collections.Generic.List[string]]::new()
                        for ($j = 0; $j -lt $entry.arguments.Count; $j++) {
                            $arg = [string]$entry.arguments[$j]
                            if ($j -eq 0 -and -not $arg.EndsWith(".exe", [StringComparison]::OrdinalIgnoreCase) -and (Test-Path "$arg.exe")) {
                                $arg = "$arg.exe"
                            } elseif ($arg -eq $oldFile) {
                                $arg = $candidate
                            }
                            if ($arg.StartsWith("@") -and $arg.Length -gt 1) {
                                $rspPath = $arg.Substring(1)
                                if (-not $rspCache.ContainsKey($rspPath)) {
                                    $tokens = @()
                                    if (Test-Path $rspPath) {
                                        $text = Get-Content $rspPath -Raw
                                        if ($text) {
                                            $tokens = @(
                                                [regex]::Matches($text, '(?:[^\s"\\]|\\.|"[^"]*")+' ) |
                                                ForEach-Object { $_.Value.Replace('\"', '"') }
                                            )
                                        }
                                    }
                                    $rspCache[$rspPath] = $tokens
                                }
                                foreach ($tok in $rspCache[$rspPath]) {
                                    $rawArgs.Add($tok)
                                }
                            } else {
                                $rawArgs.Add($arg)
                            }
                        }

                        $resolvedArgs = [System.Collections.Generic.List[string]]::new()
                        $iprefix = ""
                        for ($j = 0; $j -lt $rawArgs.Count; $j++) {
                            $tok = $rawArgs[$j]
                            if ($tok -eq "-iprefix" -and ($j + 1) -lt $rawArgs.Count) {
                                $iprefix = $rawArgs[$j + 1]
                                $j++
                            } elseif ($tok -eq "-iwithprefixbefore" -and ($j + 1) -lt $rawArgs.Count) {
                                $resolvedArgs.Add("-I$iprefix$($rawArgs[$j + 1])")
                                $j++
                            } else {
                                $resolvedArgs.Add($tok)
                            }
                        }
                        $entry.arguments = @($resolvedArgs)
                    }
                    $changed = $true
                }
            }
        }
        if ($changed) {
            $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
            [IO.File]::WriteAllText($ccPath, ($entries | ConvertTo-Json -Depth 10), $utf8NoBom)
        }
    }

    if ($uploadArgs.Count -gt 0) {
        arduino-cli.exe upload --profile esp32s3 --input-dir $buildPath @uploadArgs .
        exit $LASTEXITCODE
    }
} finally {
    Pop-Location
}
