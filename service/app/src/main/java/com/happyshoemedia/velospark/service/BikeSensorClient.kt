package com.happyshoemedia.velospark.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import com.happyshoemedia.velospark.ble.CyclingTelemetryIntegrator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.NoSuchElementException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Binds to the bike's internal sensor service (IV1Interface)
 * and streams live telemetry (power in centiwatts, RPM).
 */
class BikeSensorClient internal constructor(
    private val scope: CoroutineScope,
    private val clockMs: () -> Long,
    private val binderOps: SensorBinderOps,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val handshakeTimeoutMs: Long = HANDSHAKE_TIMEOUT_MS
) {

    constructor(context: Context, scope: CoroutineScope) : this(
        scope = scope,
        clockMs = { SystemClock.elapsedRealtime() },
        binderOps = AndroidSensorBinderOps(context)
    )

    data class BikeTelemetry(
        val rpm: Long,
        val powerCentiWatts: Long,
        val updatedElapsedMs: Long
    )

    /**
     * Reusable mutable holder allowing 1.0 Hz BLE ticks to read telemetry with zero heap allocations.
     */
    class TelemetrySample(
        var watts: Int = 0,
        var rpm: Double = 0.0
    )

    private data class V1HandshakeResult(
        val registered: Boolean,
        val recipient: IBinder.DeathRecipient?
    )

    companion object {
        private const val ACTION_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"
        private const val DESCRIPTOR_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"

        internal const val STALE_TELEMETRY_MS = 3000L
        internal const val BIND_TIMEOUT_MS = 15_000L
        internal const val HANDSHAKE_TIMEOUT_MS = 10_000L
        internal const val INITIAL_REBIND_DELAY_MS = 1000L
        internal const val MAX_REBIND_DELAY_MS = 30_000L
        internal const val ERROR_LOG_INTERVAL_MS = 30_000L

        internal fun resolveTelemetrySample(
            snap: BikeTelemetry?,
            nowElapsedMs: Long,
            out: TelemetrySample
        ) {
            if (snap == null) {
                out.watts = 0
                out.rpm = 0.0
                return
            }
            resolveTelemetrySample(
                hasTelemetry = true,
                rpm = snap.rpm,
                powerCentiWatts = snap.powerCentiWatts,
                updatedElapsedMs = snap.updatedElapsedMs,
                nowElapsedMs = nowElapsedMs,
                out = out
            )
        }

        internal fun resolveTelemetrySample(
            hasTelemetry: Boolean,
            rpm: Long,
            powerCentiWatts: Long,
            updatedElapsedMs: Long,
            nowElapsedMs: Long,
            out: TelemetrySample
        ) {
            if (!hasTelemetry || nowElapsedMs - updatedElapsedMs > STALE_TELEMETRY_MS) {
                out.watts = 0
                out.rpm = 0.0
                return
            }
            out.watts = (powerCentiWatts / 100.0).roundToInt().coerceIn(0, Short.MAX_VALUE.toInt())
            out.rpm = rpm.toDouble().coerceIn(0.0, CyclingTelemetryIntegrator.MAX_CADENCE_RPM)
        }
    }

    private val stateLock = Any()
    private val telemetryLock = Any()

    private var activeBinder: IBinder? = null
    private var pendingBinder: IBinder? = null
    private var linkedDeathBinder: IBinder? = null
    private var linkedDeathRecipient: IBinder.DeathRecipient? = null
    private var hasBindRequested = false

    @Volatile
    private var isStopped = false

    private var rebindJob: Job? = null
    private var pendingTimeoutJob: Job? = null
    private var rebindDelayMs = INITIAL_REBIND_DELAY_MS

    private var hasTelemetry = false
    private var latestRpm: Long = 0L
    private var latestPowerCentiWatts: Long = 0L
    private var latestUpdatedElapsedMs: Long = 0L

    private var lastLoggedErrorCode: Long = Long.MIN_VALUE
    private var lastErrorLogMs: Long = Long.MIN_VALUE
    private var lastTruncatedLogMs: Long = Long.MIN_VALUE

    @Volatile
    var isSensorBound: Boolean = false
        private set

    /**
     * Populates [out] with the latest (watts, rpm) reading, or (0, 0.0) if stale or unavailable,
     * with zero heap allocations.
     */
    fun readCurrentTelemetry(out: TelemetrySample) {
        val hasReading: Boolean
        val rpm: Long
        val powerCentiWatts: Long
        val updatedElapsedMs: Long
        synchronized(telemetryLock) {
            hasReading = hasTelemetry
            rpm = latestRpm
            powerCentiWatts = latestPowerCentiWatts
            updatedElapsedMs = latestUpdatedElapsedMs
        }
        resolveTelemetrySample(
            hasTelemetry = hasReading,
            rpm = rpm,
            powerCentiWatts = powerCentiWatts,
            updatedElapsedMs = updatedElapsedMs,
            nowElapsedMs = clockMs(),
            out = out
        )
    }

    private val v1CallbackListener = object : V1CallbackListener {
        override fun onSensorData(rpm: Long, powerCentiWatts: Long) {
            if (isStopped) return
            val nowElapsedMs = clockMs()
            synchronized(telemetryLock) {
                if (isStopped) return
                latestRpm = rpm
                latestPowerCentiWatts = powerCentiWatts
                latestUpdatedElapsedMs = nowElapsedMs
                hasTelemetry = true
            }
        }

        override fun onSensorDataCleared() {
            synchronized(telemetryLock) {
                hasTelemetry = false
            }
        }

        override fun onSensorDataTruncated(remainingBytes: Int) {
            val nowElapsedMs = clockMs()
            var shouldLog = false
            synchronized(telemetryLock) {
                hasTelemetry = false
                if (lastTruncatedLogMs == Long.MIN_VALUE || nowElapsedMs - lastTruncatedLogMs >= ERROR_LOG_INTERVAL_MS) {
                    lastTruncatedLogMs = nowElapsedMs
                    shouldLog = true
                }
            }
            if (shouldLog) {
                Timber.w("Truncated V1 CB_SENSOR_DATA parcel (remaining=%d bytes)", remainingBytes)
            }
        }

        override fun onSensorError(errorCode: Long) {
            val nowElapsedMs = clockMs()
            var shouldLog = false
            synchronized(telemetryLock) {
                hasTelemetry = false
                if (errorCode != lastLoggedErrorCode ||
                    lastErrorLogMs == Long.MIN_VALUE ||
                    nowElapsedMs - lastErrorLogMs >= ERROR_LOG_INTERVAL_MS
                ) {
                    lastLoggedErrorCode = errorCode
                    lastErrorLogMs = nowElapsedMs
                    shouldLog = true
                }
            }
            if (shouldLog) {
                Timber.w("V1 sensor reported error code: %d", errorCode)
            }
        }

        override fun onCalibration() {
            // Accepted and acknowledged; no telemetry mutation required.
        }
    }

    internal val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Timber.i("Sensor service connected: %s", name)
            val binder = service
            if (binder == null) {
                synchronized(stateLock) {
                    teardownActiveSessionLocked(unbindService = true)
                    if (!isStopped) {
                        scheduleRebindLocked()
                    }
                }
                return
            }

            synchronized(stateLock) {
                rebindJob?.cancel()
                rebindJob = null
                if (isStopped) {
                    teardownActiveSessionLocked(unbindService = true)
                    return
                }
                pendingBinder = binder
                schedulePendingTimeoutLocked(
                    timeoutMs = handshakeTimeoutMs,
                    reason = "Sensor service handshake timed out after %d ms; retrying"
                )
            }

            // Execute synchronous Binder handshake off the Main thread and outside stateLock
            scope.launch {
                val timedOut = AtomicBoolean(false)
                val handshake = runBinderCall(handshakeTimeoutMs) {
                    val res = performV1Handshake(binder)
                    if (res.registered && (timedOut.get() || isStopped)) {
                        res.recipient?.let { unlinkQuietly(binder, it) }
                        if (binder.isBinderAlive) {
                            binderOps.unregisterV1Callback(binder)
                        }
                        V1HandshakeResult(registered = false, recipient = null)
                    } else {
                        res
                    }
                }
                if (handshake == null) {
                    timedOut.set(true)
                }

                var shouldUnregister = false
                synchronized(stateLock) {
                    if (isStopped || pendingBinder !== binder) {
                        shouldUnregister = handshake?.registered == true
                        if (pendingBinder === binder) {
                            pendingBinder = null
                        }
                        handshake?.recipient?.let { unlinkQuietly(binder, it) }
                        return@synchronized
                    }
                    pendingTimeoutJob?.cancel()
                    pendingTimeoutJob = null
                    pendingBinder = null

                    if (handshake?.registered == true) {
                        rebindDelayMs = INITIAL_REBIND_DELAY_MS
                        activeBinder = binder
                        linkedDeathBinder = binder
                        linkedDeathRecipient = handshake.recipient
                        isSensorBound = true
                    } else {
                        handshake?.recipient?.let { unlinkQuietly(binder, it) }
                        teardownActiveSessionLocked(unbindService = true)
                        scheduleRebindLocked()
                    }
                }

                if (shouldUnregister && binder.isBinderAlive) {
                    dispatchUnregisterV1(binder)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Timber.w("Sensor service disconnected: %s", name)
            synchronized(stateLock) {
                teardownActiveSessionLocked(unbindService = false)
                if (!isStopped) {
                    scheduleRebindLocked()
                }
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            Timber.w("Sensor binding died: %s", name)
            synchronized(stateLock) {
                teardownActiveSessionLocked(unbindService = true)
                if (!isStopped) {
                    scheduleRebindLocked()
                }
            }
        }

        override fun onNullBinding(name: ComponentName?) {
            Timber.e("Sensor null binding: %s", name)
            synchronized(stateLock) {
                teardownActiveSessionLocked(unbindService = true)
                if (!isStopped) {
                    scheduleRebindLocked()
                }
            }
        }
    }

    fun start() {
        synchronized(stateLock) {
            isStopped = false
            if (activeBinder != null || pendingBinder != null || hasBindRequested || rebindJob?.isActive == true) {
                return
            }
            bindInternalLocked()
        }
    }

    fun stop() {
        val binderToUnregister: IBinder?
        synchronized(stateLock) {
            isStopped = true
            rebindJob?.cancel()
            rebindJob = null
            rebindDelayMs = INITIAL_REBIND_DELAY_MS
            binderToUnregister = activeBinder
            teardownActiveSessionLocked(unbindService = true)
        }
        if (binderToUnregister != null && binderToUnregister.isBinderAlive) {
            Thread({ binderOps.unregisterV1Callback(binderToUnregister) }, "VeloSpark-Unreg").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun bindInternalLocked() {
        if (isStopped) return
        unbindQuietlyLocked()
        try {
            hasBindRequested = true
            val bound = binderOps.bindService(ACTION_V1_INTERFACE, connection)
            if (!bound) {
                // Release the ServiceDispatcher registered in LoadedApk even when bindService returns false
                unbindQuietlyLocked()
                scheduleRebindLocked()
            } else {
                schedulePendingTimeoutLocked(
                    timeoutMs = BIND_TIMEOUT_MS,
                    reason = "Sensor service bind timed out after %d ms; retrying"
                )
            }
        } catch (e: Exception) {
            Timber.e(e, "bindService failed")
            unbindQuietlyLocked()
            scheduleRebindLocked()
        }
    }

    private fun schedulePendingTimeoutLocked(timeoutMs: Long, reason: String) {
        pendingTimeoutJob?.cancel()
        pendingTimeoutJob = scope.launch {
            delay(timeoutMs)
            synchronized(stateLock) {
                pendingTimeoutJob = null
                if (!isStopped && (hasBindRequested || pendingBinder != null) && activeBinder == null) {
                    Timber.w(reason, timeoutMs)
                    teardownActiveSessionLocked(unbindService = true)
                    scheduleRebindLocked()
                }
            }
        }
    }

    private fun scheduleRebindLocked() {
        if (isStopped || rebindJob?.isActive == true) return
        val delayMs = rebindDelayMs
        rebindDelayMs = (rebindDelayMs * 2).coerceAtMost(MAX_REBIND_DELAY_MS)
        rebindJob = scope.launch {
            Timber.w("Scheduling sensor service rebind in %d ms", delayMs)
            delay(delayMs)
            synchronized(stateLock) {
                rebindJob = null
                if (!isStopped && activeBinder == null && pendingBinder == null) {
                    unbindQuietlyLocked()
                    bindInternalLocked()
                }
            }
        }
    }

    private fun teardownActiveSessionLocked(unbindService: Boolean) {
        pendingTimeoutJob?.cancel()
        pendingTimeoutJob = null

        val oldDeathBinder = linkedDeathBinder
        val oldDeathRecipient = linkedDeathRecipient
        linkedDeathBinder = null
        linkedDeathRecipient = null

        pendingBinder = null
        activeBinder = null
        isSensorBound = false

        synchronized(telemetryLock) {
            hasTelemetry = false
            latestRpm = 0L
            latestPowerCentiWatts = 0L
            latestUpdatedElapsedMs = 0L
        }

        if (oldDeathBinder != null && oldDeathRecipient != null) {
            unlinkQuietly(oldDeathBinder, oldDeathRecipient)
        }
        if (unbindService) {
            unbindQuietlyLocked()
        }
    }

    private fun unbindQuietlyLocked() {
        if (hasBindRequested) {
            try {
                binderOps.unbindService(connection)
            } catch (e: Exception) {
                Timber.w(e, "unbindService error")
            } finally {
                hasBindRequested = false
            }
        }
    }

    private fun performV1Handshake(binder: IBinder): V1HandshakeResult {
        val descriptor = try {
            binder.interfaceDescriptor
        } catch (e: Exception) {
            Timber.w(e, "Failed to read V1 interfaceDescriptor")
            return V1HandshakeResult(registered = false, recipient = null)
        }
        if (descriptor != DESCRIPTOR_V1_INTERFACE) {
            Timber.w("Unexpected V1 interfaceDescriptor: %s", descriptor)
            return V1HandshakeResult(registered = false, recipient = null)
        }

        val recipient = IBinder.DeathRecipient { onBinderDied(binder) }
        try {
            binder.linkToDeath(recipient, 0)
        } catch (e: RemoteException) {
            Timber.w(e, "linkToDeath failed during V1 handshake")
            return V1HandshakeResult(registered = false, recipient = null)
        }

        val registered = binderOps.registerV1Callback(binder, v1CallbackListener)
        if (!registered) {
            unlinkQuietly(binder, recipient)
            return V1HandshakeResult(registered = false, recipient = null)
        }
        return V1HandshakeResult(registered = true, recipient = recipient)
    }

    private fun onBinderDied(binder: IBinder) {
        synchronized(stateLock) {
            if (isStopped || (activeBinder !== binder && pendingBinder !== binder)) {
                return
            }
            Timber.w("Sensor binder died")
            teardownActiveSessionLocked(unbindService = true)
            scheduleRebindLocked()
        }
    }

    private fun unlinkQuietly(binder: IBinder, recipient: IBinder.DeathRecipient) {
        try {
            binder.unlinkToDeath(recipient, 0)
        } catch (_: NoSuchElementException) {
            // Already unlinked or binder died.
        } catch (e: Exception) {
            Timber.w(e, "unlinkToDeath error")
        }
    }

    private fun dispatchUnregisterV1(binder: IBinder) {
        if (!isStopped && scope.isActive) {
            scope.launch(ioDispatcher) {
                binderOps.unregisterV1Callback(binder)
            }
        } else {
            Thread({ binderOps.unregisterV1Callback(binder) }, "VeloSpark-Unreg").apply {
                isDaemon = true
                start()
            }
        }
    }

    private suspend fun <T> runBinderCall(timeoutMs: Long, block: () -> T): T? {
        val deferred = CompletableDeferred<T>()
        val workerJob = scope.launch(ioDispatcher) {
            try {
                deferred.complete(block())
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    deferred.cancel(t)
                } else {
                    deferred.completeExceptionally(t)
                }
            }
        }
        workerJob.invokeOnCompletion { cause ->
            if (cause != null && !deferred.isCompleted) {
                deferred.completeExceptionally(cause)
            }
        }
        return withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
    }
}
