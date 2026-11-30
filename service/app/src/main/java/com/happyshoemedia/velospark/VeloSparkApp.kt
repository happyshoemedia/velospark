package com.happyshoemedia.velospark

import android.annotation.SuppressLint
import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import timber.log.Timber
import kotlin.math.min

class VeloSparkApp : Application() {

    companion object {
        const val LOG_TAG = "VELOSPARK"
        private const val MAX_LOG_LENGTH = 4000
    }

    override fun onCreate() {
        super.onCreate()
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        // Lightweight Timber.Tree (avoids DebugTree's Throwable().stackTrace allocation per call).
        // Debug builds log INFO+; release builds log WARN+ only.
        Timber.plant(object : Timber.Tree() {
            override fun isLoggable(tag: String?, priority: Int): Boolean =
                (isDebuggable && priority >= Log.INFO) || priority >= Log.WARN

            @SuppressLint("LogNotTimber")
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                val effectiveTag = tag ?: LOG_TAG
                val fullMessage = if (t == null) message else "$message\n${Log.getStackTraceString(t)}"
                if (fullMessage.length < MAX_LOG_LENGTH) {
                    Log.println(priority, effectiveTag, fullMessage)
                    return
                }
                var i = 0
                val length = fullMessage.length
                while (i < length) {
                    val newline = fullMessage.indexOf('\n', i)
                    val end = min(length, if (newline != -1) newline else i + MAX_LOG_LENGTH)
                    val chunkEnd = min(end, i + MAX_LOG_LENGTH)
                    Log.println(priority, effectiveTag, fullMessage.substring(i, chunkEnd))
                    i = if (chunkEnd == newline) chunkEnd + 1 else chunkEnd
                }
            }
        })
    }
}
