#include "upstream_client.h"
#include "ble_specs.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <algorithm>
#include <cstring>
#include <esp_task_wdt.h>

namespace velospark {

namespace {

// Shared synchronization between NimBLE host callbacks and main loop()
portMUX_TYPE g_packetMux = portMUX_INITIALIZER_UNLOCKED;
uint8_t g_pendingPacket[CPS_MEASUREMENT_LEN] = {0};
bool g_hasPendingPacket = false;
uint32_t g_lastPacketMs = 0;

portMUX_TYPE g_stateMux = portMUX_INITIALIZER_UNLOCKED;
NimBLEAddress g_targetAddress;
bool g_targetFound = false;
bool g_scanEnded = false;
bool g_upstreamDisconnected = false;
bool g_hasDisconnectLog = false;
int g_disconnectReason = 0;
bool g_suppressDisconnectLog = false;
bool g_disconnectPending = false;

NimBLEClient* g_client = nullptr;
NimBLEScan* g_scan = nullptr;
const NimBLEUUID kCpsServiceUuid(UUID_CPS_SERVICE);
const NimBLEUUID kCpsMeasurementUuid(UUID_CPS_MEASUREMENT);

void onUpstreamNotify(
    NimBLERemoteCharacteristic* /*pChar*/,
    uint8_t* pData,
    size_t length,
    bool /*isNotify*/
) {
    if (pData == nullptr || length != CPS_MEASUREMENT_LEN) {
        return;
    }
    const uint16_t flags = static_cast<uint16_t>(pData[0]) |
                           (static_cast<uint16_t>(pData[1]) << 8);
    if (flags != CPS_EXPECTED_FLAGS) {
        return;
    }

    const uint32_t nowMs = millis();
    portENTER_CRITICAL(&g_packetMux);
    std::memcpy(g_pendingPacket, pData, CPS_MEASUREMENT_LEN);
    g_hasPendingPacket = true;
    g_lastPacketMs = nowMs;
    portEXIT_CRITICAL(&g_packetMux);
}

class UpstreamScanCallbacks : public NimBLEScanCallbacks {
    void onResult(const NimBLEAdvertisedDevice* advertisedDevice) override {
        if (advertisedDevice == nullptr) {
            return;
        }
        bool alreadyFound = false;
        portENTER_CRITICAL(&g_stateMux);
        alreadyFound = g_targetFound;
        portEXIT_CRITICAL(&g_stateMux);
        if (alreadyFound) {
            return;
        }

        if (!advertisedDevice->haveServiceUUID() ||
            !advertisedDevice->isAdvertisingService(kCpsServiceUuid)) {
            return;
        }
        if (!advertisedDevice->haveName() ||
            advertisedDevice->getName() != CONSOLE_DEVICE_NAME) {
            return;
        }

        // Latch address only; loopTask owns NimBLEScan::stop() to prevent cross-task scan races
        const NimBLEAddress candidateAddr = advertisedDevice->getAddress();
        portENTER_CRITICAL(&g_stateMux);
        if (!g_targetFound) {
            g_targetAddress = candidateAddr;
            g_targetFound = true;
        }
        portEXIT_CRITICAL(&g_stateMux);
    }

    void onScanEnd(const NimBLEScanResults& /*results*/, int /*reason*/) override {
        portENTER_CRITICAL(&g_stateMux);
        g_scanEnded = true;
        portEXIT_CRITICAL(&g_stateMux);
    }
};

class UpstreamClientCallbacks : public NimBLEClientCallbacks {
    void onConnect(NimBLEClient* pClient) override {
        // Clear any stale disconnect state from prior attempts in strict NimBLE GAP FIFO order
        portENTER_CRITICAL(&g_stateMux);
        if (pClient == g_client) {
            g_upstreamDisconnected = false;
            g_hasDisconnectLog = false;
            g_suppressDisconnectLog = false;
            g_disconnectPending = false;
        }
        portEXIT_CRITICAL(&g_stateMux);
    }

