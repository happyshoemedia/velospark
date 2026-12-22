package com.happyshoemedia.velospark.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.happyshoemedia.velospark.VeloSparkApp
import com.happyshoemedia.velospark.service.BikeSensorClient
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Android BLE Peripheral Server hosting Cycling Power Service (0x1818).
 *
 * Implements GATT specification according to ble-specs.md and standard BLE CPS expectations:
 * - Advertises "VeloSpark" name and 0x1818 Service UUID in connectable mode.
 * - Sensor Location (0x2A5D): uint8 = 0x05 (Left Crank).
 * - Cycling Power Feature (0x2A65): uint32 LE = 0x0000000C (Wheel & Crank Revs supported).
 * - Cycling Power Measurement (0x2A63): 14 bytes LE notification packet broadcast at 1.0 Hz cadence.
 * - Client Characteristic Configuration Descriptor (0x2902): handles enable notification writes.
 */
class VeloSparkBleServer(
    private val context: Context,
    private val telemetryReader: ((BikeSensorClient.TelemetrySample) -> Unit)? = null,
    private val sensorBoundProvider: () -> Boolean = { false },
    private val scope: CoroutineScope = defaultServerScope(),
    private val telemetryIntegrator: CyclingTelemetryIntegrator = CyclingTelemetryIntegrator(),
    private val onHasConnectedClientsChanged: (Boolean) -> Unit = {},
    private val sensorProtocolProvider: () -> String = { "UNKNOWN" }
) {

    companion object {
        const val DEVICE_NAME = "VeloSpark"

        val CPS_SERVICE_UUID: UUID = UUID.fromString("00001818-0000-1000-8000-00805f9b34fb")
        val CPS_MEASUREMENT_UUID: UUID = UUID.fromString("00002A63-0000-1000-8000-00805f9b34fb")
        val CPS_FEATURE_UUID: UUID = UUID.fromString("00002A65-0000-1000-8000-00805f9b34fb")
        val SENSOR_LOCATION_UUID: UUID = UUID.fromString("00002A5D-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Feature payload: uint32 LE = 0x0000000C (Bit 2 = Wheel Rev, Bit 3 = Crank Rev)
        private val FEATURE_VALUE: ByteArray = ByteBuffer.allocate(4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x0000000C)
            .array()

        // Sensor Location payload: uint8 = 5 (Left Crank)
        private val SENSOR_LOCATION_VALUE: ByteArray = byteArrayOf(0x05)

        private const val MAX_CONNECTED_CLIENTS = 2
        private const val INITIAL_ADVERTISE_RETRY_DELAY_MS = 2000L
        private const val MAX_ADVERTISE_RETRY_DELAY_MS = 30_000L
        private const val NOTIFICATION_IN_FLIGHT_TIMEOUT_MS = 900L

        private fun defaultServerScope(): CoroutineScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, throwable ->
                Timber.e(throwable, "Uncaught coroutine exception in VeloSparkBleServer")
            }
        )
    }

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val stateLock = Any()

    @Volatile
    private var gattServer: BluetoothGattServer? = null
    @Volatile
    private var advertiser: BluetoothLeAdvertiser? = null
    @Volatile
    private var measurementCharacteristic: BluetoothGattCharacteristic? = null

    // Track connected devices and their notification subscription status
    private val connectedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val subscribedDevices = ConcurrentHashMap<String, BluetoothDevice>()

    // Fixed-capacity snapshot for allocation-free 1.0 Hz multi-client notification dispatch
    private val subscribedSnapshot = arrayOfNulls<BluetoothDevice>(MAX_CONNECTED_CLIENTS)
    private var subscribedSnapshotCount = 0
    private val dispatchTargets = arrayOfNulls<BluetoothDevice>(MAX_CONNECTED_CLIENTS)

    // Double-buffered 14-byte payloads + reusable sample holder for zero-allocation 1.0 Hz ticks
    private val packetBufferA = CpsMeasurementEncoder.encode(0, 0L, 0, 0, 0)
    private val packetBufferB = CpsMeasurementEncoder.encode(0, 0L, 0, 0, 0)
    private var useBufferA = true
    private val reusableSample = BikeSensorClient.TelemetrySample()

    private var originalAdapterName: String? = null
    private var isStopped = true
    @Volatile
    private var hasConnectedClients = false
    private var receiverRegistered = false
    private var tickerJob: Job? = null
    private var gattRetryJob: Job? = null
    private var gattRetryDelayMs = INITIAL_ADVERTISE_RETRY_DELAY_MS
    private var advertiseRetryJob: Job? = null
    private var advertiseRetryDelayMs = INITIAL_ADVERTISE_RETRY_DELAY_MS

    @Volatile
    private var isAdvertising = false
    @Volatile
    private var latestEncodedPacket: ByteArray = packetBufferA
    @Volatile
    private var lastWatts: Short = 0
    @Volatile
    private var lastRpm: Double = 0.0
    @Volatile
    private var lastSpeedMph: Double = 0.0
    private val totalPacketsNotified = AtomicLong(0L)

    // Per-device notification in-flight tracking (fixed-size arrays for zero-allocation 1.0 Hz ticks)
    private val inFlightLock = Any()
    private val inFlightAddresses = arrayOfNulls<String>(MAX_CONNECTED_CLIENTS)
    private val inFlightSinceMs = LongArray(MAX_CONNECTED_CLIENTS)

    private val adapterStateDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val tickerDispatcher = Dispatchers.Default.limitedParallelism(1)

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            val prevState = intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, BluetoothAdapter.ERROR)
            Timber.i("Bluetooth adapter state change: %d -> %d", prevState, state)
            when (state) {
                BluetoothAdapter.STATE_ON -> {
                    scope.launch(adapterStateDispatcher) {
                        val presenceChanged = synchronized(stateLock) {
                            if (isStopped) return@synchronized null
                            Timber.i("Bluetooth adapter ON; auto-recovering BLE server")
                            val changed = teardownBleSessionLocked()
                            openGattAndStartLocked()
                            changed
                        }
                        notifyClientPresenceChanged(presenceChanged)
                    }
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    scope.launch(adapterStateDispatcher) {
                        val presenceChanged = synchronized(stateLock) {
                            if (isStopped) return@synchronized null
                            Timber.i("Bluetooth adapter turning OFF; releasing BLE session state")
                            teardownBleSessionLocked()
                        }
                        notifyClientPresenceChanged(presenceChanged)
                    }
                }
            }
        }
    }

    data class ServerStatus(
        val isSensorBound: Boolean,
        val isAdvertising: Boolean,
        val connectedDevicesCount: Int,
        val connectedDeviceAddresses: List<String>,
        val subscribedDevicesCount: Int,
        val subscribedDeviceAddresses: List<String>,
        val currentWatts: Short,
        val currentRpm: Double,
        val currentSpeedMph: Double,
        val totalPacketsNotified: Long,
        val sensorProtocol: String = "UNKNOWN"
    )

    fun hasActiveClients(): Boolean = hasConnectedClients

    fun getStatus(): ServerStatus {
        val reader = telemetryReader
        val useCachedTelemetry: Boolean
        val watts: Short
        val rpm: Double
        val speedMph: Double
        val advertising: Boolean
        val packetsNotified: Long
        synchronized(stateLock) {
            useCachedTelemetry = hasConnectedClients || reader == null
            watts = lastWatts
            rpm = lastRpm
            speedMph = lastSpeedMph
            advertising = isAdvertising
            packetsNotified = totalPacketsNotified.get()
        }
        val effectiveWatts: Short
        val effectiveRpm: Double
        val effectiveSpeedMph: Double
        if (useCachedTelemetry || reader == null) {
            effectiveWatts = watts
            effectiveRpm = rpm
            effectiveSpeedMph = speedMph
        } else {
            val sample = BikeSensorClient.TelemetrySample()
            reader.invoke(sample)
            val clampedWatts = sample.watts.coerceIn(0, Short.MAX_VALUE.toInt())
            val clampedRpm = if (sample.rpm.isFinite() && sample.rpm > 0.0) {
                sample.rpm.coerceAtMost(CyclingTelemetryIntegrator.MAX_CADENCE_RPM)
            } else {
                0.0
            }
            effectiveWatts = clampedWatts.toShort()
            effectiveRpm = clampedRpm
            effectiveSpeedMph = PowerSpeedModel.powerToSpeedMph(clampedWatts.toDouble())
        }
        return ServerStatus(
            isSensorBound = sensorBoundProvider(),
            isAdvertising = advertising,
            connectedDevicesCount = connectedDevices.size,
            connectedDeviceAddresses = connectedDevices.keys.toList(),
            subscribedDevicesCount = subscribedDevices.size,
            subscribedDeviceAddresses = subscribedDevices.keys.toList(),
            currentWatts = effectiveWatts,
            currentRpm = effectiveRpm,
            currentSpeedMph = effectiveSpeedMph,
            totalPacketsNotified = packetsNotified,
            sensorProtocol = sensorProtocolProvider()
        )
    }

    @SuppressLint("LogNotTimber")
    fun logStatusDump() {
        val status = getStatus()
        Log.i(VeloSparkApp.LOG_TAG, "================== VELOSPARK STATUS DUMP ==================")
        Log.i(VeloSparkApp.LOG_TAG, "Sensor IPC Bound: ${status.isSensorBound} (${status.sensorProtocol})")
        Log.i(VeloSparkApp.LOG_TAG, "Advertising Active: ${status.isAdvertising} (Device Name: '$DEVICE_NAME')")
        Log.i(VeloSparkApp.LOG_TAG, "Connected Centrals (${status.connectedDevicesCount}): ${status.connectedDeviceAddresses}")
        Log.i(VeloSparkApp.LOG_TAG, "Subscribed Centrals (${status.subscribedDevicesCount}): ${status.subscribedDeviceAddresses}")
        Log.i(
            VeloSparkApp.LOG_TAG,
            String.format(
                Locale.US,
                "Current Telemetry: %d W | %.1f RPM | %.2f mph",
                status.currentWatts.toInt(),
                status.currentRpm,
                status.currentSpeedMph
            )
        )
        Log.i(VeloSparkApp.LOG_TAG, "Total Packets Notified: ${status.totalPacketsNotified}")
        Log.i(VeloSparkApp.LOG_TAG, "===========================================================")
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            synchronized(stateLock) {
                if (isStopped || gattServer == null || connectedDevices.size >= MAX_CONNECTED_CLIENTS) {
                    stopAdvertisingLocked()
                    return
                }
                isAdvertising = true
                advertiseRetryJob?.cancel()
                advertiseRetryJob = null
                advertiseRetryDelayMs = INITIAL_ADVERTISE_RETRY_DELAY_MS
            }
            Timber.i("BLE advertising started: %s", DEVICE_NAME)
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                synchronized(stateLock) {
                    if (isStopped || gattServer == null || connectedDevices.size >= MAX_CONNECTED_CLIENTS) {
                        stopAdvertisingLocked()
                        return
                    }
                    isAdvertising = true
                    advertiseRetryJob?.cancel()
                    advertiseRetryJob = null
                    advertiseRetryDelayMs = INITIAL_ADVERTISE_RETRY_DELAY_MS
                }
                Timber.i("BLE advertising already active for '%s'", DEVICE_NAME)
            } else {
                Timber.e("BLE advertising failed for '%s' with error code: %d", DEVICE_NAME, errorCode)
                synchronized(stateLock) {
                    isAdvertising = false
                    scheduleAdvertiseRetryLocked()
                }
            }
        }
    }

    private fun scheduleAdvertiseRetryLocked() {
        if (isStopped ||
            gattServer == null ||
            bluetoothAdapter?.isEnabled != true ||
            connectedDevices.size >= MAX_CONNECTED_CLIENTS ||
            advertiseRetryJob?.isActive == true
        ) {
            return
        }
        val delayMs = advertiseRetryDelayMs
        advertiseRetryDelayMs = (advertiseRetryDelayMs * 2).coerceAtMost(MAX_ADVERTISE_RETRY_DELAY_MS)
        advertiseRetryJob = scope.launch {
            Timber.w("Scheduling BLE advertising retry in %d ms", delayMs)
            delay(delayMs)
            synchronized(stateLock) {
                advertiseRetryJob = null
                startAdvertisingLocked()
            }
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            if (service?.uuid != CPS_SERVICE_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Timber.i("GATT service added: %s", service.uuid)
                synchronized(stateLock) {
                    startAdvertisingLocked()
                }
            } else {
                Timber.e("Failed to add GATT service %s (status=%d)", service.uuid, status)
                synchronized(stateLock) {
                    closeGattServerQuietlyLocked()
                    scheduleGattRetryLocked()
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            if (device == null) return
            val address = device.address ?: return
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                var connectedCount = 0
                var presenceChanged: Boolean? = null
                val accepted = synchronized(stateLock) {
                    val didAccept = if (isStopped || gattServer == null) {
                        false
                    } else if (connectedDevices.size >= MAX_CONNECTED_CLIENTS &&
                        !connectedDevices.containsKey(address)
                    ) {
                        pruneZombieConnectionsLocked(address)
                        if (connectedDevices.size >= MAX_CONNECTED_CLIENTS) {
                            false
                        } else {
                            connectedDevices[address] = device
                            presenceChanged = syncClientPresenceLocked()
                            true
                        }
                    } else {
                        connectedDevices[address] = device
                        presenceChanged = syncClientPresenceLocked()
                        true
                    }
                    connectedCount = connectedDevices.size
                    didAccept
                }
                notifyClientPresenceChanged(presenceChanged)
                if (accepted) {
                    Timber.i("Central connected: %s (status=%d, total=%d)", address, status, connectedCount)
                    scope.launch {
                        synchronized(stateLock) {
                            if (isStopped || gattServer == null) return@synchronized
                            if (connectedDevices.size < MAX_CONNECTED_CLIENTS) {
                                if (bluetoothAdapter?.isEnabled == true) {
                                    // Android 11 BLE controllers often halt connectable advertising on peripheral connect;
                                    // reset flag so startAdvertisingLocked() keeps remaining slots discoverable.
                                    isAdvertising = false
                                    startAdvertisingLocked()
                                }
                            } else {
                                stopAdvertisingLocked()
                            }
                        }
                    }
                } else {
                    Timber.w("Rejecting extra central %s; max clients (%d) reached", address, MAX_CONNECTED_CLIENTS)
                    try {
                        gattServer?.cancelConnection(device)
                    } catch (e: Exception) {
                        Timber.w(e, "Error cancelling rejected connection for %s", address)
                    }
                }
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                var remainingCount = 0
                var presenceChanged: Boolean? = null
                val wasConnected = synchronized(stateLock) {
                    val removed = connectedDevices.remove(address) != null
                    if (subscribedDevices.remove(address) != null) {
                        refreshSubscribedSnapshotLocked()
                    }
                    presenceChanged = syncClientPresenceLocked()
                    remainingCount = connectedDevices.size
                    removed
                }
                notifyClientPresenceChanged(presenceChanged)
                clearNotificationInFlight(address, removeSlot = true)
                Timber.i(
                    "Central disconnected: %s (status=%d, wasConnected=%b, remaining=%d)",
                    address,
                    status,
                    wasConnected,
                    remainingCount
                )
                if (wasConnected && remainingCount < MAX_CONNECTED_CLIENTS) {
                    scope.launch {
                        synchronized(stateLock) {
                            if (!isStopped &&
                                gattServer != null &&
                                bluetoothAdapter?.isEnabled == true &&
                                connectedDevices.size < MAX_CONNECTED_CLIENTS
                            ) {
                                // Some Android 11 BLE controllers silently halt advertising on peripheral connect;
                                // reset flag so startAdvertisingLocked() always ensures discoverability while slots remain.
                                isAdvertising = false
                                startAdvertisingLocked()
                            }
                        }
                    }
                }
            }
        }

        // Target console runs Android 11 (API 30); API 33+ GATT overloads are unused
        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice?,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic?
        ) {
            if (device == null) return
            if (characteristic == null) {
                sendResponseSafe(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }

            val fullValue = when (characteristic.uuid) {
                CPS_FEATURE_UUID -> FEATURE_VALUE
                SENSOR_LOCATION_UUID -> SENSOR_LOCATION_VALUE
                CPS_MEASUREMENT_UUID -> latestEncodedPacket
                else -> {
                    Timber.w("Read request for unhandled characteristic: %s", characteristic.uuid)
                    sendResponseSafe(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                    return
                }
            }

            if (offset < 0 || offset > fullValue.size) {
                sendResponseSafe(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }

            sendResponseSafe(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, sliceValue(fullValue, offset))
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorReadRequest(
            device: BluetoothDevice?,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor?
        ) {
            if (device == null) return
            val address = device.address
            if (descriptor?.uuid != CCCD_UUID || address == null) {
                sendResponseSafe(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }

            val isSubscribed = synchronized(stateLock) {
                subscribedDevices.containsKey(address)
            }
            val value = if (isSubscribed) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
            if (offset < 0 || offset > value.size) {
                sendResponseSafe(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            sendResponseSafe(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, sliceValue(value, offset))
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice?,
            requestId: Int,
            descriptor: BluetoothGattDescriptor?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (device == null) return
            val address = device.address
            if (descriptor?.uuid != CCCD_UUID || address == null) {
                if (responseNeeded) {
                    sendResponseSafe(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
                return
            }

            if (preparedWrite || offset != 0) {
                if (responseNeeded) {
                    sendResponseSafe(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                }
                return
            }

            if (value == null || value.size != 2) {
                if (responseNeeded) {
                    sendResponseSafe(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, null)
                }
                return
            }

            val isEnable = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val isDisable = !isEnable && value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            if (!isEnable && !isDisable) {
                if (responseNeeded) {
                    sendResponseSafe(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                }
                return
            }

            var subscribedCount = 0
            val isConnected = synchronized(stateLock) {
                if (isStopped || gattServer == null || !connectedDevices.containsKey(address)) {
                    false
                } else {
                    if (isEnable) {
                        subscribedDevices[address] = device
                    } else {
                        subscribedDevices.remove(address)
                    }
                    refreshSubscribedSnapshotLocked()
                    subscribedCount = subscribedDevices.size
                    true
                }
            }
            if (!isConnected) {
                if (responseNeeded) {
                    sendResponseSafe(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
                return
            }

            if (isEnable) {
                Timber.i("Central subscribed (CCCD): %s (total=%d)", address, subscribedCount)
            } else {
                Timber.i("Central unsubscribed (CCCD): %s (total=%d)", address, subscribedCount)
            }

            if (responseNeeded) {
                sendResponseSafe(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
            clearNotificationInFlight(device?.address, removeSlot = false)
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Timber.w("GATT notification failed for %s (status=%d)", device?.address, status)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun pruneZombieConnectionsLocked(incomingAddress: String) {
        val manager = bluetoothManager ?: return
        val liveAddresses = try {
            manager.getConnectedDevices(BluetoothProfile.GATT_SERVER)
                .mapNotNull { it.address }
                .toHashSet()
        } catch (e: Exception) {
            Timber.w(e, "Failed to query live GATT connections")
            return
        }
        var prunedSubscription = false
        val iterator = connectedDevices.keys.iterator()
        while (iterator.hasNext()) {
            val trackedAddr = iterator.next()
            if (trackedAddr != incomingAddress && !liveAddresses.contains(trackedAddr)) {
                Timber.w("Pruning stale zombie GATT connection: %s", trackedAddr)
                iterator.remove()
                clearNotificationInFlight(trackedAddr, removeSlot = true)
                if (subscribedDevices.remove(trackedAddr) != null) {
                    prunedSubscription = true
                }
            }
        }
        if (prunedSubscription) {
            refreshSubscribedSnapshotLocked()
        }
    }

    private fun refreshSubscribedSnapshotLocked() {
        var idx = 0
        for (device in subscribedDevices.values) {
            if (idx >= MAX_CONNECTED_CLIENTS) break
            subscribedSnapshot[idx++] = device
        }
        subscribedSnapshotCount = idx
        while (idx < MAX_CONNECTED_CLIENTS) {
            subscribedSnapshot[idx++] = null
        }
    }

    private fun tryAcquireNotificationInFlight(address: String, nowMs: Long): Boolean {
        synchronized(inFlightLock) {
            var existingIdx = -1
            var emptyIdx = -1
            for (i in 0 until MAX_CONNECTED_CLIENTS) {
                val tracked = inFlightAddresses[i]
                if (tracked == address) {
                    existingIdx = i
                    break
                }
                if (tracked == null && emptyIdx == -1) {
                    emptyIdx = i
                }
            }
            val slot = if (existingIdx != -1) existingIdx else emptyIdx
            if (slot != -1) {
                val since = inFlightSinceMs[slot]
                if (existingIdx != -1 && since != 0L && nowMs - since < NOTIFICATION_IN_FLIGHT_TIMEOUT_MS) {
                    return false
                }
                inFlightAddresses[slot] = address
                inFlightSinceMs[slot] = nowMs
                return true
            }
            return true
        }
    }

    private fun clearNotificationInFlight(address: String?, removeSlot: Boolean) {
        if (address == null) return
        synchronized(inFlightLock) {
            for (i in 0 until MAX_CONNECTED_CLIENTS) {
                if (inFlightAddresses[i] == address) {
                    inFlightSinceMs[i] = 0L
                    if (removeSlot) {
                        inFlightAddresses[i] = null
                    }
                    break
                }
            }
        }
    }

    private fun clearAllNotificationsInFlight() {
        synchronized(inFlightLock) {
            for (i in 0 until MAX_CONNECTED_CLIENTS) {
                inFlightAddresses[i] = null
                inFlightSinceMs[i] = 0L
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendResponseSafe(
        device: BluetoothDevice,
        requestId: Int,
        status: Int,
        offset: Int,
        value: ByteArray?
    ) {
        try {
            gattServer?.sendResponse(device, requestId, status, offset, value)
        } catch (e: Exception) {
            Timber.w(e, "Error sending GATT response to %s", device.address)
        }
    }

    private fun sliceValue(value: ByteArray, offset: Int): ByteArray {
        if (offset <= 0) return value
        if (offset >= value.size) return byteArrayOf()
        return value.copyOfRange(offset, value.size)
    }

    /**
     * Initializes the GATT server with CPS service hierarchy and starts BLE advertising and 1.0 Hz ticker.
     */
    fun start() {
        synchronized(stateLock) {
            isStopped = false
            if (!receiverRegistered) {
                val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
                context.registerReceiver(bluetoothReceiver, filter)
                receiverRegistered = true
            }

            if (gattServer != null) {
                return
            }

            openGattAndStartLocked()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openGattAndStartLocked() {
        if (isStopped || gattServer != null) return

        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Timber.w("Bluetooth adapter not currently enabled; waiting for STATE_ON")
            return
        }

        // Set adapter name to ensure legacy 31-byte advertising truncation is avoided (in-memory only; zero disk I/O)
        try {
            val currentName = bluetoothAdapter.name
            if (originalAdapterName == null && !currentName.isNullOrEmpty() && currentName != DEVICE_NAME) {
                originalAdapterName = currentName
            }
            if (currentName != DEVICE_NAME) {
                bluetoothAdapter.name = DEVICE_NAME
            }
        } catch (e: Exception) {
            Timber.w(e, "Could not set Bluetooth adapter local name")
        }

        val openedServer = try {
            bluetoothManager?.openGattServer(context, gattServerCallback)
        } catch (e: Exception) {
            Timber.e(e, "Exception opening BluetoothGattServer")
            null
        }

        if (openedServer == null) {
            Timber.e("Failed to open BluetoothGattServer")
            scheduleGattRetryLocked()
            return
        }

        gattServer = openedServer
        gattRetryJob?.cancel()
        gattRetryJob = null
        gattRetryDelayMs = INITIAL_ADVERTISE_RETRY_DELAY_MS

        if (!setupGattServicesLocked(openedServer)) {
            closeGattServerQuietlyLocked()
            scheduleGattRetryLocked()
        }
    }

    private fun scheduleGattRetryLocked() {
        if (isStopped ||
            !receiverRegistered ||
            gattServer != null ||
            bluetoothAdapter?.isEnabled != true ||
            gattRetryJob?.isActive == true
        ) {
            return
        }
        val delayMs = gattRetryDelayMs
        gattRetryDelayMs = (gattRetryDelayMs * 2).coerceAtMost(MAX_ADVERTISE_RETRY_DELAY_MS)
        gattRetryJob = scope.launch {
            Timber.w("Scheduling GATT server open retry in %d ms", delayMs)
            delay(delayMs)
            synchronized(stateLock) {
                gattRetryJob = null
                openGattAndStartLocked()
            }
        }
    }

    /**
     * Constructs and registers the Cycling Power Service (0x1818) and its characteristics.
     */
    // Target console runs Android 11 (API 30); API 33+ GATT overloads are unused
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun setupGattServicesLocked(server: BluetoothGattServer): Boolean {
        val cpsService = BluetoothGattService(
            CPS_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        // 1. Cycling Power Feature Characteristic (0x2A65) - Read Only
        val featureChar = BluetoothGattCharacteristic(
            CPS_FEATURE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            value = FEATURE_VALUE
        }
        cpsService.addCharacteristic(featureChar)

        // 2. Sensor Location Characteristic (0x2A5D) - Read Only
        val sensorLocationChar = BluetoothGattCharacteristic(
            SENSOR_LOCATION_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            value = SENSOR_LOCATION_VALUE
        }
        cpsService.addCharacteristic(sensorLocationChar)

        // 3. Cycling Power Measurement Characteristic (0x2A63) - Notify | Read + CCCD (0x2902)
        val measurementChar = BluetoothGattCharacteristic(
            CPS_MEASUREMENT_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            value = latestEncodedPacket
        }

        val cccd = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        ).apply {
            value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        }
        measurementChar.addDescriptor(cccd)

        cpsService.addCharacteristic(measurementChar)
        measurementCharacteristic = measurementChar

        try {
            server.clearServices()
        } catch (e: Exception) {
            Timber.w(e, "Error clearing GATT services before addService")
        }

        return try {
            server.addService(cpsService)
        } catch (e: Exception) {
            Timber.e(e, "Error adding CPS GATT service")
            false
        }
    }

    /**
     * Starts BLE advertising for CPS (0x1818).
     *
     * Advertises:
     * - Primary Packet: Name "VeloSpark" + Service UUID 0x1818 (18 bytes total, within 31-byte legacy PDU)
     * - Scan Response Packet: Name "VeloSpark" + Service UUID 0x1818
     * This guarantees both passive and active BLE scanners receive both the identity and the
     * service UUID under all conditions without packet truncation.
     */
    @SuppressLint("MissingPermission")
    private fun startAdvertisingLocked() {
        if (isStopped ||
            gattServer == null ||
            bluetoothAdapter?.isEnabled != true ||
            connectedDevices.size >= MAX_CONNECTED_CLIENTS ||
            isAdvertising
        ) {
            return
        }
        val leAdvertiser = try {
            bluetoothAdapter.bluetoothLeAdvertiser
        } catch (e: Exception) {
            Timber.w(e, "Error obtaining BluetoothLeAdvertiser")
            null
        }
        advertiser = leAdvertiser
        if (leAdvertiser == null) {
            Timber.e("BluetoothLeAdvertiser not available on this device")
            scheduleAdvertiseRetryLocked()
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0) // Advertise indefinitely
            .build()

        // Primary Advertisement: Include Name and 0x1818
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .addServiceUuid(ParcelUuid(CPS_SERVICE_UUID))
            .build()

        // Scan Response: Also provide Name and 0x1818 for active scanners
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .addServiceUuid(ParcelUuid(CPS_SERVICE_UUID))
            .build()

        try {
            leAdvertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
        } catch (e: Exception) {
            Timber.e(e, "Failed to start BLE advertising")
            isAdvertising = false
            scheduleAdvertiseRetryLocked()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingLocked() {
        advertiseRetryJob?.cancel()
        advertiseRetryJob = null
        advertiseRetryDelayMs = INITIAL_ADVERTISE_RETRY_DELAY_MS
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (e: Exception) {
            Timber.w(e, "Error stopping advertiser")
        } finally {
            advertiser = null
            isAdvertising = false
        }
    }

    private fun syncClientPresenceLocked(): Boolean? {
        val nowHasClients = !isStopped && gattServer != null && connectedDevices.isNotEmpty()
        if (nowHasClients == hasConnectedClients) return null
        hasConnectedClients = nowHasClients
        if (nowHasClients) {
            startTickerLocked()
        } else {
            tickerJob?.cancel()
            tickerJob = null
        }
        return nowHasClients
    }

    private fun notifyClientPresenceChanged(nowHasClients: Boolean?) {
        if (nowHasClients == null) return
        try {
            onHasConnectedClientsChanged(nowHasClients)
        } catch (e: Exception) {
            Timber.w(e, "Error in onHasConnectedClientsChanged(%b)", nowHasClients)
        }
    }

    /**
     * Starts the 1.0 Hz coroutine ticker that integrates cycling telemetry and notifies subscribed centrals.
     */
    private fun startTickerLocked() {
        tickerJob?.cancel()
        tickerJob = scope.launch(tickerDispatcher) {
            try {
                // Refresh latestEncodedPacket immediately on connect without advancing revolution counters
                broadcastTick(0.0)
            } catch (e: Exception) {
                Timber.e(e, "Error during initial broadcast tick")
            }
            var lastTickMs = SystemClock.elapsedRealtime()
            var nextTickMs = lastTickMs + 1000L
            while (isActive) {
                val waitMs = (nextTickMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                delay(waitMs)
                val nowMs = SystemClock.elapsedRealtime()
                val deltaSeconds = ((nowMs - lastTickMs) / 1000.0).coerceAtLeast(0.0)
                lastTickMs = nowMs
                nextTickMs += 1000L
                // Avoid burst catch-up if the thread was stalled for > 1 s
                if (nextTickMs < nowMs) {
                    nextTickMs = nowMs + 1000L
                }
                try {
                    broadcastTick(deltaSeconds)
                } catch (e: Exception) {
                    Timber.e(e, "Error during broadcast tick")
                }
            }
        }
    }

    /**
     * Generates a telemetry packet and dispatches GATT notifications to subscribed devices
     * with zero heap allocations on the steady-state 1.0 Hz path.
     */
    // Target console runs Android 11 (API 30); API 33+ GATT overloads are unused
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    internal fun broadcastTick(deltaSeconds: Double = 1.0) {
        val server: BluetoothGattServer?
        val char: BluetoothGattCharacteristic?
        val targetCount: Int
        val outPacket: ByteArray
        synchronized(stateLock) {
            if (isStopped) return
            val reader = telemetryReader
            if (reader != null) {
                reader.invoke(reusableSample)
            } else {
                reusableSample.watts = 0
                reusableSample.rpm = 0.0
            }
            val watts = reusableSample.watts
            val rpm = reusableSample.rpm

            outPacket = if (useBufferA) packetBufferA else packetBufferB
            useBufferA = !useBufferA

            telemetryIntegrator.tickInto(
                watts = watts,
                rpm = rpm,
                deltaSeconds = deltaSeconds,
                outPacket = outPacket
            )

            lastWatts = telemetryIntegrator.lastPowerWatts
            lastRpm = telemetryIntegrator.lastCadenceRpm
            lastSpeedMph = telemetryIntegrator.lastSpeedMph
            latestEncodedPacket = outPacket

            server = gattServer
            char = measurementCharacteristic
            targetCount = subscribedSnapshotCount
            for (i in 0 until targetCount) {
                dispatchTargets[i] = subscribedSnapshot[i]
            }
        }

        if (server != null && char != null && targetCount > 0) {
            char.value = outPacket
            val nowMs = SystemClock.elapsedRealtime()
            for (i in 0 until targetCount) {
                val targetDevice = dispatchTargets[i]
                dispatchTargets[i] = null
                val targetAddress = targetDevice?.address ?: continue
                if (!tryAcquireNotificationInFlight(targetAddress, nowMs)) {
                    Timber.w("Skipping notify for %s; previous GATT notification still in flight", targetAddress)
                    continue
                }
                try {
                    if (server.notifyCharacteristicChanged(targetDevice, char, false)) {
                        totalPacketsNotified.incrementAndGet()
                    } else {
                        clearNotificationInFlight(targetAddress, removeSlot = false)
                        Timber.w("Notify failed for %s", targetAddress)
                    }
                } catch (e: Exception) {
                    clearNotificationInFlight(targetAddress, removeSlot = false)
                    Timber.w(e, "Exception notifying central %s", targetAddress)
                }
            }
        } else {
            for (i in 0 until targetCount) {
                dispatchTargets[i] = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGattServerQuietlyLocked() {
        val server = gattServer
        measurementCharacteristic = null
        if (server != null) {
            for (device in connectedDevices.values) {
                try {
                    server.cancelConnection(device)
                } catch (e: Exception) {
                    Timber.w(e, "Error cancelling connection for %s", device.address)
                }
            }
            try {
                server.clearServices()
            } catch (e: Exception) {
                Timber.w(e, "Error clearing GATT services")
            }
            try {
                server.close()
            } catch (e: Exception) {
                Timber.w(e, "Error closing GATT server")
            } finally {
                gattServer = null
            }
        }
    }

    private fun teardownBleSessionLocked(): Boolean? {
        tickerJob?.cancel()
        tickerJob = null
        gattRetryJob?.cancel()
        gattRetryJob = null
        gattRetryDelayMs = INITIAL_ADVERTISE_RETRY_DELAY_MS

        stopAdvertisingLocked()
        closeGattServerQuietlyLocked()

        connectedDevices.clear()
        subscribedDevices.clear()
        refreshSubscribedSnapshotLocked()
        clearAllNotificationsInFlight()
        return syncClientPresenceLocked()
    }

    /**
     * Stops the ticker, advertising, receiver, and shuts down the GATT server.
     */
    @SuppressLint("MissingPermission")
    fun stop() {
        val presenceChanged = synchronized(stateLock) {
            isStopped = true
            val changed = teardownBleSessionLocked()

            val prevName = originalAdapterName
            originalAdapterName = null
            if (prevName != null && bluetoothAdapter?.isEnabled == true) {
                try {
                    bluetoothAdapter.name = prevName
                } catch (e: Exception) {
                    Timber.w(e, "Could not restore Bluetooth adapter local name")
                }
            }

            try {
                if (receiverRegistered) {
                    context.unregisterReceiver(bluetoothReceiver)
                    receiverRegistered = false
                }
            } catch (e: Exception) {
                Timber.w(e, "Error unregistering receiver")
            }

            Timber.i("VeloSparkBleServer stopped")
            changed
        }
        notifyClientPresenceChanged(presenceChanged)
    }
}
