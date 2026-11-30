#pragma once

#include "bridge_server.h"
#include <cstdint>

namespace velospark {

/**
 * Upstream BLE GATT Central that discovers "VeloSparkS" (0x1818),
 * claims its single client slot, subscribes to 0x2A63 notifications,
 * and forwards 14-byte payloads to BridgeServer with self-healing
 * exponential-backoff recovery.
 */
class UpstreamClient {
public:
    explicit UpstreamClient(BridgeServer& server);
    UpstreamClient(const UpstreamClient&) = delete;
    UpstreamClient& operator=(const UpstreamClient&) = delete;

    void begin();
    void tick();

private:
    enum class State {
        Idle,
        Scanning,
        Subscribed,
        BackoffWait
    };

    void startScan();
    bool connectAndSubscribe();
    void scheduleBackoff(const char* reason, bool countFailure = true);
    void disconnectClientQuietly();
    void disconnectAndReset();

    BridgeServer& server_;
    State state_ = State::Idle;
    uint32_t backoffMs_ = 0;
    uint32_t stateEnteredMs_ = 0;
    uint32_t consecutiveFails_ = 0;
    uint32_t consecutiveScanStartFails_ = 0;
};

} // namespace velospark
