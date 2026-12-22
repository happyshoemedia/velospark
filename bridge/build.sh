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
BUILD_PATH="${SCRIPT_DIR}/arduino-build"
echo "Building VeloSpark Bridge profile: ${MODE} (VELOSPARK_BRIDGE_PROFILE=${PROFILE_VALUE})"

# Initial compile downloads profile-pinned NimBLE-Arduino (2.5.2) before failing the #error guard if unpatched.
compile_exit=0
arduino-cli compile --profile esp32s3 --build-path "$BUILD_PATH" --build-property "$EXTRA_FLAGS" . || compile_exit=$?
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
    arduino-cli compile --profile esp32s3 --build-path "$BUILD_PATH" --build-property "$EXTRA_FLAGS" .
fi

# Remap arduino-cli's temporary sketch copy paths and expand @response files / -iprefix in compile_commands.json for IDE IntelliSense.
CC_PATH="${BUILD_PATH}/compile_commands.json"
if [[ -f "$CC_PATH" ]] && command -v python3 >/dev/null 2>&1; then
    python3 - "$CC_PATH" "$BUILD_PATH/sketch" "$SCRIPT_DIR" <<'PY'
import json, os, shlex, sys
cc_path, sketch_dir, root_dir = sys.argv[1], sys.argv[2], sys.argv[3]
prefix = sketch_dir.rstrip(os.sep) + os.sep
with open(cc_path, "r", encoding="utf-8") as f:
    entries = json.load(f)
changed = False
rsp_cache = {}
for entry in entries:
    src = entry.get("file", "")
    if src.startswith(prefix):
        rel = src[len(prefix):]
        cand = os.path.join(root_dir, rel)
        if not os.path.isfile(cand) and rel.endswith(".ino.cpp"):
            cand = os.path.join(root_dir, rel[:-4])
        if os.path.isfile(cand):
            entry["file"] = cand
            if "arguments" in entry:
                raw_args = []
                for arg in entry["arguments"]:
                    if arg == src:
                        arg = cand
                    if arg.startswith("@") and len(arg) > 1:
                        rsp = arg[1:]
                        if rsp not in rsp_cache:
                            if os.path.isfile(rsp):
                                with open(rsp, "r", encoding="utf-8") as rf:
                                    rsp_cache[rsp] = shlex.split(rf.read())
                            else:
                                rsp_cache[rsp] = []
                        raw_args.extend(rsp_cache[rsp])
                    else:
                        raw_args.append(arg)
                resolved = []
                iprefix = ""
                i = 0
                while i < len(raw_args):
                    tok = raw_args[i]
                    if tok == "-iprefix" and i + 1 < len(raw_args):
                        iprefix = raw_args[i + 1]
                        i += 2
                    elif tok == "-iwithprefixbefore" and i + 1 < len(raw_args):
                        resolved.append(f"-I{iprefix}{raw_args[i + 1]}")
                        i += 2
                    else:
                        resolved.append(tok)
                        i += 1
                entry["arguments"] = resolved
            changed = True
if changed:
    with open(cc_path, "w", encoding="utf-8") as f:
        json.dump(entries, f, indent=1)
PY
fi

if [[ "${#UPLOAD_ARGS[@]}" -gt 0 ]]; then
    arduino-cli upload --profile esp32s3 --input-dir "$BUILD_PATH" "${UPLOAD_ARGS[@]}" .
fi
