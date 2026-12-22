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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Binds to the bike's internal sensor service (IV1Interface on Bike, IBikeInterface on Bike+)
 * and streams live telemetry (power in centiwatts, RPM).
 */
class BikeSensorClient internal constructor(
    private val scope: CoroutineScope,
    private val detector: () -> BikeProtocol,
    private val clockMs: () -> Long,
    private val binderOps: SensorBinderOps,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val handshakeTimeoutMs: Long = HANDSHAKE_TIMEOUT_MS,
    private val pollTimeoutMs: Long = POLL_TIMEOUT_MS,
    private val v2PollIntervalMs: Long = V2_POLL_INTERVAL_MS,
    private val v2IdlePollIntervalMs: Long = V2_IDLE_POLL_INTERVAL_MS,
    private val v2IdleBackoffAfterMs: Long = V2_IDLE_BACKOFF_AFTER_MS,
    private val sensorDataSettleDelayMs: Long = SENSORDATA_SETTLE_DELAY_MS
) {

    constructor(context: Context, scope: CoroutineScope) : this(
        scope = scope,
        detector = { PelotonDeviceDetector.detect(context) },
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
        var rpm: Double = 0.0,
        var resistance: Int = -1
    )

    private data class V1HandshakeResult(
        val registered: Boolean,
        val recipient: IBinder.DeathRecipient?
    )

    private data class V2DeathLinkResult(
        val linked: Boolean,
        val recipient: IBinder.DeathRecipient?
    )

    companion object {
        private const val ACTION_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"
        private const val DESCRIPTOR_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"
        private const val ACTION_V2_INTERFACE = "com.onepeloton.affernetservice.IBikeInterface"
        private const val DESCRIPTOR_V2_INTERFACE = "com.onepeloton.affernetservice.IBikeInterface"
        private const val DESCRIPTOR_MESSENGER = "android.os.IMessenger"

        internal const val STALE_TELEMETRY_MS = 3000L
        internal const val BIND_TIMEOUT_MS = 15_000L
        internal const val HANDSHAKE_TIMEOUT_MS = 10_000L
        internal const val POLL_TIMEOUT_MS = 2_000L
        internal const val SENSORDATA_POLL_TIMEOUT_MS = 1_000L
        internal const val SENSORDATA_SETTLE_DELAY_MS = 2_000L
        internal const val V2_POLL_INTERVAL_MS = 500L
        internal const val V2_IDLE_POLL_INTERVAL_MS = 2_000L
        internal const val V2_IDLE_BACKOFF_AFTER_MS = 30_000L
        internal const val V2_MAX_CONSECUTIVE_ERRORS = 5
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
    private var pendingProtocol: BikeProtocol? = null
    private var activeProtocol: BikeProtocol? = null
    private var activeV2PollInFlight: AtomicBoolean? = null
    private var linkedDeathBinder: IBinder? = null
    private var linkedDeathRecipient: IBinder.DeathRecipient? = null
    private var hasBindRequested = false
    private var isPollingActive = false
    @Volatile
    private var includeResistanceInPoll = false
    private var useSensorDataFallback = false
    private var hasPassiveAffernetBind = false
    private var passiveAffernetStopRequested = false
    private var sensorDataProbeFailures = 0

    @Volatile
    private var isStopped = false

    @Volatile
    var detectedProtocol: BikeProtocol? = null
        private set

    private var rebindJob: Job? = null
    private var pendingTimeoutJob: Job? = null
    private var v2PollJob: Job? = null
    private var rebindDelayMs = INITIAL_REBIND_DELAY_MS
    private var consecutiveErrors = 0

    private var loggedUnsupported = false
    private var loggedDeferred = false
    private var loggedV2Experimental = false

    private var hasTelemetry = false
    private var latestRpm: Long = 0L
    private var latestPowerCentiWatts: Long = 0L
    private var latestResistance: Int = -1
    private var latestUpdatedElapsedMs: Long = 0L

    private var lastLoggedErrorCode: Long = Long.MIN_VALUE
    private var lastErrorLogMs: Long = Long.MIN_VALUE
    private var lastTruncatedLogMs: Long = Long.MIN_VALUE
    private var lastV2ErrorLogMs: Long = Long.MIN_VALUE

    @Volatile
    var isSensorBound: Boolean = false
        private set

    fun statusSummary(): String {
        if (isStopped) return "STOPPED"
        return detectedProtocol?.name ?: "DETECTING"
    }

    fun setPollingActive(active: Boolean, includeResistance: Boolean = includeResistanceInPoll) {
        synchronized(stateLock) {
            isPollingActive = active
            includeResistanceInPoll = includeResistance
            syncV2PollingLocked(initialDelayMs = 0L)
        }
    }

    /**
     * Populates [out] with the latest (watts, rpm) reading, or (0, 0.0) if stale or unavailable,
     * with zero heap allocations.
     */
    fun readCurrentTelemetry(out: TelemetrySample) {
        val hasReading: Boolean
        val rpm: Long
        val powerCentiWatts: Long
        val resistance: Int
        val updatedElapsedMs: Long
        synchronized(telemetryLock) {
            hasReading = hasTelemetry
            rpm = latestRpm
            powerCentiWatts = latestPowerCentiWatts
            resistance = latestResistance
            updatedElapsedMs = latestUpdatedElapsedMs
        }
        val nowElapsedMs = clockMs()
        resolveTelemetrySample(
            hasTelemetry = hasReading,
            rpm = rpm,
            powerCentiWatts = powerCentiWatts,
            updatedElapsedMs = updatedElapsedMs,
            nowElapsedMs = nowElapsedMs,
            out = out
        )
        out.resistance = if (hasReading && nowElapsedMs - updatedElapsedMs <= STALE_TELEMETRY_MS) {
            resistance
        } else {
            -1
        }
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
            if (isStopped) return
            synchronized(telemetryLock) {
                if (isStopped) return
                hasTelemetry = false
            }
        }

        override fun onSensorDataTruncated(remainingBytes: Int) {
            if (isStopped) return
            val nowElapsedMs = clockMs()
            var shouldLog = false
            synchronized(telemetryLock) {
                if (isStopped) return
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
            if (isStopped) return
            val nowElapsedMs = clockMs()
            var shouldLog = false
            synchronized(telemetryLock) {
                if (isStopped) return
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

    private val passiveAffernetConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Timber.i("Passive Affernet binding connected: %s", name)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Timber.w("Passive Affernet binding disconnected: %s", name)
        }

        override fun onBindingDied(name: ComponentName?) {
            Timber.w("Passive Affernet binding died: %s", name)
        }

        override fun onNullBinding(name: ComponentName?) {
            Timber.w("Passive Affernet null binding: %s", name)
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

            val protocol: BikeProtocol
            synchronized(stateLock) {
                rebindJob?.cancel()
                rebindJob = null
                if (isStopped) {
                    teardownActiveSessionLocked(unbindService = true)
                    return
                }
                protocol = pendingProtocol ?: detectedProtocol ?: BikeProtocol.V1_CALLBACK
                pendingBinder = binder
                schedulePendingTimeoutLocked(
                    timeoutMs = handshakeTimeoutMs,
                    reason = "Sensor service handshake timed out after %d ms; retrying"
                )
            }

            // Execute synchronous Binder handshake off the Main thread and outside stateLock
            scope.launch {
                when (protocol) {
                    BikeProtocol.V2_POLLING -> completeV2Handshake(binder)
                    BikeProtocol.V1_SENSORDATA -> completeSensorDataHandshake(binder)
                    else -> completeV1Handshake(binder)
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

    private suspend fun completeV1Handshake(binder: IBinder) {
        val timedOut = AtomicBoolean(false)
        val unregistered = AtomicBoolean(false)
        val resultRef = AtomicReference<V1HandshakeResult?>(null)
        val handshake = runBinderCall(handshakeTimeoutMs) {
            val res = performV1Handshake(binder)
            resultRef.set(res)
            val staleAfterRegister = res.registered && synchronized(stateLock) {
                timedOut.get() || isStopped || pendingBinder !== binder
            }
            if (staleAfterRegister) {
                res.recipient?.let { unlinkQuietly(binder, it) }
                if (unregistered.compareAndSet(false, true) && binder.isBinderAlive) {
                    binderOps.unregisterV1Callback(binder)
                }
                V1HandshakeResult(registered = false, recipient = null)
            } else {
                res
            }
        }

        var shouldUnregister = false
        synchronized(stateLock) {
            if (handshake == null) {
                timedOut.set(true)
            }
            val effectiveResult = handshake ?: resultRef.get()
            if (isStopped || pendingBinder !== binder || handshake == null) {
                shouldUnregister = effectiveResult?.registered == true && unregistered.compareAndSet(false, true)
                if (pendingBinder === binder) {
                    teardownActiveSessionLocked(unbindService = true)
                    if (!isStopped) {
                        scheduleRebindLocked()
                    }
                }
                effectiveResult?.recipient?.let { unlinkQuietly(binder, it) }
                return@synchronized
            }
            pendingTimeoutJob?.cancel()
            pendingTimeoutJob = null
            pendingBinder = null

            if (handshake.registered) {
                rebindDelayMs = INITIAL_REBIND_DELAY_MS
                activeBinder = binder
                activeProtocol = BikeProtocol.V1_CALLBACK
                linkedDeathBinder = binder
                linkedDeathRecipient = handshake.recipient
                consecutiveErrors = 0
                isSensorBound = true
            } else {
                handshake.recipient?.let { unlinkQuietly(binder, it) }
                teardownActiveSessionLocked(unbindService = true)
                if (!useSensorDataFallback && binderOps.isSensorDataAvailable()) {
                    Timber.w("V1 Affernet callback rejected; switching to SensorData Messenger fallback")
                    useSensorDataFallback = true
                    detectedProtocol = BikeProtocol.V1_SENSORDATA
                    ensurePassiveAffernetLocked()
                    rebindDelayMs = sensorDataSettleDelayMs
                }
                scheduleRebindLocked()
            }
        }

        if (shouldUnregister && binder.isBinderAlive) {
            dispatchUnregisterV1(binder)
        }
    }

    private suspend fun completeSensorDataHandshake(binder: IBinder) {
        val timedOut = AtomicBoolean(false)
        val unlinked = AtomicBoolean(false)
        val resultRef = AtomicReference<V2DeathLinkResult?>(null)
        val deathLink = runBinderCall(handshakeTimeoutMs) {
            val res = performDescriptorAndDeath(binder, DESCRIPTOR_MESSENGER, "SensorData")
            resultRef.set(res)
            val staleAfterLink = res.linked && synchronized(stateLock) {
                timedOut.get() || isStopped || pendingBinder !== binder
            }
            if (staleAfterLink) {
                if (unlinked.compareAndSet(false, true)) {
                    res.recipient?.let { unlinkQuietly(binder, it) }
                }
                V2DeathLinkResult(linked = false, recipient = null)
            } else {
                res
            }
        }
        if (deathLink == null || !deathLink.linked) {
            synchronized(stateLock) {
                if (deathLink == null) {
                    timedOut.set(true)
                }
                val effectiveResult = deathLink ?: resultRef.get()
                if (effectiveResult?.linked == true && unlinked.compareAndSet(false, true)) {
                    effectiveResult.recipient?.let { unlinkQuietly(binder, it) }
                }
                if (!isStopped && pendingBinder === binder) {
                    teardownActiveSessionLocked(unbindService = true)
                    scheduleRebindLocked()
                }
            }
            return
        }

        val stillPending = synchronized(stateLock) {
            !isStopped && pendingBinder === binder
        }
        if (!stillPending) {
            deathLink.recipient?.let { unlinkQuietly(binder, it) }
            return
        }

        val sessionInFlight = AtomicBoolean(false)
        val probe = pollTelemetryGuarded(binder, BikeProtocol.V1_SENSORDATA, sessionInFlight)
        var shouldStopAffernet = false
        synchronized(stateLock) {
            if (isStopped || pendingBinder !== binder) {
                deathLink.recipient?.let { unlinkQuietly(binder, it) }
                return@synchronized
            }
            pendingTimeoutJob?.cancel()
            pendingTimeoutJob = null
            pendingBinder = null

            when (probe.outcome) {
                V2PollOutcome.DATA_PRESENT,
                V2PollOutcome.NO_DATA -> {
                    rebindDelayMs = INITIAL_REBIND_DELAY_MS
                    sensorDataProbeFailures = 0
                    activeBinder = binder
                    activeProtocol = BikeProtocol.V1_SENSORDATA
                    detectedProtocol = BikeProtocol.V1_SENSORDATA
                    activeV2PollInFlight = sessionInFlight
                    linkedDeathBinder = binder
                    linkedDeathRecipient = deathLink.recipient
                    consecutiveErrors = 0
                    isSensorBound = true

                    if (probe.outcome == V2PollOutcome.DATA_PRESENT) {
                        val nowElapsedMs = clockMs()
                        synchronized(telemetryLock) {
                            latestRpm = probe.rpm
                            latestPowerCentiWatts = probe.powerCentiWatts
                            latestResistance = probe.resistance
                            latestUpdatedElapsedMs = nowElapsedMs
                            hasTelemetry = true
                        }
                    } else {
                        synchronized(telemetryLock) {
                            hasTelemetry = false
                            latestResistance = -1
                        }
                    }
                    syncV2PollingLocked(initialDelayMs = v2PollIntervalMs)
                }

                V2PollOutcome.DEAD_OBJECT,
                V2PollOutcome.TRANSPORT_ERROR -> {
                    sensorDataProbeFailures++
                    Timber.w(
                        "SensorData handshake probe failed (%d) (%s: %s)",
                        sensorDataProbeFailures,
                        probe.outcome,
                        probe.diagnostic
                    )
                    if (sensorDataProbeFailures >= 2 && hasPassiveAffernetBind && !passiveAffernetStopRequested) {
                        passiveAffernetStopRequested = true
                        unbindPassiveAffernetLocked()
                        shouldStopAffernet = true
                    }
                    deathLink.recipient?.let { unlinkQuietly(binder, it) }
                    teardownActiveSessionLocked(unbindService = true)
                    scheduleRebindLocked()
                }
            }
        }
        if (shouldStopAffernet) {
            Timber.w("Releasing passive Affernet binding and requesting one-time Affernet stop")
            binderOps.stopAffernetService()
        }
    }

    private suspend fun completeV2Handshake(binder: IBinder) {
        val timedOut = AtomicBoolean(false)
        val unlinked = AtomicBoolean(false)
        val resultRef = AtomicReference<V2DeathLinkResult?>(null)
        val deathLink = runBinderCall(handshakeTimeoutMs) {
            val res = performV2DescriptorAndDeath(binder)
            resultRef.set(res)
            val staleAfterLink = res.linked && synchronized(stateLock) {
                timedOut.get() || isStopped || pendingBinder !== binder
            }
            if (staleAfterLink) {
                if (unlinked.compareAndSet(false, true)) {
                    res.recipient?.let { unlinkQuietly(binder, it) }
                }
                V2DeathLinkResult(linked = false, recipient = null)
            } else {
                res
            }
        }
        if (deathLink == null || !deathLink.linked) {
            synchronized(stateLock) {
                if (deathLink == null) {
                    timedOut.set(true)
                }
                val effectiveResult = deathLink ?: resultRef.get()
                if (effectiveResult?.linked == true && unlinked.compareAndSet(false, true)) {
                    effectiveResult.recipient?.let { unlinkQuietly(binder, it) }
                }
                if (!isStopped && pendingBinder === binder) {
                    teardownActiveSessionLocked(unbindService = true)
                    scheduleRebindLocked()
                }
            }
            return
        }

        val stillPending = synchronized(stateLock) {
            !isStopped && pendingBinder === binder
        }
        if (!stillPending) {
            deathLink.recipient?.let { unlinkQuietly(binder, it) }
            return
        }

        val sessionInFlight = AtomicBoolean(false)
        val probe = pollV2TelemetryGuarded(binder, sessionInFlight)
        synchronized(stateLock) {
            if (isStopped || pendingBinder !== binder) {
                deathLink.recipient?.let { unlinkQuietly(binder, it) }
                return@synchronized
            }
            pendingTimeoutJob?.cancel()
            pendingTimeoutJob = null
            pendingBinder = null

            when (probe.outcome) {
                V2PollOutcome.DATA_PRESENT,
                V2PollOutcome.NO_DATA -> {
                    rebindDelayMs = INITIAL_REBIND_DELAY_MS
                    activeBinder = binder
                    activeProtocol = BikeProtocol.V2_POLLING
                    activeV2PollInFlight = sessionInFlight
                    linkedDeathBinder = binder
                    linkedDeathRecipient = deathLink.recipient
                    consecutiveErrors = 0
                    isSensorBound = true

                    if (probe.outcome == V2PollOutcome.DATA_PRESENT) {
                        val nowElapsedMs = clockMs()
                        synchronized(telemetryLock) {
                            latestRpm = probe.rpm
                            latestPowerCentiWatts = probe.powerCentiWatts
                            latestResistance = probe.resistance
                            latestUpdatedElapsedMs = nowElapsedMs
                            hasTelemetry = true
                        }
                    } else {
                        synchronized(telemetryLock) {
                            hasTelemetry = false
                            latestResistance = -1
                        }
                    }
                    syncV2PollingLocked(initialDelayMs = v2PollIntervalMs)
                }

                V2PollOutcome.DEAD_OBJECT,
                V2PollOutcome.TRANSPORT_ERROR -> {
                    Timber.w("V2 handshake probe failed (%s: %s)", probe.outcome, probe.diagnostic)
                    deathLink.recipient?.let { unlinkQuietly(binder, it) }
                    teardownActiveSessionLocked(unbindService = true)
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
        val previousProtocol: BikeProtocol?
        val binderToUnregister: IBinder?
        synchronized(stateLock) {
            isStopped = true
            rebindJob?.cancel()
            rebindJob = null
            rebindDelayMs = INITIAL_REBIND_DELAY_MS
            previousProtocol = activeProtocol
            binderToUnregister = activeBinder
            detectedProtocol = null
            useSensorDataFallback = false
            passiveAffernetStopRequested = false
            sensorDataProbeFailures = 0
            loggedUnsupported = false
            loggedDeferred = false
            loggedV2Experimental = false
            unbindPassiveAffernetLocked()
            teardownActiveSessionLocked(unbindService = true)
        }
        if (previousProtocol == BikeProtocol.V1_CALLBACK &&
            binderToUnregister != null &&
            binderToUnregister.isBinderAlive
        ) {
            Thread({ binderOps.unregisterV1Callback(binderToUnregister) }, "VeloSpark-Unreg").apply {
                isDaemon = true
                start()
            }
        }
        binderOps.close()
    }

    private fun bindInternalLocked() {
        if (isStopped) return
        unbindQuietlyLocked()

        val previousProtocol = detectedProtocol
        val rawProtocol = detector()
        val protocol = if (rawProtocol == BikeProtocol.V1_CALLBACK && useSensorDataFallback) {
            BikeProtocol.V1_SENSORDATA
        } else {
            rawProtocol
        }
        if (protocol != previousProtocol) {
            detectedProtocol = protocol
            Timber.i("Detected Peloton sensor protocol: %s", protocol)
        }

        when (protocol) {
            BikeProtocol.UNSUPPORTED -> {
                if (!loggedUnsupported) {
                    loggedUnsupported = true
                    Timber.w("Peloton sensor IPC unsupported on this device; halting sensor client")
                }
                return
            }

            BikeProtocol.DEFERRED_PLATFORM -> {
                if (!loggedDeferred) {
                    loggedDeferred = true
                    Timber.i("Peloton platform not yet populated; deferring sensor bind with backoff")
                }
                scheduleRebindLocked()
                return
            }

            BikeProtocol.V1_CALLBACK,
            BikeProtocol.V1_SENSORDATA,
            BikeProtocol.V2_POLLING -> {
                if (previousProtocol == BikeProtocol.DEFERRED_PLATFORM) {
                    rebindDelayMs = INITIAL_REBIND_DELAY_MS
                }
                if (protocol == BikeProtocol.V2_POLLING && !loggedV2Experimental) {
                    loggedV2Experimental = true
                    Timber.i("Using experimental community-contributed Bike+ IBikeInterface (tx=14) polling mode")
                }
                pendingProtocol = protocol
                try {
                    hasBindRequested = true
                    val bound = when (protocol) {
                        BikeProtocol.V1_CALLBACK -> binderOps.bindService(ACTION_V1_INTERFACE, connection)
                        BikeProtocol.V1_SENSORDATA -> {
                            if (!passiveAffernetStopRequested) {
                                ensurePassiveAffernetLocked()
                            }
                            binderOps.bindSensorDataService(connection)
                        }
                        BikeProtocol.V2_POLLING -> binderOps.bindService(ACTION_V2_INTERFACE, connection)
                        else -> false
                    }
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
        }
    }

    private fun syncV2PollingLocked(initialDelayMs: Long) {
        val protocol = activeProtocol
        val isPolledProtocol = protocol == BikeProtocol.V2_POLLING || protocol == BikeProtocol.V1_SENSORDATA
        val shouldPoll = !isStopped &&
            isPolledProtocol &&
            activeBinder != null &&
            isPollingActive
        if (!shouldPoll) {
            v2PollJob?.cancel()
            v2PollJob = null
            return
        }
        if (v2PollJob?.isActive == true) {
            return
        }
        val binder = activeBinder ?: return
        val inFlight = activeV2PollInFlight ?: return
        val activePollProtocol = protocol ?: return
        v2PollJob = scope.launch {
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            var lastActiveMs = clockMs()
            var nextPollMs = lastActiveMs
            while (isActive) {
                val result = pollTelemetryGuarded(binder, activePollProtocol, inFlight)
                val continueLoop = handleV2PollResult(binder, result)
                if (!continueLoop) {
                    break
                }
                val nowMs = clockMs()
                val isPedaling = result.outcome == V2PollOutcome.DATA_PRESENT &&
                    (result.rpm > 0L || result.powerCentiWatts > 0L)
                if (isPedaling) {
                    lastActiveMs = nowMs
                }
                val pollIntervalMs = if (nowMs - lastActiveMs >= v2IdleBackoffAfterMs) {
                    v2IdlePollIntervalMs
                } else {
                    v2PollIntervalMs
                }
                nextPollMs += pollIntervalMs
                if (nextPollMs < nowMs) {
                    nextPollMs = nowMs + pollIntervalMs
                }
                val waitMs = (nextPollMs - nowMs).coerceAtLeast(1L)
                delay(waitMs)
            }
        }
    }

    private fun handleV2PollResult(binder: IBinder, result: V2PollResult): Boolean {
        var shouldStopAffernet = false
        val continueLoop = synchronized(stateLock) {
            if (isStopped || activeBinder !== binder) {
                return@synchronized false
            }
            val proto = activeProtocol
            when (result.outcome) {
                V2PollOutcome.DATA_PRESENT -> {
                    consecutiveErrors = 0
                    val nowElapsedMs = clockMs()
                    synchronized(telemetryLock) {
                        latestRpm = result.rpm
                        latestPowerCentiWatts = result.powerCentiWatts
                        latestResistance = result.resistance
                        latestUpdatedElapsedMs = nowElapsedMs
                        hasTelemetry = true
                    }
                    true
                }

                V2PollOutcome.NO_DATA -> {
                    consecutiveErrors = 0
                    synchronized(telemetryLock) {
                        hasTelemetry = false
                        latestResistance = -1
                    }
                    true
                }

                V2PollOutcome.DEAD_OBJECT -> {
                    Timber.w("%s binder dead during poll (%s)", proto, result.diagnostic)
                    teardownActiveSessionLocked(unbindService = true)
                    scheduleRebindLocked()
                    false
                }

                V2PollOutcome.TRANSPORT_ERROR -> {
                    consecutiveErrors++
                    val nowMs = clockMs()
                    val shouldLog = consecutiveErrors == 1 ||
                        consecutiveErrors >= V2_MAX_CONSECUTIVE_ERRORS ||
                        lastV2ErrorLogMs == Long.MIN_VALUE ||
                        nowMs - lastV2ErrorLogMs >= ERROR_LOG_INTERVAL_MS
                    if (shouldLog) {
                        lastV2ErrorLogMs = nowMs
                        Timber.w(
                            "%s poll transport error (%d/%d): %s",
                            proto,
                            consecutiveErrors,
                            V2_MAX_CONSECUTIVE_ERRORS,
                            result.diagnostic
                        )
                    }
                    if (consecutiveErrors >= V2_MAX_CONSECUTIVE_ERRORS) {
                        if (proto == BikeProtocol.V1_SENSORDATA &&
                            hasPassiveAffernetBind &&
                            !passiveAffernetStopRequested
                        ) {
                            passiveAffernetStopRequested = true
                            unbindPassiveAffernetLocked()
                            shouldStopAffernet = true
                        }
                        teardownActiveSessionLocked(unbindService = true)
                        scheduleRebindLocked()
                        false
                    } else {
                        true
                    }
                }
            }
        }
        if (shouldStopAffernet) {
            Timber.w("Releasing passive Affernet binding and requesting one-time Affernet stop after poll failures")
            binderOps.stopAffernetService()
        }
        return continueLoop
    }

    private suspend fun pollV2TelemetryGuarded(
        binder: IBinder,
        inFlight: AtomicBoolean
    ): V2PollResult = pollTelemetryGuarded(binder, BikeProtocol.V2_POLLING, inFlight)

    private suspend fun pollTelemetryGuarded(
        binder: IBinder,
        protocol: BikeProtocol,
        inFlight: AtomicBoolean
    ): V2PollResult {
        if (!inFlight.compareAndSet(false, true)) {
            return V2PollResult(V2PollOutcome.TRANSPORT_ERROR, diagnostic = "pollInFlight busy")
        }
        val effectiveTimeoutMs = if (protocol == BikeProtocol.V1_SENSORDATA) {
            minOf(pollTimeoutMs, SENSORDATA_POLL_TIMEOUT_MS)
        } else {
            pollTimeoutMs
        }
        val deferred = CompletableDeferred<V2PollResult>()
        val workerJob = scope.launch(ioDispatcher) {
            try {
                val res = if (protocol == BikeProtocol.V1_SENSORDATA) {
                    binderOps.pollSensorData(binder, effectiveTimeoutMs, includeResistanceInPoll)
                } else {
                    binderOps.pollV2Telemetry(binder)
                }
                deferred.complete(res)
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    deferred.cancel(t)
                } else {
                    deferred.completeExceptionally(t)
                }
            } finally {
                inFlight.set(false)
            }
        }
        workerJob.invokeOnCompletion { cause ->
            if (cause != null) {
                inFlight.set(false)
                if (!deferred.isCompleted) {
                    deferred.completeExceptionally(cause)
                }
            }
        }
        return withTimeoutOrNull(effectiveTimeoutMs) {
            deferred.await()
        } ?: V2PollResult(
            V2PollOutcome.TRANSPORT_ERROR,
            diagnostic = "poll timed out after $effectiveTimeoutMs ms"
        )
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
        v2PollJob?.cancel()
        v2PollJob = null

        val oldDeathBinder = linkedDeathBinder
        val oldDeathRecipient = linkedDeathRecipient
        linkedDeathBinder = null
        linkedDeathRecipient = null

        pendingBinder = null
        pendingProtocol = null
        activeBinder = null
        activeProtocol = null
        activeV2PollInFlight = null
        consecutiveErrors = 0
        isSensorBound = false

        synchronized(telemetryLock) {
            hasTelemetry = false
            latestRpm = 0L
            latestPowerCentiWatts = 0L
            latestResistance = -1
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

    private fun ensurePassiveAffernetLocked() {
        if (hasPassiveAffernetBind) return
        try {
            hasPassiveAffernetBind = true
            val bound = binderOps.bindService(ACTION_V1_INTERFACE, passiveAffernetConnection)
            if (!bound) {
                unbindPassiveAffernetLocked()
            }
        } catch (e: Exception) {
            Timber.w(e, "Passive Affernet bind failed")
            unbindPassiveAffernetLocked()
        }
    }

    private fun unbindPassiveAffernetLocked() {
        if (hasPassiveAffernetBind) {
            try {
                binderOps.unbindService(passiveAffernetConnection)
            } catch (e: Exception) {
                Timber.w(e, "Passive Affernet unbind error")
            } finally {
                hasPassiveAffernetBind = false
            }
        }
    }

    private fun performV2DescriptorAndDeath(binder: IBinder): V2DeathLinkResult =
        performDescriptorAndDeath(binder, DESCRIPTOR_V2_INTERFACE, "V2")

    private fun performDescriptorAndDeath(
        binder: IBinder,
        expectedDescriptor: String,
        label: String
    ): V2DeathLinkResult {
        val descriptor = try {
            binder.interfaceDescriptor
        } catch (e: Exception) {
            Timber.w(e, "Failed to read %s interfaceDescriptor", label)
            return V2DeathLinkResult(linked = false, recipient = null)
        }
        if (descriptor != expectedDescriptor) {
            Timber.w("Unexpected %s interfaceDescriptor: %s", label, descriptor)
            return V2DeathLinkResult(linked = false, recipient = null)
        }

        val recipient = IBinder.DeathRecipient { onBinderDied(binder) }
        return try {
            binder.linkToDeath(recipient, 0)
            V2DeathLinkResult(linked = true, recipient = recipient)
        } catch (e: RemoteException) {
            Timber.w(e, "linkToDeath failed during %s handshake", label)
            V2DeathLinkResult(linked = false, recipient = null)
        }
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
