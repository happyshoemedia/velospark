package com.happyshoemedia.velospark.service

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.util.Locale

enum class BikeProtocol {
    V1_CALLBACK,       // IV1Interface push callbacks
    V1_SENSORDATA,     // Fallback Messenger polling via SensorData service on original Bike
    V2_POLLING,        // IBikeInterface 2.0 Hz client-gated polling
    DEFERRED_PLATFORM, // PLTN-TTR* waiting for Settings.Global["peloton_platform"] at boot
    UNSUPPORTED        // Non-Peloton brand, Tread/Tread+ (prism / PLTN-TC*), Row (caesar), aurora, or unknown
}

object PelotonDeviceDetector {

    private const val SETTING_PELOTON_PLATFORM = "peloton_platform"

    fun classifyBikeProtocol(brand: String, model: String, platform: String?): BikeProtocol {
        if (!brand.equals("Peloton", ignoreCase = true)) {
            return BikeProtocol.UNSUPPORTED
        }
        val normModel = model.trim()
        val normPlatform = platform?.trim()?.lowercase(Locale.ROOT)

        if (normModel.startsWith("PLTN-TC", ignoreCase = true)) {
            return BikeProtocol.UNSUPPORTED
        }
        if (normPlatform == "titan" || normPlatform?.startsWith("titan-") == true) {
            return BikeProtocol.V2_POLLING
        }
        if (normModel.startsWith("PLTN-TTR", ignoreCase = true)) {
            return if (normPlatform.isNullOrEmpty()) {
                BikeProtocol.DEFERRED_PLATFORM
            } else {
                BikeProtocol.UNSUPPORTED
            }
        }
        if (normPlatform.isNullOrEmpty() || normPlatform == "v1") {
            return BikeProtocol.V1_CALLBACK
        }
        return BikeProtocol.UNSUPPORTED
    }

    fun detect(context: Context): BikeProtocol {
        val platform = try {
            Settings.Global.getString(context.contentResolver, SETTING_PELOTON_PLATFORM)
        } catch (_: Exception) {
            null
        }
        return classifyBikeProtocol(Build.BRAND, Build.MODEL, platform)
    }
}
