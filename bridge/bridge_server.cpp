#include "bridge_server.h"
#include "ble_specs.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <atomic>
#include <cstdio>
#include <cstring>

namespace velospark {

namespace {

NimBLEServer* g_server = nullptr;
NimBLECharacteristic* g_cpsMeasChar = nullptr;
uint8_t g_lastCpsPacket[CPS_MEASUREMENT_LEN] = {
    0x30, 0x00, // Flags: 0x0030 LE
    0x00, 0x00, // Instantaneous Power: 0 W
    0x00, 0x00, 0x00, 0x00, // Cumulative Wheel Revolutions
    0x00, 0x00, // Last Wheel Event Time
    0x00, 0x00, // Cumulative Crank Revolutions
    0x00, 0x00  // Last Crank Event Time
};
std::atomic<bool> g_advDirty{false};
uint32_t g_lastAdvCheckMs = 0;
uint32_t g_advStartFailCount = 0;
bool g_advWarned = false;

inline constexpr uint32_t ADV_CHECK_INTERVAL_MS = 1000;
inline constexpr size_t EVENT_QUEUE_CAPACITY = 8;

enum class DownstreamEventType : uint8_t {
    Connected,
    Disconnected,
    Rejected
};

struct DownstreamEvent {
    DownstreamEventType type = DownstreamEventType::Connected;
    uint8_t count = 0;
    int reason = 0;
    NimBLEAddress address{};
};

portMUX_TYPE g_eventMux = portMUX_INITIALIZER_UNLOCKED;
DownstreamEvent g_eventQueue[EVENT_QUEUE_CAPACITY];
size_t g_eventHead = 0;
size_t g_eventCount = 0;

void pushDownstreamEvent(
    DownstreamEventType type,
    const NimBLEAddress& address,
    uint8_t count,
    int reason = 0
) {
    portENTER_CRITICAL(&g_eventMux);
    const size_t tail = (g_eventHead + g_eventCount) % EVENT_QUEUE_CAPACITY;
    g_eventQueue[tail] = DownstreamEvent{type, count, reason, address};
    if (g_eventCount < EVENT_QUEUE_CAPACITY) {
        g_eventCount++;
    } else {
        g_eventHead = (g_eventHead + 1) % EVENT_QUEUE_CAPACITY;
    }
    portEXIT_CRITICAL(&g_eventMux);
}

void drainDownstreamEvents() {
    while (true) {
        DownstreamEvent ev;
        bool hasEvent = false;
        portENTER_CRITICAL(&g_eventMux);
        if (g_eventCount > 0) {
            ev = g_eventQueue[g_eventHead];
            g_eventHead = (g_eventHead + 1) % EVENT_QUEUE_CAPACITY;
            g_eventCount--;
            hasEvent = true;
        }
        portEXIT_CRITICAL(&g_eventMux);

        if (!hasEvent) {
            break;
        }

        switch (ev.type) {
            case DownstreamEventType::Connected:
                Serial.printf(
                    "[INFO] Downstream client connected: %s (%u/%u slots)\n",
                    ev.address.toString().c_str(),
                    ev.count,
                    MAX_DOWNSTREAM_CLIENTS
                );
                break;
            case DownstreamEventType::Disconnected:
                Serial.printf(
                    "[INFO] Downstream client disconnected: %s (reason=%d, %u/%u slots)\n",
                    ev.address.toString().c_str(),
                    ev.reason,
                    ev.count,
                    MAX_DOWNSTREAM_CLIENTS
                );
                break;
            case DownstreamEventType::Rejected:
                Serial.printf(
                    "[WARN] Downstream client rejected (slots full %u/%u): %s\n",
                    ev.count,
                    MAX_DOWNSTREAM_CLIENTS,
                    ev.address.toString().c_str()
                );
                break;
        }
    }
}

void syncAdvertisingState() {
    if (g_server == nullptr) {
        return;
    }
    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    if (adv == nullptr) {
        return;
    }

    const uint8_t count = g_server->getConnectedCount();
    if (count < MAX_DOWNSTREAM_CLIENTS) {
        if (adv->isAdvertising()) {
            g_advStartFailCount = 0;
            g_advWarned = false;
        } else if (adv->start()) {
            g_advStartFailCount = 0;
            g_advWarned = false;
        } else {
            if (g_advStartFailCount < UINT32_MAX) {
                g_advStartFailCount++;
            }
            if (!g_advWarned) {
                Serial.println("[WARN] Downstream advertising start failed");
                g_advWarned = true;
            }
            if (count == 0 && g_advStartFailCount >= MAX_CONSECUTIVE_ADV_START_FAILS) {
                Serial.println("[ERROR] Downstream advertising wedged with 0 clients; rebooting");
                delay(200);
                ESP.restart();
            }
        }
    } else {
        g_advStartFailCount = 0;
        if (adv->isAdvertising()) {
            adv->stop();
        }
    }
}

class DownstreamServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        // Keep NimBLE host task callback 100% heap-free and Serial-free;
        // legacy connectable advertising already stops automatically at the Link Layer on connect.
        const uint8_t count = pServer->getConnectedCount();
        if (count > MAX_DOWNSTREAM_CLIENTS) {
            pServer->disconnect(connInfo.getConnHandle());
            pushDownstreamEvent(DownstreamEventType::Rejected, connInfo.getAddress(), count);
            g_advDirty.store(true, std::memory_order_release);
            return;
        }
        pushDownstreamEvent(DownstreamEventType::Connected, connInfo.getAddress(), count);
        g_advDirty.store(true, std::memory_order_release);
    }

    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        const uint8_t count = pServer->getConnectedCount();
        pushDownstreamEvent(DownstreamEventType::Disconnected, connInfo.getAddress(), count, reason);
        g_advDirty.store(true, std::memory_order_release);
    }
};

