# VeloSpark Service

**VeloSpark Service** (`VeloSpark`) is the headless-by-default Android 11 foreground service for **[VeloSpark](../README.md)**. Running silently on a compatible Peloton® console (`PLTN-RB1VO` verified baseline; experimental `PLTN-TTR01` / `titan` Bike+ support), it reads live Power and Cadence from the console's internal sensor service, derives virtual wheel Speed and Distance, and broadcasts them over Bluetooth Low Energy (Cycling Power Service `0x1818`) with zero manual setup (plus an optional `WindowManager` blackout ride display when `SYSTEM_ALERT_WINDOW` is granted).

---

## Role in the VeloSpark Ecosystem

Android 11 forces all sideloaded apps to advertise BLE using a rotating **Resolvable Private Address (RPA)**, which Garmin® sports watches and cycling head units silently filter out during sensor pairing. Instead of fighting locked OEM tablet permissions, **VeloSpark Service** focuses on doing one job reliably:

* **On the Bike Tablet (`VeloSpark Service`)**: Reads live sensor metrics over Android Binder IPC and advertises **`VeloSpark`** (`0x1818`) over Android's native **RPA BLE** with **2 client slots**.
* **Into the Bridges (`VeloSpark Bridge`)**: **[VeloSpark Bridge](../bridge/)** (ESP32-S3) automatically connects to `VeloSpark`, adds the companion GATT services watches expect (`0x180F` Battery, `0x180A` Device Info), and re-broadcasts on **static Public MAC addresses** as **`VeloSparkP`** (`0x1818` CPS) and/or **`VeloSparkS`** (`0x1816` CSC).

For the full ecosystem architecture, hardware baseline, and end-to-end setup, see the root **[README.md](../README.md)**.

### Data & Control Flow

```mermaid
flowchart LR
    V1["AffernetService (IV1Interface / Bike <=3.4.1)"] -->|"Binder Callback (~30 Hz)"| Client["BikeSensorClient"]
    SD["SensorData (V1_SENSORDATA / Bike 3.6.2+ Fallback)"] -->|"Client-Gated Messenger Poll (2.0 Hz Active / 0.5 Hz Idle / 0 Hz Unsubscribed)"| Client
    V2["AffernetService (IBikeInterface / Bike+ <=3.4.1)"] -->|"Client-Gated Poll (2.0 Hz Active / 0.5 Hz Idle / 0 Hz Unsubscribed)"| Client
    Client -->|"Watts + RPM (Zero-Alloc)"| Model["PowerSpeedModel & CyclingTelemetryIntegrator"]
    Client -.->|"Watts + RPM + Resistance (Opt-In)"| Overlay["RideOverlayController (Blackout Display)"]
    Model -->|"1.0 Hz Snapshot"| Encoder["CpsMeasurementEncoder (14B 0x2A63)"]
    Encoder -->|"GATT Notify"| BLE["VeloSparkBleServer (VeloSpark - RPA)"]
    BLE -->|"0x1818 (2 Client Slots)"| Bridge["VeloSpark Bridges (VeloSparkP CPS / VeloSparkS CSC)"]
```

---

## Service Architecture & Design

**VeloSpark Service** is built as a single-purpose, zero-configuration Android daemon designed for stability, automatic startup, and minimal overhead:

