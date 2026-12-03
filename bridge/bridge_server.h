#pragma once

#include <cstddef>
#include <cstdint>

namespace velospark {

/**
 * Downstream BLE GATT Peripheral hosting:
 * - Cycling Power Service (0x1818) when VELOSPARK_BRIDGE_PROFILE == CPS ("VeloSparkP")
 * - Cycling Speed and Cadence Service (0x1816) when VELOSPARK_BRIDGE_PROFILE == CSC ("VeloSparkS")
 * - Battery Service (0x180F)
 * - Device Information Service (0x180A)
 *
 * Advertises on the ESP32-S3's static Public MAC and supports
 * up to MAX_DOWNSTREAM_CLIENTS (2) concurrent centrals.
 */
class BridgeServer {
public:
    BridgeServer() = default;
    BridgeServer(const BridgeServer&) = delete;
    BridgeServer& operator=(const BridgeServer&) = delete;

    bool begin();
    void ensureAdvertising();
    void publishMeasurement(const uint8_t* data, size_t length);
    void clearInstantaneousPower();
    uint8_t connectedCount() const;

private:
    bool initialized_ = false;
};

} // namespace velospark
