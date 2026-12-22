# VeloSpark Bridge

**VeloSpark Bridge** is the ESP32-S3 BLE bridge firmware for **[VeloSpark](../README.md)**. Powered by any 5V USB source near the bike, it automatically connects to **`VeloSpark`** on the Peloton® Bike console over rotating RPA BLE, adds the companion GATT services watches expect, and re-advertises on a **static Public MAC address** with **2 simultaneous client slots**. No screen, companion app, or manual setup is needed.

Each ESP32-S3 compiles to one of two independent profiles (run either one on its own, or both together on separate boards):
* **CPS (`VeloSparkP`, `-Mode cps`, default)**: Cycling Power Service (`0x1818`, Power + Cadence).
* **CSC (`VeloSparkS`, `-Mode csc`)**: Cycling Speed & Cadence Service (`0x1816`, virtual wheel Speed + Distance + Cadence).

`bridge/` is generic **ESP32-S3** firmware built with **Arduino-ESP32 3.x** (`esp32:esp32:esp32s3`) and **NimBLE-Arduino 2.x**, with no board-specific dependencies. It runs the same on an M5Stack® M5StickS3, M5Stack® AtomS3 Lite, or a generic ESP32-S3 board.

---

## Role in the VeloSpark Ecosystem

Streaming cycling metrics directly from an Android 11 bike console to a Garmin® sports watch hits two OS/hardware constraints: Android 11 enforces a rotating **Resolvable Private Address (RPA)** for sideloaded apps, and sports watches silently ignore RPA advertisements during sensor pairing. **VeloSpark Bridge** solves both cleanly in hardware:

* **Upstream (`VeloSpark` → `VeloSpark Bridge`)**: Automatically scans for `VeloSpark` (`0x1818`), claims one of its 2 BLE client slots, and subscribes to `1.0 Hz` `0x2A63` notifications.
* **Downstream (`VeloSpark Bridge` → Watch & Apps)**: Packages the live stream with Battery (`0x180F`) and Device Information (`0x180A`) services and broadcasts **`VeloSparkP`** (`0x1818` CPS) or **`VeloSparkS`** (`0x1816` CSC) on a **static Public MAC** to up to **2 simultaneous clients** (e.g., a Garmin® watch + a cycling app like Zwift®).

For the full ecosystem architecture, hardware baseline, and end-to-end setup, see the root **[README.md](../README.md)**.

### Data & Control Flow

```mermaid
flowchart LR
    Svc["VeloSpark Service (VeloSpark - Rotating RPA)"] -->|"1. Subscribes 0x1818 (Slot 1)"| BridgeP["VeloSparkP (CPS 0x1818 - Static Public MAC)"]
    Svc -->|"1. Subscribes 0x1818 (Slot 2)"| BridgeS["VeloSparkS (CSC 0x1816 - Static Public MAC)"]
    BridgeP -->|"2. Public MAC + 0x1818/0x180F/0x180A"| Watch["Sports Watch (e.g. Garmin Epix Pro Gen 2)"]
    BridgeS -->|"2. Public MAC + 0x1816/0x180F/0x180A"| Watch
    BridgeP -->|"2. Public MAC + 0x1818 (Slot 2)"| App["Cycling App (e.g. Zwift)"]
    BridgeP -.->|"Verify End-to-End (Auto-Disconnect)"| Probe["VeloSpark Probe (Python Diagnostics)"]
    BridgeS -.->|"Verify End-to-End (Auto-Disconnect)"| Probe
```

---

## Bridge Architecture & Design

**VeloSpark Bridge** is a single-purpose, zero-configuration firmware appliance designed to start immediately on USB power and run unattended:

