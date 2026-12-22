package com.happyshoemedia.velospark.service

import android.content.ServiceConnection
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.happyshoemedia.velospark.ble.CyclingTelemetryIntegrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileDescriptor
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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

        // Excess power is clamped to Short.MAX_VALUE (32767 W)
        val overPower = BikeSensorClient.BikeTelemetry(
            rpm = 80L,
            powerCentiWatts = 5_000_000L, // 50,000 W
            updatedElapsedMs = 10_000L
        )
        BikeSensorClient.resolveTelemetrySample(snap = overPower, nowElapsedMs = 11_000L, out = out)
        assertEquals(Short.MAX_VALUE.toInt(), out.watts)

        // Stale snapshot (> 3000 ms) -> zeroes
        BikeSensorClient.resolveTelemetrySample(snap = fresh, nowElapsedMs = 13_001L, out = out)
        assertEquals(0, out.watts)
        assertEquals(0.0, out.rpm, 0.0)
    }

    @Test
    fun testV1ImmediateZeroingOnClearedTruncatedAndError() {
        val nowMs = AtomicLong(10_000L)
        val ops = FakeSensorBinderOps()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V1_CALLBACK },
                clockMs = { nowMs.get() },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO
            )
            client.start()
            val binder = FakeIBinder("com.onepeloton.affernetservice.IV1Interface")
            client.connection.onServiceConnected(null, binder)
            assertTrue(ops.awaitRegister(1))
            assertTrue(awaitCondition { client.isSensorBound })

            val listener = ops.lastListener!!
            val out = BikeSensorClient.TelemetrySample()

            // Active pedaling
            listener.onSensorData(rpm = 88L, powerCentiWatts = 21_500L)
            client.readCurrentTelemetry(out)
            assertEquals(215, out.watts)
            assertEquals(88.0, out.rpm, 0.0)

            // present == 0 immediately zeroes without waiting 3000 ms
            nowMs.addAndGet(100L)
            listener.onSensorDataCleared()
            client.readCurrentTelemetry(out)
            assertEquals(0, out.watts)
            assertEquals(0.0, out.rpm, 0.0)

            // Resume pedaling, then truncated parcel immediately zeroes
            listener.onSensorData(rpm = 90L, powerCentiWatts = 20_000L)
            client.readCurrentTelemetry(out)
            assertEquals(200, out.watts)
            listener.onSensorDataTruncated(remainingBytes = 8)
            client.readCurrentTelemetry(out)
            assertEquals(0, out.watts)
            assertEquals(0.0, out.rpm, 0.0)

            // Resume pedaling, then sensor error immediately zeroes
            listener.onSensorData(rpm = 95L, powerCentiWatts = 25_000L)
            client.readCurrentTelemetry(out)
            assertEquals(250, out.watts)
            listener.onSensorError(errorCode = 42L)
            client.readCurrentTelemetry(out)
            assertEquals(0, out.watts)
            assertEquals(0.0, out.rpm, 0.0)

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testV1DescriptorMismatchRejectsBindingAndUnbinds() {
        val ops = FakeSensorBinderOps()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V1_CALLBACK },
                clockMs = { 1_000L },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO
            )
            client.start()
            val wrongBinder = FakeIBinder("com.example.WrongInterface")
            client.connection.onServiceConnected(null, wrongBinder)

            assertTrue(awaitCondition { ops.unbindCount.get() >= 1 })
            assertFalse(client.isSensorBound)
            assertEquals(0, ops.registerCount.get())

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testV1HandshakeTimeoutUnregistersLateCallback() {
        val blockRegisterLatch = CountDownLatch(1)
        val registerEnteredLatch = CountDownLatch(1)
        val ops = FakeSensorBinderOps(
            onRegister = {
                registerEnteredLatch.countDown()
                blockRegisterLatch.await(5, TimeUnit.SECONDS)
                true
            }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V1_CALLBACK },
                clockMs = { 1_000L },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                handshakeTimeoutMs = 80L
            )
            client.start()
            val binder = FakeIBinder("com.onepeloton.affernetservice.IV1Interface")
            client.connection.onServiceConnected(null, binder)

            assertTrue(registerEnteredLatch.await(2, TimeUnit.SECONDS))
            // Wait for handshake timeout to fire and unbind
            assertTrue(awaitCondition { ops.unbindCount.get() >= 1 })
            assertFalse(client.isSensorBound)

            // Release the slow registerV1Callback; it should immediately unregister the stale binder
            blockRegisterLatch.countDown()
            assertTrue(awaitCondition { ops.unregisterCount.get() >= 1 })
            assertEquals(binder, ops.unregisteredBinders.firstOrNull())

            client.stop()
        } finally {
            blockRegisterLatch.countDown()
            scope.cancel()
        }
    }

    @Test
    fun testAbaSafeDeathRecipientIgnoresStaleBinderAndTearsDownActiveBinder() {
        val ops = FakeSensorBinderOps()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V1_CALLBACK },
                clockMs = { 1_000L },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO
            )
            client.start()

            val binder1 = FakeIBinder("com.onepeloton.affernetservice.IV1Interface")
            client.connection.onServiceConnected(null, binder1)
            assertTrue(awaitCondition { client.isSensorBound })
            val staleRecipient = binder1.lastRecipient
            assertNotNull(staleRecipient)

            // Simulate disconnect and reconnect with binder2
            client.connection.onServiceDisconnected(null)
            assertFalse(client.isSensorBound)

            val binder2 = FakeIBinder("com.onepeloton.affernetservice.IV1Interface")
            client.connection.onServiceConnected(null, binder2)
            assertTrue(awaitCondition { client.isSensorBound })
            val activeRecipient = binder2.lastRecipient
            assertNotNull(activeRecipient)

            // Late death from binder1 must NOT tear down binder2
            staleRecipient!!.binderDied()
            assertTrue(client.isSensorBound)

            // Death of binder2 MUST tear down and unbind
            activeRecipient!!.binderDied()
            assertFalse(client.isSensorBound)
            assertTrue(ops.unbindCount.get() >= 1)

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testStartIdempotencyAndStopRestart() {
        val ops = FakeSensorBinderOps()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V1_CALLBACK },
                clockMs = { 1_000L },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO
            )
            client.start()
            client.start()
            assertEquals(1, ops.bindCount.get())

            val binder = FakeIBinder("com.onepeloton.affernetservice.IV1Interface")
            client.connection.onServiceConnected(null, binder)
            assertTrue(awaitCondition { client.isSensorBound })

            client.start()
            assertEquals(1, ops.bindCount.get())

            client.stop()
            assertFalse(client.isSensorBound)
            assertTrue(awaitCondition { ops.unregisterCount.get() >= 1 })

            // Restart after stop should bind again
            client.start()
            assertEquals(2, ops.bindCount.get())

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testUnsupportedHaltsCleanlyWithoutBindingOrRebind() {
        val ops = FakeSensorBinderOps()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.UNSUPPORTED },
                clockMs = { 1_000L },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO
            )
            assertNull(client.detectedProtocol)
            assertEquals("DETECTING", client.statusSummary())

            client.start()
            assertEquals(BikeProtocol.UNSUPPORTED, client.detectedProtocol)
            assertEquals("UNSUPPORTED", client.statusSummary())
            assertEquals(0, ops.bindCount.get())
            assertFalse(client.isSensorBound)

            client.stop()
            assertEquals("STOPPED", client.statusSummary())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testDeferredPlatformRetriesWithBackoffAndBindsOnceTitanAppears() {
        val currentProtocol = AtomicReference(BikeProtocol.DEFERRED_PLATFORM)
        val detectorCalls = AtomicInteger(0)
        val ops = FakeSensorBinderOps()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = {
                    detectorCalls.incrementAndGet()
                    currentProtocol.get()
                },
                clockMs = { 1_000L },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO
            )

            client.start()
            assertEquals(BikeProtocol.DEFERRED_PLATFORM, client.detectedProtocol)
            assertEquals(0, ops.bindCount.get())

            // Repeat start() during DEFERRED_PLATFORM backoff must NOT bypass backoff timer
            client.start()
            assertEquals(1, detectorCalls.get())

            // Flip platform to titan; next backoff retry (~1000 ms) should bind IBikeInterface
            currentProtocol.set(BikeProtocol.V2_POLLING)
            assertTrue(awaitCondition(timeoutMs = 3_000L) { ops.bindCount.get() == 1 })
            assertEquals(BikeProtocol.V2_POLLING, client.detectedProtocol)
            assertEquals("com.onepeloton.affernetservice.IBikeInterface", ops.lastBoundAction)

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testV2ClientGatedPollingAndAutoStartAcrossRebind() {
        val nowMs = AtomicLong(1_000L)
        val pollSeq = AtomicInteger(0)
        val ops = FakeSensorBinderOps(
            onPollV2 = {
                val n = pollSeq.incrementAndGet()
                if (n == 1) {
                    V2PollResult(V2PollOutcome.NO_DATA)
                } else {
                    V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = 90L, powerCentiWatts = 22_000L)
                }
            }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V2_POLLING },
                clockMs = { nowMs.get() },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                v2PollIntervalMs = 25L
            )
            // Enable polling BEFORE binding completes
            client.setPollingActive(true)
            client.start()

            val binder1 = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
            client.connection.onServiceConnected(null, binder1)
            assertTrue(awaitCondition { client.isSensorBound })

            // Handshake NO_DATA succeeds and auto-starts v2PollJob because isPollingActive == true
            assertTrue(awaitCondition { ops.pollCount.get() >= 3 })
            val out = BikeSensorClient.TelemetrySample()
            client.readCurrentTelemetry(out)
            assertEquals(220, out.watts)
            assertEquals(90.0, out.rpm, 0.0)

            // Disable polling -> 0 Hz idle
            client.setPollingActive(false)
            val countAfterStop = ops.pollCount.get()
            Thread.sleep(100L)
            assertEquals(countAfterStop, ops.pollCount.get())

            // Disconnect and rebind while polling is re-enabled -> auto-starts on new binder
            client.setPollingActive(true)
            client.connection.onServiceDisconnected(null)
            assertFalse(client.isSensorBound)

            val binder2 = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
            client.connection.onServiceConnected(null, binder2)
            assertTrue(awaitCondition { client.isSensorBound })
            assertTrue(awaitCondition { ops.pollCount.get() >= countAfterStop + 2 })

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testV2NoDataClearsTelemetryAndTransportErrorsTeardownAfterFive() {
        val nowMs = AtomicLong(1_000L)
        val nextResult = AtomicReference(
            V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = 85L, powerCentiWatts = 18_000L)
        )
        val ops = FakeSensorBinderOps(onPollV2 = { nextResult.get() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V2_POLLING },
                clockMs = { nowMs.get() },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                v2PollIntervalMs = 20L
            )
            client.start()
            val binder = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
            client.connection.onServiceConnected(null, binder)
            assertTrue(awaitCondition { client.isSensorBound })

            val out = BikeSensorClient.TelemetrySample()
            client.readCurrentTelemetry(out)
            assertEquals(180, out.watts)

            // NO_DATA immediately clears telemetry
            nextResult.set(V2PollResult(V2PollOutcome.NO_DATA))
            client.setPollingActive(true)
            assertTrue(awaitCondition {
                client.readCurrentTelemetry(out)
                out.watts == 0 && out.rpm == 0.0
            })

            // 5 consecutive TRANSPORT_ERRORs trigger teardown + unbind
            nextResult.set(V2PollResult(V2PollOutcome.TRANSPORT_ERROR, diagnostic = "test error"))
            assertTrue(awaitCondition { !client.isSensorBound && ops.unbindCount.get() >= 1 })

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testV2PollTimeoutPreventsLateWriteAndSingleFlightBlocksOverlap() {
        val nowMs = AtomicLong(1_000L)
        val pollAttempt = AtomicInteger(0)
        val releaseHungPoll = CountDownLatch(1)
        val hungPollEntered = CountDownLatch(1)

        val ops = FakeSensorBinderOps(
            onPollV2 = {
                val n = pollAttempt.incrementAndGet()
                if (n == 1) {
                    V2PollResult(V2PollOutcome.NO_DATA)
                } else {
                    hungPollEntered.countDown()
                    releaseHungPoll.await(5, TimeUnit.SECONDS)
                    V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = 100L, powerCentiWatts = 30_000L)
                }
            }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V2_POLLING },
                clockMs = { nowMs.get() },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                pollTimeoutMs = 50L,
                v2PollIntervalMs = 15L
            )
            client.start()
            val binder = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
            client.connection.onServiceConnected(null, binder)
            assertTrue(awaitCondition { client.isSensorBound })

            client.setPollingActive(true)
            assertTrue(hungPollEntered.await(2, TimeUnit.SECONDS))

            // While poll #2 is hung, single-flight guard keeps pollV2Telemetry calls at 2
            // and 4 skipped ticks increment consecutiveErrors to 5 -> teardown
            assertTrue(awaitCondition(timeoutMs = 2_000L) { !client.isSensorBound && ops.unbindCount.get() >= 1 })
            assertEquals(2, ops.pollCount.get())

            // Release late DATA_PRESENT; it must NOT mutate hasTelemetry after timeout/teardown
            releaseHungPoll.countDown()
            Thread.sleep(50L)
            val out = BikeSensorClient.TelemetrySample()
            client.readCurrentTelemetry(out)
            assertEquals(0, out.watts)
            assertEquals(0.0, out.rpm, 0.0)

            client.stop()
        } finally {
            releaseHungPoll.countDown()
            scope.cancel()
        }
    }

    @Test
    fun testV2HungPollOnOldBinderDoesNotBlockReboundSession() {
        val nowMs = AtomicLong(1_000L)
        val releaseHungPoll = CountDownLatch(1)
        val hungPollEntered = CountDownLatch(1)
        val oldBinder = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
        val newBinder = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
        val oldPollCount = AtomicInteger(0)

        val ops = FakeSensorBinderOps(
            onPollV2 = {
                val n = oldPollCount.incrementAndGet()
                when (n) {
                    1 -> V2PollResult(V2PollOutcome.NO_DATA)
                    2 -> {
                        hungPollEntered.countDown()
                        releaseHungPoll.await(5, TimeUnit.SECONDS)
                        V2PollResult(V2PollOutcome.NO_DATA)
                    }
                    else -> V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = 88L, powerCentiWatts = 21_500L)
                }
            }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V2_POLLING },
                clockMs = { nowMs.get() },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                pollTimeoutMs = 50L,
                v2PollIntervalMs = 15L
            )
            client.start()
            client.connection.onServiceConnected(null, oldBinder)
            assertTrue(awaitCondition { client.isSensorBound })

            client.setPollingActive(true)
            assertTrue(hungPollEntered.await(2, TimeUnit.SECONDS))

            // Old binder tears down after 5 timeouts while poll #2 is still blocked
            assertTrue(awaitCondition(timeoutMs = 2_000L) { !client.isSensorBound && ops.unbindCount.get() >= 1 })
            assertTrue(awaitCondition(timeoutMs = 2_000L) { ops.bindCount.get() >= 2 })

            // Rebind to a new binder while oldBinder's poll is STILL blocked
            client.connection.onServiceConnected(null, newBinder)
            assertTrue(awaitCondition(timeoutMs = 2_000L) { client.isSensorBound })

            val out = BikeSensorClient.TelemetrySample()
            assertTrue(awaitCondition(timeoutMs = 2_000L) {
                client.readCurrentTelemetry(out)
                out.watts == 215 && out.rpm == 88.0
            })

            client.stop()
        } finally {
            releaseHungPoll.countDown()
            scope.cancel()
        }
    }

    @Test
    fun testV2DeadObjectAndDescriptorMismatchTeardownImmediately() {
        val ops = FakeSensorBinderOps(
            onPollV2 = { V2PollResult(V2PollOutcome.NO_DATA) }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V2_POLLING },
                clockMs = { 1_000L },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                v2PollIntervalMs = 20L
            )
            client.start()

            // Descriptor mismatch rejects V2 binding
            val wrongBinder = FakeIBinder("com.onepeloton.affernetservice.IV1Interface")
            client.connection.onServiceConnected(null, wrongBinder)
            assertTrue(awaitCondition { ops.unbindCount.get() >= 1 })
            assertFalse(client.isSensorBound)

            // Wait for backoff rebind to call bindService again, then connect valid V2 binder
            assertTrue(awaitCondition(timeoutMs = 2_000L) { ops.bindCount.get() >= 2 })
            val unbindBefore = ops.unbindCount.get()
            val v2Binder = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
            client.connection.onServiceConnected(null, v2Binder)
            assertTrue(awaitCondition { client.isSensorBound })

            ops.nextPollOverride = { V2PollResult(V2PollOutcome.DEAD_OBJECT, diagnostic = "dead") }
            client.setPollingActive(true)
            assertTrue(awaitCondition { !client.isSensorBound && ops.unbindCount.get() > unbindBefore })

            client.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testV1RejectionFallsBackToSensorDataWithPassiveAffernet() {
        val nowMs = AtomicLong(10_000L)
        val sensorDataBindCount = AtomicInteger(0)
        val sensorDataPollCount = AtomicInteger(0)
        val ops = FakeSensorBinderOps(
            onRegister = { false },
            sensorDataAvailable = true,
            onBindSensorData = {
                sensorDataBindCount.incrementAndGet()
                true
            },
            onPollSensorData = {
                sensorDataPollCount.incrementAndGet()
                V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = 86L, powerCentiWatts = 21_950L)
            }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V1_CALLBACK },
                clockMs = { nowMs.get() },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                v2PollIntervalMs = 25L,
                sensorDataSettleDelayMs = 20L
            )
            client.setPollingActive(true)
            client.start()

            // Initial V1 Affernet bind connects, but registerV1Callback is rejected (3.6.2+)
            val v1Binder = FakeIBinder("com.onepeloton.affernetservice.IV1Interface")
            client.connection.onServiceConnected(null, v1Binder)
            assertTrue(ops.awaitRegister(1))

            // Passive Affernet bind + SensorData bind should occur after settle delay
            assertTrue(awaitCondition { sensorDataBindCount.get() >= 1 })
            assertTrue(ops.bindCount.get() >= 2) // 1 initial V1 bind + 1 passive Affernet bind

            // SensorData Messenger connects and returns live telemetry
            val sdBinder = FakeIBinder("android.os.IMessenger")
            client.connection.onServiceConnected(null, sdBinder)
            assertTrue(awaitCondition { client.isSensorBound })
            assertEquals(BikeProtocol.V1_SENSORDATA, client.detectedProtocol)
            assertEquals("V1_SENSORDATA", client.statusSummary())

            val out = BikeSensorClient.TelemetrySample()
            client.readCurrentTelemetry(out)
            assertEquals(220, out.watts) // 219.5 W rounds to 220 W
            assertEquals(86.0, out.rpm, 0.0)

            // Polling continues while active
            assertTrue(awaitCondition { sensorDataPollCount.get() >= 3 })

            // Stop releases both SensorData and passive Affernet bindings
            val unbindsBeforeStop = ops.unbindCount.get()
            client.stop()
            assertTrue(ops.unbindCount.get() >= unbindsBeforeStop + 2)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun polledTransport_backsOffWhenIdleAndSnapsBackOnPedaling() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pollTimestamps = CopyOnWriteArrayList<Long>()
        val pedaling = AtomicBoolean(false)
        val ops = FakeSensorBinderOps(
            onPollV2 = {
                pollTimestamps.add(System.currentTimeMillis())
                if (pedaling.get()) {
                    V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = 80L, powerCentiWatts = 15_000L)
                } else {
                    V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = 0L, powerCentiWatts = 0L)
                }
            }
        )
        try {
            val client = BikeSensorClient(
                scope = scope,
                detector = { BikeProtocol.V2_POLLING },
                clockMs = { System.currentTimeMillis() },
                binderOps = ops,
                ioDispatcher = Dispatchers.IO,
                v2PollIntervalMs = 25L,
                v2IdlePollIntervalMs = 150L,
                v2IdleBackoffAfterMs = 60L
            )
            client.setPollingActive(true)
            client.start()

            val binder = FakeIBinder("com.onepeloton.affernetservice.IBikeInterface")
            client.connection.onServiceConnected(null, binder)
            assertTrue(awaitCondition { client.isSensorBound })

            // Wait past the 60 ms idle threshold so polling backs off to ~150 ms
            Thread.sleep(220L)
            val countBeforeIdleWindow = pollTimestamps.size
            Thread.sleep(320L)
            val idlePolls = pollTimestamps.size - countBeforeIdleWindow
            assertTrue("Expected backed-off idle polls (<= 4), got $idlePolls", idlePolls in 1..4)

            // Resume pedaling; polling should snap back to ~25 ms
            pedaling.set(true)
            assertTrue(
                awaitCondition(timeoutMs = 1_500L) {
                    val before = pollTimestamps.size
                    Thread.sleep(160L)
                    pollTimestamps.size - before >= 4
                }
            )
            client.stop()
        } finally {
            scope.cancel()
        }
    }

    private fun awaitCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(10L)
        }
        return predicate()
    }

    private class FakeSensorBinderOps(
        private val onRegister: () -> Boolean = { true },
        private val onPollV2: () -> V2PollResult = { V2PollResult(V2PollOutcome.NO_DATA) },
        private val sensorDataAvailable: Boolean = false,
        private val onBindSensorData: () -> Boolean = { false },
        private val onPollSensorData: () -> V2PollResult = { V2PollResult(V2PollOutcome.NO_DATA) }
    ) : SensorBinderOps {
        val bindCount = AtomicInteger(0)
        val unbindCount = AtomicInteger(0)
        val registerCount = AtomicInteger(0)
        val unregisterCount = AtomicInteger(0)
        val pollCount = AtomicInteger(0)
        val stopAffernetCount = AtomicInteger(0)
        val unregisteredBinders = CopyOnWriteArrayList<IBinder>()

        @Volatile
        var lastBoundAction: String? = null

        @Volatile
        var lastListener: V1CallbackListener? = null

        @Volatile
        var nextPollOverride: (() -> V2PollResult)? = null

        private val registerLatch = AtomicInteger(0)

        override fun bindService(action: String, connection: ServiceConnection): Boolean {
            lastBoundAction = action
            bindCount.incrementAndGet()
            return true
        }

        override fun unbindService(connection: ServiceConnection) {
            unbindCount.incrementAndGet()
        }

        override fun registerV1Callback(binder: IBinder, listener: V1CallbackListener): Boolean {
            lastListener = listener
            val ok = onRegister()
            registerCount.incrementAndGet()
            registerLatch.incrementAndGet()
            return ok
        }

        override fun unregisterV1Callback(binder: IBinder): Boolean {
            unregisterCount.incrementAndGet()
            unregisteredBinders.add(binder)
            return true
        }

        override fun pollV2Telemetry(binder: IBinder): V2PollResult {
            pollCount.incrementAndGet()
            return nextPollOverride?.invoke() ?: onPollV2()
        }

        override fun isSensorDataAvailable(): Boolean = sensorDataAvailable

        override fun bindSensorDataService(connection: ServiceConnection): Boolean = onBindSensorData()

        override fun stopAffernetService() {
            stopAffernetCount.incrementAndGet()
        }

        override fun pollSensorData(
            binder: IBinder,
            timeoutMs: Long,
            includeResistance: Boolean
        ): V2PollResult = onPollSensorData()

        fun awaitRegister(expectedCount: Int, timeoutMs: Long = 2_000L): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (registerLatch.get() >= expectedCount) return true
                Thread.sleep(10L)
            }
            return registerLatch.get() >= expectedCount
        }
    }

    private class FakeIBinder(
        private val descriptor: String,
        @Volatile var alive: Boolean = true
    ) : IBinder {
        @Volatile
        var lastRecipient: IBinder.DeathRecipient? = null

        override fun getInterfaceDescriptor(): String = descriptor
        override fun pingBinder(): Boolean = alive
        override fun isBinderAlive(): Boolean = alive
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) {}
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) {}
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = true

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            lastRecipient = recipient
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (lastRecipient === recipient) {
                lastRecipient = null
            }
            return true
        }
    }
}
