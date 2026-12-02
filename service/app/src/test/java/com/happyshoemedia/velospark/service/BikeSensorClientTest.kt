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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileDescriptor
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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

    private fun awaitCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(10L)
        }
        return predicate()
    }

    private class FakeSensorBinderOps(
        private val onRegister: () -> Boolean = { true }
    ) : SensorBinderOps {
        val bindCount = AtomicInteger(0)
        val unbindCount = AtomicInteger(0)
        val registerCount = AtomicInteger(0)
        val unregisterCount = AtomicInteger(0)
        val unregisteredBinders = CopyOnWriteArrayList<IBinder>()

        @Volatile
        var lastListener: V1CallbackListener? = null
        private val registerLatch = AtomicInteger(0)

        override fun bindService(action: String, connection: ServiceConnection): Boolean {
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