| Responsibility | Behavior |
| :--- | :--- |
| **Upstream Discovery (`VeloSpark`)** | Scans for `VeloSpark` advertising Cycling Power Service (`0x1818`) and connects automatically. |
| **Upstream Subscription** | Enables `0x2A63` notifications via CCCD (`0x2902`) and forwards each `1.0 Hz` payload downstream (`0x2A63` on `VeloSparkP`, or `0x2A5B` on `VeloSparkS`). |
| **Watch-Compatible GATT Server** | Hosts `0x1818` (CPS) or `0x1816` (CSC), `0x180F` (Battery Service), and `0x180A` (Device Information) on a **static Public MAC**. |
| **Dual-Client Broadcaster** | Serves up to **2 concurrent BLE centrals** simultaneously so a sports watch and a training app can ride together; stops advertising immediately when both slots are occupied. |
| **Self-Healing Link Recovery** | Automatically re-scans with exponential backoff (`1 s`–`15 s`), resets stale `0x2A63` feeds (`10 s`), recreates the BLE client every 5 consecutive failures, self-recovers wedged BLE scan/advertising states when idle, and guards dual-core idle + main loop tasks with `esp_task_wdt` (`45 s`). |

### Core Design Principles
* **Turn On & Ride (Zero Configuration)**: No Wi-Fi credentials, config files, IP addresses, or pairing buttons; just plug into 5V USB power and ride.
* **Dual-Client Simultaneous Broadcast**: Keeps 2 BLE peripheral slots open so your watch records native Firstbeat/training metrics while a third-party app receives live telemetry at the same time.
* **Built-In Resilience**: Starts immediately on USB power, isolates all NimBLE GAP/GATT lifecycle and serial logging to the main loop (keeping `nimble_host` callbacks heap-free and non-blocking), and recovers automatically from upstream (`VeloSpark`) or downstream (watch/app) disconnects and `millis()` 49.7-day rollovers.
* **Minimal Serial Logging (No Loop Spam)**: Logs only boot, upstream (`VeloSpark`) / downstream (watch/app) connection transitions, and errors (`INFO` / `WARN` / `ERROR`) over non-blocking USB CDC (`1 ms` TX timeout across both HWCDC and TinyUSB CDC modes so unconnected 5V wall chargers never stall), with zero per-second `0x2A63` / `0x2A5B` packet dumps or flash/NVS log writes in the forwarding loop.

### Intentional Design Decisions
* **Synchronous Upstream Connect & Discovery (`connectAndSubscribe`)**: Uses blocking `connect()` (`3 s` timeout) and synchronous GATT discovery with inter-step `esp_task_wdt_reset()` and `ensureAdvertising()` calls on `loopTask` instead of `asyncConnect = true`, avoiding NimBLE-Arduino 2.x async and multi-task callback races (`45 s` WDT > `30 s` ATT timeout). Upstream link parameters (`30–60 ms` interval, slave latency `0`, `6000 ms` supervision timeout) keep every connection event active and prevent Android 11 / dual-role `0x208` (`520`) supervision timeouts. *(A non-blocking state machine or mutex-guarded task would only be needed if sub-second downstream advertising recovery during an upstream stall were required.)*
* **No Synthetic `0 W` Notifications on Upstream Drop**: On link loss or stale feed (`10 s`), `clearInstantaneousPower()` resets the GATT `READ` value to `0 W` without sending `notify()`, preventing synthetic wheel/crank deltas from skewing watch zero-averaging; subscribed watches/apps handle dropout via their native sensor timeout.
* **Scan-Response Advertising (`enableScanResponse(true)`)**: Splits advertising payloads so `"VeloSparkP"` / `"VeloSparkS"` and `0x1818` / `0x1816` fit cleanly within legacy 31-byte BLE PDUs (target sports watches, cycling apps, and `VeloSpark Probe` all use active scanning).
* **Pinned Toolchain Versions in `sketch.yaml`**: Pins both `esp32:esp32` and `NimBLE-Arduino` in [sketch.yaml](sketch.yaml) so future `arduino-cli` builds remain reproducible and insulated from breaking `4.x` core releases.

---

## Tested Baseline

We've personally tested **VeloSpark Bridge** on both an **M5Stack® M5StickS3** and an **M5Stack® AtomS3 Lite** (ESP32-S3, BLE 5.0 LE) paired with a **Garmin® Epix™ Pro (Gen 2)** (Firmware `28.08`); generic ESP32-S3 boards and other standard `0x1818` / `0x1816` receivers should work as well. See the root **[README.md](../README.md#tested-baseline)** for the full hardware and firmware matrix.

