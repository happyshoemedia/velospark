# VeloSpark Probe

**VeloSpark Probe** is the Python BLE diagnostic script for **[VeloSpark](../README.md)**. Running on your computer with zero arguments by default (plus an optional `-d`/`--duration` flag for longer diagnostic windows or computers in another room), it finds **`VeloSpark`** (ESP32-S3 Bridge) and/or **`VeloSparkS`** (Bike Console Service), checks BLE address types, GATT services, and live **`0x2A63`** Cycling Power packets, and disconnects cleanly—no config files or required flags needed.

---

## Role in the VeloSpark Ecosystem

Because `VeloSpark Service` (`VeloSparkS`) on the bike tablet supports only **1 active BLE client connection**—which **`VeloSpark Bridge`** claims automatically when powered on—naive BLE scanners can accidentally steal the console's slot or leave orphaned connections behind. **VeloSpark Probe** solves this by coordinating discovery and slot safety automatically:

* **End-to-End Check (`VeloSpark`)**: When `VeloSpark Bridge` is powered on, `Probe` connects using **1 of the Bridge's 2 client slots**, leaving the upstream `VeloSparkS` $\rightarrow$ `Bridge` link undisturbed.
* **Console Isolation Check (`VeloSparkS`)**: When `VeloSpark Bridge` is unplugged, `Probe` detects `VeloSparkS` directly over RPA, verifies `0x1818` and 5 live packets, and disconnects immediately so the slot is open when you plug the Bridge back in.

For the full ecosystem architecture, hardware baseline, and end-to-end setup, see the root **[README.md](../README.md)**.

### Diagnostic Decision Flow

```mermaid
flowchart TD
    Start["Run Probe (No Arguments)"] --> Scan["Non-Connective BLE Scan for VeloSpark & VeloSparkS (0x1818)"]
    Scan --> Found{"What Is Advertising?"}
    Found -->|"VeloSpark (Bridge) Found"| Yield["Yield ~2s if VeloSparkS also visible so Bridge claims the 1 console slot"]
    Yield --> CheckBridge["Connect to VeloSpark (1 of 2 slots), verify Public MAC + GATT + 5 packets, Auto-Disconnect"]
    Found -->|"Only VeloSparkS (Console) Found"| CheckSvc["Connect to VeloSparkS (1 of 1 slot), verify RPA + 0x1818 + 5 packets, Auto-Disconnect"]
    Found -->|"Neither Found"| Guide["Print checklist (Console awake & Bluetooth ON? Service running? Bridge USB powered?)"]
```

---

## Probe Architecture & Design

**VeloSpark Probe** is a single-purpose CLI diagnostic utility designed for fast, repeatable, fault-tolerant verification of the VeloSpark BLE pipeline:

| Stage | Responsibility |
| :--- | :--- |
| **Non-Connective BLE Discovery** | Scans (`8s` timeout) advertisements and scan responses matching `VeloSpark` / `VeloSparkS` and Service UUID `0x1818` without occupying GATT slots, waiting briefly for WinRT `ADV_IND` completion (`0.5s`) and scanner teardown (`0.75s`). |
| **Slot-Safe Yielding** | If `VeloSparkS` appears first, waits up to `2.5s` for `VeloSpark`; if both appear, yields `2.0s` so `VeloSpark Bridge` claims `VeloSparkS`'s single slot first. |
| **Self-Healing Handshake Retry** | Automatically backs off (`2s`), re-scans (`5s`), and rotates past stale RPA addresses once if a transient BLE stall, RPA rotation, or simultaneous Bridge slot-claim interrupts the initial handshake. |
| **GATT & Address Validation** | Verifies static Public MAC vs. Rotating RPA, checks notifiable `0x2A63`, reads `0x2A5D` (Sensor Location) and `0x2A65` (Power Feature) (uncached by default on WinRT), and checks companion watch services (`0x180F` / `0x2A19`, `0x180A` / `0x2A29`, `0x2A24`) on `VeloSpark`. |
| **Live Packet Verification** | Subscribes to `0x2A63` via CCCD (`0x2902`), decodes **5 live notifications** with local `HH:MM:SS.mmm` timestamps and inter-packet delta intervals (`+X.XXXs`) into Power (W), Cadence (RPM), Speed (mph / km/h), and Distance, checks ~`1.0 Hz` cadence (warning if out of range), and flags missing upstream feeds or mid-stream disconnects. |
| **Guaranteed Auto-Disconnect** | Enforces strict connect (`15s`), read (`5s`), idle-packet (`8s`), overall-stream (`15s`), and disconnect (`30s`) timeouts inside `try/finally` so BLE client slots are always released—even on malformed packets or `Ctrl+C`. |

