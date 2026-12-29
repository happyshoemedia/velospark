package com.happyshoemedia.velospark.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideSessionTrackerTest {

    @Test
    fun testAccumulatesOutputDistanceAndAverages() {
        val tracker = RideSessionTracker(
            autoHideIdleSeconds = 20.0,
            autoResetIdleSeconds = 300.0,
            showDebounceTicks = 1
        )
        assertFalse(tracker.isOverlayVisible)

        // 10 seconds at 200 W, 85 RPM, 45% resistance, 21.3 mph
        repeat(10) {
            tracker.tick(watts = 200, rpm = 85.0, resistance = 45, speedMph = 21.3, deltaSeconds = 1.0)
        }
        assertTrue(tracker.isOverlayVisible)
        assertEquals(10.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(2.0, tracker.totalOutputKj, 1e-6) // 200 W * 10 s = 2000 J = 2.0 kJ
        assertEquals(21.3 * (10.0 / 3600.0), tracker.distanceMiles, 1e-6)
        assertEquals(200.0, tracker.avgWatts, 1e-6)
        assertEquals(85.0, tracker.avgRpm, 1e-6)
        assertEquals(45.0, tracker.avgResistance, 1e-6)
        assertEquals(21.3, tracker.avgSpeedMph, 1e-6)
    }

    @Test
    fun testAutoHideAndAutoResetAfterLongIdle() {
        val tracker = RideSessionTracker(
            autoHideIdleSeconds = 5.0,
            autoResetIdleSeconds = 15.0,
            showDebounceTicks = 1
        )

        tracker.tick(watts = 150, rpm = 80.0, resistance = 40, speedMph = 19.0, deltaSeconds = 1.0)
        assertTrue(tracker.isOverlayVisible)
        assertEquals(0, tracker.autoHideCountdownSeconds)

        // 4 seconds idle -> still visible, elapsed time auto-paused at 1.0 s, countdown drops 4 -> 3 -> 2 -> 1
        repeat(4) { i ->
            tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
            assertEquals(4 - i, tracker.autoHideCountdownSeconds)
            assertEquals(1.0, tracker.elapsedSeconds, 1e-6)
        }
        assertTrue(tracker.isOverlayVisible)

        // 5th idle second -> auto-hides, elapsed remains paused at 1.0 s, countdown returns to 0
        tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
        assertFalse(tracker.isOverlayVisible)
        assertEquals(0, tracker.autoHideCountdownSeconds)
        assertEquals(1.0, tracker.elapsedSeconds, 1e-6)

        // Resume before autoResetIdleSeconds -> preserves elapsed time and kJ
        tracker.tick(watts = 150, rpm = 80.0, resistance = 40, speedMph = 19.0, deltaSeconds = 1.0)
        assertTrue(tracker.isOverlayVisible)
        assertEquals(2.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(0.30, tracker.totalOutputKj, 1e-6)

        // Idle >= 15 seconds -> next pedal stroke resets session
        repeat(15) {
            tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
        }
        assertFalse(tracker.isOverlayVisible)

        tracker.tick(watts = 100, rpm = 70.0, resistance = 30, speedMph = 16.2, deltaSeconds = 1.0)
        assertTrue(tracker.isOverlayVisible)
        assertEquals(1.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(0.10, tracker.totalOutputKj, 1e-6)
        assertEquals(100.0, tracker.avgWatts, 1e-6)
    }

    @Test
    fun testDozeWakeupAutoResetsWithoutIntegratingSleepGap() {
        val tracker = RideSessionTracker(
            autoHideIdleSeconds = 30.0,
            autoResetIdleSeconds = 300.0,
            showDebounceTicks = 1
        )

        // Ride for 10 seconds at 200 W
        repeat(10) {
            tracker.tick(watts = 200, rpm = 80.0, resistance = 40, speedMph = 21.3, deltaSeconds = 1.0)
        }
        assertEquals(2.0, tracker.totalOutputKj, 1e-6)

        // Stop pedaling for 30 s so overlay auto-hides
        tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 30.0)
        assertFalse(tracker.isOverlayVisible)

        // Tablet sleeps in Doze for 10 hours (36,000 s) and wakes directly into pedaling
        tracker.tick(watts = 100, rpm = 70.0, resistance = 30, speedMph = 16.2, deltaSeconds = 36_000.0)
        assertTrue(tracker.isOverlayVisible)
        assertEquals(1.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(0.10, tracker.totalOutputKj, 1e-6)
        assertEquals(100.0, tracker.avgWatts, 1e-6)
    }

    @Test
    fun testPartialIdlePlusDozeGapTriggersAutoReset() {
        val tracker = RideSessionTracker(
            autoHideIdleSeconds = 30.0,
            autoResetIdleSeconds = 300.0,
            showDebounceTicks = 1
        )

        // Ride for 10 seconds at 200 W
        repeat(10) {
            tracker.tick(watts = 200, rpm = 80.0, resistance = 40, speedMph = 21.3, deltaSeconds = 1.0)
        }
        assertEquals(2.0, tracker.totalOutputKj, 1e-6)

        // Accumulate 250 s of normal idle ticks (overlay hides at 30 s)
        repeat(250) {
            tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
        }
        assertFalse(tracker.isOverlayVisible)

        // Doze pauses ticks for 60 s (total idle = 310 s >= 300 s) and wakes directly into pedaling
        tracker.tick(watts = 120, rpm = 75.0, resistance = 35, speedMph = 17.5, deltaSeconds = 60.0)
        assertTrue(tracker.isOverlayVisible)
        assertEquals(1.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(0.12, tracker.totalOutputKj, 1e-6)
        assertEquals(120.0, tracker.avgWatts, 1e-6)
    }

    @Test
    fun testResetWhileStoppedKeepsOverlayVisibleUntilAutoHide() {
        val tracker = RideSessionTracker(
            autoHideIdleSeconds = 30.0,
            autoResetIdleSeconds = 300.0,
            showDebounceTicks = 1
        )

        // Ride for 10 seconds then stop for 5 seconds
        repeat(10) {
            tracker.tick(watts = 200, rpm = 80.0, resistance = 40, speedMph = 21.3, deltaSeconds = 1.0)
        }
        repeat(5) {
            tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
        }
        assertTrue(tracker.isOverlayVisible)

        // Tap RESET while stopped -> zeroes totals, stays visible, restarts 30 s countdown
        tracker.reset()
        assertTrue(tracker.isOverlayVisible)
        assertEquals(0.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(0.0, tracker.totalOutputKj, 1e-6)
        assertEquals(0, tracker.autoHideCountdownSeconds)

        // After 29 idle seconds, still visible with 1 s left
        repeat(29) {
            tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
        }
        assertTrue(tracker.isOverlayVisible)
        assertEquals(1, tracker.autoHideCountdownSeconds)

        // 30th idle second auto-hides the overlay
        tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
        assertFalse(tracker.isOverlayVisible)
    }

    @Test
    fun testResumeShortlyAfterAutoHideCreditsSingleSecond() {
        val tracker = RideSessionTracker(
            autoHideIdleSeconds = 30.0,
            autoResetIdleSeconds = 300.0,
            showDebounceTicks = 1
        )

        repeat(10) {
            tracker.tick(watts = 200, rpm = 80.0, resistance = 40, speedMph = 21.3, deltaSeconds = 1.0)
        }
        repeat(30) {
            tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 1.0)
        }
        assertFalse(tracker.isOverlayVisible)

        // Resume 4.0 s after auto-hide: should credit 1.0 s active, not 4.0 s
        tracker.tick(watts = 150, rpm = 75.0, resistance = 35, speedMph = 18.0, deltaSeconds = 4.0)
        assertTrue(tracker.isOverlayVisible)
        assertEquals(11.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(2.15, tracker.totalOutputKj, 1e-6)
    }

    @Test
    fun testOverlayDisabledClearsVisibilityAndSessionTotals() {
        val tracker = RideSessionTracker(
            autoHideIdleSeconds = 30.0,
            autoResetIdleSeconds = 300.0,
            showDebounceTicks = 1
        )

        repeat(10) {
            tracker.tick(watts = 200, rpm = 80.0, resistance = 40, speedMph = 21.3, deltaSeconds = 1.0)
        }
        assertTrue(tracker.isOverlayVisible)

        tracker.onOverlayDisabled()
        assertFalse(tracker.isOverlayVisible)
        assertFalse(tracker.hasRideStarted)
        assertEquals(0.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(0.0, tracker.totalOutputKj, 1e-6)

        // Idle tick after re-enabling does not pop up the overlay
        tracker.tick(watts = 0, rpm = 0.0, resistance = -1, speedMph = 0.0, deltaSeconds = 0.0)
        assertFalse(tracker.isOverlayVisible)
    }

    @Test
    fun testDefaultDebounceIgnoresSingleTickSensorSpikes() {
        val tracker = RideSessionTracker()
        assertFalse(tracker.isOverlayVisible)
        assertFalse(tracker.isPendingShow)

        // Single stray non-zero spike does not show overlay or start ride
        tracker.tick(watts = 25, rpm = 15.0, resistance = 30, speedMph = 5.0, deltaSeconds = 1.0)
        assertFalse(tracker.isOverlayVisible)
        assertTrue(tracker.isPendingShow)
        assertFalse(tracker.hasRideStarted)

        // Next idle tick clears pending state
        tracker.tick(watts = 0, rpm = 0.0, resistance = 30, speedMph = 0.0, deltaSeconds = 1.0)
        assertFalse(tracker.isOverlayVisible)
        assertFalse(tracker.isPendingShow)

        // Another isolated stray spike hours later still does not show overlay
        tracker.tick(watts = 25, rpm = 15.0, resistance = 30, speedMph = 5.0, deltaSeconds = 7200.0)
        assertFalse(tracker.isOverlayVisible)
        assertTrue(tracker.isPendingShow)
        tracker.tick(watts = 0, rpm = 0.0, resistance = 30, speedMph = 0.0, deltaSeconds = 1.0)
        assertFalse(tracker.isOverlayVisible)
        assertFalse(tracker.isPendingShow)

        // Two consecutive pedaling ticks show the overlay
        tracker.tick(watts = 150, rpm = 75.0, resistance = 35, speedMph = 18.0, deltaSeconds = 1.0)
        assertFalse(tracker.isOverlayVisible)
        assertTrue(tracker.isPendingShow)
        tracker.tick(watts = 160, rpm = 78.0, resistance = 35, speedMph = 18.5, deltaSeconds = 1.0)
        assertTrue(tracker.isOverlayVisible)
        assertFalse(tracker.isPendingShow)
        assertTrue(tracker.hasRideStarted)
        assertEquals(1.0, tracker.elapsedSeconds, 1e-6)
    }

    @Test
    fun testDebouncedDozeWakeupStillAutoResetsTotals() {
        val tracker = RideSessionTracker(autoHideIdleSeconds = 30.0, autoResetIdleSeconds = 300.0)

        // Start ride (2 ticks to show + 4 more ticks = 5 s elapsed)
        repeat(6) {
            tracker.tick(watts = 200, rpm = 80.0, resistance = 40, speedMph = 21.3, deltaSeconds = 1.0)
        }
        assertTrue(tracker.isOverlayVisible)
        assertEquals(5.0, tracker.elapsedSeconds, 1e-6)

        // Auto-hide after 30 s idle
        tracker.tick(watts = 0, rpm = 0.0, resistance = 40, speedMph = 0.0, deltaSeconds = 30.0)
        assertFalse(tracker.isOverlayVisible)

        // Wake after 10 h Doze with 2 consecutive pedaling ticks -> totals reset cleanly
        tracker.tick(watts = 100, rpm = 70.0, resistance = 30, speedMph = 16.2, deltaSeconds = 36_000.0)
        assertFalse(tracker.isOverlayVisible)
        assertTrue(tracker.isPendingShow)
        tracker.tick(watts = 100, rpm = 70.0, resistance = 30, speedMph = 16.2, deltaSeconds = 1.0)
        assertTrue(tracker.isOverlayVisible)
        assertFalse(tracker.isPendingShow)
        assertEquals(1.0, tracker.elapsedSeconds, 1e-6)
        assertEquals(0.10, tracker.totalOutputKj, 1e-6)
    }

    @Test
    fun testFormatElapsedTime() {
        assertEquals("00:00", RideSessionTracker.formatElapsedTime(0))
        assertEquals("05:09", RideSessionTracker.formatElapsedTime(309))
        assertEquals("1:02:05", RideSessionTracker.formatElapsedTime(3725))
    }
}
