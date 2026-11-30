package com.happyshoemedia.velospark.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerSpeedModelTest {

    @Test
    fun testZeroNegativeOrNonFiniteWatts() {
        assertEquals(0.0, PowerSpeedModel.powerToSpeedMph(0.0), 0.0001)
        assertEquals(0.0, PowerSpeedModel.powerToSpeedMph(-10.0), 0.0001)
        assertEquals(0.0, PowerSpeedModel.powerToSpeedMph(Double.NaN), 0.0001)
        assertEquals(0.0, PowerSpeedModel.powerToSpeedMph(Double.POSITIVE_INFINITY), 0.0001)
        assertEquals(0.0, PowerSpeedModel.powerToSpeedMph(Double.NEGATIVE_INFINITY), 0.0001)
        assertEquals(0.0, PowerSpeedModel.powerToSpeedMps(0.0), 0.0001)
    }

    @Test
    fun testLowPowerRegimeBelow26WAndRegimeTransition() {
        // At 16 Watts (r = 4.0):
        // speed = 0.057 - 0.172*4 + 0.759*(16) - 0.079*(64) = 6.457 mph
        val speed16W = PowerSpeedModel.powerToSpeedMph(16.0)
        assertEquals(6.457, speed16W, 0.01)

        // Verify monotonic transition across the 26W piecewise boundary (~8.44 mph -> ~8.69 mph)
        val below26W = PowerSpeedModel.powerToSpeedMph(25.999)
        val at26W = PowerSpeedModel.powerToSpeedMph(26.0)
        assertEquals(8.441, below26W, 0.01)
        assertEquals(8.689, at26W, 0.01)
        assertTrue("Speed across 26W boundary must increase monotonically", at26W > below26W)
    }

    @Test
    fun testAerodynamicRegimeAbove26W() {
        // At 150 Watts baseline (~19.08 mph):
        val speed150W = PowerSpeedModel.powerToSpeedMph(150.0)
        assertEquals(19.08, speed150W, 0.05)

        // At 200 Watts:
        val speed200W = PowerSpeedModel.powerToSpeedMph(200.0)
        assertTrue("Speed at 200W should be higher than 150W", speed200W > speed150W)
        assertEquals(21.27, speed200W, 0.05)
    }

    @Test
    fun testMpsConversion() {
        val speedMph = PowerSpeedModel.powerToSpeedMph(150.0)
        val speedMps = PowerSpeedModel.powerToSpeedMps(150.0)
        assertEquals(speedMph * 0.44704, speedMps, 0.0001)
    }
}
