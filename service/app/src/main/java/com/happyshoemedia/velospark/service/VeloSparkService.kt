package com.happyshoemedia.velospark.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.happyshoemedia.velospark.R
import com.happyshoemedia.velospark.VeloSparkApp
import com.happyshoemedia.velospark.ble.PowerSpeedModel
import com.happyshoemedia.velospark.ble.VeloSparkBleServer
import com.happyshoemedia.velospark.ui.RideOverlayController
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import timber.log.Timber

/**
 * Headless Android Foreground Service hosting the BLE Cycling Power Service peripheral.
 *
 * Requirements:
 * - Runs with foregroundServiceType="connectedDevice" (API 29+).
 * - Displays a silent, low-priority persistent notification.
 * - Acquires a PARTIAL_WAKE_LOCK to prevent CPU sleep during workouts / screen sleep.
 * - Acquires a screen wake lock (SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP) while
 *   the opt-in blackout ride overlay is showing so pedaling wakes a sleeping screen.
 * - Auto-initializes BikeSensorClient and VeloSparkBleServer for 1.0 Hz telemetry streaming.
 */
class VeloSparkService : LifecycleService() {

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "velospark_service_channel"
        const val NOTIFICATION_ID = 1818

        const val ACTION_START = "com.happyshoemedia.velospark.action.START"
        const val ACTION_STOP = "com.happyshoemedia.velospark.action.STOP"
        const val ACTION_STATUS = "com.happyshoemedia.velospark.action.STATUS"