| Component | Responsibility |
| :--- | :--- |
| **`VeloSparkApp`** | `Application` entry point; plants a lightweight, stack-walk-free `Timber.Tree` (`VELOSPARK` tag: `INFO+` in debug, `WARN+` in release). |
| **`BootReceiver`** | Listens for `BOOT_COMPLETED`, `QUICKBOOT_POWERON`, and `MY_PACKAGE_REPLACED` to start `VeloSparkService` automatically. |
| **`VeloSparkService`** | `LifecycleService` running with `foregroundServiceType="connectedDevice"`, an idempotent silent low-priority notification, fault-isolated coroutine supervision, a `PARTIAL_WAKE_LOCK` to keep telemetry streaming when the screen sleeps, and an opt-in screen wake lock (`SCREEN_BRIGHT_WAKE_LOCK \| ACQUIRE_CAUSES_WAKEUP`) that wakes and holds the display while the blackout overlay is showing. |
| **`PelotonDeviceDetector`** | Classifies `Build.BRAND` / `Build.MODEL` and `Settings.Global["peloton_platform"]` into `V1_CALLBACK` (Bike, with runtime fallback to `V1_SENSORDATA` on `AffernetService 3.6.2+`), `V2_POLLING` (Bike+ `titan`), `DEFERRED_PLATFORM` (Topaz early-boot wait), or `UNSUPPORTED` (Tread/Row/non-Peloton). |
| **`BikeSensorClient`** | Binds to `com.onepeloton.affernetservice` (`IV1Interface` push callbacks on Bike, or client-gated `500 ms` `IBikeInterface` `tx=14` polling on Bike+), automatically falls back to `com.peloton.service.SensorData` (`V1_SENSORDATA`, client-gated `500 ms` Messenger polling with a passive `AffernetService` binding) when `AffernetService 3.6.2+` rejects the caller on original Bike hardware, stores the latest reading with zero heap allocations (`telemetryLock`), guards against stuck binds/handshakes (`15s`/`10s` timeout), `DeadObjectException` / `DeathRecipient`, and stale telemetry (>3s), and automatically rebinds with exponential backoff (`1s`–`30s`). |
| **`SensorDataProtocol`** | Pure Kotlin parser and checksum validator for the original Bike's `F5`/`F1` ASCII and `E1` combined serial frames (RPM, Power, Resistance) exchanged over `SensorData` Messenger IPC (credited to `AfferFree`, MIT License). |
| **`RideSessionTracker`** | Pure Kotlin ride session state tracker (elapsed time, `kJ`, miles, active averages, 2-tick pedaling show debounce, 30 s idle auto-hide countdown, and 5-minute idle auto-reset). |
| **`RideOverlayController`** | Opt-in full-screen blackout ride metrics display (`TYPE_APPLICATION_OVERLAY`) active whenever `SYSTEM_ALERT_WINDOW` is granted (across `V1_CALLBACK`, `V1_SENSORDATA`, and `V2_POLLING`; resistance shows `--` when unavailable); supports 2 layouts (`LAYOUT`), `RESET`, and a collapsible top-right live pill (`TIME | RPM | W | %`). |
| **`PowerSpeedModel`** | Implements the two-piece PeloMon polynomial regression (by Imran Haque; `P < 26W` and `P >= 26W`) to derive virtual wheel speed (mph) from instantaneous Watts. |
| **`CyclingTelemetryIntegrator`** | Integrates cumulative wheel revolutions (`2096 mm` circumference, `1/2048 s` event clock) and cumulative crank revolutions (`1/1024 s` event clock) using precision-bounded fractional accumulators and 16-bit/32-bit rollover handling. |
| **`CpsMeasurementEncoder`** | Encodes the 14-byte Little-Endian `0x2A63` Cycling Power Measurement payload (`Flags = 0x0030`) directly into double-buffered byte arrays without intermediate `ByteBuffer` allocations. |
| **`VeloSparkBleServer`** | Manages `BluetoothGattServer` and `BluetoothLeAdvertiser`, sets the local name to `VeloSpark` in-memory (zero `SharedPreferences`/disk I/O), enforces the 2-client connection cap, validates ATT offsets & `0x2902` CCCD writes, and drives the allocation-free, drift-free `1.0 Hz` notification loop (`SystemClock.elapsedRealtime()`). |

### Core Design Principles
* **Headless by Default (Opt-In Blackout Ride Display)**: Zero activities or `INTERNET` permission. Without `SYSTEM_ALERT_WINDOW`, `VeloSpark Service` stays 100% headless. Granting `SYSTEM_ALERT_WINDOW` via `appops` enables the opt-in full-screen black ride metrics screen on any supported protocol, waking the screen and auto-showing on pedaling and auto-hiding after 30 s at `0 RPM`.
* **Zero-Allocation Hot Paths**: V1 Binder callbacks (~30 Hz) and the 1.0 Hz BLE ticker run with zero steady-state heap allocations (pre-allocated double buffers, primitive `telemetryLock` fields, and zero disk I/O), while `V1_SENSORDATA` and `V2_POLLING` client-gated polling (`2.0 Hz` while pedaling, backing off to `0.5 Hz` after 30 s idle, and `0 Hz` when no BLE central is connected and the blackout display is disabled) runs on `Dispatchers.IO` and writes the same primitive `telemetryLock` fields.
* **Built-In Resilience**:
  * **Auto-Start on Boot**: `BootReceiver` launches `VeloSparkService` whenever the console boots or updates, while idempotent `startForeground()` handling, `PARTIAL_WAKE_LOCK`, and `START_STICKY` keep it running cleanly across repeat boot broadcasts and screen sleep cycles.
  * **Self-Healing Connections**: Synchronized exponential-backoff Binder rebinding (`1s`–`30s`), exponential-backoff BLE GATT/advertising retries (`2s`–`30s`), serialized lifecycle state, stale GATT service cleanup on startup/teardown, active connection cancellation on shutdown, stable advertising across disconnects, and clean BLE session teardown & auto-recovery across Bluetooth adapter `STATE_OFF` / `STATE_ON` transitions.
