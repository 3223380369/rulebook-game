package com.rulebook.game

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 崩溃日志记录器（Kotlin 重写自 CrashGuard.java） */
object CrashGuard {
    private const val TAG = "RulebookCrash"
    private const val FILE_NAME = "crash.log"
    private const val MAX_BYTES = 256 * 1024

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sb = StringBuilder()
                sb.append("=== 崩溃时间 ")
                    .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                    .append(" 线程: ").append(t.name).append(" ===\n")
                sb.append(Log.getStackTraceString(e)).append("\n\n")
                appendWithCap(File(app.filesDir, FILE_NAME), sb.toString().toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    fun last(ctx: Context): String? = try {
        val f = File(ctx.filesDir, FILE_NAME)
        if (f.exists() && f.length() > 0) {
            val len = minOf(f.length(), 64L * 1024).toInt()
            val b = ByteArray(len)
            FileInputStream(f).use { it.read(b); String(b, Charsets.UTF_8) }
        } else null
    } catch (_: Throwable) { null }

    fun clear(ctx: Context) {
        try { File(ctx.filesDir, FILE_NAME).delete() } catch (_: Throwable) {}
    }

    private fun appendWithCap(f: File, data: ByteArray) {
        if (f.length() + data.size > MAX_BYTES) {
            FileOutputStream(f).use { it.write(data) }
        } else {
            FileOutputStream(f, true).use { it.write(data) }
        }
    }
}