DownstreamServerCallbacks g_serverCallbacks;

} // namespace

bool BridgeServer::begin() {
    if (initialized_) {
        return true;
    }

    g_server = NimBLEDevice::createServer();
    if (g_server == nullptr) {
        Serial.println("[ERROR] Failed to create NimBLE server");
        return false;
    }
    g_server->setCallbacks(&g_serverCallbacks);
    g_server->advertiseOnDisconnect(false);

    // 1. Cycling Power Service (0x1818)
    NimBLEService* cpsService = g_server->createService(NimBLEUUID(UUID_CPS_SERVICE));
    if (cpsService == nullptr) {
        Serial.println("[ERROR] Failed to allocate 0x1818 service");
        return false;
    }
    g_cpsMeasChar = cpsService->createCharacteristic(
        NimBLEUUID(UUID_CPS_MEASUREMENT),
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY
    );
    NimBLECharacteristic* cpsFeatureChar = cpsService->createCharacteristic(
        NimBLEUUID(UUID_CPS_FEATURE),
        NIMBLE_PROPERTY::READ
    );
    NimBLECharacteristic* sensorLocChar = cpsService->createCharacteristic(
        NimBLEUUID(UUID_SENSOR_LOCATION),
        NIMBLE_PROPERTY::READ
    );
    if (g_cpsMeasChar == nullptr || cpsFeatureChar == nullptr || sensorLocChar == nullptr) {
        Serial.println("[ERROR] Failed to allocate 0x1818 characteristics");
        return false;
    }
    g_cpsMeasChar->setValue(g_lastCpsPacket, CPS_MEASUREMENT_LEN);

    uint8_t featureBytes[4] = {
        static_cast<uint8_t>(CPS_FEATURE_VALUE & 0xFF),
        static_cast<uint8_t>((CPS_FEATURE_VALUE >> 8) & 0xFF),
        static_cast<uint8_t>((CPS_FEATURE_VALUE >> 16) & 0xFF),
        static_cast<uint8_t>((CPS_FEATURE_VALUE >> 24) & 0xFF)
    };
    cpsFeatureChar->setValue(featureBytes, sizeof(featureBytes));

    uint8_t sensorLoc = SENSOR_LOCATION_LEFT_CRANK;
    sensorLocChar->setValue(&sensorLoc, 1);

    if (!cpsService->start()) {
        Serial.println("[ERROR] Failed to start 0x1818 Cycling Power Service");
        return false;
    }

    // 2. Battery Service (0x180F) — required for Garmin watch compatibility
    NimBLEService* batService = g_server->createService(NimBLEUUID(UUID_BATTERY_SERVICE));
    if (batService == nullptr) {
        Serial.println("[ERROR] Failed to allocate 0x180F service");
        return false;
    }
    NimBLECharacteristic* batLevelChar = batService->createCharacteristic(
        NimBLEUUID(UUID_BATTERY_LEVEL),
        NIMBLE_PROPERTY::READ
    );
    if (batLevelChar == nullptr) {
        Serial.println("[ERROR] Failed to allocate 0x2A19 characteristic");
        return false;
    }
    uint8_t batLevel = BATTERY_LEVEL_USB_POWERED;
    batLevelChar->setValue(&batLevel, 1);
    if (!batService->start()) {
        Serial.println("[ERROR] Failed to start 0x180F Battery Service");
        return false;
    }

    // 3. Device Information Service (0x180A) — required for Garmin watch compatibility
    NimBLEService* disService = g_server->createService(NimBLEUUID(UUID_DEVICE_INFO_SERVICE));
    if (disService == nullptr) {
        Serial.println("[ERROR] Failed to allocate 0x180A service");
        return false;
    }
    NimBLECharacteristic* mfgChar = disService->createCharacteristic(
        NimBLEUUID(UUID_DIS_MANUFACTURER),
        NIMBLE_PROPERTY::READ
    );
    NimBLECharacteristic* modelChar = disService->createCharacteristic(
        NimBLEUUID(UUID_DIS_MODEL_NUMBER),
        NIMBLE_PROPERTY::READ
    );
    NimBLECharacteristic* serialChar = disService->createCharacteristic(
        NimBLEUUID(UUID_DIS_SERIAL_NUMBER),
        NIMBLE_PROPERTY::READ
    );
    NimBLECharacteristic* fwChar = disService->createCharacteristic(
        NimBLEUUID(UUID_DIS_FIRMWARE_REV),
        NIMBLE_PROPERTY::READ
    );
    if (mfgChar == nullptr || modelChar == nullptr || serialChar == nullptr || fwChar == nullptr) {
        Serial.println("[ERROR] Failed to allocate 0x180A characteristics");
        return false;
    }
    mfgChar->setValue(DIS_MANUFACTURER);
    modelChar->setValue(DIS_MODEL);

    char serialBuf[24];
    std::snprintf(
        serialBuf,
        sizeof(serialBuf),
        "%s",
        NimBLEDevice::getAddress().toString().c_str()
    );
    serialChar->setValue(serialBuf);
    fwChar->setValue(DIS_FIRMWARE_REV);

    if (!disService->start()) {
        Serial.println("[ERROR] Failed to start 0x180A Device Info Service");
        return false;
    }

    // Configure connectable advertising with Static Public MAC.
    // Scan response ensures name + 0x1818 UUID fit cleanly in 31-byte legacy PDUs (target watches/apps use active scan).
    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    if (adv == nullptr) {
        Serial.println("[ERROR] Failed to obtain NimBLE advertising handle");
        return false;
    }
    adv->enableScanResponse(true);
    adv->setName(BRIDGE_DEVICE_NAME);
    adv->addServiceUUID(NimBLEUUID(UUID_CPS_SERVICE));

    if (!adv->start()) {
        Serial.println("[ERROR] Failed to start initial downstream advertising");
        return false;
    }

    g_lastAdvCheckMs = millis();
    initialized_ = true;
    Serial.printf(
        "[INFO] Downstream GATT server started: name=%s mac=%s\n",
        BRIDGE_DEVICE_NAME,
        serialBuf
    );
    return true;
}