        private const val WAKELOCK_TAG = "VeloSpark:BleServiceWakeLock"
        private const val SCREEN_WAKELOCK_TAG = "VeloSpark:RideOverlayScreenWakeLock"
    }

    private val daemonExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.e(throwable, "Uncaught daemon coroutine exception")
    }
    private val daemonScope by lazy {
        lifecycleScope + Dispatchers.Default + daemonExceptionHandler
    }

    private val wakeLockLock = Any()
    @Volatile
    private var bleServer: VeloSparkBleServer? = null
    @Volatile
    private var sensorClient: BikeSensorClient? = null
    @Volatile
    private var overlayController: RideOverlayController? = null
    private var overlayJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var isStarted = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    @SuppressLint("LogNotTimber")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val action = intent?.action ?: ACTION_START

        when (action) {
            ACTION_STOP -> {
                enterForeground()
                stopService()
                return START_NOT_STICKY
            }
            ACTION_STATUS -> {
                enterForeground()
                if (!isStarted) {
                    Log.i(VeloSparkApp.LOG_TAG, "VeloSparkService is not running")
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                bleServer?.logStatusDump()
                return START_STICKY
            }
            ACTION_START -> {
                startServiceForeground()
                return START_STICKY
            }
            else -> {
                Timber.w("Received unrecognized service action: %s", action)
                enterForeground()
                if (!isStarted) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
        }
    }

    private fun enterForeground() {
        val notification = buildNotification()

        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }

        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundType)
    }

    private fun startServiceForeground() {
        // Always satisfy Android's startForegroundService() 5-second contract even on repeat START intents
        enterForeground()
        val newlyStarted = synchronized(wakeLockLock) {
            val wasStarted = isStarted
            isStarted = true
            !wasStarted
        }
        startSensorClient()
        startBlePeripheral()
        startRideOverlayLoop()

        if (newlyStarted) {
            Timber.i("VeloSparkService started")
        }
    }

    private fun canDrawOverlays(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            Settings.canDrawOverlays(applicationContext)
    }

    private fun startRideOverlayLoop() {
        if (overlayJob?.isActive == true) return
        overlayJob = daemonScope.launch {
            val sample = BikeSensorClient.TelemetrySample()
            var lastOverlayEnabled = false
            var cachedCanDrawOverlays = false
            var lastPermissionCheckMs = Long.MIN_VALUE
            var lastTickMs = SystemClock.elapsedRealtime()
            var nextTickMs = lastTickMs
            while (isActive) {
                val nowMs = SystemClock.elapsedRealtime()
                if (lastPermissionCheckMs == Long.MIN_VALUE || nowMs - lastPermissionCheckMs >= 5000L) {
                    cachedCanDrawOverlays = canDrawOverlays()
                    lastPermissionCheckMs = nowMs
                }

                val client = sensorClient
                val overlayEnabled = client != null && cachedCanDrawOverlays
                val transitioned = overlayEnabled != lastOverlayEnabled
                if (transitioned) {
                    lastOverlayEnabled = overlayEnabled
                    syncClientActivityState(cachedCanDrawOverlays)
                }
                if (overlayEnabled) {
                    val controller = overlayController ?: synchronized(wakeLockLock) {
                        if (!isStarted) return@launch
                        overlayController ?: RideOverlayController(
                            context = applicationContext,
                            onVisibilityChanged = { syncClientActivityState() }
                        ).also { overlayController = it }
                    }
                    client?.readCurrentTelemetry(sample)
                    val pedaling = sample.rpm > 0.0 || sample.watts > 0
                    if (pedaling || controller.isShowing || controller.isPendingShow || transitioned) {
                        val deltaSeconds = ((nowMs - lastTickMs) / 1000.0).coerceAtLeast(0.0)
                        lastTickMs = nowMs
                        val speedMph = PowerSpeedModel.powerToSpeedMph(sample.watts.toDouble())
                        controller.onTelemetryTick(
                            enabled = true,
                            watts = sample.watts,
                            rpm = sample.rpm,
                            resistance = sample.resistance,
                            speedMph = speedMph,
                            deltaSeconds = deltaSeconds
                        )
                    }
                    nextTickMs += 1000L
                    val afterMs = SystemClock.elapsedRealtime()
                    if (nextTickMs < afterMs) {
                        nextTickMs = afterMs + 1000L
                    }
                    delay((nextTickMs - afterMs).coerceAtLeast(1L))
                } else {
                    if (transitioned) {
                        overlayController?.onTelemetryTick(
                            enabled = false,
                            watts = 0,
                            rpm = 0.0,
                            resistance = -1,
                            speedMph = 0.0,
                            deltaSeconds = 0.0
                        )
                    }
                    delay(5000L)
                    nextTickMs = SystemClock.elapsedRealtime()
                    lastTickMs = nextTickMs
                }
            }
        }
    }

    private fun startSensorClient() {
        if (sensorClient == null) {
            sensorClient = BikeSensorClient(applicationContext, daemonScope)
        }
        sensorClient?.start()
    }

    private fun startBlePeripheral() {
        if (bleServer == null) {
            bleServer = VeloSparkBleServer(
                context = applicationContext,
                telemetryReader = { sample ->
                    val client = sensorClient
                    if (client != null) {
                        client.readCurrentTelemetry(sample)
                    } else {
                        sample.watts = 0
                        sample.rpm = 0.0
                    }
                },
                sensorBoundProvider = { sensorClient?.isSensorBound == true },
                sensorProtocolProvider = { sensorClient?.statusSummary() ?: "STOPPED" },
                scope = daemonScope,
                onHasConnectedClientsChanged = { _ ->
                    syncClientActivityState()
                }
            )
        }
        bleServer?.start()
    }

    private fun syncClientActivityState(canDrawOverlaysOverride: Boolean? = null) {
        val canDraw = canDrawOverlaysOverride ?: canDrawOverlays()
        synchronized(wakeLockLock) {
            val client = sensorClient
            val activeClients = isStarted && (bleServer?.hasActiveClients() == true)
            val overlayNeedsPolling = isStarted && canDraw
            val overlayShowing = overlayNeedsPolling && (overlayController?.isShowing == true)
            if (activeClients) {
                acquireWakeLockLocked()
            } else {
                releaseWakeLockLocked()
            }
            if (overlayShowing) {
                acquireScreenWakeLockLocked()
            } else {
                releaseScreenWakeLockLocked()
            }
            client?.setPollingActive(
                active = activeClients || overlayNeedsPolling,
                includeResistance = overlayShowing
            )
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLockLocked() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLockLocked() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            Timber.w(e, "Error releasing wake lock")
        } finally {
            wakeLock = null
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout")
    private fun acquireScreenWakeLockLocked() {
        if (screenWakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        screenWakeLock = powerManager?.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            SCREEN_WAKELOCK_TAG
        )?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseScreenWakeLockLocked() {
        try {
            if (screenWakeLock?.isHeld == true) {
                screenWakeLock?.release()
            }
        } catch (e: Exception) {
            Timber.w(e, "Error releasing screen wake lock")
        } finally {
            screenWakeLock = null
        }
    }

    private fun stopService() {
        Timber.i("VeloSparkService stopped")
        teardownComponents()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        Timber.i("VeloSparkService destroyed")
        teardownComponents()
        super.onDestroy()
    }

    private fun teardownComponents() {
        val oldSensorClient: BikeSensorClient?
        val oldBleServer: VeloSparkBleServer?
        val oldOverlay: RideOverlayController?
        val oldOverlayJob: Job?
        synchronized(wakeLockLock) {
            isStarted = false
            oldSensorClient = sensorClient
            sensorClient = null
            oldBleServer = bleServer
            bleServer = null
            oldOverlay = overlayController
            overlayController = null
            oldOverlayJob = overlayJob
            overlayJob = null
            releaseWakeLockLocked()
            releaseScreenWakeLockLocked()
        }
        oldOverlayJob?.cancel()
        oldOverlay?.stop()
        oldSensorClient?.stop()
        oldBleServer?.stop()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