| Layer | Target / Tested Baseline | Notes |
| :--- | :--- | :--- |
| **BLE Bridge Hardware** | M5Stack® M5StickS3 & M5Stack® AtomS3 Lite (ESP32-S3, BLE 5.0 LE) | Both tested and confirmed; also compatible with generic ESP32-S3 boards. |
| **Power Source** | Standard 5V USB power | Starts automatically on power-up. |
| **Toolchain (`sketch.yaml`)** | Pinned in [sketch.yaml](sketch.yaml) | `esp32:esp32` + `NimBLE-Arduino` for reproducible `arduino-cli` builds. |

---

## BLE & GATT Specification

### GATT Profiles (`VeloSparkP` CPS & `VeloSparkS` CSC)

| Property | `VeloSparkP` (`cps`) | `VeloSparkS` (`csc`) |
| :--- | :--- | :--- |
| **Advertised Name** | `VeloSparkP` (10 chars) | `VeloSparkS` (10 chars) |
| **MAC Address Type** | **Static Public MAC** | **Static Public MAC** |
| **Max Concurrent Clients** | **2** (Watch + App) | **2** (Watch + App) |
| **Primary Cycling Service** | `0x1818` CPS (`0x2A63` Notify/Read, `0x2A65 = 0x0000000C`, `0x2A5D = 0x05`) | `0x1816` CSC (`0x2A5B` Notify/Read, `0x2A5C = 0x0003`, `0x2A5D = 0x05`, `0x2A55` SC Control Point) |
| **Battery Service (`0x180F`)** | **Yes** (`0x2A19` = `100%`) | **Yes** (`0x2A19` = `100%`) |
| **Device Info (`0x180A`)** | `0x2A29` (`VeloSpark`), `0x2A24` (`VeloSpark Bridge CPS`), `0x2A25` (Public MAC), `0x2A26` (`0.4.0`) | `0x2A29` (`VeloSpark`), `0x2A24` (`VeloSpark Bridge CSC`), `0x2A25` (Public MAC), `0x2A26` (`0.4.0`) |
| **Notification Rate** | `1.0 Hz` (14-byte LE `0x2A63`, `Flags = 0x0030`) | `1.0 Hz` (11-byte LE `0x2A5B`, `Flags = 0x03`) |