* **Minimal Release-Safe Logging**: Uses a unified `VELOSPARK` `Timber` tag (`INFO+` in debug, `WARN+` in release, without `Throwable` stack-trace generation overhead) with zero disk I/O and zero 1 Hz telemetry logging. Release builds suppress background `Timber.i` lifecycle/connection logs at runtime while keeping on-demand `ACTION_STATUS` (`Log.i`) state dumps available alongside `adb shell pidof`, `VELOSPARK:W`, and `VeloSpark Probe`.

### Intentional Trade-Offs
1. **Instant Turn-On-and-Ride Readiness (`PARTIAL_WAKE_LOCK` & 1.0 Hz Ticker)**: BLE advertising (`VeloSpark`) runs in hardware whenever a client slot is free, while the CPU `PARTIAL_WAKE_LOCK` and `1.0 Hz` telemetry ticker are active whenever a BLE central is connected. Because `VeloSpark Bridge` stays USB-powered 24/7 and stays connected to `VeloSpark`, the console remains ready for instant turn-on-and-ride telemetry with zero wakeup or reconnect delay (while still allowing the console to sleep if the bridges are unplugged).
2. **Required `VeloSpark` Identity (In-Memory Adapter Name)**: `VeloSpark Bridge` and `VeloSpark Probe` require the exact advertised name `"VeloSpark"`. Because Android 11's `BluetoothLeAdvertiser` (`setIncludeDeviceName(true)`) reads the system Bluetooth adapter name, `VeloSparkBleServer` sets `bluetoothAdapter.name = "VeloSpark"` in-memory (zero `SharedPreferences`/disk I/O) and restores the previous name on `stop()`.
3. **Stale-Telemetry Guard Without Forced Unbind**: `BikeSensorClient` zeroes readings immediately on empty frames (`present == 0` / `hasData == 0`) or after `3000 ms` without a fresh V1 `onTransact`, `V1_SENSORDATA` poll, or V2 poll update, and rebinds only on real transport/process failures (`onServiceDisconnected`, `onBindingDied`, `onNullBinding`, `DeathRecipient`, bind/handshake timeouts, or `DEAD_OBJECT` / 5 consecutive `TRANSPORT_ERROR`s), avoiding proactive unbind/rebind churn when the sensor service is legitimately idle or polling is paused at `0 Hz`.
4. **Android 11 Install-Time Permissions**: Targets the `PLTN-RB1VO` Android 11 (API 30) baseline (`adb install -g`) without Android 12+ runtime permission prompts or unused `SDK_INT >= 31` UI flows in a 100% headless daemon.
5. **Static Notification Text**: Keeps a single low-priority notification string (`strings.xml`) with zero `NotificationManager.notify()` updates during BT/IPC transitions.
6. **Lean Unit-Test Dependencies**: Unit tests cover pure-Kotlin math, integration, `0x2A63` encoding, platform detection, `SensorData` serial frame decoding, ride session tracking, and `BikeSensorClient` IPC state-machine logic (`JUnit 4` only via `SensorBinderOps`, zero Robolectric/Mockito bloat), while live wire IPC and BLE GATT behavior are verified on-device via `ACTION_STATUS` and `VeloSpark Probe`.

---

## Tested Baseline

