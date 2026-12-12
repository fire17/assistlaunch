package com.fire17.assistlaunch

import android.content.Context
import android.util.Log
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.presetN0
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's end of the GENIE LINK to its ONE genie. Copied from Storage Genie's Link.kt
 * (proven on Tami's phone); only TAG, ALPN and the verb table differ.
 *
 * Frames: 4-byte big-endian length + payload. Replies: type byte 0 (json) + body.
 *
 * Verbs in this version are READ-ONLY: ping, state, log, diag.
 * TODO(write verbs, need Tami's separate OK + an on-phone confirm before they exist):
 *   - `restore`: put back a pending saved default (AssistSwitch.restoreOnStart) after the person taps
 *     Confirm on the phone.
 *   - `trigger`: run AssistSwitch.request(<pkg>) for a live repro, again only after an on-phone confirm.
 *   No `shell` verb, ever.
 */
object Link {
    private const val TAG = "AlLink"
    val ALPN: ByteArray = "assistlaunch/1".toByteArray(Charsets.UTF_8)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var running = false
    @Volatile var lastHeardAt = 0L
        private set
    @Volatile var online = false
        private set
    /** UI refresh hook (set by MainActivity while visible). */
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile private var endpoint: Endpoint? = null

    fun start(ctx: Context) {
        if (running) return
        running = true
        val app = ctx.applicationContext
        scope.launch {
            while (running) {
                try {
                    val ep = Endpoint.bind(
                        EndpointOptions(preset = presetN0(), secretKey = Binding.secretKey(app).toBytes(), alpns = listOf(ALPN)),
                    )
                    endpoint = ep
                    online = true; onChange?.invoke()
                    acceptLoop(app, ep)
                    endpoint = null
                    try { ep.close() } catch (_: Throwable) {}
                } catch (t: Throwable) {
                    Log.w(TAG, "bind/accept failed: ${t.javaClass.simpleName}")
                }
                online = false; onChange?.invoke()
                delay(3000)
            }
        }
    }

    /** The person pressed Stop: close the endpoint so the genie can no longer reach the phone. */
    fun stop() {
        running = false
        val ep = endpoint; endpoint = null
        scope.launch { try { ep?.close() } catch (_: Throwable) {} }
        online = false
    }

    private suspend fun acceptLoop(ctx: Context, ep: Endpoint) {
        while (running) {
            val inc = try { ep.acceptNext() } catch (_: Throwable) { delay(200); continue }
            if (inc == null) { delay(200); continue }
            scope.launch {
                try {
                    val accepting = inc.accept()
                    if (!accepting.alpn().contentEquals(ALPN)) return@launch
                    val conn = accepting.connect()
                    val bi = conn.acceptBi()
                    val recv = bi.recv()
                    val send = bi.send()

                    suspend fun readFrame(): ByteArray {
                        val h = recv.readExact(4u)
                        val n = ((h[0].toInt() and 0xff) shl 24) or ((h[1].toInt() and 0xff) shl 16) or
                            ((h[2].toInt() and 0xff) shl 8) or (h[3].toInt() and 0xff)
                        if (n > 1_000_000) throw IllegalStateException("frame too big")
                        return if (n <= 0) ByteArray(0) else recv.readExact(n.toUInt())
                    }
                    suspend fun writeJson(o: JSONObject) {
                        val payload = byteArrayOf(0) + o.toString().toByteArray()
                        val n = payload.size
                        send.writeAll(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + payload)
                    }

                    val hello = try { JSONObject(String(readFrame())) } catch (_: Throwable) { JSONObject() }
                    when (val a = Binding.authenticate(ctx, hello.optString("auth"), hello.optString("genie"))) {
                        is Binding.Auth.Refused -> {
                            AppLog.add(ctx, "genie link: refused a connection (${a.error})")
                            writeJson(JSONObject().put("error", a.error))
                            delay(300); return@launch
                        }
                        is Binding.Auth.Ok -> {
                            val r = JSONObject().put("ok", true).put("app", "assistlaunch")
                                .put("version", BuildConfig.VERSION_NAME).put("genie", a.genie)
                            if (a.newToken != null) {
                                r.put("paired", true).put("token", a.newToken)
                                AppLog.add(ctx, "genie link: PAIRED with ${a.genie.ifBlank { "a genie" }}")
                            }
                            writeJson(r)
                            onChange?.invoke()
                        }
                    }
                    lastHeardAt = System.currentTimeMillis()
                    while (running) {
                        val cmd = try { JSONObject(String(readFrame())) } catch (e: Throwable) {
                            if (e is org.json.JSONException) { writeJson(JSONObject().put("error", "bad json")); continue }
                            throw e
                        }
                        lastHeardAt = System.currentTimeMillis()
                        // A forget in the app ends every session on the next command.
                        if (!Binding.isBound(ctx)) { writeJson(JSONObject().put("error", "unpaired")); break }
                        writeJson(run(ctx, cmd))
                        onChange?.invoke()
                    }
                } catch (t: Throwable) {
                    Log.d(TAG, "session ended: ${t.javaClass.simpleName}")
                }
            }
        }
    }

    private const val DIAG_MAX = 200_000

    private fun run(ctx: Context, cmd: JSONObject): JSONObject = try {
        when (cmd.optString("cmd")) {
            "ping" -> JSONObject().put("ok", true).put("version", BuildConfig.VERSION_NAME)
                .put("versionCode", BuildConfig.VERSION_CODE)
                .put("genie", Binding.genie(ctx)).put("shizuku", GenieState.shizuku(ctx))
                .put("switch_running", AssistSwitch.isBusy)
            "state" -> GenieState.state(ctx)
            "log" -> GenieState.log(ctx, cmd.optInt("tail", 200), cmd.optLong("since", 0L))
            "diag" -> GenieState.diag(ctx, DIAG_MAX)
            else -> JSONObject().put("error", "unknown cmd ${cmd.optString("cmd")}")
                .put("verbs", JSONArray(listOf("ping", "state", "log", "diag")))
        }
    } catch (t: Throwable) {
        JSONObject().put("error", "${t.javaClass.simpleName}: ${t.message ?: ""}".take(200))
    }
}
