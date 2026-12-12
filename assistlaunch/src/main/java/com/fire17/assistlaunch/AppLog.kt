package com.fire17.assistlaunch

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app log. Two files:
 *  - assistlaunch.log: the last ~400 lines, shown in the app (HH:mm:ss.SSS  msg);
 *  - assistlaunch-log.jsonl: APPEND-ONLY {"t": epoch ms, "msg": …} rows for the Genie Link `log` verb.
 *    It rolls over to assistlaunch-log.1.jsonl at 1 MB (two generations kept), never edited in place.
 */
object AppLog {
    private const val FILE = "assistlaunch.log"
    private const val JSONL = "assistlaunch-log.jsonl"
    private const val JSONL_OLD = "assistlaunch-log.1.jsonl"
    private const val JSONL_MAX = 1_000_000L
    private const val KEEP = 400
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    @Volatile var listener: (() -> Unit)? = null

    @Synchronized
    fun add(ctx: Context, msg: String) {
        val now = System.currentTimeMillis()
        val f = File(ctx.filesDir, FILE)
        val line = fmt.format(Date(now)) + "  " + msg
        runCatching {
            val old = if (f.exists()) f.readLines() else emptyList()
            f.writeText((old.takeLast(KEEP - 1) + line).joinToString("\n") + "\n")
        }
        runCatching {
            val j = File(ctx.filesDir, JSONL)
            if (j.exists() && j.length() > JSONL_MAX) j.renameTo(File(ctx.filesDir, JSONL_OLD))
            j.appendText(JSONObject().put("t", now).put("msg", msg).toString() + "\n")
        }
        listener?.invoke()
    }

    @Synchronized
    fun read(ctx: Context): String =
        runCatching { File(ctx.filesDir, FILE).readText() }.getOrDefault("")

    /** All JSONL rows, oldest first (previous generation + current). */
    @Synchronized
    fun rows(ctx: Context): List<JSONObject> = listOf(JSONL_OLD, JSONL).flatMap { name ->
        val f = File(ctx.filesDir, name)
        if (!f.exists()) emptyList() else f.readLines().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
    }

    /** Clears only the on-screen view; the append-only JSONL stays. */
    @Synchronized
    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE).delete() }
        listener?.invoke()
    }
}