We've only tested **VeloSpark Service** on our `PLTN-RB1VO` Gen 2 console (Android 11 / API 30, Build `RO.260930.C`, OS `11.40.3003` / FW `00_T12`, both `AffernetService` `3.4.1` via `V1_CALLBACK` and `AffernetService` `3.6.2` via `V1_SENSORDATA` / `SensorData` `2.8.3618`). See the root **[README.md](../README.md#tested-baseline)** for the full hardware and firmware matrix.

| Layer | Tested Baseline | Notes |
| :--- | :--- | :--- |
| **Target OS & IPC** | Android 11 (API 30) / `AffernetService` + `SensorData` fallback | Install-time Bluetooth permissions (`-g` on install); binds `IV1Interface` first and falls back automatically to `SensorData` Messenger polling on `AffernetService 3.6.2+` (standalone, without concurrent stock rides). Experimental Bike+ `IBikeInterface` (`tx=14`) support is untested on hardware and is not covered by the `SensorData` fallback on `3.6.2+`. |
| **Android SDK** | `compileSdk 35`, `targetSdk 30`, `minSdk 24` | Built specifically for the Android 11 (API 30) console baseline. |
| **Java / Build** | JDK 17; Gradle / AGP / Kotlin pinned in wrapper & `build.gradle` | Build host: Windows 11, macOS, or Linux. |

---

## BLE & GATT Specification

### GATT Profile (`VeloSpark`)

| Property | Value | Notes |
| :--- | :--- | :--- |
| **Advertised Name** | `VeloSpark` (9 chars) | Included in both `ADV_IND` (18 bytes total with `0x1818`, within the 31-byte legacy PDU budget) and `SCAN_RSP` for reliable passive and active discovery. |
| **MAC Address Type** | Rotating RPA | Enforced by Android 11 for sideloaded apps. |
| **Max Concurrent Clients** | **2** | Enforced in `VeloSparkBleServer` (extra centrals are rejected); supports `VeloSparkP` (CPS) and `VeloSparkS` (CSC) bridges simultaneously. |
| **Cycling Power (`0x1818`)** | Yes | `0x2A63` (Notify/Read), `0x2A65` (`0x0000000C`), `0x2A5D` (`0x05` Left Crank), `0x2902` CCCD. |
| **Battery / Device Info (`0x180F` / `0x180A`)** | Omitted | Provided downstream by `VeloSpark Bridge` for sports watch compatibility. |
| **Notification Rate** | `1.0 Hz` (`0x2902` CCCD) | 14-byte Little-Endian `0x2A63` payload (`Flags = 0x0030`: Wheel + Crank rev data). |