void BridgeServer::ensureAdvertising() {
    if (!initialized_) {
        return;
    }
    drainDownstreamEvents();
    const uint32_t now = millis();
    if (g_advDirty.exchange(false, std::memory_order_acq_rel) ||
        hasElapsedMs(now, g_lastAdvCheckMs, ADV_CHECK_INTERVAL_MS)) {
        g_lastAdvCheckMs = now;
        syncAdvertisingState();
    }
}

void BridgeServer::publishMeasurement(const uint8_t* data, size_t length) {
    if (!initialized_ || g_cpsMeasChar == nullptr || data == nullptr || length != CPS_MEASUREMENT_LEN) {
        return;
    }
    std::memcpy(g_lastCpsPacket, data, CPS_MEASUREMENT_LEN);
    g_cpsMeasChar->setValue(g_lastCpsPacket, CPS_MEASUREMENT_LEN);
    if (g_server != nullptr && g_server->getConnectedCount() > 0) {
        g_cpsMeasChar->notify();
    }
}

void BridgeServer::clearInstantaneousPower() {
    if (!initialized_ || g_cpsMeasChar == nullptr) {
        return;
    }
    // Update READ value to 0 W without notify(): avoids synthetic wheel/crank deltas that skew watch zero-averaging;
    // subscribed watches/apps handle upstream loss via their native sensor-dropout timeout.
    g_lastCpsPacket[2] = 0x00;
    g_lastCpsPacket[3] = 0x00;
    g_cpsMeasChar->setValue(g_lastCpsPacket, CPS_MEASUREMENT_LEN);
}

uint8_t BridgeServer::connectedCount() const {
    if (g_server == nullptr) {
        return 0;
    }
    return g_server->getConnectedCount();
}

} // namespace velospark
