package io.github.shaonialife.cardeck.session

import android.content.Context
import io.github.shaonialife.cardeck.util.DebugFileLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 进程级日志缓冲与增量推送中心（抽离自 SessionController）。
 * Activity 重建时只需重新挂接 [logListener]，历史缓冲不丢失。
 */
internal class SessionLogStore {
    private val logLock = Any()
    private val logBuilder = StringBuilder()
    private val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    var logListener: ((String) -> Unit)? = null

    @Volatile
    var logEnabled: Boolean = true

    fun append(
        context: Context?,
        message: String,
    ) {
        val sanitized = if (message.indexOf('\u0000') >= 0) message.replace('\u0000', '␀') else message
        android.util.Log.i("CarPlaySender", sanitized)
        context?.let {
            DebugFileLog.append(it, sanitized)
        }
        if (!logEnabled) return
        val line =
            synchronized(logLock) {
                val stamped = '[' + timestamp.format(Date()) + "] " + sanitized + '\n'
                logBuilder.append(stamped)
                if (logBuilder.length > 40_000) logBuilder.delete(0, logBuilder.length - 20_000)
                stamped
            }
        logListener?.invoke(line)
    }

    fun text(): String = synchronized(logLock) { logBuilder.toString() }

    fun clear() {
        synchronized(logLock) { logBuilder.setLength(0) }
    }
}