    void onDisconnect(NimBLEClient* pClient, int reason) override {
        // Defer Serial logging to loopTask to keep NimBLE host task callback heap-free and non-blocking;
        // ignore delayed callbacks from superseded clients awaiting deleteOnDisconnect.
        portENTER_CRITICAL(&g_stateMux);
        if (pClient == g_client) {
            g_upstreamDisconnected = true;
            g_disconnectPending = false;
            if (!g_suppressDisconnectLog) {
                g_disconnectReason = reason;
                g_hasDisconnectLog = true;
            }
            g_suppressDisconnectLog = false;
        }
        portEXIT_CRITICAL(&g_stateMux);
    }
};

UpstreamScanCallbacks g_scanCallbacks;
UpstreamClientCallbacks g_clientCallbacks;

void resetWatchdogIfActive() {
    if (esp_task_wdt_status(nullptr) == ESP_OK) {
        esp_task_wdt_reset();
    }
}

} // namespace

UpstreamClient::UpstreamClient(BridgeServer& server)
    : server_(server), backoffMs_(RECONNECT_MIN_DELAY_MS) {}

void UpstreamClient::begin() {
    g_scan = NimBLEDevice::getScan();
    if (g_scan == nullptr) {
        scheduleBackoff("scanner unavailable");
        return;
    }
    g_scan->setScanCallbacks(&g_scanCallbacks, false);
    g_scan->setActiveScan(true);
    g_scan->setInterval(SCAN_INTERVAL_MS);
    g_scan->setWindow(SCAN_ACTIVE_WINDOW_MS);
    g_scan->setMaxResults(0); // Do not cache scan results in RAM

    startScan();
}

void UpstreamClient::startScan() {
    if (g_scan == nullptr) {
        scheduleBackoff("scanner unavailable");
        return;
    }

    if (g_scan->isScanning()) {
        g_scan->stop();
    }

    portENTER_CRITICAL(&g_stateMux);
    g_targetFound = false;
    g_scanEnded = false;
    g_upstreamDisconnected = false;
    g_suppressDisconnectLog = false;
    portEXIT_CRITICAL(&g_stateMux);

    if (g_scan->start(SCAN_WINDOW_MS, false, true)) {
        consecutiveScanStartFails_ = 0;
        state_ = State::Scanning;
        stateEnteredMs_ = millis();
    } else {
        if (consecutiveScanStartFails_ < UINT32_MAX) {
            consecutiveScanStartFails_++;
        }
        if ((consecutiveScanStartFails_ >= MAX_CONSECUTIVE_SCAN_START_FAILS &&
             server_.connectedCount() == 0) ||
            consecutiveScanStartFails_ >= MAX_CONSECUTIVE_SCAN_START_FAILS_FORCE_REBOOT) {
            Serial.println("[ERROR] BLE scanner wedged; rebooting to recover");
            delay(200);
            ESP.restart();
        }
        scheduleBackoff("scan start failed");
    }
}

void UpstreamClient::disconnectClientQuietly() {
    if (g_client != nullptr && g_client->isConnected()) {
        bool shouldDisconnect = false;
        portENTER_CRITICAL(&g_stateMux);
        if (!g_upstreamDisconnected) {
            g_suppressDisconnectLog = true;
            g_disconnectPending = true;
            shouldDisconnect = true;
        }
        portEXIT_CRITICAL(&g_stateMux);
        if (shouldDisconnect && !g_client->disconnect()) {
            portENTER_CRITICAL(&g_stateMux);
            g_disconnectPending = false;
            g_suppressDisconnectLog = false;
            portEXIT_CRITICAL(&g_stateMux);
        }
    }
}

bool UpstreamClient::connectAndSubscribe() {
    if (g_scan != nullptr && g_scan->isScanning()) {
        g_scan->stop(); // setMaxResults(0) stores 0 entries; stop() clears scan state
    }

    NimBLEAddress addr;
    portENTER_CRITICAL(&g_stateMux);
    addr = g_targetAddress;
    g_targetFound = false;
    portEXIT_CRITICAL(&g_stateMux);

    Serial.printf("[INFO] Connecting to %s (%s)\n", CONSOLE_DEVICE_NAME, addr.toString().c_str());

    bool disconnectPending = false;
    portENTER_CRITICAL(&g_stateMux);
    disconnectPending = g_disconnectPending;
    portEXIT_CRITICAL(&g_stateMux);

    if (g_client == nullptr) {
        NimBLEClient* newClient = NimBLEDevice::createClient();
        if (newClient == nullptr) {
            Serial.println("[ERROR] Failed to create NimBLE client");
            return false;
        }
        newClient->setClientCallbacks(&g_clientCallbacks, false);
        newClient->setConnectionParams(
            UPSTREAM_CONN_MIN_ITVL,
            UPSTREAM_CONN_MAX_ITVL,
            UPSTREAM_CONN_LATENCY,
            UPSTREAM_SUPERVISION_TIMEOUT
        );
        newClient->setConnectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS);
        portENTER_CRITICAL(&g_stateMux);
        g_client = newClient;
        portEXIT_CRITICAL(&g_stateMux);
    } else if (g_client->isConnected() || disconnectPending) {
        // Recreate client rather than racing a CONNECTED/DISCONNECTING link with an immediate connect()
        NimBLEClient* oldClient = g_client;
        portENTER_CRITICAL(&g_stateMux);
        g_client = nullptr;
        g_disconnectPending = false;
        portEXIT_CRITICAL(&g_stateMux);
        NimBLEDevice::deleteClient(oldClient);
        return false;
    }

