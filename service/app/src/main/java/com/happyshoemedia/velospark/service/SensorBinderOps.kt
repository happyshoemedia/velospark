package com.happyshoemedia.velospark.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

internal interface V1CallbackListener {
    fun onSensorData(rpm: Long, powerCentiWatts: Long)
    fun onSensorDataCleared()
    fun onSensorDataTruncated(remainingBytes: Int)
    fun onSensorError(errorCode: Long)
    fun onCalibration()
}

internal enum class V2PollOutcome {
    DATA_PRESENT,
    NO_DATA,
    DEAD_OBJECT,
    TRANSPORT_ERROR
}

internal data class V2PollResult(
    val outcome: V2PollOutcome,
    val rpm: Long = 0L,
    val powerCentiWatts: Long = 0L,
    val resistance: Int = -1,
    val diagnostic: String? = null
)

internal interface SensorBinderOps {
    fun bindService(action: String, connection: ServiceConnection): Boolean
    fun unbindService(connection: ServiceConnection)
    fun registerV1Callback(binder: IBinder, listener: V1CallbackListener): Boolean
    fun unregisterV1Callback(binder: IBinder): Boolean
    fun pollV2Telemetry(binder: IBinder): V2PollResult
    fun isSensorDataAvailable(): Boolean = false
    fun bindSensorDataService(connection: ServiceConnection): Boolean = false
    fun stopAffernetService() {}
    fun pollSensorData(
        binder: IBinder,
        timeoutMs: Long,
        includeResistance: Boolean = true
    ): V2PollResult =
        V2PollResult(V2PollOutcome.TRANSPORT_ERROR, diagnostic = "SensorData unsupported")
    fun close() {}
}

