#!/usr/bin/env bash
set -euo pipefail

# Automates ESP32-S3 build with the NimBLE-Arduino 2.5.2 MAX_CONNECTIONS patch.
# Usage: ./build.sh [arduino-cli upload args...]
# Example: ./build.sh -p /dev/ttyACM0

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# Initial compile downloads profile-pinned NimBLE-Arduino (2.5.2) before failing the #error guard if unpatched.
if ! arduino-cli compile --profile esp32s3 .; then
    patched=0
    for cfg in \
        "$HOME/.arduino15/internal/NimBLE-Arduino_2.5.2_"*/NimBLE-Arduino/src/nimconfig.h \
        "$HOME/Library/Arduino15/internal/NimBLE-Arduino_2.5.2_"*/NimBLE-Arduino/src/nimconfig.h; do
        if [[ -f "$cfg" ]]; then
            perl -0777 -pi -e 's/#ifndef CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 3\r?\n#endif/#undef CONFIG_BT_NIMBLE_MAX_CONNECTIONS\n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 8/g; s/#ifndef CONFIG_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#endif/#undef CONFIG_NIMBLE_MAX_CONNECTIONS\n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS/g' "$cfg"
            patched=1
        fi
    done
    if [[ "$patched" -eq 0 ]]; then
        echo "Error: Could not find NimBLE-Arduino 2.5.2 nimconfig.h to patch." >&2
        exit 1
    fi
    arduino-cli compile --profile esp32s3 .
fi

if [[ "$#" -gt 0 ]]; then
    arduino-cli upload --profile esp32s3 "$@" .
fi
