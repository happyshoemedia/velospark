package com.happyshoemedia.velospark.service

/**
 * Pure parser for the original bike's 19,200 baud serial frames exchanged through
 * the console's SensorData Messenger service (credit: AfferFree, MIT License).
 *
 * Frame formats:
 * - ASCII query reply (`0xF1`): `[0xF1, id, len, d_0..d_{len-1}, sum_mod_256, 0xF6]`
 *   where ASCII digits are least-significant first.
 *   - RPM (`id = 0x41`, `len = 3`): integer RPM.
 *   - Power (`id = 0x44`, `len = 5`): tenths of a watt (`* 10` = centiwatts).
 * - Combined binary reply (`0xE1`, 11 bytes):
 *   `[0xE1, 0x41, 0x06, rpm, resistance, watts_hi, watts_lo, ..., xor_checksum, 0xF6]`.
 *   Resistance `0xFE` (254) indicates emergency brake active -> `(0 RPM, 0 W)`.
 */
internal object SensorDataProtocol {

    const val CMD_RPM = "F5,41,36,F6"
    const val CMD_POWER = "F5,44,39,F6"
    const val CMD_RESISTANCE = "F5,49,3E,F6"

    private const val HEADER_ASCII = 0xF1
    private const val HEADER_BINARY = 0xE1
    private const val TERMINATOR = 0xF6
    private const val ID_RPM = 0x41
    private const val ID_POWER = 0x44
    private const val ID_RESISTANCE = 0x49
    private const val DIGITS_RPM = 3
    private const val DIGITS_POWER = 5
    private const val DIGITS_RESISTANCE_MIN = 3
    private const val DIGITS_RESISTANCE_MAX = 4
    private const val COMBINED_FRAME_LEN = 11
    private const val EMERGENCY_BRAKE_RESISTANCE = 254
    private const val MAX_HEX_REPLY_CHARS = 96

    data class CombinedSample(
        val rpm: Long,
        val powerCentiWatts: Long,
        val resistance: Int
    )

    fun parseHexFrame(hex: String?): ByteArray? {
        if (hex == null || hex == "TIME_OUT" || hex.length > MAX_HEX_REPLY_CHARS) {
            return null
        }
        val len = hex.length
        val buf = ByteArray(COMBINED_FRAME_LEN)
        var count = 0
        var i = 0
        while (i < len) {
            while (i < len && isSeparator(hex[i])) i++
            if (i >= len) break
            val start = i
            while (i < len && !isSeparator(hex[i])) i++
            if (i - start != 2 || count >= COMBINED_FRAME_LEN) return null
            val hi = Character.digit(hex[start], 16)
            val lo = Character.digit(hex[start + 1], 16)
            if (hi < 0 || lo < 0) return null
            buf[count++] = ((hi shl 4) or lo).toByte()
        }
        if (count < 8) return null
        return if (count == COMBINED_FRAME_LEN) buf else buf.copyOf(count)
    }

    private fun isSeparator(c: Char): Boolean = c == ',' || c.isWhitespace()

    fun validateFrame(frame: ByteArray): Boolean {
        val n = frame.size
        if (n < 5) return false
        val payloadLen = frame[2].toInt() and 0xFF
        if (n != payloadLen + 5) return false
        if ((frame[n - 1].toInt() and 0xFF) != TERMINATOR) return false

        val header = frame[0].toInt() and 0xFF
        val isBinary = header == HEADER_BINARY
        if (!isBinary && header != HEADER_ASCII) return false

        var check = 0
        for (i in 0 until n - 2) {
            val b = frame[i].toInt() and 0xFF
            check = if (isBinary) check xor b else (check + b) and 0xFF
        }
        return (check and 0xFF) == (frame[n - 2].toInt() and 0xFF)
    }

    fun isCombinedFrame(frame: ByteArray): Boolean {
        return frame.isNotEmpty() && (frame[0].toInt() and 0xFF) == HEADER_BINARY
    }

    fun decodeCombined(frame: ByteArray): CombinedSample? {
        if (frame.size != COMBINED_FRAME_LEN) return null
        if ((frame[0].toInt() and 0xFF) != HEADER_BINARY) return null
        if ((frame[1].toInt() and 0xFF) != ID_RPM) return null
        if (!validateFrame(frame)) return null

        var rpm = (frame[3].toInt() and 0xFF).toLong()
        var resistance = frame[4].toInt() and 0xFF
        var watts = ((frame[5].toInt() and 0xFF) shl 8) or (frame[6].toInt() and 0xFF)
        if (resistance == EMERGENCY_BRAKE_RESISTANCE) {
            rpm = 0L
            watts = 0
            resistance = 100
        }
        return CombinedSample(
            rpm = rpm,
            powerCentiWatts = watts.toLong() * 100L,
            resistance = resistance.coerceIn(0, 100)
        )
    }

    fun decodeRpm(frame: ByteArray): Long? {
        if (frame.size < 5) return null
        if ((frame[0].toInt() and 0xFF) != HEADER_ASCII) return null
        if ((frame[1].toInt() and 0xFF) != ID_RPM) return null
        if ((frame[2].toInt() and 0xFF) != DIGITS_RPM) return null
        return decodeLsbFirstDecimal(frame)
    }

    fun decodePowerCentiWatts(frame: ByteArray): Long? {
        if (frame.size < 5) return null
        if ((frame[0].toInt() and 0xFF) != HEADER_ASCII) return null
        if ((frame[1].toInt() and 0xFF) != ID_POWER) return null
        if ((frame[2].toInt() and 0xFF) != DIGITS_POWER) return null
        val tenthsOfWatt = decodeLsbFirstDecimal(frame) ?: return null
        return tenthsOfWatt * 10L
    }

    fun decodeResistance(frame: ByteArray): Int? {
        if (frame.size < 5) return null
        if ((frame[0].toInt() and 0xFF) != HEADER_ASCII) return null
        if ((frame[1].toInt() and 0xFF) != ID_RESISTANCE) return null
        val len = frame[2].toInt() and 0xFF
        if (len !in DIGITS_RESISTANCE_MIN..DIGITS_RESISTANCE_MAX) return null
        val level = decodeLsbFirstDecimal(frame) ?: return null
        return level.toInt().coerceIn(0, 100)
    }

    private fun decodeLsbFirstDecimal(frame: ByteArray): Long? {
        if (!validateFrame(frame)) return null
        var value = 0L
        for (i in (frame.size - 3) downTo 3) {
            val digit = (frame[i].toInt() and 0xFF) - '0'.code
            if (digit < 0 || digit > 9) return null
            value = value * 10L + digit.toLong()
        }
        return value
    }
}