For the byte-by-byte `0x2A63` and `0x2A5B` payload specifications, see the root **[README.md](../README.md#14-byte-0x2a63-cycling-power-measurement-payload-little-endian)**.

---

## Project Layout

```text
bridge/
├── README.md                      # Bridge architecture, GATT specification & operational guide
├── bridge.ino                     # Entry point, hardware watchdog (esp_task_wdt) & main loop
├── build.ps1                      # Automated Windows PowerShell compile & NimBLE-Arduino patch helper
├── build.sh                       # Automated Linux/macOS compile & NimBLE-Arduino patch helper
├── ble_specs.h                    # BLE UUIDs, CPS/CSC contracts & recovery/backoff constants
├── bridge_server.h / .cpp         # Downstream 2-slot GATT server (0x1818 or 0x1816, 0x180F, 0x180A)
├── upstream_client.h / .cpp       # Self-healing VeloSpark GATT client & stale-feed recovery
└── sketch.yaml                    # Arduino CLI profile (esp32:esp32:esp32s3 + NimBLE-Arduino)
```

---

## Setup, Flashing & Verification Guide

### Step 1: Flash the Firmware

#### Option A: Pre-Built Firmware (Recommended, No Build Tools)
1. **Browser Web Flasher (ESP Web Tools)**:
   * Open the **[VeloSpark Bridge Web Flasher](https://happyshoemedia.github.io/velospark/)** in **Google Chrome** or **Microsoft Edge** on Windows 11, macOS, or Linux.
   * Plug your **M5StickS3 / AtomS3 Lite / ESP32-S3** into your computer with a USB-C data cable, click **Connect** under **CPS Bridge (`VeloSparkP`)** and/or **CSC Bridge (`VeloSparkS`)**, select the serial device when prompted, and click **Install**. *(If using both profiles, flash each onto its own ESP32-S3 one at a time.)*
2. **CLI (`esptool`)**:
   * Download `velospark-bridge-cps-<tag>-esp32s3-merged.bin` (`VeloSparkP`) and/or `velospark-bridge-csc-<tag>-esp32s3-merged.bin` (`VeloSparkS`) from **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)** and flash at offset `0x0`:
     ```bash
     esptool --chip esp32s3 write_flash 0x0 velospark-bridge-cps-<tag>-esp32s3-merged.bin
     ```
*(Note: On an M5StickS3, after flashing, **double-click** the side power button to power off, wait 2 seconds, then **single-click** to power on and boot the firmware. Generic ESP32-S3 boards reset automatically or via `RST`/`EN`. See the Download Mode and `115200` baud serial monitor notes in **Option B** below if your board needs manual bootloader entry or you want to inspect logs.)*

#### Option B: Build & Flash from Source (Developers)

##### 1. Install Arduino CLI & Dependencies (One-Time)
* **Windows (PowerShell)**:
  ```powershell
  winget install ArduinoSA.CLI
  # Open a new PowerShell window, then:
  arduino-cli.exe config init
  arduino-cli.exe core update-index
  arduino-cli.exe core install esp32:esp32@3.3.12
  ```
* **macOS / Linux**:
  ```bash
  curl -fsSL https://raw.githubusercontent.com/arduino/arduino-cli/master/install.sh | BINDIR=~/.local/bin sh
  arduino-cli config init
  arduino-cli core update-index
  arduino-cli core install esp32:esp32@3.3.12
  ```
*(Note: Ensure `~/.local/bin` is on your `PATH` on Linux. [sketch.yaml](sketch.yaml) pins the exact `esp32:esp32`, `NimBLE-Arduino`, and `CDCOnBoot=cdc` configuration for `--profile esp32s3`, which `arduino-cli compile` downloads and resolves automatically.)*

##### 2. Compile, Flash & Verify on USB-C
1. **Plug in & identify the serial port**:
   * Connect the M5StickS3 via USB-C *(factory units boot to `UIFlow v2.4.8 MODE CLOUD`; ignore this screen, as flashing replaces it)*.
   * On **Windows PowerShell**, if `arduino-cli.exe board list` shows multiple `Unknown` COM ports, look for Espressif's **`VID_303A`** in `InstanceId` (e.g., `COM4` on UIFlow, or `COM5` in Download Mode / running firmware):
     ```powershell
     Get-PnpDevice -Class Ports -Status OK | Select-Object FriendlyName, InstanceId
     ```
   * On **Linux**, use `/dev/ttyACM0` (on **macOS**, use `/dev/cu.usbmodem*`).
2. **Compile, patch `NimBLE-Arduino`, and flash (One-Time)** from the `bridge/` folder:
   > [!IMPORTANT]
   > **Required ESP32-S3 `NimBLE-Arduino` `2.5.2` Fix (Automated by `build.ps1` / `build.sh`)**  
   > ESP32-S3's BLE controller supports 6 activities (`CONFIG_BT_CTRL_BLE_MAX_ACT = 6`, handles `0`–`5`), while `sdkconfig.h` defaults `CONFIG_BT_NIMBLE_MAX_CONNECTIONS` to `3`. `NimBLE-Arduino` `2.5.2` (`ble_gap.c`) allocates `slave_conn[BLE_MAX_CONNECTIONS + 1]` (4 slots: `0`–`3`) without bounds-checking, so when a client reconnects on handle `4`, `slave_conn[4] = 1` corrupts `ble_gap_update_entries` and causes a `Core 0 LoadProhibited (0x00000015)` panic. *(If unpatched, `bridge.ino` fails compilation with a `#error` guard.)*  
   > `build.ps1` and `build.sh` automatically run an initial compile to fetch `NimBLE-Arduino` `2.5.2`, raise `CONFIG_BT_NIMBLE_MAX_CONNECTIONS` to `8` in `nimconfig.h` (9 slots: `0`–`8`), re-compile, and upload:
   * **Windows (PowerShell)**:
     ```powershell
     cd bridge
     .\build.ps1 -Mode cps -p COM5   # VeloSparkP (CPS 0x1818, default)
     .\build.ps1 -Mode csc -p COM6   # VeloSparkS (CSC 0x1816, optional second bridge)
     ```
   * **macOS / Linux (`bash` / `zsh`)** *(replace the port with `/dev/cu.usbmodem*` on macOS or `/dev/ttyACM0` on Linux)*:
     ```bash
     cd bridge
     ./build.sh --mode cps -p /dev/ttyACM0   # VeloSparkP (CPS 0x1818, default)
     ./build.sh --mode csc -p /dev/ttyACM1   # VeloSparkS (CSC 0x1816, optional second bridge)
     ```
   * **If `upload` fails (`Write timeout` / `Failed to connect`)**, enter **Download Mode** manually: unplug USB-C, hold the side power/reset button while plugging USB-C back in for ~2 seconds, release, re-check `Get-PnpDevice` for `VID_303A` in case the COM number shifted, and re-run `upload`.
3. **Exit Download Mode & monitor logs**:
   * **M5StickS3**: **Double-click** the side power button (power off), wait 2 seconds, then **single-click** (power on) to boot the firmware *(unplugging USB-C alone won't reset an M5StickS3 because of its internal battery; the screen stays off by design)*. **Generic ESP32-S3 boards**: press `RST`/`EN` or unplug and re-plug USB-C.
   * Re-check `Get-PnpDevice` for `VID_303A` if the COM port shifted, then monitor at `115200` baud with `dtr=off rts=off` *(on macOS/Linux, use `arduino-cli monitor -p <port> -c baudrate=115200 -c dtr=off -c rts=off` with `/dev/cu.usbmodem*` or `/dev/ttyACM0`)*:
     ```powershell
     arduino-cli.exe monitor -p COM5 -c baudrate=115200 -c dtr=off -c rts=off
     ```
   * Confirm the boot logs show `[INFO] Downstream GATT server started: name=VeloSparkP ...` (or `name=VeloSparkS ...` for CSC) and `[INFO] Subscribed to VeloSpark 0x2A63 notifications` when the console is awake.

### Step 2: Power On Near the Bike
Plug the ESP32-S3(s) into any standard **5V USB power source** near the bike. With no configuration required, each bridge automatically scans for `VeloSpark` (`0x1818`), subscribes to live telemetry, and begins advertising `VeloSparkP` (`0x1818`) or `VeloSparkS` (`0x1816`) on a static Public MAC. *(The bridge runs completely headless with no LED or screen indicators yet; see the planned hardware indicators in **[README.md](../README.md#roadmap)**, and use `VeloSpark Probe` in Step 3 or a `115200` baud USB Serial monitor to inspect live status.)*

### Step 3: Verify with `VeloSpark Probe` (Optional)
With both the console (`VeloSpark`) and `VeloSpark Bridge`(s) powered on, run **[VeloSpark Probe](../probe/velospark_probe.py)** from your computer with zero arguments (see [probe/README.md](../probe/README.md) for `uv` setup):
```bash
# Windows 11 (PowerShell), macOS, or Linux (from the repository root):
uv run --project probe python probe/velospark_probe.py
```
*(Or, if you downloaded `velospark_probe.py` standalone from **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)**, run `uv run --isolated --no-project --with "bleak>=0.22.0,<4.0.0" velospark_probe.py`.)*
`Probe` connects using **1 of each Bridge's 2 client slots** (leaving the `VeloSpark` → `Bridge` link undisturbed), verifies the static Public MAC, GATT services, and 5 live packets, and **disconnects automatically**. *(To target a specific node directly, pass `-t cps`, `-t csc`, or `-t console`.)*

### Step 4: Pair Your Watch & Cycling Apps
1. **On your Garmin® watch** *(pair whichever bridge(s) you flashed)*:
   * **If using CPS (`VeloSparkP`)**: Open **Settings** → **Sensors & Accessories** → **Add New** → **Power** (or **Search All**) and select **`VeloSparkP`** for Power & Cadence.
   * **If using CSC (`VeloSparkS`)**: Open **Settings** → **Sensors & Accessories** → **Add New** → **Speed / Cadence** (or **Search All**), select **`VeloSparkS`**, and set its **Wheel Size** on the watch to **`2096 mm`** (700×23C) so Speed and Distance match VeloSpark's virtual wheel math. *(When both are paired, the watch reads Power from `VeloSparkP` and Speed/Distance/Cadence from `VeloSparkS`.)*
2. **On a secondary app (Optional, e.g. Zwift®)**:
   * Search for Power / Cadence over Bluetooth and select **`VeloSparkP`** *(rather than `VeloSpark` so the bridges keep the console's 2 slots)*. Both your watch and the app receive live metrics simultaneously.
3. **Quick pre-ride sanity check**: Because `VeloSparkP` and `VeloSparkS` advertise even while waiting for `VeloSpark`, pedal briefly to confirm non-zero Watts/RPM on your watch before starting a workout.

---

## Management & Troubleshooting

### Updating `VeloSpark Bridge`

Plug the ESP32-S3 back into your computer via USB-C and re-flash using the **[VeloSpark Bridge Web Flasher](https://happyshoemedia.github.io/velospark/)**, `esptool` with the new `velospark-bridge-cps-<tag>-esp32s3-merged.bin` / `velospark-bridge-csc-<tag>-esp32s3-merged.bin`, or `.\build.ps1` / `./build.sh` if building from source.

### Expected Bridge States

| State | What Is Happening | Action |
| :--- | :--- | :--- |
| **Connected to `VeloSpark` + Advertising `VeloSparkP` / `VeloSparkS`** | Normal operation; up to 2 downstream clients can subscribe per bridge. | Ready to pair watch and/or cycling app. |
| **Advertising `VeloSparkP` / `VeloSparkS` without live updates** | Upstream `VeloSpark` feed is missing or console is asleep. | Wake the console, confirm Bluetooth is ON, check `VeloSpark Service` via `adb` (`pidof` / `ACTION_STATUS` in [README.md](../README.md)), or run `velospark_probe.py -t console` (unplugging one bridge if both slots are occupied). |
| **Not visible on Watch / App** | Bridge has no USB power, or both of its 2 client slots are occupied. | Check 5V USB power and close any extra BLE scanner apps (e.g., *nRF Connect*) holding a slot. |

### Frequently Asked Questions

* **Can I run multiple VeloSpark bikes in the same room?**  
  Not currently. `VeloSpark Bridge` auto-connects to the first `VeloSpark` (`0x1818`) advertisement it sees, so VeloSpark assumes a single bike within BLE range.
* **Why doesn't `VeloSpark` appear in a BLE scan while both bridges are plugged in?**  
  `VeloSpark` on the tablet accepts **2 active client connections**, which `VeloSparkP` and `VeloSparkS` claim automatically whenever powered on. This is normal and expected. Temporarily unplug one bridge from USB power if you need to scan or test `VeloSpark` directly (`-t console`).
* **Why can't a third Bluetooth device connect to `VeloSparkP` or `VeloSparkS`?**  
  Each `VeloSpark Bridge` provides **2 concurrent client slots** (for example, your Garmin® watch + Zwift®). Disconnect an unused app or phone scanner if both slots are already occupied.
* **What happens if a bridge reports no upstream feed in `VeloSpark Probe`?**  
  Unplug one bridge from USB power if both console slots are occupied and run `velospark_probe.py -t console` to verify whether `VeloSpark` on the console is awake and advertising `0x1818` (and check `VeloSpark Service` with `adb shell pidof com.happyshoemedia.velospark` / `ACTION_STATUS` as shown in [README.md](../README.md)).

---

## Legal, Trademarks & License

**VeloSpark** is an independent, community-developed open-source project provided **"AS IS"** without warranty under the **[GNU General Public License v3.0 (GPL-3.0)](../LICENSE)** and is not affiliated with or endorsed by any third-party hardware, software, or trademark holders mentioned in this documentation. See the root **[README.md](../README.md#legal)** for full trademark, warranty, assumption-of-risk, and licensing terms.
