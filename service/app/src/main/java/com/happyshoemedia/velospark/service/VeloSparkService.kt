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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.happyshoemedia.velospark.R
import com.happyshoemedia.velospark.ble.VeloSparkBleServer
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.plus
import timber.log.Timber

/**
 * Headless Android Foreground Service hosting the BLE Cycling Power Service peripheral.
 *
 * Requirements:
 * - Runs with foregroundServiceType="connectedDevice" (API 29+).
 * - Displays a silent, low-priority persistent notification.
 * - Acquires a PARTIAL_WAKE_LOCK to prevent CPU sleep during workouts / screen sleep.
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
    private var wakeLock: PowerManager.WakeLock? = null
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
                    Log.i("VELOSPARK", "VeloSparkService is not running")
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

        if (newlyStarted) {
            Timber.i("VeloSparkService started")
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

    private fun syncClientActivityState() {
        val client: BikeSensorClient?
        val activeClients: Boolean
        synchronized(wakeLockLock) {
            client = sensorClient
            activeClients = isStarted && (bleServer?.hasActiveClients() == true)
            if (activeClients) {
                acquireWakeLockLocked()
            } else {
                releaseWakeLockLocked()
            }
        }
        client?.setPollingActive(activeClients)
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
        synchronized(wakeLockLock) {
            isStarted = false
            oldSensorClient = sensorClient
            sensorClient = null
            oldBleServer = bleServer
            bleServer = null
            releaseWakeLockLocked()
        }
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