    portENTER_CRITICAL(&g_stateMux);
    g_upstreamDisconnected = false;
    g_suppressDisconnectLog = false;
    portEXIT_CRITICAL(&g_stateMux);

    // Synchronous connect/discovery avoids NimBLE async-connect callback races;
    // WDT is fed and downstream advertising synced between steps (WDT 45 s > 30 s ATT timeout).
    resetWatchdogIfActive();
    server_.ensureAdvertising();
    if (!g_client->connect(addr)) {
        Serial.printf("[WARN] Connect failed to %s\n", addr.toString().c_str());
        return false;
    }

    resetWatchdogIfActive();
    server_.ensureAdvertising();
    NimBLERemoteService* cpsSvc = g_client->getService(kCpsServiceUuid);
    if (cpsSvc == nullptr) {
        Serial.println("[WARN] Upstream 0x1818 service missing");
        disconnectClientQuietly();
        return false;
    }

    resetWatchdogIfActive();
    server_.ensureAdvertising();
    NimBLERemoteCharacteristic* measChar = cpsSvc->getCharacteristic(kCpsMeasurementUuid);
    if (measChar == nullptr || !measChar->canNotify()) {
        Serial.println("[WARN] Upstream 0x2A63 characteristic missing or not notifiable");
        disconnectClientQuietly();
        return false;
    }

    // Clear stale packet state BEFORE enabling CCCD so an immediate first notification is not wiped
    const uint32_t preSubMs = millis();
    portENTER_CRITICAL(&g_packetMux);
    g_hasPendingPacket = false;
    g_lastPacketMs = preSubMs;
    portEXIT_CRITICAL(&g_packetMux);

    resetWatchdogIfActive();
    server_.ensureAdvertising();
    if (!measChar->subscribe(true, onUpstreamNotify, true)) {
        Serial.println("[WARN] Failed to subscribe to 0x2A63 CCCD");
        disconnectClientQuietly();
        return false;
    }

    bool droppedDuringSubscribe = false;
    portENTER_CRITICAL(&g_stateMux);
    droppedDuringSubscribe = g_upstreamDisconnected;
    portEXIT_CRITICAL(&g_stateMux);
    if (droppedDuringSubscribe || !g_client->isConnected()) {
        Serial.println("[WARN] Upstream link dropped during 0x2A63 subscription");
        disconnectClientQuietly();
        return false;
    }

    const uint32_t postSubMs = millis();
    portENTER_CRITICAL(&g_packetMux);
    if (!g_hasPendingPacket) {
        g_lastPacketMs = postSubMs;
    }
    portEXIT_CRITICAL(&g_packetMux);

    consecutiveFails_ = 0;
    backoffMs_ = RECONNECT_MIN_DELAY_MS;
    state_ = State::Subscribed;
    stateEnteredMs_ = millis();
    Serial.printf("[INFO] Subscribed to %s 0x2A63 notifications\n", CONSOLE_DEVICE_NAME);
    return true;
}

