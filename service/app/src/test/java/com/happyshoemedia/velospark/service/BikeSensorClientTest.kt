package com.happyshoemedia.velospark.service

import com.happyshoemedia.velospark.ble.CyclingTelemetryIntegrator
import org.junit.Assert.assertEquals
import org.junit.Test

class BikeSensorClientTest {

    @Test
    fun testResolveTelemetrySampleRoundingClampingAndStaleness() {
        val out = BikeSensorClient.TelemetrySample()

        // Null snapshot -> zeroes
        BikeSensorClient.resolveTelemetrySample(snap = null, nowElapsedMs = 5_000L, out = out)
        assertEquals(0, out.watts)
        assertEquals(0.0, out.rpm, 0.0)

        // Fresh snapshot (<= 3000 ms) rounds centiwatts and clamps negative/excess values
        val fresh = BikeSensorClient.BikeTelemetry(
            rpm = 92L,
            powerCentiWatts = 15_050L, // 150.50 W -> rounds to 151 W
            updatedElapsedMs = 10_000L
        )
        BikeSensorClient.resolveTelemetrySample(snap = fresh, nowElapsedMs = 13_000L, out = out)
        assertEquals(151, out.watts)
        assertEquals(92.0, out.rpm, 0.0)

        // Negative centiwatts and excessive RPM are clamped
        val extreme = BikeSensorClient.BikeTelemetry(
            rpm = 999L,
            powerCentiWatts = -500L,
            updatedElapsedMs = 10_000L
        )
        BikeSensorClient.resolveTelemetrySample(snap = extreme, nowElapsedMs = 11_000L, out = out)
        assertEquals(0, out.watts)
        assertEquals(CyclingTelemetryIntegrator.MAX_CADENCE_RPM, out.rpm, 0.0)

        // Stale snapshot (> 3000 ms) -> zeroes
        BikeSensorClient.resolveTelemetrySample(snap = fresh, nowElapsedMs = 13_001L, out = out)
        assertEquals(0, out.watts)
        assertEquals(0.0, out.rpm, 0.0)
    }
}