### Core Design Principles
* **Turn On & Verify (Zero Arguments by Default)**: No IP addresses, MAC addresses, or required CLI flags—just run the script to verify 5 packets. For extended live monitoring (e.g. walking to the bike and pedaling), pass an optional `-d <seconds>` / `--duration <seconds>` (`1..300`). Invalid flags or out-of-range durations fail fast with exit code `1`.
* **Slot-Safe by Default**: Never permanently occupies a BLE slot; always calls `stop_notify()` (bounded to `2.0s`) for explicit BlueZ/WinRT CCCD cleanup before `disconnect()` after verifying 5 live packets (or completing `-d/--duration` / `Ctrl+C` / bounded timeouts).
* **Actionable Diagnostics**: Clearly distinguishes between a missing `VeloSparkS` console broadcast, a missing `VeloSpark` bridge broadcast, and a `VeloSpark` bridge advertising without an active upstream `0x2A63` feed.
* **On-Demand Live Inspection**: As the ecosystem's dedicated diagnostic tool, `Probe` intentionally streams line-buffered live decoded `0x2A63` telemetry and GATT validation results to `stdout` when run—replacing the need for continuous telemetry logging in `Service` and `Bridge`.

---

## Tested Baseline

**VeloSpark Probe** is tested on **Python 3.10+** (`>=3.10` in `pyproject.toml`) with `bleak` (`>=0.22.0,<4.0.0`) on **Windows 11** (PowerShell), **macOS**, and **Linux**. See the root **[README.md](../README.md#tested-baseline)** for the full hardware and firmware matrix.

| Layer | Tested Baseline | Notes |
| :--- | :--- | :--- |
| **Python** | Python `3.10+` (`>=3.10` in `pyproject.toml`) | Managed automatically via `uv` (`.venv/`). |
| **BLE Stack** | `bleak` (`>=0.22.0,<4.0.0`) | Declared in `pyproject.toml`; uses PyWinRT (`winrt-*`) on Windows 11, CoreBluetooth on macOS, or BlueZ (`dbus-fast`) on Linux. |
| **Host OS** | Windows 11 (PowerShell) / macOS / Linux (`x86_64`) | BLE scan/connect requires an active host Bluetooth LE adapter. *(On macOS, CoreBluetooth does not expose raw Public vs. RPA address types, so `Probe` logs `[WARN] ... Unavailable from OS backend` and continues.)* |

---

## BLE & GATT Validation Specification

| Check | `VeloSpark` (`VeloSpark Bridge`) | `VeloSparkS` (`VeloSpark Service`) |
| :--- | :--- | :--- |
| **Target Advertised Name** | `VeloSpark` (9 chars) | `VeloSparkS` (10 chars) |
| **Expected Address Type** | **Static Public MAC** | Rotating RPA (Android 11 enforced) |
| **Client Slots Used** | **1 of 2** (auto-released) | **1 of 1** (auto-released) |
| **Cycling Power (`0x1818`)** | Required (`0x2A63` notify, `0x2A65 = 0x0000000C`, `0x2A5D = 0x05`) | Required (`0x2A63` notify, `0x2A65 = 0x0000000C`, `0x2A5D = 0x05`) |
| **Battery Service (`0x180F`)** | **Required** (`0x2A19` Battery Level, watch compatibility) | Not required |
| **Device Info (`0x180A`)** | **Required** (`0x2A29` Manufacturer, `0x2A24` Model, watch compatibility) | Not required |
| **Live Telemetry Check** | 5 valid ~`1.0 Hz` `0x2A63` packets (`Flags = 0x0030`) | 5 valid ~`1.0 Hz` `0x2A63` packets (`Flags = 0x0030`) |

> [!NOTE]
> `VeloSpark` enforces strict Garmin® connection requirements (`FAIL` on mismatch, including any non-Public MAC other than `unknown` OS backend), whereas `VeloSparkS` treats non-RPA `random`/`unknown` addresses, `0x2A5D != 0x05`, and extra `0x2A65` feature bits (when `0x0000000C` is present) as `[WARN]` (failing only on `Public MAC` or missing `0x0000000C`). During live `0x2A63` telemetry, `Flags != 0x0030` fails the verdict, while negative Watts (`< 0 W`) emit a `[WARN]`.

For the byte-by-byte `0x2A63` payload specification, see the root **[README.md](../README.md#14-byte-0x2a63-cycling-power-measurement-payload-little-endian)**.

---

## Project Layout

```text
probe/
├── README.md                  # Probe architecture, usage & diagnostic guide
├── pyproject.toml             # Python 3.10+ project metadata, dependencies, ruff & pyright config
├── uv.lock                    # Locked dependency graph for reproducible environments
├── velospark_probe.py         # Zero-argument BLE scanner, GATT validator & 0x2A63 packet decoder
└── tests/
    └── test_velospark_probe.py # Offline unit tests for 0x2A63 decoding, rollover, discovery & GATT flows
```

---

## Setup & Diagnostic Usage Guide

### Step 1: Prepare the Python Environment
Install [`uv`](https://docs.astral.sh/uv/) if not already available (`winget install astral-sh.uv` on Windows 11, `brew install uv` on macOS, or `curl -LsSf https://astral.sh/uv/install.sh | sh` on Linux):

* **Zero-Install Run (Recommended for Riders — Windows 11 / macOS / Linux)**:
  Download **`velospark_probe.py`** from **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)** (or run from `probe/` in a repo checkout):
  ```bash
  uv run --isolated --no-project --with "bleak>=0.22.0,<4.0.0" velospark_probe.py
  ```
  *(From the repository root, you can also run `uv run --project probe python probe/velospark_probe.py`.)*
* **Developer Setup (Linting, Type Checking & Unit Tests)**:
  ```powershell
  # Windows PowerShell (from probe/):
  uv sync
  uv run ruff format --check .; if ($LASTEXITCODE -eq 0) { uv run ruff check . }; if ($LASTEXITCODE -eq 0) { uv run pyright }
  uv run python -m unittest discover -s tests -v
  ```
  ```bash
  # macOS / Linux (from probe/):
  uv sync
  uv run ruff format --check . && uv run ruff check . && uv run pyright
  uv run python -m unittest discover -s tests -v
  ```

### Step 2: Run an End-to-End Check (Bridge Powered On)
With the bike console awake (`VeloSparkS` running) and `VeloSpark Bridge` plugged into USB power, run the probe:
```bash
uv run --isolated --no-project --with "bleak>=0.22.0,<4.0.0" velospark_probe.py
```
*(Or `uv run python velospark_probe.py` inside `probe/` if you already ran `uv sync`.)*

`Probe` detects `VeloSpark`, validates its static Public MAC, GATT services (`0x1818`, `0x180F`, `0x180A`), characteristics (`0x2A63`, `0x2A5D`, `0x2A65`), and 5 live `0x2A63` packets, and **disconnects automatically**.

To monitor live `0x2A63` telemetry for an extended window (`1..300` seconds) instead of stopping after 5 packets:
```bash
uv run --isolated --no-project --with "bleak>=0.22.0,<4.0.0" velospark_probe.py -d 180
```
*(Or `uv run python velospark_probe.py --duration 180` inside `probe/`. Note that `Probe` holds 1 BLE client slot until the duration completes or you press `Ctrl+C`.)*

<details>
<summary><strong>Example: Healthy Output</strong></summary>

```text
VeloSpark Probe: scanning for VeloSpark / VeloSparkS (0x1818)...
Target selected: VeloSpark [Bridge (End-to-End)]
[PASS] Address Type:   AA:BB:CC:DD:EE:FF (Public MAC)
Connecting to VeloSpark...
[PASS] Connected to VeloSpark (slot will auto-release)
[PASS] Service 0x1818: Cycling Power Service present
[PASS] Service 0x180F Battery Service present
[PASS] Char 0x2A19:    100% (Battery Level)
[PASS] Service 0x180A Device Information present
[PASS] Char 0x2A29:    VeloSpark (Manufacturer)
[PASS] Char 0x2A24:    VeloSpark Bridge (Model)
[PASS] Char 0x2A63:    Cycling Power Measurement (notify)
[PASS] Char 0x2A5D:    0x05 (Left Crank)
[PASS] Char 0x2A65:    0x0000000C (Wheel Revolution Data, Crank Revolution Data)
Subscribing to 0x2A63 (waiting for 5 live packets)...
  [1/5] 10:22:31.123 (+0.000s) | Power:  150 W | Cadence:   0.0 RPM | Speed:  0.00 mph ( 0.00 km/h) | Dist: 0.000 mi (0.000 km)
  [2/5] 10:22:32.125 (+1.002s) | Power:  152 W | Cadence:  80.0 RPM | Speed: 18.20 mph (29.29 km/h) | Dist: 0.005 mi (0.008 km)
  [3/5] 10:22:33.124 (+0.999s) | Power:  150 W | Cadence:  80.0 RPM | Speed: 18.12 mph (29.16 km/h) | Dist: 0.010 mi (0.016 km)
  [4/5] 10:22:34.126 (+1.002s) | Power:  151 W | Cadence:  80.0 RPM | Speed: 18.16 mph (29.23 km/h) | Dist: 0.015 mi (0.024 km)
  [5/5] 10:22:35.125 (+0.999s) | Power:  150 W | Cadence:  80.0 RPM | Speed: 18.12 mph (29.16 km/h) | Dist: 0.020 mi (0.032 km)
[PASS] Telemetry Rate: 1.00 Hz (expected ~1.0 Hz)
[PASS] Disconnected cleanly from VeloSpark (BLE slot released)

VERDICT: PASS — VeloSpark healthy end-to-end (5/5 packets verified). Ready to pair watch/apps.
```

</details>

### Step 3: Run a Direct Console Isolation Check (Bridge Unplugged)
To verify `VeloSparkS` on the bike console directly:
1. Temporarily unplug **VeloSpark Bridge** from USB power so `VeloSparkS`'s single BLE client slot is free.
2. Run the exact same probe command above.
3. `Probe` connects to `VeloSparkS` over RPA, validates `0x1818` and 5 live packets, and **disconnects immediately** so the slot is ready when you plug `VeloSpark Bridge` back in.

---

## Diagnostic Scenarios & Troubleshooting

### Expected Diagnostic Outcomes

| Observed Broadcast | What `VeloSpark Probe` Does | Next Action |
| :--- | :--- | :--- |
| **`VeloSpark` + live `0x2A63` packets** | Validates Bridge Public MAC, `0x1818`/`0x180F`/`0x180A`, and 5 live packets, then disconnects. | Healthy end-to-end; ready to pair your watch and apps. |
| **`VeloSpark` with no upstream feed** | Flags missing live `0x2A63` updates from the bike console. | Unplug `VeloSpark Bridge` and re-run `Probe` to test `VeloSparkS` directly. |
| **Only `VeloSparkS` visible** | Connects over RPA, validates `0x1818` and 5 live packets, then disconnects. | Console service is healthy; verify `VeloSpark Bridge` USB power. |
| **Neither device found** | Prints a startup troubleshooting checklist. | Confirm console is awake, Bluetooth is ON, `VeloSparkService` is running (via `adb shell pidof` / `ACTION_STATUS` in [service/README.md](../service/README.md)), and Bridge has USB power. |

**Exit codes**: `0` = pass, `1` = fail (including invalid CLI flags or `-d`/`--duration` outside `1..300`), `130` = interrupted (`Ctrl+C`).

### Frequently Asked Questions

* **Why doesn't `VeloSparkS` appear when `VeloSpark Bridge` is plugged in?**  
  `VeloSparkS` accepts **1 active client connection**, which `VeloSpark Bridge` claims automatically whenever powered on. This is normal and expected—unplug the Bridge temporarily if you want `Probe` to test `VeloSparkS` directly.
* **Will running `VeloSpark Probe` steal a connection slot from my Garmin® watch?**  
  No. `Probe` uses 1 of `VeloSpark Bridge`'s 2 client slots only for the few seconds needed to validate 5 packets, then disconnects automatically.

---

## Legal, Trademarks & License

**VeloSpark** is an independent, community-developed open-source project provided **"AS IS"** without warranty under the **[GNU General Public License v3.0 (GPL-3.0)](../LICENSE)** and is not affiliated with or endorsed by any third-party hardware, software, or trademark holders mentioned in this documentation. See the root **[README.md](../README.md#legal)** for full trademark, warranty, assumption-of-risk, and licensing terms.
