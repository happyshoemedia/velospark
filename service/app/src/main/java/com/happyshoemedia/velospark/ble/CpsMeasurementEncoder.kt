package com.happyshoemedia.velospark.ble

/**
 * Encodes Cycling Power Service (0x1818) measurement characteristics (0x2A63).
 *
 * Implements standard 14-byte little-endian payload with Wheel & Crank Rev data:
 * - Bytes 0..1: Flags uint16 (0x0030: Bit 4 Wheel Rev Present, Bit 5 Crank Rev Present)
 * - Bytes 2..3: Instantaneous Power sint16 (Watts)
 * - Bytes 4..7: Cumulative Wheel Revolutions uint32
 * - Bytes 8..9: Last Wheel Event Time uint16 (1/2048 s resolution, modulo 65536)
 * - Bytes 10..11: Cumulative Crank Revolutions uint16
 * - Bytes 12..13: Last Crank Event Time uint16 (1/1024 s resolution, modulo 65536)
 */
object CpsMeasurementEncoder {

    const val FLAGS_WHEEL_AND_CRANK: Short = 0x0030.toShort()
    const val PACKET_SIZE = 14

    /**
     * Encodes the 14-byte payload directly into [dest] with zero heap allocations.
     */
    fun encodeInto(
        dest: ByteArray,
        powerWatts: Short,
        cumulativeWheelRevs: Long,
        lastWheelEventTime2048: Int,
        cumulativeCrankRevs: Int,
        lastCrankEventTime1024: Int
    ) {
        require(dest.size >= PACKET_SIZE) { "Destination buffer must be at least $PACKET_SIZE bytes" }

        val flags = FLAGS_WHEEL_AND_CRANK.toInt()
        dest[0] = (flags and 0xFF).toByte()
        dest[1] = ((flags ushr 8) and 0xFF).toByte()

        val watts = powerWatts.toInt()
        dest[2] = (watts and 0xFF).toByte()
        dest[3] = ((watts ushr 8) and 0xFF).toByte()

        val wheelRevs = (cumulativeWheelRevs and 0xFFFFFFFFL).toInt()
        dest[4] = (wheelRevs and 0xFF).toByte()
        dest[5] = ((wheelRevs ushr 8) and 0xFF).toByte()
        dest[6] = ((wheelRevs ushr 16) and 0xFF).toByte()
        dest[7] = ((wheelRevs ushr 24) and 0xFF).toByte()

        val wheelTime = lastWheelEventTime2048 and 0xFFFF
        dest[8] = (wheelTime and 0xFF).toByte()
        dest[9] = ((wheelTime ushr 8) and 0xFF).toByte()

        val crankRevs = cumulativeCrankRevs and 0xFFFF
        dest[10] = (crankRevs and 0xFF).toByte()
        dest[11] = ((crankRevs ushr 8) and 0xFF).toByte()

        val crankTime = lastCrankEventTime1024 and 0xFFFF
        dest[12] = (crankTime and 0xFF).toByte()
        dest[13] = ((crankTime ushr 8) and 0xFF).toByte()
    }

    /**
     * Encodes the 14-byte payload for 0x2A63 characteristic into a new [ByteArray].
     *
     * @param powerWatts Instantaneous power in Watts.
     * @param cumulativeWheelRevs Cumulative count of wheel revolutions.
     * @param lastWheelEventTime2048 Last wheel event timestamp in 1/2048 s units (0..65535).
     * @param cumulativeCrankRevs Cumulative count of crank revolutions.
     * @param lastCrankEventTime1024 Last crank event timestamp in 1/1024 s units (0..65535).
     * @return 14-byte little-endian byte array ready for GATT notification.
     */
    fun encode(
        powerWatts: Short,
        cumulativeWheelRevs: Long,
        lastWheelEventTime2048: Int,
        cumulativeCrankRevs: Int,
        lastCrankEventTime1024: Int
    ): ByteArray {
        val out = ByteArray(PACKET_SIZE)
        encodeInto(
            dest = out,
            powerWatts = powerWatts,
            cumulativeWheelRevs = cumulativeWheelRevs,
            lastWheelEventTime2048 = lastWheelEventTime2048,
            cumulativeCrankRevs = cumulativeCrankRevs,
            lastCrankEventTime1024 = lastCrankEventTime1024
        )
        return out
    }
}
