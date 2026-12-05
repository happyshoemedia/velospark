#pragma once

#include <cstddef>
#include <cstdint>

namespace velospark {

// Compile-time bridge profile selection (1 = CPS VeloSparkP, 2 = CSC VeloSparkS)
#define VELOSPARK_BRIDGE_PROFILE_CPS 1
#define VELOSPARK_BRIDGE_PROFILE_CSC 2

#ifndef VELOSPARK_BRIDGE_PROFILE
#define VELOSPARK_BRIDGE_PROFILE VELOSPARK_BRIDGE_PROFILE_CPS
#endif

#if VELOSPARK_BRIDGE_PROFILE != VELOSPARK_BRIDGE_PROFILE_CPS && \
    VELOSPARK_BRIDGE_PROFILE != VELOSPARK_BRIDGE_PROFILE_CSC
#error "VELOSPARK_BRIDGE_PROFILE must be VELOSPARK_BRIDGE_PROFILE_CPS (1) or VELOSPARK_BRIDGE_PROFILE_CSC (2)"
#endif

// Advertised BLE names
#if VELOSPARK_BRIDGE_PROFILE == VELOSPARK_BRIDGE_PROFILE_CPS
inline constexpr const char* BRIDGE_DEVICE_NAME = "VeloSparkP";
inline constexpr const char* DIS_MODEL = "VeloSpark Bridge CPS";
#else
inline constexpr const char* BRIDGE_DEVICE_NAME = "VeloSparkS";
inline constexpr const char* DIS_MODEL = "VeloSpark Bridge CSC";
#endif
inline constexpr const char* CONSOLE_DEVICE_NAME = "VeloSpark";

// Device Information Service (0x180A) metadata
inline constexpr const char* DIS_MANUFACTURER = "VeloSpark";
inline constexpr const char* DIS_FIRMWARE_REV = "0.3.0";

// Standard 16-bit Bluetooth SIG UUIDs
inline constexpr uint16_t UUID_CPS_SERVICE = 0x1818;
inline constexpr uint16_t UUID_CPS_MEASUREMENT = 0x2A63;
inline constexpr uint16_t UUID_CPS_FEATURE = 0x2A65;
inline constexpr uint16_t UUID_SENSOR_LOCATION = 0x2A5D;

inline constexpr uint16_t UUID_CSC_SERVICE = 0x1816;
inline constexpr uint16_t UUID_CSC_MEASUREMENT = 0x2A5B;
inline constexpr uint16_t UUID_CSC_FEATURE = 0x2A5C;
inline constexpr uint16_t UUID_SC_CONTROL_POINT = 0x2A55;

inline constexpr uint16_t UUID_BATTERY_SERVICE = 0x180F;
inline constexpr uint16_t UUID_BATTERY_LEVEL = 0x2A19;

inline constexpr uint16_t UUID_DEVICE_INFO_SERVICE = 0x180A;
inline constexpr uint16_t UUID_DIS_MANUFACTURER = 0x2A29;
inline constexpr uint16_t UUID_DIS_MODEL_NUMBER = 0x2A24;
inline constexpr uint16_t UUID_DIS_SERIAL_NUMBER = 0x2A25;
inline constexpr uint16_t UUID_DIS_FIRMWARE_REV = 0x2A26;

// GATT characteristic static payloads
inline constexpr uint32_t CPS_FEATURE_VALUE = 0x0000000C; // Bit 2 (Wheel Rev) + Bit 3 (Crank Rev)
inline constexpr uint8_t SENSOR_LOCATION_LEFT_CRANK = 0x05;
inline constexpr uint8_t BATTERY_LEVEL_USB_POWERED = 100;

// 0x2A63 Cycling Power Measurement payload contract
inline constexpr size_t CPS_MEASUREMENT_LEN = 14;
inline constexpr uint16_t CPS_EXPECTED_FLAGS = 0x0030; // Wheel Rev + Crank Rev present

// 0x2A5B Cycling Speed and Cadence Measurement payload contract
inline constexpr uint16_t CSC_FEATURE_VALUE = 0x0003; // Bit 0 (Wheel Rev) + Bit 1 (Crank Rev)
inline constexpr size_t CSC_MEASUREMENT_LEN = 11;
inline constexpr uint8_t CSC_EXPECTED_FLAGS = 0x03; // Wheel Rev + Crank Rev present

// Radio & ATT configuration (NimBLE-Arduino 2.x uses dBm directly)
inline constexpr int8_t BLE_TX_POWER_DBM = 9;
inline constexpr uint16_t BLE_PREFERRED_MTU = 128;

// Connection & resilience tuning
inline constexpr uint8_t MAX_DOWNSTREAM_CLIENTS = 2; // Watch + secondary app (e.g. Zwift)
// 45 s (> 3 s connect + 30 s Bluetooth SIG ATT transaction timeout) avoids rebooting active downstream clients on upstream ATT stalls
inline constexpr uint32_t WDT_TIMEOUT_MS = 45000;

inline constexpr uint32_t SCAN_WINDOW_MS = 5000;
inline constexpr uint32_t SCAN_INTERVAL_MS = 100;
inline constexpr uint32_t SCAN_ACTIVE_WINDOW_MS = 40;

inline constexpr uint16_t UPSTREAM_CONN_MIN_ITVL = 24;       // 30.0 ms (1.25 ms units)
inline constexpr uint16_t UPSTREAM_CONN_MAX_ITVL = 48;       // 60.0 ms (1.25 ms units)
inline constexpr uint16_t UPSTREAM_CONN_LATENCY = 0;         // Require every event (avoid Android 11 / dual-role supervision timeouts)
inline constexpr uint16_t UPSTREAM_SUPERVISION_TIMEOUT = 600; // 6000 ms (10 ms units)
inline constexpr uint32_t UPSTREAM_CONNECT_TIMEOUT_MS = 3000;

inline constexpr uint32_t RECONNECT_MIN_DELAY_MS = 1000;
inline constexpr uint32_t RECONNECT_MAX_DELAY_MS = 15000;
inline constexpr uint32_t UPSTREAM_STALE_TIMEOUT_MS = 10000;
inline constexpr uint8_t MAX_CONSECUTIVE_CONNECT_FAILS = 5;

// Self-healing local BLE controller recovery thresholds
inline constexpr uint32_t MAX_CONSECUTIVE_SCAN_START_FAILS = 10;
inline constexpr uint32_t MAX_CONSECUTIVE_SCAN_START_FAILS_FORCE_REBOOT = 30;
inline constexpr uint32_t MAX_CONSECUTIVE_ADV_START_FAILS = 30;

// Wraparound-safe (49.7-day millis() rollover) and cross-core skew-safe elapsed check (< 24.8 days)
inline constexpr bool hasElapsedMs(uint32_t nowMs, uint32_t sinceMs, uint32_t durationMs) noexcept {
    return static_cast<int32_t>(nowMs - sinceMs) >= static_cast<int32_t>(durationMs);
}

} // namespace velospark
