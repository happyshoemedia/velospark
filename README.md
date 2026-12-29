# VeloSpark

**VeloSpark** is a weekend open-source project we built to stream live indoor cycling metrics (Power, Cadence, Speed, and Distance) from a compatible Peloton® Bike console to Garmin® sports watches and cycling apps over standard Bluetooth Low Energy (Cycling Power `0x1818` and/or Cycling Speed & Cadence `0x1816`), with no companion app, cloud subscription, or daily IP setup.

Because Android 11 prevents sideloaded apps from advertising a static Public MAC (which Garmin® watches require), VeloSpark pairs a background service on the bike with an inexpensive, USB-powered **ESP32-S3** bridge device (an off-the-shelf board, no soldering required). Once set up, both run headless in the background and recover on their own across reboots, sleep cycles, and BLE disconnects.

### `AffernetService 3.6.2+` Compatibility Update (December 2026)

Peloton® updated `com.onepeloton.affernetservice` to `3.6.2` (`versionCode 3006002`) with a `ClientAuthorizer` signing-certificate check that blocks third-party Binder IPC callers:

* **Original Bike (`PLTN-RB1VO` / `PLTN-RB1VQ`) on `AffernetService <= 3.4.1`**: Unchanged — uses `IV1Interface` (`V1_CALLBACK`) and works alongside the stock Peloton® app.
* **Original Bike (`PLTN-RB1VO` / `PLTN-RB1VQ`) on `AffernetService 3.6.2+`**: `VeloSpark Service` automatically falls back to **`V1_SENSORDATA`** (`com.peloton.service.SensorData` Messenger polling with a passive `AffernetService` binding), verified live on `PLTN-RB1VO` with `AffernetService 3.6.2`. Because only one reader can own the bike's serial port (`/dev/ttyO0`) at a time, you cannot run stock Peloton® rides simultaneously in `V1_SENSORDATA` mode — keep the console on the home screen (or another app) while your watch/app receives live Power, Cadence, Speed, and Distance. If you ever want to take a stock Peloton® ride on `3.6.2+`, stop `VeloSpark Service` first via `ACTION_STOP` (see [Useful ADB Commands](#useful-adb-commands-velospark-service)) and restart it with `ACTION_START` afterward.
* **Bike+ (`PLTN-TTR01` / `titan`)**: Unchanged on `AffernetService <= 3.4.1` (`IBikeInterface`, untested on hardware), but **broken on `AffernetService 3.6.2+`** because Bike+ does not have `com.peloton.service.SensorData` (its controller is USB-C `317e:a005`).
* **Optional Blackout Ride Display**: If you lost *Just Ride* on `3.6.2+` (or just want a clean metrics screen on any supported protocol, with or without bridges), see [Optional Blackout Ride Display](#optional-blackout-ride-display).

---

## What You Need

* **Your Peloton® Bike connected to Wi-Fi** *(**Peloton Bike `PLTN-RB1VO` Gen 2 console / `IV1Interface`** is the hardware-verified baseline; experimental **Peloton Bike+ `PLTN-TTR01` / `titan` / `IBikeInterface`** support is implemented from community findings and **untested on Bike+ hardware**; see [Tested Hardware & Software Baseline](#tested-baseline))*.
* **One or two inexpensive ESP32-S3 boards** (typically ~$5–$15 each off-the-shelf, a fraction of the $100+ cost of dedicated commercial adapters, such as an M5Stack® M5StickS3 or M5Stack® AtomS3 Lite; no soldering required), a **USB-C data cable** for one-time flashing, and **5V USB power** near the bike:
  * **1 board**: Flash **CPS (`VeloSparkP`)** for Power + Cadence, or **CSC (`VeloSparkS`)** for Speed + Distance + Cadence.
  * **2 boards**: Flash one of each to get all four metrics on your watch.
  * *(Skip the ESP32-S3 boards if your watch or app already connects to rotating-RPA BLE Cycling Power directly, such as Zwift® on a phone or computer, and you don't need a static Public MAC or CSC.)*
* **A Windows 11, macOS, or Linux computer** for a one-time ~10-minute setup (no daily computer connection needed afterward).
* **A Garmin® watch** (or other standard BLE Cycling Power watch, bike computer, or app).

### Confirmed Working Combinations

| Bike Frame | Console & Firmware | BLE Bridge | Watch / Receiver | Verified Release | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Peloton® Bike (Gen 1)** | `PLTN-RB1VO` (Android 11, Build `RO.260930.C`, OS `11.40.3003`, FW `00_T12`, `AffernetService` `3.4.1` & `3.6.2` via `SensorData` `2.8.3618`) | **M5Stack® M5StickS3 / M5Stack® AtomS3 Lite** (ESP32-S3) | **Garmin® Epix™ Pro (Gen 2)** (FW `28.08`) | `v0.4.3` | Verified on `AffernetService` `3.4.1` (`V1_CALLBACK`) and `3.6.2` (`V1_SENSORDATA` fallback + blackout ride display). On the Epix Pro Gen 2, CPS (`VeloSparkP`) reads Power + Cadence only; CSC (`VeloSparkS`) reads Speed + Cadence (set Wheel Size to `2096 mm` on the watch for Distance); when both are paired, the watch reads Power from `VeloSparkP` and Speed/Distance/Cadence from `VeloSparkS`. |

While we built this for a Garmin® watch setup, `VeloSpark` implements standard Bluetooth SIG Cycling Power (`0x1818`), Cycling Speed & Cadence (`0x1816`), Battery (`0x180F`), and Device Information (`0x180A`) over static Public MACs. Any sports watch, bike computer, or cycling app that accepts standard BLE Cycling Power or Speed/Cadence sensors should work, and up to 2 clients can connect to each bridge at the same time.

---

## Setup Guide

Once you have your ESP32-S3 board in hand, initial setup is a one-time ~10-minute process using `adb` over Wi-Fi and a browser flasher; once installed, riding is completely hands-off with no daily IP or companion app setup.

### Quick Install (No Code / No Toolchain)
1. **Put `VeloSpark Service` on the Peloton**: Download `velospark-service-<tag>.apk` from **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)** and install it using **OpenPelo** (or `adb` over Wi-Fi, then reboot or start the service).
2. **Flash & Plug In the ESP32-S3 Bridge**: Open the **[VeloSpark Bridge Web Flasher](https://happyshoemedia.github.io/velospark/)** in Chrome or Edge *(Safari and Firefox don't support USB web flashing)*, plug in your ESP32-S3 via USB-C, click **Connect** to select the serial device, then click **Install**, and plug it into 5V USB power near the bike.
3. **Pair Your Watch & Ride**: Add **`VeloSparkP`** as a Power sensor and/or **`VeloSparkS`** as a Speed/Cadence sensor (`2096 mm` wheel size) on your watch.

Follow the steps below for details.

### Step 1: Download `VeloSpark Service`
1. Download **`velospark-service-<tag>.apk`** from the latest **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)** page and save it to your computer (for example, in your `Downloads` folder).

<details>
<summary><strong>Optional: Build from Source (Developers)</strong></summary>

From the repository root (requires JDK 17 and Android SDK 35; see [service/README.md](service/README.md) for architecture, unit tests, and release APK details):
```powershell
# Windows PowerShell:
.\service\gradlew.bat -p service assembleDebug
```
```bash
# macOS / Linux:
./service/gradlew -p service assembleDebug
```
When complete (`BUILD SUCCESSFUL`), the APK is generated at `service/app/build/outputs/apk/debug/app-debug.apk`.

</details>

### Step 2: Install on the Peloton Console

#### Option A: Already Using OpenPelo (or Another Sideloading Tool)
If you already sideload apps on your console with OpenPelo or a similar tool, install `velospark-service-<tag>.apk` using your existing workflow, then:
1. Make sure **Bluetooth** is turned **ON** in the console's **Device Settings → Connected devices**.
2. Reboot the console once (so `BootReceiver` starts `VeloSpark Service` automatically) or start `com.happyshoemedia.velospark/.service.VeloSparkService` from your tool/shell.
3. Exempt **VeloSpark Service** (`com.happyshoemedia.velospark`) from Android battery optimization / Doze so it stays active when the screen sleeps.
4. *(Optional)* Grant **Display over other apps** (`SYSTEM_ALERT_WINDOW`) if you want the [Optional Blackout Ride Display](#optional-blackout-ride-display); leave it denied to keep `VeloSpark Service` 100% headless.

Once installed, jump straight to **[Step 3: Flash & Power On `VeloSpark Bridge`](#step-3-flash--power-on-velospark-bridge-velosparkp--velosparks)**.

#### Option B: First-Time Sideloading (`adb` Over Wi-Fi)
1. **Install `adb` on Your Computer (One-Time)**:
   * **Windows 11 (PowerShell)** *(Recommended for Riders)*:
     ```powershell
     winget install Google.PlatformTools
     ```
     *(Restart PowerShell after installing so `adb` is on your `PATH`.)*
   * **macOS / Linux**:
     ```bash
     # macOS (Homebrew): brew install --cask android-platform-tools
     # Ubuntu / Debian:
     sudo apt update && sudo apt install -y adb
     ```
   Confirm `adb` is version `1.0.41` (Platform Tools `30.0.0`) or newer so wireless pairing is supported:
   ```bash
   adb --version
   ```

2. **Enable Bluetooth & Wireless Debugging on the Bike Console (One-Time)**:
   Perform these steps directly on the bike touchscreen (no USB cables required):
   * **Enable Bluetooth**: Tap the top-right settings icon → **Device Settings** → **Connected devices** → **Bluetooth** → toggle **ON**.
   * **Unlock Developer Options**: Go to **Device Settings** → **About Tablet** → scroll to **Build Number** and tap it **7 times** rapidly until *"You are now a developer!"* appears.
   * **Turn On Wireless Debugging**: Go back → **System** → **Developer Options** → scroll down and toggle **Wireless Debugging** **ON** (tap **Allow** when prompted). Leave *USB Debugging* OFF.

3. **Pair & Connect Your Computer Over Wi-Fi**:
   Android 11 uses a temporary pairing port once, then a separate connection port.
   * **Get Pairing Details**: In **Developer Options**, tap the words **Wireless Debugging** → tap **Pair device with pairing code**. Note the temporary **IP & Port** (e.g., `192.168.1.50:36857`) and the **6-digit Wi-Fi pairing code**.
   * **Pair (One-Time)**:
     ```bash
     adb pair <console-ip>:<pairing-port> <6-digit-code>
     ```
     *(Expected output: `Successfully paired to <console-ip>:<pairing-port>`)*
   * **Connect**: Close the pairing popup on the console and note the main **IP address & Port** shown under **Wireless Debugging** (e.g., `192.168.1.50:45599`). Run:
     ```bash
     adb connect <console-ip>:<connect-port>
     ```
   * **Verify Connection**:
     ```bash
     adb devices -l
     ```
     *(You should see `model:PLTN_RB1VO` attached).*

4. **Install, Start & Verify `VeloSpark Service` (`VeloSpark`)**:
   * **Install the APK** (run from the folder where you saved it, e.g. `cd ~/Downloads`, and replace `<tag>` with the release tag like `v0.1.0`, or use `service/app/build/outputs/apk/debug/app-debug.apk` if you built from source; `-g` grants permissions automatically):
     ```bash
     adb install -r -g velospark-service-<tag>.apk
     ```
     *(Note: if switching between a release APK and a locally built debug APK, run `adb uninstall com.happyshoemedia.velospark` first so the signing key change doesn't fail `-r`.)*
   * **Start the Background Service**:
     ```bash
     adb shell am start-foreground-service -a com.happyshoemedia.velospark.action.START -n com.happyshoemedia.velospark/.service.VeloSparkService
     ```
   * **Exempt from Android Doze (Recommended for Set-and-Forget)**:
     ```bash
     adb shell dumpsys deviceidle whitelist +com.happyshoemedia.velospark
     ```
   * **Optional — Enable Full-Screen Blackout Ride Display**:
     ```bash
     adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW allow
     ```
     *(Skip this step if you want `VeloSpark Service` to stay 100% headless.)*
   * **Verify Service Health (Recommended)**:
     ```bash
     adb shell pidof com.happyshoemedia.velospark
     adb logcat -d -s VELOSPARK:W
     ```
     Confirm `pidof` prints a process ID and `logcat` shows no warnings or errors. *(Note: the release APK `velospark-service-<tag>.apk` suppresses background `INFO` lifecycle logs and only logs `WARN+` by default; on-demand `ACTION_STATUS` dumps still log at `INFO` level, or install `velospark-service-<tag>-debug.apk` from GitHub Releases if you also want `VELOSPARK:I` lifecycle/connection logs.)*

   From now on, `VeloSpark Service` will run silently in the background and restart automatically whenever the console reboots or updates, while staying active across sleep cycles. *(Recommended: once verified, toggle **Wireless Debugging** back **OFF** in **Developer Options** to close the network `adb` port; you can re-enable it later if you ever need `adb` logs or updates.)*

### Step 3: Flash & Power On `VeloSpark Bridge` (`VeloSparkP` / `VeloSparkS`)
1. **Flash from Your Browser (Recommended, No Tools Required)**:
   * Open the **[VeloSpark Bridge Web Flasher](https://happyshoemedia.github.io/velospark/)** (GitHub Pages) in **Google Chrome** or **Microsoft Edge** on Windows 11, macOS, or Linux.
   * Plug your **M5StickS3 / AtomS3 Lite / ESP32-S3** into your computer with a USB-C data cable, click **Connect** under **CPS Bridge (`VeloSparkP`)** and/or **CSC Bridge (`VeloSparkS`)**, select the serial device when prompted, and click **Install**. *(You can run either profile by itself or both together; if using both, flash each onto its own ESP32-S3 one at a time.)*
   * *(Alternatively, download `velospark-bridge-cps-<tag>-esp32s3-merged.bin` or `velospark-bridge-csc-<tag>-esp32s3-merged.bin` from **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)** and flash with `esptool --chip esp32s3 write_flash 0x0 velospark-bridge-cps-<tag>-esp32s3-merged.bin`, or see [bridge/README.md](bridge/README.md) to build from source in `cps` (`VeloSparkP`) or `csc` (`VeloSparkS`) mode.)*
   * **M5StickS3 Post-Flash Reboot**: After flashing an **M5StickS3**, **double-click** the side power button to power off (unplugging USB-C alone will not reset it due to its internal battery), wait 2 seconds, then **single-click** to power on and boot the firmware. *(Generic ESP32-S3 boards reset automatically or via `RST`/`EN`.)*
2. **Power On Near the Bike**: Plug the flashed ESP32-S3(s) into any standard 5V USB power source near the bike. *(The bridge runs completely headless with no LED or screen indicators yet; use [VeloSpark Probe](#optional-diagnostics-velospark-probe), or a `115200` baud USB Serial monitor, if you ever want to inspect live status.)*
3. **No configuration needed**: Each bridge automatically scans for `VeloSpark` (`0x1818`), subscribes to live telemetry, and begins advertising `VeloSparkP` (`0x1818` CPS) or `VeloSparkS` (`0x1816` CSC) on a static Public MAC with 2 open client slots.

### Step 4: Pair Your Watch & Cycling Apps
1. **On your Garmin® watch** *(pair whichever bridge(s) you flashed)*:
   * **If using CPS (`VeloSparkP`)**: Open **Settings** → **Sensors & Accessories** → **Add New** → **Power** (or **Search All**) and select **`VeloSparkP`** for Power & Cadence.
   * **If using CSC (`VeloSparkS`)**: Open **Settings** → **Sensors & Accessories** → **Add New** → **Speed / Cadence** (or **Search All**), select **`VeloSparkS`**, and set its **Wheel Size** on the watch to **`2096 mm`** (700×23C) so Speed and Distance match VeloSpark's virtual wheel math. *(When both are paired, the watch reads Power from `VeloSparkP` and Speed/Distance/Cadence from `VeloSparkS`.)*
2. **On a secondary app (Optional, e.g. Zwift®)**:
   * Open the pairing screen, search for Power / Cadence over Bluetooth, and select **`VeloSparkP`** *(rather than `VeloSpark` so the bridges keep the console's 2 slots)*. Both your watch and the app receive live metrics simultaneously.
3. **Quick pre-ride sanity check**: Because `VeloSparkP` and `VeloSparkS` advertise even while waiting for the console's `VeloSpark` feed, pedal briefly to confirm non-zero Watts/RPM on your watch before starting a workout.

### Optional Blackout Ride Display

By default, `VeloSpark Service` runs 100% headless with no UI. If you want clean on-screen ride metrics without Peloton® promo clutter (especially useful on `AffernetService 3.6.2+` where *Just Ride* cannot run concurrently, and works standalone even without an ESP32-S3 bridge or watch), grant `SYSTEM_ALERT_WINDOW`:

```bash
adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW allow
```

Once enabled, the pure-black overlay wakes the screen and appears automatically once you start pedaling (after 2 consecutive active ticks to ignore stray idle sensor spikes), keeps the screen awake while riding, and hides automatically after 30 seconds at `0 RPM` (auto-resetting session totals after 5 minutes idle). It shows elapsed Time (auto-paused at `0 RPM`), Cadence, Power, Resistance (`%` on `V1_SENSORDATA`; `--` on `V1_CALLBACK` and `V2_POLLING`), Speed, Distance, and Total Output (`kJ`), with three top-right controls:
* **`LAYOUT`**: Toggles between the default 2-row hero view and a 6-across bottom bar.
* **`RESET`**: Clears current ride totals and averages.
* **`HIDE`**: Collapses the full-screen view into a compact top-right live pill (`TIME | RPM | W | %`); tap the pill to expand it again.

To disable it and return to 100% headless mode at any time:
```bash
adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW deny
```

---

## Management & Troubleshooting

### Optional Diagnostics (`VeloSpark Probe`)
If anything isn't connecting, download **`velospark_probe.py`** from **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)** (or use `probe/velospark_probe.py` from a repo checkout) and run it from that folder (e.g., `cd ~/Downloads`) with **zero arguments** by default (or pass `-t cps|csc|console -d <seconds>` for longer diagnostic windows when your computer is in another room) using [`uv`](https://docs.astral.sh/uv/) (install with `winget install astral-sh.uv` on Windows 11, `brew install uv` on macOS, or `curl -LsSf https://astral.sh/uv/install.sh | sh` on Linux; see [probe/README.md](probe/README.md)):
```bash
# Windows 11 (PowerShell), macOS, or Linux (zero-install via uv):
uv run --isolated --no-project --with "bleak>=0.22.0,<4.0.0" velospark_probe.py
```
*(From a full repo checkout, you can also run `uv run --project probe python probe/velospark_probe.py` from the repo root, or `uv run python velospark_probe.py` inside `probe/`.)*

`VeloSpark Probe` handles discovery and slot safety automatically, with no flags or configuration needed:

* **Bridges Powered On (End-to-End Check)**: Connects to `VeloSparkP` (`0x1818`) and/or `VeloSparkS` (`0x1816`) using 1 of each bridge's 2 slots (leaving the `VeloSpark` → `Bridge` links undisturbed), validates the static Public MACs, GATT services, and 5 live packets, then **disconnects automatically**. *(Pass `-t cps`, `-t csc`, or `-t console` to target a single node directly.)*
* **Direct Console Check**: Run `velospark_probe.py -t console` (unplugging one bridge if both console slots are already occupied). `Probe` validates `0x1818` + 5 live packets over RPA and **disconnects immediately**.
* **No Upstream Feed Detected**: If `VeloSparkP` or `VeloSparkS` is advertising without live updates, `Probe` flags the missing upstream feed and prompts you to test `VeloSpark` (`-t console`) directly.

*(For sample healthy outputs, see [probe/README.md](probe/README.md#step-2-run-an-end-to-end-check-bridges-powered-on) for `VeloSpark Probe` and [service/README.md](service/README.md#step-3-install--start-on-the-bike-console) for `ACTION_STATUS`.)*

```mermaid
flowchart TD
    Start["Run Probe (No Arguments)"] --> Scan["Non-Connective BLE Scan for VeloSparkP (0x1818), VeloSparkS (0x1816), and VeloSpark (0x1818)"]
    Scan --> Found{"What Is Advertising?"}
    Found -->|"Both Bridges Found (VeloSparkP + VeloSparkS)"| YieldBoth["Yield ~2s if VeloSpark also visible so Bridges claim console slots"]
    YieldBoth --> CheckBoth["Connect to VeloSparkP and VeloSparkS (1 of 2 slots each), verify Public MAC + GATT + 5 packets, Auto-Disconnect"]
    Found -->|"1 Bridge Found (+ optional VeloSpark)"| YieldOne["Yield ~2s if VeloSpark also visible so Bridge claims its console slot"]
    YieldOne --> CheckOne["Connect to that Bridge (and VeloSpark if visible), verify GATT + 5 packets each, Auto-Disconnect"]
    Found -->|"Only VeloSpark (Console) Found"| CheckSvc["Connect to VeloSpark (1 of 2 slots), verify RPA + 0x1818 + 5 packets, Auto-Disconnect"]
    Found -->|"Neither Found"| Guide["Print checklist (Console awake & Bluetooth ON? Service running? Bridge USB powered?)"]
```

### Useful ADB Commands (`VeloSpark Service`)

*(Note: Android 11 Wireless Debugging assigns a new connection port after a reboot or toggle. If `adb` reports no device found, check the current **IP & Port** under **Developer Options → Wireless Debugging** and run `adb connect <console-ip>:<connect-port>`. You do not need to re-pair.)*

| Action | Copy-Paste Command |
| :--- | :--- |
| **Check if running** | `adb shell pidof com.happyshoemedia.velospark` *(prints process ID if active)* |
| **Watch service & error logs** | `adb logcat -s VELOSPARK:W` *(warnings & errors in release builds; use `VELOSPARK:I` to see on-demand `ACTION_STATUS` dumps, or on `-debug.apk` builds to also see `INFO` lifecycle/connection events)* |
| **Dump BLE server status** | `adb shell am start-foreground-service -a com.happyshoemedia.velospark.action.STATUS -n com.happyshoemedia.velospark/.service.VeloSparkService` |
| **Restart service** | `adb shell "am start-foreground-service -a com.happyshoemedia.velospark.action.STOP -n com.happyshoemedia.velospark/.service.VeloSparkService && sleep 1 && am start-foreground-service -a com.happyshoemedia.velospark.action.START -n com.happyshoemedia.velospark/.service.VeloSparkService"` |
| **Stop service** | `adb shell am start-foreground-service -a com.happyshoemedia.velospark.action.STOP -n com.happyshoemedia.velospark/.service.VeloSparkService` |
| **Enable blackout display** | `adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW allow` |
| **Disable blackout display** | `adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW deny` |
| **Enable console Bluetooth** | `adb shell svc bluetooth enable` |
| **Force stop** | `adb shell am force-stop com.happyshoemedia.velospark` |
| **Uninstall app** | `adb uninstall com.happyshoemedia.velospark` |

### Updating VeloSpark

* **`VeloSpark Service`**: Re-enable **Wireless Debugging** if you turned it off, run `adb connect <console-ip>:<connect-port>` (no re-pairing needed), and install the new release APK from your download folder:
  ```bash
  adb install -r -g velospark-service-<tag>.apk
  ```
  *(The `MY_PACKAGE_REPLACED` receiver restarts the service automatically; if switching between a release APK and a locally built debug APK, run `adb uninstall com.happyshoemedia.velospark` first.)*
* **`VeloSpark Bridge`**: Plug the ESP32-S3 back into your computer via USB-C and re-flash using the **[VeloSpark Bridge Web Flasher](https://happyshoemedia.github.io/velospark/)** (or `esptool` with the new `velospark-bridge-*-esp32s3-merged.bin`).

### Frequently Asked Questions

* **Can I run multiple VeloSpark bikes in the same room?**  
  Not currently. `VeloSpark Bridge` auto-connects to the first `VeloSpark` (`0x1818`) advertisement it sees, so VeloSpark assumes a single bike within BLE range.
* **My sports watch cannot find `VeloSparkP` or `VeloSparkS` when scanning.**
  1. Ensure your **VeloSpark Bridge** ESP32-S3(s) are powered on. Watches ignore the console's direct `VeloSpark` RPA broadcast and only connect through the bridges' static Public MAC signals (`VeloSparkP` / `VeloSparkS`).
  2. Check that two other Bluetooth devices (such as a phone scanner app + tablet) aren't already occupying both of a bridge's 2 client connection slots.
  3. Run `VeloSpark Probe` (which checks health and auto-disconnects) to see whether the issue is at `VeloSpark` (console) or at `VeloSparkP` / `VeloSparkS` (bridges).
* **Why doesn't `VeloSpark` appear in a BLE scan while both bridges are plugged in?**  
  `VeloSpark` accepts **2 active clients**, which `VeloSparkP` and `VeloSparkS` claim automatically whenever powered on. To scan or test `VeloSpark` directly (`velospark_probe.py -t console`), temporarily unplug one bridge from USB power (and close any scanner apps like *nRF Connect* when finished so the bridge can reconnect).
* **My watch connects to `VeloSparkP` or `VeloSparkS`, but readings stay at 0 (no live updates).**  
  Each bridge advertises even before its upstream link to `VeloSpark` is active. If readings stay at 0 while pedaling, verify `VeloSpark Service` is running (`adb shell pidof com.happyshoemedia.velospark`), ensure no stray scanner app (such as *nRF Connect*) is holding a console slot, and run `VeloSpark Probe` or `ACTION_STATUS` via `adb` to check the upstream feed.
* **Does `VeloSpark Service` survive a tablet reboot or sleep cycle?**  
  Yes. It registers `BOOT_COMPLETED`, `QUICKBOOT_POWERON`, and `MY_PACKAGE_REPLACED` receivers, holds a `PARTIAL_WAKE_LOCK` (`START_STICKY`) while a BLE central (such as `VeloSpark Bridge`) is connected so telemetry stays ready across sleep cycles (while still allowing the console to sleep when the Bridge is unplugged), and automatically rebinds to sensor and Bluetooth services if either restarts.
* **It worked previously, but stopped reporting Power and Cadence after a Peloton console update.**  
  `VeloSpark Service` binds to `AffernetService` first and automatically falls back to `V1_SENSORDATA` (`com.peloton.service.SensorData`) on `AffernetService 3.6.2+` (original Bike only). If an OTA update breaks both paths, inspect `adb logcat -s VELOSPARK:W` and run `ACTION_STATUS` + `adb logcat -d -s VELOSPARK:I` (if `Sensor IPC Bound: false` persists while pedaling alongside `VELOSPARK` binding errors, rather than simple `0 W` idle readings, an OTA likely changed the IPC contract). Compare your console's OS/build version (**Settings → About Tablet**) against the [Tested Hardware & Software Baseline](#tested-baseline), and include both the build string and `logcat` excerpt if opening an issue or PR.

---

## Why It Works This Way

Streaming metrics directly from the bike's Android 11 tablet to a Garmin® sports watch hits two hardware/OS constraints that cannot be bypassed in software on the tablet alone:

| Constraint | What Happens | Why Software on the Tablet Cannot Override It |
| :--- | :--- | :--- |
| **1. Tablet Enforces Rotating RPA** | Android 11 forces all sideloaded apps to advertise BLE using a rotating **Resolvable Private Address (RPA)** instead of the hardware MAC. | Broadcasting a static Public MAC on Android 11 requires `BLUETOOTH_PRIVILEGED`, which is locked behind OEM firmware signing keys. |
| **2. Sports Watches Ignore RPA** | Garmin® watches and head units **silently filter out and ignore RPA advertisements** during sensor pairing, expecting physical power meters to use a static Public MAC plus full GATT profile services (`0x1818` Cycling Power + `0x180F` Battery + `0x180A` Device Info). | Even when the tablet broadcasts valid `0x1818` packets, the watch never displays the sensor because the advertisement comes from an RPA. |
| **3. One MAC = One Watch Profile (Why 2 Bridges for All 4 Metrics)** | Garmin® watches ignore wheel revolution data inside `0x1818` Cycling Power and enforce **1 BLE MAC = 1 sensor profile** (hiding `0x1816` Speed/Cadence when `0x1818` is on the same MAC). | A single ESP32-S3 (`NimBLE`) shares one global GATT database and cannot hold two simultaneous connections from the same watch MAC, so `VeloSparkP` (`0x1818`) and `VeloSparkS` (`0x1816`) run on separate boards with distinct static Public MACs. |

### Our Solution
Instead of fighting locked tablet OS permissions, buying $100+ dedicated commercial adapters, or modifying bike wiring, **VeloSpark** splits the job cleanly across dedicated single-purpose tools using commodity ~$5–$15 ESP32-S3 boards (~$10–$30 total even if running both CPS and CSC):
1. **On the Bike Tablet (`VeloSpark Service`)**: Captures live bike sensor metrics and advertises **`VeloSpark`** over Android's native **RPA BLE** with **2 client slots**, which standard BLE microcontrollers and computers can discover and read without restriction.
2. **On ESP32-S3 Bridge(s) (`VeloSpark Bridge`)**: Automatically reads from **`VeloSpark`**, packages the data with every GATT service Garmin® requires (`0x180F`, `0x180A`), and advertises on **static Public MAC addresses** with **2 simultaneous client slots** each: **`VeloSparkP`** (`0x1818` CPS) and/or **`VeloSparkS`** (`0x1816` CSC).
3. **On Your Computer (`VeloSpark Probe`)**: Scans **`VeloSparkP`**, **`VeloSparkS`**, and **`VeloSpark`** broadcasts to verify signal health, GATT compliance, and live telemetry packets.

```mermaid
flowchart LR
    Bike["Bike Sensors (Power & Cadence)"] --> Svc["VeloSpark Service (VeloSpark - Rotating RPA)"]
    Svc -.->|"Ignored: Watch Filters Out RPA"| Watch["Sports Watch (e.g. Garmin Epix Pro Gen 2)"]
    Svc -->|"1. Reads RPA BLE (0x1818, Slot 1)"| BridgeP["VeloSparkP (CPS 0x1818)"]
    Svc -->|"1. Reads RPA BLE (0x1818, Slot 2)"| BridgeS["VeloSparkS (CSC 0x1816)"]
    BridgeP -->|"2. Public MAC + 0x1818/0x180F/0x180A"| Watch
    BridgeS -->|"2. Public MAC + 0x1816/0x180F/0x180A"| Watch
    BridgeP -->|"2. Public MAC + 0x1818 (Slot 2)"| App["Cycling App (e.g. Zwift)"]
    Svc -.->|"Verify RPA Broadcast"| Probe["VeloSpark Probe (Python Diagnostics)"]
    BridgeP -.->|"Verify Public MAC"| Probe
    BridgeS -.->|"Verify Public MAC"| Probe
```

---

## Ecosystem Overview

| Component | Advertised Name | BLE Address Type | Platform | Role |
| :--- | :--- | :--- | :--- | :--- |
| **1. VeloSpark Service** | `VeloSpark` | Rotating RPA | Android 11 Foreground Service (Bike Console) | Reads live sensor data from the console's internal telemetry service and broadcasts BLE Cycling Power (`0x1818`) to up to **2 clients**. |
| **2. VeloSpark Bridge** | `VeloSparkP` (`cps`) / `VeloSparkS` (`csc`) | **Static Public MAC** | ESP32-S3 Firmware (`M5StickS3` / `AtomS3 Lite` / ESP32-S3) | Auto-connects to `VeloSpark` over RPA BLE, adds required watch GATT services (`0x180F`, `0x180A`), and serves `0x1818` CPS or `0x1816` CSC to up to **2 simultaneous clients**. |
| **3. VeloSpark Probe** | *(Scanner)* | *(Auto-Scans Public & RPA)* | Python CLI Script (Host Computer) | Diagnostic script that runs with zero arguments by default (plus optional `-t`/`--target` and `-d`/`--duration` flags), automatically detects `VeloSparkP`, `VeloSparkS`, and/or `VeloSpark`, validates GATT & live packets without stealing active slots, and auto-disconnects. |

---

<a id="tested-baseline"></a>
## Tested Hardware & Software Baseline

We only have one Peloton Bike (`PLTN-RB1VO` Gen 2 console, tested on both `IV1Interface` and `SensorData` `V1_SENSORDATA`) and one Garmin watch on hand, so VeloSpark has only been hardware-verified on the exact hardware, OS, and firmware combination below. Experimental **Peloton Bike+ (`PLTN-TTR01` / `titan` / `IBikeInterface`)** support is included based on community findings and pure-JVM unit tests, but remains **untested on Bike+ hardware**. Other bike frames, console generations, firmware builds, or receivers may behave differently.

### Runtime Hardware & Firmware

| Layer | Component | Tested Model / Identifier | Verified Version / Build | Notes |
| :--- | :--- | :--- | :--- | :--- |
| **Bike Frame** | Stationary Bike | Peloton® Bike (Gen 1) | Original Gen 1 frame | Wired reed-switch cadence + magnetic resistance sensor. |
| **Bike Console** | Touchscreen Tablet | `PLTN-RB1VO` | Gen 2 console (letter `O`, not zero `0`) | Android 11 (API 30); install-time Bluetooth permissions. |
| **Console Firmware** | System OS & Sensor IPC | Build `RO.260930.C` | OS `11.40.3003` / FW `00_T12` | `AffernetService` `3.4.1` (`V1_CALLBACK`) and `3.6.2` (`V1_SENSORDATA` fallback via `SensorData` `2.8.3618`). |
| **BLE Bridge** | ESP32-S3 Hardware | M5Stack® M5StickS3 & M5Stack® AtomS3 Lite | ESP32-S3 (BLE 5.0 LE) | Both tested and confirmed; also compatible with generic ESP32-S3 boards. |
| **Sports Watch** | Primary BLE Receiver | Garmin® Epix™ Pro (Gen 2) | Firmware `28.08` | Paired via BLE Cycling Power (`0x1818`) and optional CSC (`0x1816`); virtual wheel uses `2096 mm`. |

### Build & Diagnostic Host Environment

| Tool | Tested Baseline | Purpose |
| :--- | :--- | :--- |
| **Host OS** | Windows 11 (`x86_64`) / macOS / Linux (`x86_64`) | Running `adb` over Wi-Fi, flashing via ESP Web Tools, running `VeloSpark Probe`, and building from source. |
| **ADB** | Android Debug Bridge `>= 30.0.0` (`1.0.41+`) | Required for Android 11 wireless pairing (`adb pair`). |
| **Java / Build** | JDK `17` & Android SDK `35` *(optional)* | Only needed if building `VeloSpark Service` from source (Gradle wrapper manages exact plugin/Kotlin versions). |
| **ESP32-S3 Flash / Build** | `esptool` or `Arduino CLI` *(optional)* | Only needed for CLI flashing (`esptool`) or building `VeloSpark Bridge` from source (versions pinned in [bridge/sketch.yaml](bridge/sketch.yaml)). |
| **Python** | Python 3.10+ with `uv` (or `bleak>=0.22.0,<4.0.0`) | Running `VeloSpark Probe` diagnostics. |

---

## BLE & GATT Specification

### Component GATT Profile Comparison

| Property | `VeloSpark Service` (Console) | `VeloSparkP` (`cps` Bridge) | `VeloSparkS` (`csc` Bridge) |
| :--- | :--- | :--- | :--- |
| **Advertised Name** | `VeloSpark` (9 chars) | `VeloSparkP` (10 chars) | `VeloSparkS` (10 chars) |
| **MAC Address Type** | Rotating RPA (Android 11 enforced) | **Static Public MAC** | **Static Public MAC** |
| **Max Concurrent Clients** | **2** *(occupied by `VeloSparkP` & `VeloSparkS`)* | **2** (Watch + App) | **2** (Watch + App) |
| **Primary Cycling Service** | `0x1818` CPS (`0x2A63`, `0x2A65`, `0x2A5D`) | `0x1818` CPS (`0x2A63`, `0x2A65`, `0x2A5D`) | `0x1816` CSC (`0x2A5B`, `0x2A5C`, `0x2A5D`, `0x2A55`) |
| **Battery Service (`0x180F`)** | Not required | **Yes** (`0x2A19` = `100%`) | **Yes** (`0x2A19` = `100%`) |
| **Device Info (`0x180A`)** | Not required | **Yes** (`VeloSpark Bridge CPS`) | **Yes** (`VeloSpark Bridge CSC`) |
| **Notification Rate** | `1.0 Hz` (`0x2902` CCCD) | `1.0 Hz` (`0x2902` CCCD) | `1.0 Hz` (`0x2902` CCCD) |

### 14-Byte `0x2A63` Cycling Power Measurement Payload (Little-Endian)

`VeloSpark` and `VeloSparkP` use standard GATT characteristics (`0x2A65` Power Feature = `0x0000000C`, meaning Wheel + Crank Revolution Data Supported, and `0x2A5D` Sensor Location = `0x05`, Left Crank) and transmit a 14-byte `0x2A63` notification once per second (`1.0 Hz`, matching Peloton telemetry and standard 1-second Garmin FIT recording):

| Bytes | Size | Field | Type | Resolution / Derivation |
| :--- | :--- | :--- | :--- | :--- |
| `0..1` | 2 B | **Flags** | `uint16` LE | `0x0030` (Bit 4: Wheel Rev Data Present, Bit 5: Crank Rev Data Present) |
| `2..3` | 2 B | **Instantaneous Power** | `sint16` LE | **Watts** (`0..32767 W` clamped, direct from bike sensor service) |
| `4..7` | 4 B | **Cumulative Wheel Revolutions** | `uint32` LE | Derived from Power using a `2096 mm` virtual wheel → **Speed & Distance** |
| `8..9` | 2 B | **Last Wheel Event Time** | `uint16` LE | `1/2048` s units (rolls over modulo `65536`) |
| `10..11` | 2 B | **Cumulative Crank Revolutions** | `uint16` LE | Integrated from bike RPM → **Cadence** |
| `12..13` | 2 B | **Last Crank Event Time** | `uint16` LE | `1/1024` s units (rolls over modulo `65536`) |

* **Metrics Included**: Power (Watts), Cadence (RPM), Speed, and Distance.
* **Metrics Out of Scope**: Manual resistance knob percentage is not part of standard Bluetooth Cycling Power (`0x1818`), though it is shown on the optional blackout ride display when running in `V1_SENSORDATA` mode. Heart rate and calories are calculated directly by your watch or training app.

### 11-Byte `0x2A5B` Cycling Speed & Cadence Measurement Payload (Little-Endian)

`VeloSparkS` (`csc` Bridge) hosts `0x1816` (`0x2A5C` CSC Feature = `0x0003`, `0x2A5D` Sensor Location = `0x05`, `0x2A55` SC Control Point returning `0x10 <op> 0x02`) and translates each `1.0 Hz` upstream `0x2A63` notification into an 11-byte `0x2A5B` notification:

| Bytes | Size | Field | Type | Resolution / Derivation |
| :--- | :--- | :--- | :--- | :--- |
| `0` | 1 B | **Flags** | `uint8` | `0x03` (Bit 0: Wheel Rev Data Present, Bit 1: Crank Rev Data Present) |
| `1..4` | 4 B | **Cumulative Wheel Revolutions** | `uint32` LE | Forwarded from `0x2A63[4..7]` (`2096 mm` virtual wheel) → **Speed & Distance** |
| `5..6` | 2 B | **Last Wheel Event Time** | `uint16` LE | `1/1024` s units (unwrapped from `0x2A63` `1/2048` s clock, rolls over modulo `65536`) |
| `7..8` | 2 B | **Cumulative Crank Revolutions** | `uint16` LE | Forwarded from `0x2A63[10..11]` → **Cadence** |
| `9..10` | 2 B | **Last Crank Event Time** | `uint16` LE | `1/1024` s units (forwarded from `0x2A63[12..13]`, rolls over modulo `65536`) |

---

## Project Layout

```text
velospark/
├── .github/        # CI and release workflows
├── service/        # VeloSpark Service (VeloSpark): Headless Android 11 app (com.happyshoemedia.velospark)
├── bridge/         # VeloSpark Bridge (VeloSparkP CPS / VeloSparkS CSC): ESP32-S3 BLE bridge firmware
├── probe/          # VeloSpark Probe: Python BLE scanner & packet diagnostic tool
├── docs/           # ESP Web Tools browser flasher (docs/flasher/)
├── LICENSE         # GNU General Public License v3.0 (GPL-3.0)
└── README.md       # Ecosystem overview & setup guide
```

See [service/README.md](service/README.md), [bridge/README.md](bridge/README.md), and [probe/README.md](probe/README.md) for component-level architecture, build, and troubleshooting guides.

---

## Acknowledgments

VeloSpark wouldn't exist without the groundwork shared by others in the indoor cycling maker community:

* **[selalipop/grupetto](https://github.com/selalipop/grupetto)**: Documented Android Binder IPC binding (`IV1Interface`) to the console's internal `AffernetService` concurrently with native software without root or hardware modification.
* **[doudar/grupetto](https://github.com/doudar/grupetto)**: Extended `grupetto` with BLE broadcasting and documented Bike+ (`IBikeInterface` / `titan`) `AffernetService` telemetry polling.
* **[doudar/AfferFree](https://github.com/doudar/AfferFree)**: Documented the MIT-licensed original Bike `SensorData` Messenger transport and `F5`/`F1`/`E1` serial frame formats used for `AffernetService 3.6.2+` recovery.
* **[digitalducktape/OpenRide](https://github.com/digitalducktape/OpenRide)**: Documented Peloton Home's periodic `AffernetService` reconnects and the passive `AffernetService` binding workaround that prevents `/dev/ttyO0` serial probes from interrupting `SensorData` reads.
* **[Imran S. Haque, PeloMon: Decoding Peloton](https://ihaque.org/posts/2020/10/15/pelomon-part-i-decoding-peloton/)**: Derived the two-piece polynomial power-to-speed regression (`P < 26W` and `P >= 26W`) used to compute virtual wheel speed from Watts.
* **[avikohn/peleton-esp32s3-bridge](https://github.com/avikohn/peleton-esp32s3-bridge)**: Validated ESP32-S3 BLE bridge GATT requirements confirming sports watches expect companion Battery (`0x180F`) and Device Information (`0x180A`) services alongside Cycling Power (`0x1818`).

---

<a id="roadmap"></a>
## Roadmap

To keep things simple and board-agnostic, the bridge currently runs completely headless. One thing we'd like to add later is optional onboard LED/screen status cues on boards like the M5StickS3 (booting, scanning for `VeloSpark`, upstream connected, and active client slots).

---

<a id="support"></a>
## Support This Project

VeloSpark is free and open-source under GPL-3.0; you don't need to buy anything here to use it (any compatible ESP32-S3 board will work). If you want to support **Happy Shoe Media LLC** and the project, these optional links help cover hardware and development time:

### Compatible ESP32-S3 Bridge Hardware *(Amazon Affiliate Links)*
* **[M5Stack® M5StickS3 (Development Reference Board)](https://link.amazon/B01pDlq4G)**: *Tested & Verified.* Our original development board; personally tested and confirmed with the VeloSpark Bridge firmware (includes a built-in screen and battery that VeloSpark doesn't currently use).
* **[M5Stack® AtomS3 Lite (Compact ESP32-S3 Board)](https://link.amazon/B08IKmnMy)**: *Tested & Verified.* A smaller, lighter, and less expensive ESP32-S3 option; personally tested and confirmed with the VeloSpark Bridge firmware.

### Garmin® Connect IQ™ Watch Face *(Paid)*
* **[Happy Shoe Media LLC Watch Face on Garmin Connect IQ](https://apps.garmin.com/apps/7b1bacf0-924e-4f37-a548-16465c7604f0)**: A **paid** Garmin Connect IQ watch face developed by **Happy Shoe Media LLC** (unrelated to VeloSpark's cycling power bridge functionality, offered purely as an optional way to support our work).

**Disclosure**: All links in this section support **Happy Shoe Media LLC** and the VeloSpark project. As an Amazon Associate, Happy Shoe Media LLC earns from qualifying purchases made through the Amazon links above at no additional cost to you. The Connect IQ watch face is a paid product created and sold by Happy Shoe Media LLC.

---

<a id="legal"></a>
## Legal, Trademarks & License

### Non-Affiliation & Trademark Disclaimer
**VeloSpark** is an independent, community-developed open-source project. It is **not** affiliated with, endorsed by, authorized by, sponsored by, or in any way officially connected with **Peloton Interactive, Inc.**, **Garmin Ltd.**, **Zwift, Inc.**, **M5Stack**, **Espressif Systems**, **Google LLC**, **Apple Inc.**, **Microsoft Corporation**, or any other third-party hardware, software, or service providers mentioned in this repository.

All product names, logos, brands, and trademarks mentioned in this repository (including *Peloton®*, *Garmin®*, *Epix™*, *Connect IQ™*, *Zwift®*, *Android™*, *Bluetooth®*, *M5Stack®*, *ESP32-S3™*, and *Amazon®*) are the property of their respective trademark holders and are used strictly under nominative fair use to describe device compatibility and technical interoperability.

### Warranty & Assumption of Risk
This software, firmware, and documentation are provided **"AS IS"**, without warranty of any kind, express or implied. Enabling Developer Options, sideloading third-party applications, or operating auxiliary BLE bridges with exercise equipment is performed **entirely at your own risk**. Manufacturer software updates may break functionality at any time, and modifications may affect manufacturer warranty coverage. VeloSpark is not a medical or safety device.

### Open-Source License
Copyright © 2026 **Happy Shoe Media LLC**.  
Licensed under the **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**.

* You are free to study, use, modify, and distribute this software and firmware under the terms of the GPL-3.0.
* Any distributed modifications, derivative works, or pre-flashed hardware incorporating VeloSpark code **must** remain open-source under GPL-3.0 with complete corresponding source code and unlocked installation instructions provided to recipients.
* Pursuant to GPL-3.0 Section 7, this license does **not** grant permission to use the **VeloSpark** name, logos, or contributor names for endorsement or promotion of derived products without prior written permission.
