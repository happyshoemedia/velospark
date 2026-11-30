package com.happyshoemedia.velospark.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CpsMeasurementEncoderTest {

    @Test
    fun testExactPacketSizeAndLittleEndianEncoding() {
        val powerWatts: Short = 150
        val wheelRevs = 1234L
        val wheelEventTime2048 = 45678
        val crankRevs = 567
        val crankEventTime1024 = 34567

        val bytes = CpsMeasurementEncoder.encode(
            powerWatts = powerWatts,
            cumulativeWheelRevs = wheelRevs,
            lastWheelEventTime2048 = wheelEventTime2048,
            cumulativeCrankRevs = crankRevs,
            lastCrankEventTime1024 = crankEventTime1024
        )

        val preallocated = ByteArray(CpsMeasurementEncoder.PACKET_SIZE)
        CpsMeasurementEncoder.encodeInto(
            dest = preallocated,
            powerWatts = powerWatts,
            cumulativeWheelRevs = wheelRevs,
            lastWheelEventTime2048 = wheelEventTime2048,
            cumulativeCrankRevs = crankRevs,
            lastCrankEventTime1024 = crankEventTime1024
        )
        assertArrayEquals(bytes, preallocated)
        assertEquals("Packet size must be exactly 14 bytes", 14, bytes.size)

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // 1. Flags (0x0030)
        val flags = buffer.short
        assertEquals(0x0030.toShort(), flags)

        // 2. Power Watts (150)
        val decodedWatts = buffer.short
        assertEquals(powerWatts, decodedWatts)

        // 3. Wheel Revs (1234)
        val decodedWheelRevs = buffer.int.toLong() and 0xFFFFFFFFL
        assertEquals(wheelRevs, decodedWheelRevs)

        // 4. Wheel Event Time (45678)
        val decodedWheelTime = buffer.short.toInt() and 0xFFFF
        assertEquals(wheelEventTime2048, decodedWheelTime)

        // 5. Crank Revs (567)
        val decodedCrankRevs = buffer.short.toInt() and 0xFFFF
        assertEquals(crankRevs, decodedCrankRevs)

        // 6. Crank Event Time (34567)
        val decodedCrankTime = buffer.short.toInt() and 0xFFFF
        assertEquals(crankEventTime1024, decodedCrankTime)
    }

    @Test
    fun test16BitRolloverHandling() {
        // Test values exceeding 65535 to verify rollover masking
        val bytes = CpsMeasurementEncoder.encode(
            powerWatts = 200,
            cumulativeWheelRevs = 0x100000002L, // > 32-bit int
            lastWheelEventTime2048 = 65536 + 120, // 65656 -> should be 120
            cumulativeCrankRevs = 65536 + 42,     // -> should be 42
            lastCrankEventTime1024 = 65536 + 350  // -> should be 350
        )

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x0030.toShort(), buffer.short) // Flags
        assertEquals(200.toShort(), buffer.short)   // Power

        val wheelRevs = buffer.int.toLong() and 0xFFFFFFFFL
        assertEquals(2L, wheelRevs)

        val wheelTime = buffer.short.toInt() and 0xFFFF
        assertEquals(120, wheelTime)

        val crankRevs = buffer.short.toInt() and 0xFFFF
        assertEquals(42, crankRevs)

        val crankTime = buffer.short.toInt() and 0xFFFF
        assertEquals(350, crankTime)
    }

    @Test
    fun testCyclingTelemetryIntegratorDeterministicTicks() {
        val integratorA = CyclingTelemetryIntegrator()
        val integratorB = CyclingTelemetryIntegrator()
        val outPacket = ByteArray(CpsMeasurementEncoder.PACKET_SIZE)

        // Tick 5 times deterministically at 150W, 60 RPM (1 rev per second)
        var lastSnapshot: CyclingTelemetryIntegrator.TelemetrySnapshot? = null
        for (i in 1..5) {
            val snap = integratorA.tickWith(watts = 150, rpm = 60.0, deltaSeconds = 1.0)
            integratorB.tickInto(watts = 150, rpm = 60.0, deltaSeconds = 1.0, outPacket = outPacket)
            assertArrayEquals(snap.encodedBytes, outPacket)
            assertEquals(snap, snap.copy(encodedBytes = outPacket.copyOf()))
            assertEquals(snap.hashCode(), snap.copy(encodedBytes = outPacket.copyOf()).hashCode())

            assertEquals(150.toShort(), snap.powerWatts)
            assertEquals(60.0, snap.cadenceRpm, 0.001)
            // Speed calculated from 150W (~19.08 mph)
            assertEquals(19.08, snap.speedMph, 0.05)
            assertEquals(14, snap.encodedBytes.size)
            lastSnapshot = snap
        }

        // At 60 RPM for 5 seconds, crank revs should equal 5
        assertEquals(5, lastSnapshot!!.cumulativeCrankRevs)
        assertTrue(lastSnapshot.cumulativeWheelRevs > 0)
    }

    @Test
    fun testFractionalEventTimeInterpolationAndCoasting() {
        val integrator = CyclingTelemetryIntegrator()

        // 75.0 RPM = 1.25 crank revs/sec
        val tick1 = integrator.tickWith(watts = 100, rpm = 75.0, deltaSeconds = 1.0)
        val tick2 = integrator.tickWith(watts = 100, rpm = 75.0, deltaSeconds = 1.0)

        val dCrank = tick2.cumulativeCrankRevs - tick1.cumulativeCrankRevs
        val dCrankTicks = (tick2.lastCrankEventTime1024 - tick1.lastCrankEventTime1024) and 0xFFFF
        val derivedRpm = (dCrank / (dCrankTicks / 1024.0)) * 60.0
        assertEquals(75.0, derivedRpm, 0.2)

        // Coasting at 0W / 0 RPM must hold cumulative revs and event times constant
        val coast = integrator.tickWith(watts = 0, rpm = 0.0, deltaSeconds = 1.0)
        assertEquals(tick2.cumulativeCrankRevs, coast.cumulativeCrankRevs)
        assertEquals(tick2.lastCrankEventTime1024, coast.lastCrankEventTime1024)
        assertEquals(tick2.cumulativeWheelRevs, coast.cumulativeWheelRevs)
        assertEquals(tick2.lastWheelEventTime2048, coast.lastWheelEventTime2048)
    }

    @Test
    fun testTimestampRolloverAndPowerClamp() {
        val integrator = CyclingTelemetryIntegrator()

        // Advance past 64 seconds so 1/1024 s (wraps at 64s) and 1/2048 s (wraps at 32s) roll over 65535
        var prevSnapshot = integrator.tickWith(watts = 50000, rpm = 90.0, deltaSeconds = 1.0)
        assertEquals(Short.MAX_VALUE, prevSnapshot.powerWatts)

        var sawWheelWrap = false
        var sawCrankWrap = false
        for (i in 1..70) {
            val next = integrator.tickWith(watts = 150, rpm = 90.0, deltaSeconds = 1.0)
            if (next.lastWheelEventTime2048 < prevSnapshot.lastWheelEventTime2048) sawWheelWrap = true
            if (next.lastCrankEventTime1024 < prevSnapshot.lastCrankEventTime1024) sawCrankWrap = true
            assertTrue(next.lastWheelEventTime2048 in 0..65535)
            assertTrue(next.lastCrankEventTime1024 in 0..65535)
            prevSnapshot = next
        }
        assertTrue("Expected wheel timestamp rollover mod 65536", sawWheelWrap)
        assertTrue("Expected crank timestamp rollover mod 65536", sawCrankWrap)
    }

    @Test
    fun testLongRunningRevolutionRolloverAndNonFiniteSanitization() {
        val integrator = CyclingTelemetryIntegrator()
        val packet = ByteArray(CpsMeasurementEncoder.PACKET_SIZE)

        // Non-finite or negative inputs must never poison state with NaN
        val badSnap = integrator.tickWith(watts = -50, rpm = Double.NaN, deltaSeconds = Double.NaN)
        assertEquals(0.toShort(), badSnap.powerWatts)
        assertEquals(0.0, badSnap.cadenceRpm, 0.0)
        assertEquals(0.0, badSnap.speedMph, 0.0)
        assertEquals(0, badSnap.cumulativeCrankRevs)

        // Excessive cadence from corrupted IPC must be clamped to MAX_CADENCE_RPM
        val clampedSnap = integrator.tickWith(watts = 150, rpm = 5000.0, deltaSeconds = 1.0)
        assertEquals(CyclingTelemetryIntegrator.MAX_CADENCE_RPM, clampedSnap.cadenceRpm, 0.0)
        integrator.reset()

        // Simulate > 65,536 crank revolutions (e.g. 120 RPM = 2 revs/sec for 33,000 seconds = 66,000 revs)
        for (i in 1..33_000) {
            integrator.tickInto(watts = 200, rpm = 120.0, deltaSeconds = 1.0, outPacket = packet)
        }
        // 66,000 mod 65,536 = 464
        assertEquals(66_000 and 0xFFFF, integrator.cumulativeCrankRevs)
        assertTrue(integrator.lastWheelEventTime2048 in 0..65535)
        assertTrue(integrator.lastCrankEventTime1024 in 0..65535)
    }

    @Test
    fun testVariableDeltaSecondsAndReset() {
        val integrator = CyclingTelemetryIntegrator()

        // 60 RPM = 1.0 rev/s over variable tick durations totaling 3.0 s -> 3 crank revs
        integrator.tickWith(watts = 150, rpm = 60.0, deltaSeconds = 1.05)
        integrator.tickWith(watts = 150, rpm = 60.0, deltaSeconds = 0.95)
        val snap = integrator.tickWith(watts = 150, rpm = 60.0, deltaSeconds = 1.00)

        assertEquals(3, snap.cumulativeCrankRevs)
        assertEquals(3 * 1024, snap.lastCrankEventTime1024)

        integrator.reset()
        assertEquals(0L, integrator.cumulativeWheelRevs)
        assertEquals(0, integrator.cumulativeCrankRevs)
        assertEquals(0, integrator.lastWheelEventTime2048)
        assertEquals(0, integrator.lastCrankEventTime1024)
        assertEquals(0.toShort(), integrator.lastPowerWatts)
        assertEquals(0.0, integrator.lastCadenceRpm, 0.0)
        assertEquals(0.0, integrator.lastSpeedMph, 0.0)
    }

    @Test
    fun test32BitWheelRevsRolloverAndNonPositiveCircumferenceGuard() {
        val zeroCirc = CyclingTelemetryIntegrator(wheelCircumferenceMeters = 0.0)
        val zeroSnap = zeroCirc.tickWith(watts = 150, rpm = 90.0, deltaSeconds = 1.0)
        assertEquals(0L, zeroSnap.cumulativeWheelRevs)
        assertEquals(0, zeroSnap.cumulativeCrankRevs)

        // Two large steps totaling > 2^32 wheel revolutions must wrap modulo 0x1_0000_0000L
        val integrator = CyclingTelemetryIntegrator()
        val first = integrator.tickWith(watts = 150, rpm = 90.0, deltaSeconds = 600_000_000.0)
        val second = integrator.tickWith(watts = 150, rpm = 90.0, deltaSeconds = 600_000_000.0)
        assertTrue(first.cumulativeWheelRevs in 1L..0xFFFFFFFFL)
        assertTrue(second.cumulativeWheelRevs in 0L..0xFFFFFFFFL)
        assertTrue(
            "Expected cumulativeWheelRevs to wrap across 32-bit boundary",
            second.cumulativeWheelRevs < first.cumulativeWheelRevs
        )
    }
}