internal class AndroidSensorBinderOps(
    private val context: Context
) : SensorBinderOps {

    companion object {
        private const val SENSOR_PACKAGE = "com.onepeloton.affernetservice"
        private const val SENSOR_SERVICE_CLASS = "com.onepeloton.affernetservice.AffernetService"
        private const val DESCRIPTOR_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"
        private const val DESCRIPTOR_V1_CALLBACK = "com.onepeloton.affernetservice.IV1Callback"
        private const val DESCRIPTOR_V2_INTERFACE = "com.onepeloton.affernetservice.IBikeInterface"

        private const val SENSORDATA_PACKAGE = "com.peloton.service.SensorData"
        private const val SENSORDATA_SERVICE_CLASS = "com.peloton.sensor.SensorService"
        private const val SENSORDATA_ACTION = "android.intent.action.peloton.SensorData"
        private const val SENSORDATA_CATEGORY_BIKE = "com.peloton.sensor.category.BIKE"
        private const val SENSORDATA_MSG_READ_ONCE = 12
        private const val SENSORDATA_MSG_RESPONSE = 14
        private val SENSORDATA_MODEL_REGEX = Regex("(?:PLTN-)?RB1V[OQ](?:-[0-9]+)?")

        private const val TX_REGISTER_CALLBACK = 1
        private const val TX_UNREGISTER_CALLBACK = 2
        private const val TX_V2_GET_BIKE_DATA = 14

        private const val CB_SENSOR_DATA = 1
        private const val CB_SENSOR_ERROR = 2
        private const val CB_CALIBRATION = 3
    }

    private val callbackStateLock = Any()
    @Volatile
    private var callbackListener: V1CallbackListener? = null
    private var registeredV1Binder: IBinder? = null

    private val sensorDataSeq = AtomicLong(0L)
    private val sensorDataPending = ConcurrentHashMap<String, CompletableFuture<String?>>()
    @Volatile
    private var pipelineSeparateFields = false

    private val sensorDataThreadLock = Any()
    private var sensorDataClosed = false
    private var sensorDataThread: HandlerThread? = null
    private var sensorDataReplyMessenger: Messenger? = null
    private var cachedRemoteBinder: IBinder? = null
    private var cachedRemoteMessenger: Messenger? = null

    private fun getOrCreateSensorDataMessenger(): Messenger {
        synchronized(sensorDataThreadLock) {
            if (sensorDataClosed) {
                throw CancellationException("SensorBinderOps closed")
            }
            sensorDataReplyMessenger?.let { return it }
            val thread = HandlerThread("VeloSpark-SensorData").apply {
                isDaemon = true
                start()
            }
            val messenger = Messenger(
                Handler(thread.looper) { msg ->
                    if (msg.what == SENSORDATA_MSG_RESPONSE) {
                        val data = msg.peekData()
                        val id = data?.getString("requestId")
                        val future = if (id != null) sensorDataPending.remove(id) else null
                        future?.complete(data?.getString("responseHexString"))
                    }
                    true
                }
            )
            sensorDataThread = thread
            sensorDataReplyMessenger = messenger
            return messenger
        }
    }

    override fun close() {
        synchronized(sensorDataThreadLock) {
            sensorDataClosed = true
            sensorDataReplyMessenger = null
            sensorDataThread?.quitSafely()
            sensorDataThread = null
            cachedRemoteBinder = null
            cachedRemoteMessenger = null
        }
        for (future in sensorDataPending.values) {
            future.cancel(false)
        }
        sensorDataPending.clear()
        pipelineSeparateFields = false
    }

    private fun getOrCreateRemoteMessenger(binder: IBinder): Messenger {
        synchronized(sensorDataThreadLock) {
            val existing = cachedRemoteMessenger
            if (cachedRemoteBinder === binder && existing != null) {
                return existing
            }
            val messenger = Messenger(binder)
            cachedRemoteBinder = binder
            cachedRemoteMessenger = messenger
            return messenger
        }
    }

    private val callbackBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                CB_SENSOR_DATA -> {
                    data.enforceInterface(DESCRIPTOR_V1_CALLBACK)
                    val listener = callbackListener
                    if (data.dataAvail() < 4) {
                        listener?.onSensorDataTruncated(data.dataAvail())
                        reply?.writeNoException()
                        return true
                    }
                    val present = data.readInt()
                    if (present != 0) {
                        if (data.dataAvail() >= 16) {
                            val rpm = data.readLong()
                            val power = data.readLong()
                            listener?.onSensorData(rpm, power)
                        } else {
                            listener?.onSensorDataTruncated(data.dataAvail())
                        }
                    } else {
                        listener?.onSensorDataCleared()
                    }
                    reply?.writeNoException()
                    return true
                }

                CB_SENSOR_ERROR -> {
                    data.enforceInterface(DESCRIPTOR_V1_CALLBACK)
                    val errorCode = when {
                        data.dataAvail() >= 8 -> data.readLong()
                        data.dataAvail() >= 4 -> data.readInt().toLong()
                        else -> -1L
                    }
                    callbackListener?.onSensorError(errorCode)
                    reply?.writeNoException()
                    return true
                }

                CB_CALIBRATION -> {
                    data.enforceInterface(DESCRIPTOR_V1_CALLBACK)
                    callbackListener?.onCalibration()
                    reply?.writeNoException()
                    return true
                }

                else -> return super.onTransact(code, data, reply, flags)
            }
        }
    }

    override fun bindService(action: String, connection: ServiceConnection): Boolean {
        val intent = Intent(action).apply {
            setPackage(SENSOR_PACKAGE)
        }
        return context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun unbindService(connection: ServiceConnection) {
        context.unbindService(connection)
    }

    override fun registerV1Callback(binder: IBinder, listener: V1CallbackListener): Boolean {
        synchronized(callbackStateLock) {
            callbackListener = listener
            registeredV1Binder = binder
        }
        val ok = transactCallback(binder, TX_REGISTER_CALLBACK, "registerCallback")
        if (!ok) {
            synchronized(callbackStateLock) {
                if (registeredV1Binder === binder) {
                    callbackListener = null
                    registeredV1Binder = null
                }
            }
        }
        return ok
    }

    override fun unregisterV1Callback(binder: IBinder): Boolean {
        synchronized(callbackStateLock) {
            if (registeredV1Binder === binder) {
                callbackListener = null
                registeredV1Binder = null
            }
        }
        return transactCallback(binder, TX_UNREGISTER_CALLBACK, "unregisterCallback")
    }

    override fun isSensorDataAvailable(): Boolean {
        val model = Build.MODEL?.uppercase(Locale.ROOT) ?: return false
        if (!SENSORDATA_MODEL_REGEX.matches(model)) return false
        return try {
            val resolved = context.packageManager.resolveService(sensorDataIntent(), 0)
            resolved?.serviceInfo?.exported == true
        } catch (e: Exception) {
            Timber.w(e, "Failed to resolve SensorData service")
            false
        }
    }

    override fun bindSensorDataService(connection: ServiceConnection): Boolean {
        synchronized(sensorDataThreadLock) {
            sensorDataClosed = false
        }
        return context.bindService(sensorDataIntent(), connection, Context.BIND_AUTO_CREATE)
    }

    override fun stopAffernetService() {
        try {
            val intent = Intent().setComponent(ComponentName(SENSOR_PACKAGE, SENSOR_SERVICE_CLASS))
            context.stopService(intent)
        } catch (e: Exception) {
            Timber.w(e, "stopAffernetService request failed")
        }
    }

    override fun pollSensorData(
        binder: IBinder,
        timeoutMs: Long,
        includeResistance: Boolean
    ): V2PollResult {
        if (!binder.isBinderAlive) {
            pipelineSeparateFields = false
            return V2PollResult(V2PollOutcome.DEAD_OBJECT, diagnostic = "SensorData binder not alive")
        }
        val remote = getOrCreateRemoteMessenger(binder)
        val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs
        val roundIds = ArrayList<String>(if (includeResistance) 3 else 2)
        return try {
            val rpmFuture = sendSensorDataQuery(remote, SensorDataProtocol.CMD_RPM, roundIds)
            val pipelinedPowerFuture = if (pipelineSeparateFields) {
                sendSensorDataQuery(remote, SensorDataProtocol.CMD_POWER, roundIds)
            } else {
                null
            }
            val pipelinedResistanceFuture = if (pipelineSeparateFields && includeResistance) {
                sendSensorDataQuery(remote, SensorDataProtocol.CMD_RESISTANCE, roundIds)
            } else {
                null
            }

            val rpmHex = awaitFuture(rpmFuture, deadlineMs, "rpm")
            val rpmFrame = SensorDataProtocol.parseHexFrame(rpmHex)
                ?: return failSensorDataRound("invalid rpm reply: $rpmHex")

            if (SensorDataProtocol.isCombinedFrame(rpmFrame)) {
                pipelineSeparateFields = false
                val combined = SensorDataProtocol.decodeCombined(rpmFrame)
                    ?: return failSensorDataRound("invalid combined frame")
                return V2PollResult(
                    V2PollOutcome.DATA_PRESENT,
                    rpm = combined.rpm,
                    powerCentiWatts = combined.powerCentiWatts,
                    resistance = combined.resistance
                )
            }

            val rpm = SensorDataProtocol.decodeRpm(rpmFrame)
                ?: return failSensorDataRound("invalid rpm frame")

            val powerFuture = pipelinedPowerFuture
                ?: sendSensorDataQuery(remote, SensorDataProtocol.CMD_POWER, roundIds)
            val powerHex = awaitFuture(powerFuture, deadlineMs, "power")
            val powerFrame = SensorDataProtocol.parseHexFrame(powerHex)
                ?: return failSensorDataRound("invalid power reply: $powerHex")
            val powerCentiWatts = SensorDataProtocol.decodePowerCentiWatts(powerFrame)
                ?: return failSensorDataRound("invalid power frame")

            val resistance = if (includeResistance) {
                val resistanceFuture = pipelinedResistanceFuture
                    ?: sendSensorDataQuery(remote, SensorDataProtocol.CMD_RESISTANCE, roundIds)
                val resistanceHex = awaitFuture(resistanceFuture, deadlineMs, "res")
                val resistanceFrame = SensorDataProtocol.parseHexFrame(resistanceHex)
                if (resistanceFrame != null) {
                    SensorDataProtocol.decodeResistance(resistanceFrame) ?: -1
                } else {
                    -1
                }
            } else {
                -1
            }

            pipelineSeparateFields = true
            V2PollResult(
                V2PollOutcome.DATA_PRESENT,
                rpm = rpm,
                powerCentiWatts = powerCentiWatts,
                resistance = resistance
            )
        } catch (e: DeadObjectException) {
            pipelineSeparateFields = false
            V2PollResult(V2PollOutcome.DEAD_OBJECT, diagnostic = e.javaClass.simpleName)
        } catch (e: RemoteException) {
            pipelineSeparateFields = false
            V2PollResult(V2PollOutcome.DEAD_OBJECT, diagnostic = "${e.javaClass.simpleName}: ${e.message}")
        } catch (e: TimeoutException) {
            failSensorDataRound(e.message ?: "SensorData timeout")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is InterruptedException) Thread.currentThread().interrupt()
            failSensorDataRound("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            for (id in roundIds) {
                sensorDataPending.remove(id)
            }
        }
    }

    private fun sensorDataIntent(): Intent {
        return Intent(SENSORDATA_ACTION)
            .addCategory(SENSORDATA_CATEGORY_BIKE)
            .setComponent(ComponentName(SENSORDATA_PACKAGE, SENSORDATA_SERVICE_CLASS))
    }

    private fun sendSensorDataQuery(
        remote: Messenger,
        command: String,
        roundIds: MutableList<String>
    ): CompletableFuture<String?> {
        val replyMessenger = getOrCreateSensorDataMessenger()
        val id = "vs-${sensorDataSeq.incrementAndGet()}"
        val future = CompletableFuture<String?>()
        sensorDataPending[id] = future
        roundIds.add(id)
        val msg = Message.obtain(null, SENSORDATA_MSG_READ_ONCE).apply {
            data.putString("requestId", id)
            data.putString("command", command)
            replyTo = replyMessenger
        }
        try {
            remote.send(msg)
        } catch (e: Exception) {
            msg.recycle()
            throw e
        }
        return future
    }

    private fun awaitFuture(
        future: CompletableFuture<String?>,
        deadlineMs: Long,
        tag: String
    ): String? {
        val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
        if (remainingMs <= 0L) {
            throw TimeoutException("SensorData $tag deadline expired")
        }
        return future.get(remainingMs, TimeUnit.MILLISECONDS)
    }

    private fun failSensorDataRound(diagnostic: String): V2PollResult {
        pipelineSeparateFields = false
        return V2PollResult(V2PollOutcome.TRANSPORT_ERROR, diagnostic = diagnostic)
    }

    override fun pollV2Telemetry(binder: IBinder): V2PollResult {
        if (!binder.isBinderAlive) {
            return V2PollResult(V2PollOutcome.DEAD_OBJECT, diagnostic = "binder not alive")
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR_V2_INTERFACE)
            val transacted = binder.transact(TX_V2_GET_BIKE_DATA, data, reply, 0)
            if (!transacted) {
                return V2PollResult(
                    V2PollOutcome.TRANSPORT_ERROR,
                    diagnostic = "transact($TX_V2_GET_BIKE_DATA) returned false"
                )
            }
            reply.readException()
            val payloadBytes = reply.dataAvail()
            if (payloadBytes < 4) {
                return V2PollResult(
                    V2PollOutcome.TRANSPORT_ERROR,
                    diagnostic = "payloadBytes=$payloadBytes (<4)"
                )
            }
            val hasData = reply.readInt()
            if (hasData == 0) {
                return V2PollResult(V2PollOutcome.NO_DATA)
            }
            val remaining = reply.dataAvail()
            if (remaining < 16) {
                return V2PollResult(
                    V2PollOutcome.TRANSPORT_ERROR,
                    diagnostic = "hasData=$hasData payloadBytes=$payloadBytes remaining=$remaining (<16)"
                )
            }
            val rpm = reply.readLong()
            val power = reply.readLong()
            V2PollResult(V2PollOutcome.DATA_PRESENT, rpm = rpm, powerCentiWatts = power)
        } catch (e: DeadObjectException) {
            V2PollResult(V2PollOutcome.DEAD_OBJECT, diagnostic = e.javaClass.simpleName)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            V2PollResult(
                V2PollOutcome.TRANSPORT_ERROR,
                diagnostic = "${e.javaClass.simpleName}: ${e.message}"
            )
        } finally {
            data.recycle()
            reply.recycle()
        }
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
            Timber.w(e, "%s(tx=%d) failed", label, txCode)
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
