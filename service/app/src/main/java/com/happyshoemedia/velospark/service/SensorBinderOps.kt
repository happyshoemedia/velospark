package com.happyshoemedia.velospark.service

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import timber.log.Timber

internal interface V1CallbackListener {
    fun onSensorData(rpm: Long, powerCentiWatts: Long)
    fun onSensorDataCleared()
    fun onSensorDataTruncated(remainingBytes: Int)
    fun onSensorError(errorCode: Long)
    fun onCalibration()
}

internal interface SensorBinderOps {
    fun bindService(action: String, connection: ServiceConnection): Boolean
    fun unbindService(connection: ServiceConnection)
    fun registerV1Callback(binder: IBinder, listener: V1CallbackListener): Boolean
    fun unregisterV1Callback(binder: IBinder): Boolean
}

internal class AndroidSensorBinderOps(
    private val context: Context
) : SensorBinderOps {

    companion object {
        private const val SENSOR_PACKAGE = "com.onepeloton.affernetservice"
        private const val DESCRIPTOR_V1_INTERFACE = "com.onepeloton.affernetservice.IV1Interface"
        private const val DESCRIPTOR_V1_CALLBACK = "com.onepeloton.affernetservice.IV1Callback"

        private const val TX_REGISTER_CALLBACK = 1
        private const val TX_UNREGISTER_CALLBACK = 2

        private const val CB_SENSOR_DATA = 1
        private const val CB_SENSOR_ERROR = 2
        private const val CB_CALIBRATION = 3
    }

    @Volatile
    private var callbackListener: V1CallbackListener? = null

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
        callbackListener = listener
        return transactCallback(binder, TX_REGISTER_CALLBACK, "registerCallback")
    }

    override fun unregisterV1Callback(binder: IBinder): Boolean {
        return transactCallback(binder, TX_UNREGISTER_CALLBACK, "unregisterCallback")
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
