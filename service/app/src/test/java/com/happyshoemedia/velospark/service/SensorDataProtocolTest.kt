package com.happyshoemedia.velospark.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorDataProtocolTest {

    @Test
    fun testDecodeZeroStationaryFrames() {
        // Real stationary RB1VQ frames: 0 RPM, 0.0 W
        val rpmFrame = SensorDataProtocol.parseHexFrame("F1,41,03,30,30,30,C5,F6")
        assertNotNull(rpmFrame)
        assertEquals(0L, SensorDataProtocol.decodeRpm(rpmFrame!!))

        val powerFrame = SensorDataProtocol.parseHexFrame("F1 44 05 30 30 30 30 30 2A F6")
        assertNotNull(powerFrame)
        assertEquals(0L, SensorDataProtocol.decodePowerCentiWatts(powerFrame!!))

        // Real stationary RB1VQ resistance frame: "210" LSB-first -> 12
        val resFrame = SensorDataProtocol.parseHexFrame("F1 49 03 32 31 30 D0 F6")
        assertNotNull(resFrame)
        assertEquals(12, SensorDataProtocol.decodeResistance(resFrame!!))
    }

    @Test
    fun testDecodeActivePedalingAsciiFrames() {
        // 86 RPM -> ASCII LSB-first: '6' (0x36), '8' (0x38), '0' (0x30)
        // sum = (0xF1 + 0x41 + 0x03 + 0x36 + 0x38 + 0x30) & 0xFF = 0xD3
        val rpmFrame = SensorDataProtocol.parseHexFrame("F1,41,03,36,38,30,D3,F6")
        assertNotNull(rpmFrame)
        assertEquals(86L, SensorDataProtocol.decodeRpm(rpmFrame!!))

        // 219.5 W = 2195 tenths -> ASCII LSB-first: "59120" -> 0x35 0x39 0x31 0x32 0x30
        // sum = (0xF1 + 0x44 + 0x05 + 0x35 + 0x39 + 0x31 + 0x32 + 0x30) & 0xFF = 0x3B
        val powerFrame = SensorDataProtocol.parseHexFrame("F1,44,05,35,39,31,32,30,3B,F6")
        assertNotNull(powerFrame)
        assertEquals(21_950L, SensorDataProtocol.decodePowerCentiWatts(powerFrame!!))
    }

    @Test
    fun testDecodeCombinedBinaryFrameAndEmergencyBrake() {
        // 0xE1, 0x41, 0x06, rpm=90 (0x5A), res=45 (0x2D), watts=260 (0x01, 0x04), 0x00, 0x00, xor, 0xF6
        val payload = intArrayOf(0xE1, 0x41, 0x06, 0x5A, 0x2D, 0x01, 0x04, 0x00, 0x00)
        var xor = 0
        for (b in payload) xor = xor xor b
        val hex = (payload + xor + 0xF6).joinToString(",") { "%02X".format(it) }
        val frame = SensorDataProtocol.parseHexFrame(hex)
        assertNotNull(frame)
        assertTrue(SensorDataProtocol.isCombinedFrame(frame!!))
        val sample = SensorDataProtocol.decodeCombined(frame)
        assertNotNull(sample)
        assertEquals(90L, sample!!.rpm)
        assertEquals(26_000L, sample.powerCentiWatts)
        assertEquals(45, sample.resistance)

        // Emergency brake (resistance = 0xFE) zeroes RPM and power and reports resistance 100
        val brakePayload = intArrayOf(0xE1, 0x41, 0x06, 0x5A, 0xFE, 0x01, 0x04, 0x00, 0x00)
        var brakeXor = 0
        for (b in brakePayload) brakeXor = brakeXor xor b
        val brakeHex = (brakePayload + brakeXor + 0xF6).joinToString(",") { "%02X".format(it) }
        val brakeFrame = SensorDataProtocol.parseHexFrame(brakeHex)
        assertNotNull(brakeFrame)
        val brakeSample = SensorDataProtocol.decodeCombined(brakeFrame!!)
        assertNotNull(brakeSample)
        assertEquals(0L, brakeSample!!.rpm)
        assertEquals(0L, brakeSample.powerCentiWatts)
        assertEquals(100, brakeSample.resistance)
    }

    @Test
    fun testRejectsTimeoutBadChecksumAndMalformedFrames() {
        assertNull(SensorDataProtocol.parseHexFrame(null))
        assertNull(SensorDataProtocol.parseHexFrame("TIME_OUT"))
        assertNull(SensorDataProtocol.parseHexFrame("F1,41,03,30")) // too short
        assertNull(SensorDataProtocol.parseHexFrame("F1,41,03,ZZ,30,30,C5,F6")) // non-hex

        // Bad checksum
        val badChecksum = SensorDataProtocol.parseHexFrame("F1,41,03,30,30,30,C4,F6")
        assertNotNull(badChecksum)
        assertFalse(SensorDataProtocol.validateFrame(badChecksum!!))
        assertNull(SensorDataProtocol.decodeRpm(badChecksum))

        // Non-decimal ASCII digit ('A' = 0x41) with valid checksum
        val sum = (0xF1 + 0x41 + 0x03 + 0x41 + 0x30 + 0x30) and 0xFF
        val nonDecimal = SensorDataProtocol.parseHexFrame("F1,41,03,41,30,30,%02X,F6".format(sum))
        assertNotNull(nonDecimal)
        assertNull(SensorDataProtocol.decodeRpm(nonDecimal!!))
    }
}
