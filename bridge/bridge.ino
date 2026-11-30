#include "ble_specs.h"
#include "bridge_server.h"
#include "upstream_client.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <esp_idf_version.h>
#include <esp_task_wdt.h>

#if defined(CONFIG_BT_NIMBLE_MAX_CONNECTIONS) && (CONFIG_BT_NIMBLE_MAX_CONNECTIONS < 6)
#error "CONFIG_BT_NIMBLE_MAX_CONNECTIONS < 6 — run build.ps1 or build.sh to apply the nimconfig.h patch before flashing ESP32-S3"
#endif

namespace {

velospark::BridgeServer g_bridgeServer;
velospark::UpstreamClient g_upstreamClient(g_bridgeServer);
bool g_wdtActive = false;

void initWatchdog() {
#if ESP_IDF_VERSION >= ESP_IDF_VERSION_VAL(5, 0, 0)
    esp_task_wdt_config_t wdtConfig{};
    wdtConfig.timeout_ms = velospark::WDT_TIMEOUT_MS;
    wdtConfig.idle_core_mask = (1U << portNUM_PROCESSORS) - 1U;
    wdtConfig.trigger_panic = true;
    esp_err_t err = esp_task_wdt_reconfigure(&wdtConfig);
    if (err == ESP_ERR_INVALID_STATE) {
        err = esp_task_wdt_init(&wdtConfig);
    }
    if (err != ESP_OK) {
        Serial.printf("[WARN] Task WDT init/reconfigure failed (err=%d)\n", static_cast<int>(err));
        return;
    }
    if (esp_task_wdt_status(nullptr) == ESP_ERR_NOT_FOUND) {
        if (esp_task_wdt_add(nullptr) != ESP_OK) {
            Serial.println("[WARN] Failed to subscribe loopTask to Task WDT");
            return;
        }
    }
    g_wdtActive = true;
#else
    if (esp_task_wdt_init(velospark::WDT_TIMEOUT_MS / 1000, true) != ESP_OK) {
        Serial.println("[WARN] Task WDT init failed");
        return;
    }
    if (esp_task_wdt_status(nullptr) == ESP_ERR_NOT_FOUND) {
        if (esp_task_wdt_add(nullptr) != ESP_OK) {
            Serial.println("[WARN] Failed to subscribe loopTask to Task WDT");
            return;
        }
    }
    g_wdtActive = true;
#endif
}

} // namespace

void setup() {
    // Non-blocking USB Serial: never block on !Serial or full HWCDC/USBCDC TX FIFO on a 5V wall adapter
    Serial.begin(115200);
#if defined(ARDUINO_USB_CDC_ON_BOOT) && ARDUINO_USB_CDC_ON_BOOT
    Serial.setTxTimeoutMs(1);
#endif
    delay(200);
    Serial.println("[INFO] VeloSpark Bridge booting (ESP32-S3)");

    initWatchdog();

    // Initialize NimBLE with ESP32-S3's factory-burned Static Public MAC
    if (!NimBLEDevice::init(velospark::BRIDGE_DEVICE_NAME)) {
        Serial.println("[ERROR] NimBLE init failed; rebooting");
        delay(1000);
        ESP.restart();
    }
    NimBLEDevice::setOwnAddrType(BLE_OWN_ADDR_PUBLIC);
    NimBLEDevice::setPower(velospark::BLE_TX_POWER_DBM);
    NimBLEDevice::setMTU(velospark::BLE_PREFERRED_MTU);

    if (!g_bridgeServer.begin()) {
        Serial.println("[ERROR] Downstream GATT server init failed; rebooting");
        delay(1000);
        ESP.restart();
    }

    g_upstreamClient.begin();
}

void loop() {
    if (g_wdtActive) {
        esp_task_wdt_reset();
    }

    g_upstreamClient.tick();
    g_bridgeServer.ensureAdvertising();

    delay(10);
}