void UpstreamClient::scheduleBackoff(const char* reason, bool countFailure) {
    if (countFailure) {
        if (consecutiveFails_ < UINT32_MAX) {
            consecutiveFails_++;
        }
        Serial.printf(
            "[WARN] Upstream recovery (%s); retrying in %lu ms (attempt %lu)\n",
            reason,
            static_cast<unsigned long>(backoffMs_),
            static_cast<unsigned long>(consecutiveFails_)
        );

        if ((consecutiveFails_ % MAX_CONSECUTIVE_CONNECT_FAILS) == 0 && g_client != nullptr) {
            NimBLEClient* oldClient = g_client;
            portENTER_CRITICAL(&g_stateMux);
            g_client = nullptr;
            g_disconnectPending = false;
            portEXIT_CRITICAL(&g_stateMux);
            NimBLEDevice::deleteClient(oldClient);
        }
    } else {
        Serial.printf(
            "[WARN] Upstream recovery (%s); retrying in %lu ms\n",
            reason,
            static_cast<unsigned long>(backoffMs_)
        );
    }

    state_ = State::BackoffWait;
    stateEnteredMs_ = millis();
}

void UpstreamClient::disconnectAndReset() {
    disconnectClientQuietly();
    portENTER_CRITICAL(&g_packetMux);
    g_hasPendingPacket = false;
    portEXIT_CRITICAL(&g_packetMux);
    server_.clearInstantaneousPower();
}

void UpstreamClient::tick() {
    // 1. Snapshot callback flags, deferred disconnect log & pending 0x2A63 payload
    bool targetFound = false;
    bool scanEnded = false;
    bool disconnected = false;
    bool logDisconnect = false;
    int disconnectReason = 0;
    portENTER_CRITICAL(&g_stateMux);
    targetFound = g_targetFound;
    scanEnded = g_scanEnded;
    disconnected = g_upstreamDisconnected;
    if (g_hasDisconnectLog) {
        logDisconnect = true;
        disconnectReason = g_disconnectReason;
        g_hasDisconnectLog = false;
    }
    portEXIT_CRITICAL(&g_stateMux);

    if (logDisconnect) {
        Serial.printf(
            "[WARN] Upstream %s disconnected (reason=%d)\n",
            CONSOLE_DEVICE_NAME,
            disconnectReason
        );
    }

    uint8_t packet[CPS_MEASUREMENT_LEN];
    bool hasPacket = false;
    portENTER_CRITICAL(&g_packetMux);
    if (g_hasPendingPacket) {
        std::memcpy(packet, g_pendingPacket, CPS_MEASUREMENT_LEN);
        g_hasPendingPacket = false;
        hasPacket = true;
    }
    const uint32_t lastPktMs = g_lastPacketMs;
    portEXIT_CRITICAL(&g_packetMux);

    if (hasPacket && state_ == State::Subscribed && !disconnected) {
        server_.publishMeasurement(packet, CPS_MEASUREMENT_LEN);
    }

    const uint32_t now = millis();

    switch (state_) {
        case State::Idle:
            startScan();
            break;

        case State::Scanning:
            if (targetFound) {
                if (!connectAndSubscribe()) {
                    scheduleBackoff("connect/subscribe failed");
                }
            } else if (scanEnded || hasElapsedMs(now, stateEnteredMs_, SCAN_WINDOW_MS + 1000)) {
                if (g_scan != nullptr && g_scan->isScanning()) {
                    g_scan->stop();
                }
                scheduleBackoff("VeloSpark not found", false);
            }
            break;

        case State::Subscribed:
            if (disconnected || g_client == nullptr || !g_client->isConnected()) {
                disconnectAndReset();
                backoffMs_ = RECONNECT_MIN_DELAY_MS;
                scheduleBackoff("link lost");
            } else if (hasElapsedMs(now, lastPktMs, UPSTREAM_STALE_TIMEOUT_MS)) {
                Serial.println("[WARN] Upstream 0x2A63 feed stale; resetting link");
                disconnectAndReset();
                backoffMs_ = RECONNECT_MIN_DELAY_MS;
                scheduleBackoff("stale feed");
            }
            break;

        case State::BackoffWait:
            if (hasElapsedMs(now, stateEnteredMs_, backoffMs_)) {
                backoffMs_ = std::min<uint32_t>(backoffMs_ * 2U, RECONNECT_MAX_DELAY_MS);
                startScan();
            }
            break;
    }
}

} // namespace velospark
