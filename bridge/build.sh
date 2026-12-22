#!/usr/bin/env bash
set -euo pipefail

# Automates ESP32-S3 build with the NimBLE-Arduino 2.5.2 MAX_CONNECTIONS patch.
# Usage: ./build.sh [--mode cps|csc] [arduino-cli upload args...]
# Example: ./build.sh --mode cps -p /dev/ttyACM0
#          ./build.sh --mode csc -p /dev/ttyACM1

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

MODE="cps"
UPLOAD_ARGS=()
while [[ "$#" -gt 0 ]]; do
    case "$1" in
        --mode)
            if [[ "$#" -lt 2 ]]; then
                echo "Error: --mode requires an argument (cps or csc)" >&2
                exit 1
            fi
            MODE="$2"
            shift 2
            ;;
        --mode=*)
            MODE="${1#*=}"
            shift
            ;;
        *)
            UPLOAD_ARGS+=("$1")
            shift
            ;;
    esac
done

MODE="$(printf '%s' "$MODE" | tr '[:upper:]' '[:lower:]')"
case "$MODE" in
    cps) PROFILE_VALUE=1 ;;
    csc) PROFILE_VALUE=2 ;;
    *)
        echo "Error: Invalid mode '$MODE'. Expected 'cps' or 'csc'." >&2
        exit 1
        ;;
esac

EXTRA_FLAGS="compiler.cpp.extra_flags=-DVELOSPARK_BRIDGE_PROFILE=${PROFILE_VALUE}"
echo "Building VeloSpark Bridge profile: ${MODE} (VELOSPARK_BRIDGE_PROFILE=${PROFILE_VALUE})"

# Initial compile downloads profile-pinned NimBLE-Arduino (2.5.2) before failing the #error guard if unpatched.
compile_exit=0
arduino-cli compile --profile esp32s3 --build-property "$EXTRA_FLAGS" . || compile_exit=$?
if [[ "$compile_exit" -ne 0 ]]; then
    found=0
    patched=0
    for cfg in \
        "$HOME/.arduino15/internal/NimBLE-Arduino_2.5.2_"*/NimBLE-Arduino/src/nimconfig.h \
        "$HOME/Library/Arduino15/internal/NimBLE-Arduino_2.5.2_"*/NimBLE-Arduino/src/nimconfig.h; do
        if [[ -f "$cfg" ]]; then
            found=1
            if grep -q '#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 3' "$cfg"; then
                perl -0777 -pi -e 's/#ifndef CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 3\r?\n#endif/#undef CONFIG_BT_NIMBLE_MAX_CONNECTIONS\n#define CONFIG_BT_NIMBLE_MAX_CONNECTIONS 8/g; s/#ifndef CONFIG_NIMBLE_MAX_CONNECTIONS\r?\n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS\r?\n#endif/#undef CONFIG_NIMBLE_MAX_CONNECTIONS\n#define CONFIG_NIMBLE_MAX_CONNECTIONS CONFIG_BT_NIMBLE_MAX_CONNECTIONS/g' "$cfg"
                patched=1
            fi
        fi
    done
    if [[ "$found" -eq 0 ]]; then
        echo "Error: Could not find NimBLE-Arduino 2.5.2 nimconfig.h to patch." >&2
        exit 1
    fi
    if [[ "$patched" -eq 0 ]]; then
        exit "$compile_exit"
    fi
    arduino-cli compile --profile esp32s3 --build-property "$EXTRA_FLAGS" .
fi

if [[ "${#UPLOAD_ARGS[@]}" -gt 0 ]]; then
    arduino-cli upload --profile esp32s3 "${UPLOAD_ARGS[@]}" .
fi
