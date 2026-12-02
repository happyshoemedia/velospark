package com.happyshoemedia.velospark.service

import org.junit.Assert.assertEquals
import org.junit.Test

class PelotonDeviceDetectorTest {

    @Test
    fun testV1BikeConsoles() {
        assertEquals(
            BikeProtocol.V1_CALLBACK,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-RB1VO", null)
        )
        assertEquals(
            BikeProtocol.V1_CALLBACK,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-RB1VO", "v1")
        )
        assertEquals(
            BikeProtocol.V1_CALLBACK,
            PelotonDeviceDetector.classifyBikeProtocol("peloton", "PLTN-RB1VQ", " V1 ")
        )
    }

    @Test
    fun testBikePlusTitanVariants() {
        assertEquals(
            BikeProtocol.V2_POLLING,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TTR01", "titan")
        )
        assertEquals(
            BikeProtocol.V2_POLLING,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TTR01-2", "titan-p")
        )
        assertEquals(
            BikeProtocol.V2_POLLING,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TTR01", " TITAN ")
        )
    }

    @Test
    fun testTopazNonBikeNeverFallsThroughToV1() {
        listOf("prism", "prism-l", "caesar", "aurora", "unknown").forEach { platform ->
            assertEquals(
                "Expected UNSUPPORTED for platform=$platform",
                BikeProtocol.UNSUPPORTED,
                PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TTR01", platform)
            )
        }
    }

    @Test
    fun testTopazDeferredPlatformWhenUnsetOrBlank() {
        assertEquals(
            BikeProtocol.DEFERRED_PLATFORM,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TTR01", null)
        )
        assertEquals(
            BikeProtocol.DEFERRED_PLATFORM,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TTR01-2", "   ")
        )
    }

    @Test
    fun testTreadPlusAndNonPelotonAreUnsupported() {
        assertEquals(
            BikeProtocol.UNSUPPORTED,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TC1VS", null)
        )
        assertEquals(
            BikeProtocol.UNSUPPORTED,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-TC1VS", "v1")
        )
        assertEquals(
            BikeProtocol.UNSUPPORTED,
            PelotonDeviceDetector.classifyBikeProtocol("Google", "Pixel 8", null)
        )
        assertEquals(
            BikeProtocol.UNSUPPORTED,
            PelotonDeviceDetector.classifyBikeProtocol("Peloton", "PLTN-RB1VO", "unknown")
        )
    }
}