For the byte-by-byte `0x2A63` payload specification, see the root **[README.md](../README.md#14-byte-0x2a63-cycling-power-measurement-payload-little-endian)**.

---

## Project Layout

```text
service/
├── app/
│   ├── build.gradle                                      # App module config (compileSdk 35, minSdk 24, JDK 17, R8/resource shrinking in release)
│   ├── proguard-rules.pro                                # R8/ProGuard keep rules for release builds
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml                       # Permissions, foregroundServiceType, BootReceiver
│       │   ├── java/com/happyshoemedia/velospark/
│       │   │   ├── VeloSparkApp.kt                       # Application & Timber setup
│       │   │   ├── ble/
│       │   │   │   ├── CpsMeasurementEncoder.kt          # 14-byte 0x2A63 Little-Endian packet builder
│       │   │   │   ├── CyclingTelemetryIntegrator.kt     # Wheel/crank revolution & fractional clock integrator
│       │   │   │   ├── PowerSpeedModel.kt                # Watts -> mph polynomial model
│       │   │   │   └── VeloSparkBleServer.kt             # GATT server, advertiser & 1 Hz notification loop
│       │   │   ├── service/
│       │   │       ├── BikeSensorClient.kt               # Multi-protocol IPC client (IV1Interface / SensorData / IBikeInterface)
│       │   │       ├── BootReceiver.kt                   # Auto-start on boot / quickboot / package update
│       │   │       ├── PelotonDeviceDetector.kt          # Runtime V1 / V2_POLLING / DEFERRED_PLATFORM / UNSUPPORTED classifier
│       │   │       ├── SensorBinderOps.kt                # Android Binder/Messenger seam for JVM testability
│       │   │       ├── SensorDataProtocol.kt             # Original Bike F5/F1/E1 serial frame parser & checksum validator
│       │   │       └── VeloSparkService.kt               # Foreground service lifecycle & wake lock
│       │   │   └── ui/
│       │   │       ├── RideOverlayController.kt          # Opt-in full-screen blackout ride display & collapsed pill
│       │   │       └── RideSessionTracker.kt             # Elapsed time, kJ, distance, averages & 30s auto-hide state
│       │   └── res/values/strings.xml                    # Notification & app strings
│       └── test/java/com/happyshoemedia/velospark/
│           ├── ble/
│           │   ├── CpsMeasurementEncoderTest.kt          # 0x2A63 byte-layout & CyclingTelemetryIntegrator unit tests
│           │   └── PowerSpeedModelTest.kt                # Speed-from-power unit tests
│           ├── service/
│           │   ├── BikeSensorClientTest.kt               # V1/SensorData/V2 lifecycle, timeout, clamping & staleness tests
│           │   ├── PelotonDeviceDetectorTest.kt          # Hardware/platform classification tests
│           │   └── SensorDataProtocolTest.kt             # F1/E1 serial frame decoding & checksum unit tests
│           └── ui/
│               └── RideSessionTrackerTest.kt             # Session kJ/distance/averages & auto-hide countdown tests
├── gradle/                                               # Gradle wrapper
├── build.gradle                                          # Root Gradle configuration
├── gradle.properties                                     # JVM & AndroidX build properties
├── gradlew                                               # Gradle wrapper script (macOS / Linux)
├── gradlew.bat                                           # Gradle wrapper script (Windows)
├── settings.gradle                                       # Project settings
└── README.md                                             # Service architecture, build & ADB guide
```

---

## Build, Test & Deployment Guide

### Step 1: Build the Debug APK
From the `service/` directory (requires Android SDK 35 and `JAVA_HOME` pointing to JDK 17):
```powershell
# Windows PowerShell:
.\gradlew.bat assembleDebug
```
```bash
# macOS / Linux:
./gradlew assembleDebug
```
When complete (`BUILD SUCCESSFUL`), the APK is generated at:
`service/app/build/outputs/apk/debug/app-debug.apk`
*(For a minified, resource-shrunk, non-debuggable release APK, run `.\gradlew.bat assembleRelease` on Windows or `./gradlew assembleRelease` on macOS/Linux to generate `service/app/build/outputs/apk/release/app-release.apk`. It uses `service/keystore.properties` if present, or falls back to the local Android debug keystore.)*

### Step 2: Run Unit Tests (Optional)
Run the encoder, power-to-speed model, and sensor client unit tests locally from `service/`:
```powershell
# Windows PowerShell:
.\gradlew.bat testDebugUnitTest
```
```bash
# macOS / Linux:
./gradlew testDebugUnitTest
```

### Step 3: Install & Start on the Bike Console
> Prerequisite: Android Platform Tools (`adb` `>= 30.0.0` / `1.0.41+`) is installed on your computer, Wireless Debugging is enabled on the bike console, and `adb` is connected over Wi-Fi (see [Option B in the root README](../README.md#option-b-first-time-sideloading-adb-over-wi-fi)).

1. **Install the APK** (from `service/`, or replace the path with `velospark-service-<tag>.apk` if downloaded from **[GitHub Releases](https://github.com/happyshoemedia/velospark/releases)**; `-g` grants install-time permissions automatically on Android 11):
   ```bash
   adb install -r -g app/build/outputs/apk/debug/app-debug.apk
   ```
   *(Note: if switching between a GitHub Release APK and a locally built debug APK, run `adb uninstall com.happyshoemedia.velospark` first so the signing key change doesn't fail `-r`.)*
2. **Start the Background Service**:
   ```bash
   adb shell am start-foreground-service -a com.happyshoemedia.velospark.action.START -n com.happyshoemedia.velospark/.service.VeloSparkService
   ```
3. **Exempt from Android Doze (Recommended for Set-and-Forget)**:
   ```bash
   adb shell dumpsys deviceidle whitelist +com.happyshoemedia.velospark
   ```
4. **Optional — Enable Full-Screen Blackout Ride Display**:
   ```bash
   adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW allow
   ```
   *(Skip this step if you want `VeloSpark Service` to stay 100% headless.)*
5. **Verify Service Health (Recommended)**:
   * Trigger `ACTION_STATUS` and check `VELOSPARK:I` (works on both debug and release APKs):
     ```bash
     adb shell am start-foreground-service -a com.happyshoemedia.velospark.action.STATUS -n com.happyshoemedia.velospark/.service.VeloSparkService
     adb logcat -d -s VELOSPARK:I
     ```
     Confirm the status dump shows `Sensor IPC Bound: true (V1_CALLBACK)` (or `V1_SENSORDATA` on `AffernetService 3.6.2+`, or `V2_POLLING` on Bike+) and `Advertising Active: true` before moving on. *(Note: on client-gated polling modes `V1_SENSORDATA` and `V2_POLLING`, idle `0 Hz` polling reports `0 W | 0.0 RPM` in `ACTION_STATUS` when no BLE client is connected and the optional blackout display is not enabled, even while pedaling.)*
   * On the **release APK** (`velospark-service-<tag>.apk`), background `Timber.i` lifecycle logs are suppressed, so also check `adb shell pidof com.happyshoemedia.velospark` and `adb logcat -d -s VELOSPARK:W` (plus `VeloSpark Probe`).

   <details>
   <summary><strong>Example: Healthy <code>ACTION_STATUS</code> Output</strong></summary>

   ```text
   ================== VELOSPARK STATUS DUMP ==================
   Sensor IPC Bound: true (V1_CALLBACK)
   Advertising Active: true (Device Name: 'VeloSpark')
   Connected Centrals (2): [28:84:85:77:E6:ED, 44:1B:F6:F5:61:C9]
   Subscribed Centrals (2): [28:84:85:77:E6:ED, 44:1B:F6:F5:61:C9]
   Current Telemetry: 150 W | 82.0 RPM | 19.08 mph
   Total Packets Notified: 420
   ===========================================================
   ```

   </details>

   From now on, `VeloSpark Service` runs silently in the background and restarts automatically whenever the console reboots or updates, while staying active across sleep cycles. *(Recommended: once verified, toggle **Wireless Debugging** back **OFF** in **Developer Options** to close the network `adb` port; you can re-enable it later if you ever need `adb` logs or updates.)*

### Step 4: Verify in Isolation with `VeloSpark Probe` (Optional)
Because `VeloSpark` accepts **2 active BLE client connections**, dual `VeloSparkP` + `VeloSparkS` bridges normally occupy both slots. To test `VeloSpark Service` directly:
1. Temporarily unplug one **VeloSpark Bridge** from USB power so a `VeloSpark` slot is free.
2. Run **[VeloSpark Probe](../probe/velospark_probe.py)** with `-t console` from the repository root (or using `--isolated` from `probe/`):
   ```bash
   # Windows 11 (PowerShell), macOS, or Linux (from repository root):
   uv run --project probe python probe/velospark_probe.py -t console

   # Or from the probe/ directory (standalone zero-install):
   uv run --isolated --no-project --with "bleak>=0.22.0,<4.0.0" velospark_probe.py -t console
   ```
3. `Probe` connects to `VeloSpark` over RPA, validates `0x1818` and 5 live `0x2A63` packets, and **disconnects automatically** so the slot is open when you plug the bridge back in.

---

## Management & Troubleshooting

### Useful ADB Commands

*(Note: Android 11 Wireless Debugging assigns a new connection port after a reboot or toggle. If `adb` reports no device found, check the current **IP & Port** under **Developer Options → Wireless Debugging** and run `adb connect <console-ip>:<connect-port>`. You do not need to re-pair.)*

| Action | Copy-Paste Command |
| :--- | :--- |
| **Check if running** | `adb shell pidof com.happyshoemedia.velospark` *(prints process ID if active)* |
| **Watch service & error logs** | `adb logcat -s VELOSPARK:W` *(warnings & errors in release builds; use `VELOSPARK:I` to see on-demand `ACTION_STATUS` dumps, or on `-debug.apk` builds to also see `INFO` lifecycle/connection events)* |
| **Dump BLE server status** | `adb shell am start-foreground-service -a com.happyshoemedia.velospark.action.STATUS -n com.happyshoemedia.velospark/.service.VeloSparkService` |
| **Inspect GATT & connections** | `adb shell "dumpsys bluetooth_manager | grep -A 15 'GATT Handle Map'"` *(verifies a single `0x1818` service and active connection count)* |
| **Restart service** | `adb shell "am start-foreground-service -a com.happyshoemedia.velospark.action.STOP -n com.happyshoemedia.velospark/.service.VeloSparkService && sleep 1 && am start-foreground-service -a com.happyshoemedia.velospark.action.START -n com.happyshoemedia.velospark/.service.VeloSparkService"` |
| **Stop service** | `adb shell am start-foreground-service -a com.happyshoemedia.velospark.action.STOP -n com.happyshoemedia.velospark/.service.VeloSparkService` |
| **Enable blackout display** | `adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW allow` |
| **Disable blackout display** | `adb shell appops set com.happyshoemedia.velospark SYSTEM_ALERT_WINDOW deny` |
| **Enable console Bluetooth** | `adb shell svc bluetooth enable` |
| **Force stop** | `adb shell am force-stop com.happyshoemedia.velospark` |
| **Uninstall app** | `adb uninstall com.happyshoemedia.velospark` |

### Updating `VeloSpark Service`

Re-enable **Wireless Debugging** if you turned it off, run `adb connect <console-ip>:<connect-port>` (no re-pairing needed), and install the updated APK:
```bash
adb install -r -g velospark-service-<tag>.apk
```
*(The `MY_PACKAGE_REPLACED` receiver restarts `VeloSparkService` automatically; if switching between a GitHub Release APK and a locally built debug APK, run `adb uninstall com.happyshoemedia.velospark` first so the signing key change doesn't fail `-r`.)*

### Frequently Asked Questions

* **Why do connection attempts fail or get rejected while both `VeloSpark` bridges are plugged in?**
  `VeloSpark` accepts **2 active client connections**. Whenever both `VeloSparkP` and `VeloSparkS` bridges are powered on, they occupy both slots and any additional connection attempt is rejected (`cancelConnection`). This is normal and expected. Temporarily unplug one bridge from USB power to test `VeloSpark` directly with `velospark_probe.py -t console` (and close any manual BLE scanner app such as *nRF Connect* when finished so the bridge can reclaim its slot).
* **Can my sports watch pair directly to `VeloSpark` without `VeloSpark Bridge`?**
  No. Android 11 enforces a rotating RPA on sideloaded BLE peripherals, and Garmin® watches silently filter out RPA advertisements during sensor pairing. `VeloSpark Bridge` is required to bridge `VeloSpark` onto static Public MACs (`VeloSparkP` / `VeloSparkS`).
* **Does `VeloSpark Service` survive a tablet reboot or sleep cycle?**
  Yes. `BootReceiver` handles `BOOT_COMPLETED`, `QUICKBOOT_POWERON`, and `MY_PACKAGE_REPLACED`, while `BikeSensorClient` and `VeloSparkBleServer` automatically recover from IPC or Bluetooth adapter restarts.
* **It worked previously, but stopped reporting Power and Cadence after a Peloton console update.**
  `VeloSpark Service` binds to `AffernetService` first and automatically falls back to `V1_SENSORDATA` (`com.peloton.service.SensorData`) on `AffernetService 3.6.2+` (original Bike only). If an OTA update breaks both paths, inspect `adb logcat -s VELOSPARK:W` and run `ACTION_STATUS` + `adb logcat -d -s VELOSPARK:I` (if `Sensor IPC Bound: false` persists while pedaling alongside `VELOSPARK` binding error logs, rather than simple `0 W` idle readings, an OTA likely changed the IPC contract). Compare your console's OS/build version (**Settings → About Tablet**) against the [Tested Hardware & Software Baseline](../README.md#tested-baseline), and include both the build string and `logcat` excerpt if opening an issue or PR.

---

## Legal, Trademarks & License

**VeloSpark** is an independent, community-developed open-source project provided **"AS IS"** without warranty under the **[GNU General Public License v3.0 (GPL-3.0)](../LICENSE)** and is not affiliated with or endorsed by any third-party hardware, software, or trademark holders mentioned in this documentation. See the root **[README.md](../README.md#legal)** for full trademark, warranty, assumption-of-risk, and licensing terms.
