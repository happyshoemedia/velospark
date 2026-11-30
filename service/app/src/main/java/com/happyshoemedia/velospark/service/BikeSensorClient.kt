package com.happyshoemedia.velospark.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import com.happyshoemedia.velospark.ble.CyclingTelemetryIntegrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.roundToInt

/**
 * Binds to the bike's internal sensor service (IV1Interface)
 * and streams live telemetry (power in centiwatts, RPM).
 */
class BikeSensorClient(
    private val context: Context,
    private val scope: CoroutineScope
) {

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

    companion object {
        private const val SENSOR_PACKAGE = "com.onepeloton.affernetservice"
        private const val ACTION_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"
        private const val DESCRIPTOR_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"
        private const val DESCRIPTOR_V1_CALLBACK = "com.onepeloton.affernetservice.IV1Callback"

        private const val TX_REGISTER_CALLBACK = 1
        private const val TX_UNREGISTER_CALLBACK = 2
        private const val TX_ON_SENSOR_DATA_CHANGE = 1

        private const val STALE_TELEMETRY_MS = 3000L
        private const val BIND_TIMEOUT_MS = 15_000L
        private const val INITIAL_REBIND_DELAY_MS = 1000L
        private const val MAX_REBIND_DELAY_MS = 30_000L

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
            out.watts = (powerCentiWatts / 100.0).roundToInt().coerceAtLeast(0)
            out.rpm = rpm.toDouble().coerceIn(0.0, CyclingTelemetryIntegrator.MAX_CADENCE_RPM)
        }
    }

    private val stateLock = Any()
    private val telemetryLock = Any()
    private var v1Binder: IBinder? = null
    private var pendingBinder: IBinder? = null
    private var hasBindRequested = false
    @Volatile
    private var isStopped = false
    private var rebindJob: Job? = null
    private var bindTimeoutJob: Job? = null
    private var rebindDelayMs = INITIAL_REBIND_DELAY_MS
    private var hasTelemetry = false
    private var latestRpm: Long = 0L
    private var latestPowerCentiWatts: Long = 0L
    private var latestUpdatedElapsedMs: Long = 0L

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
            nowElapsedMs = SystemClock.elapsedRealtime(),
            out = out
        )
    }

    private val callbackBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == TX_ON_SENSOR_DATA_CHANGE) {
                data.enforceInterface(DESCRIPTOR_V1_CALLBACK)
                val present = data.readInt()
                if (present != 0) {
                    val rpm = data.readLong()
                    val power = data.readLong()
                    val nowElapsedMs = SystemClock.elapsedRealtime()
                    synchronized(telemetryLock) {
                        latestRpm = rpm
                        latestPowerCentiWatts = power
                        latestUpdatedElapsedMs = nowElapsedMs
                        hasTelemetry = true
                    }
                }
                reply?.writeNoException()
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Timber.i("Sensor service connected: %s", name)
            val binder = service
            if (binder == null) {
                synchronized(stateLock) {
                    bindTimeoutJob?.cancel()
                    bindTimeoutJob = null
                    rebindJob?.cancel()
                    rebindJob = null
                    pendingBinder = null
                    v1Binder = null
                    isSensorBound = false
                    if (isStopped) {
                        unbindQuietlyLocked()
                    } else {
                        scheduleRebindLocked()
                    }
                }
                return
            }
            synchronized(stateLock) {
                bindTimeoutJob?.cancel()
                bindTimeoutJob = null
                rebindJob?.cancel()
                rebindJob = null
                if (isStopped) {
                    unbindQuietlyLocked()
                    return
                }
                pendingBinder = binder
            }

            // Execute synchronous Binder callback registration off the Main thread and outside stateLock
            scope.launch {
                val registered = registerCallback(binder)
                var shouldUnregister = false
                synchronized(stateLock) {
                    if (isStopped || pendingBinder !== binder) {
                        shouldUnregister = registered
                        if (pendingBinder === binder) {
                            pendingBinder = null
                        }
                        return@synchronized
                    }
                    pendingBinder = null
                    if (registered) {
                        rebindDelayMs = INITIAL_REBIND_DELAY_MS
                        v1Binder = binder
                        isSensorBound = true
                    } else {
                        v1Binder = null
                        isSensorBound = false
                        scheduleRebindLocked()
                    }
                }
                if (shouldUnregister) {
                    unregisterCallback(binder)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Timber.w("Sensor service disconnected: %s", name)
            synchronized(stateLock) {
                bindTimeoutJob?.cancel()
                bindTimeoutJob = null
                pendingBinder = null
                v1Binder = null
                isSensorBound = false
                scheduleRebindLocked()
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            Timber.w("Sensor binding died: %s", name)
            synchronized(stateLock) {
                bindTimeoutJob?.cancel()
                bindTimeoutJob = null
                pendingBinder = null
                v1Binder = null
                isSensorBound = false
                scheduleRebindLocked()
            }
        }

        override fun onNullBinding(name: ComponentName?) {
            Timber.e("Sensor null binding: %s", name)
            synchronized(stateLock) {
                bindTimeoutJob?.cancel()
                bindTimeoutJob = null
                pendingBinder = null
                v1Binder = null
                isSensorBound = false
                scheduleRebindLocked()
            }
        }
    }

    fun start() {
        synchronized(stateLock) {
            isStopped = false
            if (v1Binder != null || pendingBinder != null || hasBindRequested) return
            bindInternalLocked()
        }
    }

    private fun bindInternalLocked() {
        if (isStopped) return
        val intent = Intent(ACTION_V1_INTERFACE).apply {
            setPackage(SENSOR_PACKAGE)
        }
        try {
            hasBindRequested = true
            val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (!bound) {
                // Release the ServiceDispatcher registered in LoadedApk even when bindService returns false
                unbindQuietlyLocked()
                scheduleRebindLocked()
            } else {
                scheduleBindTimeoutLocked()
            }
        } catch (e: Exception) {
            Timber.e(e, "bindService failed")
            unbindQuietlyLocked()
            scheduleRebindLocked()
        }
    }

    private fun scheduleBindTimeoutLocked() {
        bindTimeoutJob?.cancel()
        bindTimeoutJob = scope.launch {
            delay(BIND_TIMEOUT_MS)
            synchronized(stateLock) {
                bindTimeoutJob = null
                if (!isStopped && hasBindRequested && v1Binder == null && pendingBinder == null) {
                    Timber.w("Sensor service bind timed out after %d ms; retrying", BIND_TIMEOUT_MS)
                    unbindQuietlyLocked()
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
                if (!isStopped && v1Binder == null && pendingBinder == null) {
                    unbindQuietlyLocked()
                    bindInternalLocked()
                }
            }
        }
    }

    fun stop() {
        val binderToUnregister: IBinder?
        synchronized(stateLock) {
            isStopped = true
            bindTimeoutJob?.cancel()
            bindTimeoutJob = null
            rebindJob?.cancel()
            rebindJob = null
            rebindDelayMs = INITIAL_REBIND_DELAY_MS
            binderToUnregister = v1Binder
            pendingBinder = null
            v1Binder = null
            isSensorBound = false
            synchronized(telemetryLock) {
                hasTelemetry = false
                latestRpm = 0L
                latestPowerCentiWatts = 0L
                latestUpdatedElapsedMs = 0L
            }
            unbindQuietlyLocked()
        }
        if (binderToUnregister != null) {
            Thread({ unregisterCallback(binderToUnregister) }, "VeloSpark-Unreg").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun unbindQuietlyLocked() {
        if (hasBindRequested) {
            try {
                context.unbindService(connection)
            } catch (e: Exception) {
                Timber.w(e, "unbindService error")
            } finally {
                hasBindRequested = false
            }
        }
    }

    private fun registerCallback(binder: IBinder): Boolean {
        return transactCallback(binder, TX_REGISTER_CALLBACK, "registerCallback")
    }

    private fun unregisterCallback(binder: IBinder) {
        transactCallback(binder, TX_UNREGISTER_CALLBACK, "unregisterCallback")
    }

    private fun transactCallback(binder: IBinder, txCode: Int, label: String): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR_V1_INTERFACE)
            data.writeStrongBinder(callbackBinder)
            data.writeString(context.packageName)
            val transacted = binder.transact(txCode, data, reply, 0)
            if (!transacted) {
                Timber.w("%s(tx=%d) returned false", label, txCode)
                return false
            }
            reply.readException()
            true
        } catch (e: Exception) {
            if (isStopped) {
                Timber.w(e, "%s(tx=%d) failed during shutdown", label, txCode)
            } else {
                Timber.e(e, "%s(tx=%d) failed", label, txCode)
            }
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
