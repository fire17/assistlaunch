package com.fire17.assistlaunch

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tiny append-only log shown in the app (filesDir/assistlaunch.log, trimmed to the last ~400 lines). */
object AppLog {
    private const val FILE = "assistlaunch.log"
    private const val KEEP = 400
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    @Volatile var listener: (() -> Unit)? = null

    @Synchronized
    fun add(ctx: Context, msg: String) {
        val f = File(ctx.filesDir, FILE)
        val line = fmt.format(Date()) + "  " + msg
        runCatching {
            val old = if (f.exists()) f.readLines() else emptyList()
            f.writeText((old.takeLast(KEEP - 1) + line).joinToString("\n") + "\n")
        }
        listener?.invoke()
    }

    @Synchronized
    fun read(ctx: Context): String =
        runCatching { File(ctx.filesDir, FILE).readText() }.getOrDefault("")

    @Synchronized
    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE).delete() }
        listener?.invoke()
    }
}
