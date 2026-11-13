package com.handemu.connect

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量日志：同时写 logcat 和 App 私有目录，崩溃时也落盘。
 * 路径：Android/data/com.handemu.connect/files/logs/demu-connect.log
 */
object DLog {
    private const val TAG = "DemuConnect"
    private const val MAX_BYTES = 256 * 1024L
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                append(app, "FATAL", "thread=${thread.name} ${throwable.javaClass.name}: ${throwable.message}")
                throwable.stackTraceToString().lineSequence().forEach { line ->
                    append(app, "FATAL", "  $line")
                }
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
        i(app, "logger installed sdk=${Build.VERSION.SDK_INT} model=${Build.MANUFACTURER} ${Build.MODEL}")
    }

    fun i(context: Context, message: String) {
        Log.i(TAG, message)
        append(context.applicationContext, "I", message)
    }

    fun e(context: Context, message: String, throwable: Throwable? = null) {
        Log.e(TAG, message, throwable)
        append(context.applicationContext, "E", message)
        throwable?.stackTraceToString()?.lineSequence()?.forEach { line ->
            append(context.applicationContext, "E", "  $line")
        }
    }

    fun file(context: Context): File {
        val dir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "demu-connect.log")
    }

    fun dump(context: Context): String {
        val f = file(context)
        return if (f.exists()) f.readText() else "暂无日志"
    }

    fun exportToClipboard(context: Context): File {
        val text = dump(context)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DemuConnect 日志", text))
        return file(context)
    }

    private fun append(context: Context, level: String, message: String) {
        synchronized(this) {
            try {
                val f = file(context)
                if (f.exists() && f.length() > MAX_BYTES) {
                    val tail = f.readText().takeLast((MAX_BYTES / 2).toInt())
                    f.writeText(tail)
                }
                val line = "${timeFormat.format(Date())} $level $message\n"
                f.appendText(line)
            } catch (_: Throwable) {
            }
        }
    }
}
