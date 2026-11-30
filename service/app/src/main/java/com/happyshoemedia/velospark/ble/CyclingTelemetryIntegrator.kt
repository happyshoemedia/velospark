package com.happyshoemedia.velospark.ble

import kotlin.math.roundToLong

/**
 * Integrates cycling telemetry (Watts and Cadence RPM) over time into cumulative
 * wheel/crank revolutions and rollover timestamps (modulo 65536), encoding each
 * snapshot into a 14-byte BLE Cycling Power Service (0x2A63) packet.
 *
 * Uses bounded [0.0, 1.0) fractional revolution accumulators and a 64.0-second
 * periodic clock (exact common period of 1/2048 s and 1/1024 s uint16 clocks) so
 * IEEE-754 floating-point precision never degrades over months of 24/7 operation.
 */
class CyclingTelemetryIntegrator(
    val wheelCircumferenceMeters: Double = 2.096
) {
    companion object {
        const val MAX_UINT16 = 65536
        const val MAX_CADENCE_RPM = 300.0
        private const val EVENT_CLOCK_PERIOD_SECONDS = 64.0
    }

    private var wheelRevFraction: Double = 0.0
    private var crankRevFraction: Double = 0.0
    private var elapsedSecondsMod64: Double = 0.0

    var cumulativeWheelRevs: Long = 0L
        private set
    var cumulativeCrankRevs: Int = 0
        private set

    var lastWheelEventTime2048: Int = 0
        private set
    var lastCrankEventTime1024: Int = 0
        private set

    var lastPowerWatts: Short = 0
        private set
    var lastCadenceRpm: Double = 0.0
        private set
    var lastSpeedMph: Double = 0.0
        private set

    data class TelemetrySnapshot(
        val powerWatts: Short,
        val cadenceRpm: Double,
        val speedMph: Double,
        val cumulativeWheelRevs: Long,
        val lastWheelEventTime2048: Int,
        val cumulativeCrankRevs: Int,
        val lastCrankEventTime1024: Int,
        val encodedBytes: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TelemetrySnapshot) return false
            return powerWatts == other.powerWatts &&
                cadenceRpm.compareTo(other.cadenceRpm) == 0 &&
                speedMph.compareTo(other.speedMph) == 0 &&
                cumulativeWheelRevs == other.cumulativeWheelRevs &&
                lastWheelEventTime2048 == other.lastWheelEventTime2048 &&
                cumulativeCrankRevs == other.cumulativeCrankRevs &&
                lastCrankEventTime1024 == other.lastCrankEventTime1024 &&
                encodedBytes.contentEquals(other.encodedBytes)
        }

        override fun hashCode(): Int {
            var result = powerWatts.toInt()
            result = 31 * result + cadenceRpm.hashCode()
            result = 31 * result + speedMph.hashCode()
            result = 31 * result + cumulativeWheelRevs.hashCode()
            result = 31 * result + lastWheelEventTime2048
            result = 31 * result + cumulativeCrankRevs
            result = 31 * result + lastCrankEventTime1024
            result = 31 * result + encodedBytes.contentHashCode()
            return result
        }
    }

    /**
     * Advances time by [deltaSeconds] using live [watts] and [rpm] readings and writes
     * the 14-byte CPS measurement packet directly into [outPacket] with zero heap allocations.
     */
    fun tickInto(
        watts: Int,
        rpm: Double,
        deltaSeconds: Double = 1.0,
        outPacket: ByteArray
    ) {
        val safeDelta = if (deltaSeconds.isFinite() && deltaSeconds > 0.0) deltaSeconds else 0.0
        val tickStartSeconds = elapsedSecondsMod64
        elapsedSecondsMod64 += safeDelta
        if (elapsedSecondsMod64 >= EVENT_CLOCK_PERIOD_SECONDS) {
            elapsedSecondsMod64 %= EVENT_CLOCK_PERIOD_SECONDS
        }

        val currentWatts = watts.coerceIn(0, Short.MAX_VALUE.toInt())
        val currentRpm = if (rpm.isFinite() && rpm > 0.0) rpm.coerceAtMost(MAX_CADENCE_RPM) else 0.0
        val currentSpeedMph = PowerSpeedModel.powerToSpeedMph(currentWatts.toDouble())
        val currentSpeedMps = currentSpeedMph * PowerSpeedModel.MPH_TO_METERS_PER_SEC

        lastPowerWatts = currentWatts.toShort()
        lastCadenceRpm = currentRpm
        lastSpeedMph = currentSpeedMph

        if (safeDelta > 0.0 && wheelCircumferenceMeters > 0.0) {
            val prevWheelFrac = wheelRevFraction
            val wheelRevsDelta = (currentSpeedMps / wheelCircumferenceMeters) * safeDelta
            val totalWheelRevs = prevWheelFrac + wheelRevsDelta
            val wholeWheelRevs = totalWheelRevs.toLong()
            wheelRevFraction = totalWheelRevs - wholeWheelRevs.toDouble()

            if (wholeWheelRevs > 0L && wheelRevsDelta > 0.0) {
                val fracIntoTick = ((wholeWheelRevs.toDouble() - prevWheelFrac) / wheelRevsDelta).coerceIn(0.0, 1.0)
                val eventTimeSeconds = tickStartSeconds + fracIntoTick * safeDelta
                cumulativeWheelRevs = (cumulativeWheelRevs + wholeWheelRevs) and 0xFFFFFFFFL
                lastWheelEventTime2048 = (eventTimeSeconds * 2048.0).roundToLong().mod(MAX_UINT16)
            }

            val prevCrankFrac = crankRevFraction
            val crankRevsDelta = (currentRpm / 60.0) * safeDelta
            val totalCrankRevs = prevCrankFrac + crankRevsDelta
            val wholeCrankRevs = totalCrankRevs.toLong()
            crankRevFraction = totalCrankRevs - wholeCrankRevs.toDouble()

            if (wholeCrankRevs > 0L && crankRevsDelta > 0.0) {
                val fracIntoTick = ((wholeCrankRevs.toDouble() - prevCrankFrac) / crankRevsDelta).coerceIn(0.0, 1.0)
                val eventTimeSeconds = tickStartSeconds + fracIntoTick * safeDelta
                cumulativeCrankRevs = ((cumulativeCrankRevs.toLong() + wholeCrankRevs) and 0xFFFFL).toInt()
                lastCrankEventTime1024 = (eventTimeSeconds * 1024.0).roundToLong().mod(MAX_UINT16)
            }
        }

        CpsMeasurementEncoder.encodeInto(
            dest = outPacket,
            powerWatts = lastPowerWatts,
            cumulativeWheelRevs = cumulativeWheelRevs,
            lastWheelEventTime2048 = lastWheelEventTime2048,
            cumulativeCrankRevs = cumulativeCrankRevs,
            lastCrankEventTime1024 = lastCrankEventTime1024
        )
    }

    /**
     * Advances time by [deltaSeconds] using live [watts] and [rpm] readings
     * and returns an immutable [TelemetrySnapshot] containing the encoded 14-byte packet.
     */
    fun tickWith(watts: Int, rpm: Double, deltaSeconds: Double = 1.0): TelemetrySnapshot {
        val encoded = ByteArray(CpsMeasurementEncoder.PACKET_SIZE)
        tickInto(watts = watts, rpm = rpm, deltaSeconds = deltaSeconds, outPacket = encoded)
        return TelemetrySnapshot(
            powerWatts = lastPowerWatts,
            cadenceRpm = lastCadenceRpm,
            speedMph = lastSpeedMph,
            cumulativeWheelRevs = cumulativeWheelRevs,
            lastWheelEventTime2048 = lastWheelEventTime2048,
            cumulativeCrankRevs = cumulativeCrankRevs,
            lastCrankEventTime1024 = lastCrankEventTime1024,
            encodedBytes = encoded
        )
    }

    /**
     * Resets state back to zero.
     */
    fun reset() {
        wheelRevFraction = 0.0
        crankRevFraction = 0.0
        elapsedSecondsMod64 = 0.0
        cumulativeWheelRevs = 0L
        cumulativeCrankRevs = 0
        lastWheelEventTime2048 = 0
        lastCrankEventTime1024 = 0
        lastPowerWatts = 0
        lastCadenceRpm = 0.0
        lastSpeedMph = 0.0
    }
}
