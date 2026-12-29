package com.happyshoemedia.velospark.ui

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/**
 * Tracks a standalone indoor ride session (elapsed time, total output in kJ,
 * distance in miles, and session averages) plus auto-show / auto-hide / auto-reset
 * state for the full-screen blackout metrics overlay.
 */
internal class RideSessionTracker(
    private val autoHideIdleSeconds: Double = AUTO_HIDE_IDLE_SECONDS,
    private val autoResetIdleSeconds: Double = AUTO_RESET_IDLE_SECONDS,
    showDebounceTicks: Int = DEFAULT_SHOW_DEBOUNCE_TICKS
) {
    companion object {
        const val AUTO_HIDE_IDLE_SECONDS = 30.0
        const val AUTO_RESET_IDLE_SECONDS = 300.0
        const val MAX_ACTIVE_DELTA_SECONDS = 5.0
        const val DEFAULT_SHOW_DEBOUNCE_TICKS = 2

        fun formatElapsedTime(totalSeconds: Long): String {
            val clamped = max(0L, totalSeconds)
            val hours = clamped / 3600L
            val minutes = (clamped % 3600L) / 60L
            val seconds = clamped % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, seconds)
            }
        }
    }

    private val showDebounceTicks: Int = showDebounceTicks.coerceAtLeast(1)

    var isOverlayVisible: Boolean = false
        private set
    var hasRideStarted: Boolean = false
        private set
    val isPendingShow: Boolean
        get() = !isOverlayVisible && consecutivePedalingTicks > 0
    var elapsedSeconds: Double = 0.0
        private set
    var totalOutputKj: Double = 0.0
        private set
    var distanceMiles: Double = 0.0
        private set

    var currentWatts: Int = 0
        private set
    var currentRpm: Double = 0.0
        private set
    var currentResistance: Int = -1
        private set
    var currentSpeedMph: Double = 0.0
        private set

    private var idleSeconds: Double = 0.0
    private var consecutivePedalingTicks: Int = 0
    private var weightedSeconds: Double = 0.0
    private var weightedWattsSum: Double = 0.0
    private var weightedRpmSum: Double = 0.0
    private var weightedSpeedSum: Double = 0.0
    private var resistanceSeconds: Double = 0.0
    private var weightedResistanceSum: Double = 0.0

    val avgWatts: Double
        get() = if (weightedSeconds > 0.0) weightedWattsSum / weightedSeconds else 0.0

    val avgRpm: Double
        get() = if (weightedSeconds > 0.0) weightedRpmSum / weightedSeconds else 0.0

    val avgSpeedMph: Double
        get() = if (weightedSeconds > 0.0) weightedSpeedSum / weightedSeconds else 0.0

    val avgResistance: Double
        get() = if (resistanceSeconds > 0.0) weightedResistanceSum / resistanceSeconds else -1.0

    /**
     * Remaining seconds before the overlay auto-hides while idle (`0` when actively pedaling
     * or already hidden).
     */
    val autoHideCountdownSeconds: Int
        get() {
            if (!isOverlayVisible || idleSeconds <= 0.0) return 0
            return ceil(autoHideIdleSeconds - idleSeconds).toInt().coerceAtLeast(0)
        }

    fun tick(
        watts: Int,
        rpm: Double,
        resistance: Int,
        speedMph: Double,
        deltaSeconds: Double = 1.0
    ) {
        val dt = if (deltaSeconds.isFinite() && deltaSeconds > 0.0) deltaSeconds else 0.0
        val safeWatts = max(0, watts)
        val safeRpm = if (rpm.isFinite() && rpm > 0.0) rpm else 0.0
        val safeSpeed = if (speedMph.isFinite() && speedMph > 0.0) speedMph else 0.0
        val safeResistance = if (resistance in 0..100) resistance else -1

        currentWatts = safeWatts
        currentRpm = safeRpm
        currentResistance = safeResistance
        currentSpeedMph = safeSpeed

        val pedaling = safeRpm > 0.0 || safeWatts > 0
        if (pedaling) {
            if (!isOverlayVisible) {
                consecutivePedalingTicks++
                if (consecutivePedalingTicks < showDebounceTicks) {
                    if (hasRideStarted && dt > 0.0) {
                        idleSeconds += dt
                    }
                    return
                }
            }
            val effectiveIdleSeconds = if (!isOverlayVisible || dt > MAX_ACTIVE_DELTA_SECONDS) {
                idleSeconds + dt
            } else {
                idleSeconds
            }
            if (hasRideStarted && effectiveIdleSeconds >= autoResetIdleSeconds) {
                resetTotals()
            }
            val activeDt = if (!isOverlayVisible || dt > MAX_ACTIVE_DELTA_SECONDS) 1.0 else dt
            hasRideStarted = true
            isOverlayVisible = true
            consecutivePedalingTicks = 0
            idleSeconds = 0.0
            if (activeDt > 0.0) {
                elapsedSeconds += activeDt
                totalOutputKj += (safeWatts.toDouble() * activeDt) / 1000.0
                distanceMiles += safeSpeed * (activeDt / 3600.0)
                weightedSeconds += activeDt
                weightedWattsSum += safeWatts.toDouble() * activeDt
                weightedRpmSum += safeRpm * activeDt
                weightedSpeedSum += safeSpeed * activeDt
                if (safeResistance >= 0) {
                    resistanceSeconds += activeDt
                    weightedResistanceSum += safeResistance.toDouble() * activeDt
                }
            }
        } else {
            consecutivePedalingTicks = 0
            if ((hasRideStarted || isOverlayVisible) && dt > 0.0) {
                idleSeconds += dt
                if (isOverlayVisible && idleSeconds >= autoHideIdleSeconds) {
                    isOverlayVisible = false
                }
            }
        }
    }

    fun reset() {
        resetTotals()
        hasRideStarted = false
        idleSeconds = 0.0
        consecutivePedalingTicks = 0
        isOverlayVisible = true
    }

    fun onOverlayDisabled() {
        resetTotals()
        hasRideStarted = false
        idleSeconds = 0.0
        consecutivePedalingTicks = 0
        isOverlayVisible = false
    }

    private fun resetTotals() {
        elapsedSeconds = 0.0
        totalOutputKj = 0.0
        distanceMiles = 0.0
        weightedSeconds = 0.0
        weightedWattsSum = 0.0
        weightedRpmSum = 0.0
        weightedSpeedSum = 0.0
        resistanceSeconds = 0.0
        weightedResistanceSum = 0.0
    }
}
