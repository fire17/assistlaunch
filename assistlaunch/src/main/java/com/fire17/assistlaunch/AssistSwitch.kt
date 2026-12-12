package com.fire17.assistlaunch

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Act as if X were my default assistant": temporarily give X the ASSISTANT role, fire the
 * SYSTEM assist action (KEYCODE_ASSIST, the same path as a long-press of the assist/side key),
 * wait for the session to end, then put the previous default back and verify it.
 *
 * Recipe and sources: notes/v2-default-switch.md. Every shell call runs as the shell uid via Shizuku.
 * The snapshot of the old values is committed to storage BEFORE anything changes; if the app dies
 * mid-way, [restorePending] (called on every app start) puts them back.
 */
object AssistSwitch {
    const val ROLE = "android.app.role.ASSISTANT"
    private const val PREFS = "assist_switch"
    private const val FLAG_DONT_KILL = "1" // RoleManager.MANAGE_HOLDERS_FLAG_DONT_KILL_APP
    private const val APPLY_TIMEOUT_MS = 3_000L
    private const val SHOW_TIMEOUT_MS = 5_000L
    private const val SESSION_CAP_MS = 60_000L
    private val SETTINGS = listOf("assistant", "voice_interaction_service", "voice_recognition_service")

    private val busy = AtomicBoolean(false)

    /** Old state. `settings get` prints the literal "null" for an unset key; we keep it raw. */
    data class Snapshot(val role: String, val values: Map<String, String>)

    data class Result(val ok: Boolean, val message: String)

    // ---------------------------------------------------------------- public entry points

    /** Plain system assistant call, no switch: whatever is the default right now. */
    fun triggerCurrent(ctx: Context): Result {
        val r = sh(ctx, "input", "keyevent", "KEYCODE_ASSIST")
        return if (r.code == 0) Result(true, "Assist key sent (current default)")
        else Result(false, "input keyevent failed: ${r.output}")
    }

    /** The main feature. Blocking (up to ~75 s); call off the main thread. */
    fun switchAndTrigger(ctx: Context, target: String, label: String): Result {
        if (!busy.compareAndSet(false, true)) return Result(false, "A switch is already running")
        try {
            log(ctx, "=== $label ($target): temporary switch start")
            // A leftover snapshot means an earlier run never finished: restore it first.
            restorePending(ctx)?.let { if (!it.ok) return Result(false, "Previous restore failed, not switching: ${it.message}") }

            val old = read(ctx)
            log(ctx, "old: role='${old.role}' ${old.values}")
            if (old.role == target) {
                log(ctx, "$target is already the default: just triggering")
                return triggerCurrent(ctx).also { log(ctx, it.message) }
            }
            save(ctx, old, target)
            log(ctx, "snapshot saved")

            var triggered = false
            try {
                val add = sh(ctx, "cmd", "role", "add-role-holder", "--user", "0", ROLE, target, FLAG_DONT_KILL)
                if (add.code != 0) return Result(false, "add-role-holder failed (${add.code}): ${add.output}")

                val vis = awaitApplied(ctx, target)
                if (vis == null) return Result(false, "switch not applied within ${APPLY_TIMEOUT_MS}ms")

                val t = sh(ctx, "input", "keyevent", "KEYCODE_ASSIST")
                if (t.code != 0) return Result(false, "trigger failed: ${t.output}")
                triggered = true
                log(ctx, "KEYCODE_ASSIST sent")
                awaitSessionEnd(ctx, isVis = vis)
                return Result(true, "$label was shown as the assistant")
            } finally {
                val r = restore(ctx, old, target)
                if (!triggered) log(ctx, "(restored after a failed step)")
                AppLog.add(ctx, "=== done: restore ${if (r.ok) "OK" else "FAILED"}: ${r.message}")
            }
        } catch (t: Throwable) {
            log(ctx, "error: $t")
            return Result(false, t.toString())
        } finally {
            busy.set(false)
        }
    }

    /** Called on app start (and before every switch). Returns null when nothing was pending. */
    private fun restorePending(ctx: Context): Result? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.getBoolean("pending", false)) return null
        val old = Snapshot(p.getString("role", "") ?: "", SETTINGS.associateWith { p.getString(it, "null") ?: "null" })
        val target = p.getString("target", "") ?: ""
        log(ctx, "pending snapshot found (target '$target'): restoring")
        return restore(ctx, old, target)
    }

    /** App-start crash recovery; skipped while a switch is running (it restores itself). */
    fun restoreOnStart(ctx: Context): Result? {
        if (!busy.compareAndSet(false, true)) return null
        try { return restorePending(ctx) } finally { busy.set(false) }
    }

    val isBusy: Boolean get() = busy.get()

    fun hasPending(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("pending", false)

    // ---------------------------------------------------------------- steps

    private fun read(ctx: Context): Snapshot {
        val role = sh(ctx, "cmd", "role", "get-role-holders", "--user", "0", ROLE)
        check(role.code == 0) { "get-role-holders failed: ${role.output}" }
        val values = SETTINGS.associateWith { k ->
            val r = sh(ctx, "settings", "get", "secure", k)
            check(r.code == 0) { "settings get $k failed: ${r.output}" }
            r.output.trim()
        }
        return Snapshot(role.output.trim().split(';').firstOrNull { it.isNotBlank() } ?: "", values)
    }

    private fun save(ctx: Context, s: Snapshot, target: String) {
        val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("pending", true).putString("role", s.role).putString("target", target)
            .putLong("at", System.currentTimeMillis())
        s.values.forEach { (k, v) -> e.putString(k, v) }
        check(e.commit()) { "could not write snapshot" }
    }

    private fun clearSnapshot(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("pending", false).commit()

    /**
     * Polls until the RoleObserver in system_server has rewritten the secure settings for [target].
     * Returns true if the target is a VoiceInteractionService (and it is bound), false if it is an
     * ASSIST-activity assistant, null on timeout.
     */
    private fun awaitApplied(ctx: Context, target: String): Boolean? {
        val start = System.currentTimeMillis()
        val deadline = start + APPLY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val vis = get(ctx, "voice_interaction_service")
            val asst = get(ctx, "assistant")
            if (vis.startsWith("$target/")) {
                val d = sh(ctx, "dumpsys", "voiceinteraction").output
                if (d.contains("mComponent=$target/") && d.contains("mBound=true")) {
                    log(ctx, "applied: VIS $vis bound after ${System.currentTimeMillis() - start}ms")
                    return true
                }
            } else if (asst.startsWith("$target/")) {
                log(ctx, "applied: ASSIST activity $asst after ${System.currentTimeMillis() - start}ms")
                return false
            }
            Thread.sleep(100)
        }
        log(ctx, "timeout: assistant='${get(ctx, "assistant")}' vis='${get(ctx, "voice_interaction_service")}'")
        return null
    }

    /** VIS: wait for "Active session ... mShown=true" to appear, then to go away (cap 60 s). */
    private fun awaitSessionEnd(ctx: Context, isVis: Boolean) {
        if (!isVis) {
            // An ASSIST activity is a normal task; it survives the role change. Give it a moment to start.
            Thread.sleep(1_500)
            log(ctx, "ASSIST-activity assistant: restoring after 1.5 s")
            return
        }
        val start = System.currentTimeMillis()
        var seen = false
        while (true) {
            val el = System.currentTimeMillis() - start
            val shown = sessionShown(ctx)
            if (shown && !seen) { seen = true; log(ctx, "session shown after ${el}ms") }
            if (seen && !shown) { log(ctx, "session ended after ${el}ms"); return }
            if (!seen && el > SHOW_TIMEOUT_MS) { log(ctx, "no session seen within ${SHOW_TIMEOUT_MS}ms"); return }
            if (el > SESSION_CAP_MS) { log(ctx, "session still open at the ${SESSION_CAP_MS / 1000}s cap: restoring anyway (this closes it)"); return }
            Thread.sleep(if (seen) 1_000 else 250)
        }
    }

    private fun sessionShown(ctx: Context): Boolean {
        val d = sh(ctx, "dumpsys", "voiceinteraction").output
        val i = d.indexOf("Active session:")
        return i >= 0 && d.indexOf("mShown=true", i) >= 0
    }

    /** Puts [old] back, verifies, retries once, falls back to writing the settings directly. */
    private fun restore(ctx: Context, old: Snapshot, target: String): Result {
        for (attempt in 1..2) {
            val r = if (old.role.isNotEmpty()) {
                sh(ctx, "cmd", "role", "add-role-holder", "--user", "0", ROLE, old.role, FLAG_DONT_KILL)
            } else {
                sh(ctx, "cmd", "role", "remove-role-holder", "--user", "0", ROLE, target, FLAG_DONT_KILL)
            }
            log(ctx, "restore #$attempt: role -> '${old.role.ifEmpty { "(none)" }}' exit ${r.code} ${r.output}")
            val v = verify(ctx, old, target)
            if (v.ok) { clearSnapshot(ctx); return v }
            log(ctx, "verify #$attempt: ${v.message}")
        }
        // Role is back but settings differ (or the role step keeps failing): write the old settings directly.
        for ((k, v) in old.values) {
            if (k == "voice_recognition_service" && old.role.isNotEmpty()) continue // written by VIMS from the VIS
            val r = if (v == "null") sh(ctx, "settings", "delete", "secure", k) else sh(ctx, "settings", "put", "secure", k, v)
            log(ctx, "fallback: settings ${k}='$v' exit ${r.code}")
        }
        val v = verify(ctx, old, target)
        if (v.ok) clearSnapshot(ctx)
        return v
    }

    private fun verify(ctx: Context, old: Snapshot, target: String): Result {
        val deadline = System.currentTimeMillis() + APPLY_TIMEOUT_MS
        var now: Snapshot? = null
        while (System.currentTimeMillis() < deadline) {
            now = runCatching { read(ctx) }.getOrNull()
            if (now != null && now.role == old.role &&
                now.values["assistant"] == old.values["assistant"] &&
                now.values["voice_interaction_service"] == old.values["voice_interaction_service"]
            ) return Result(true, "default is back: '${old.role.ifEmpty { "(none)" }}'")
            // Old default was "none" but the platform re-added its fallback holder on remove (see notes §5).
            if (now != null && old.role.isEmpty() && now.role.isNotEmpty() && now.role != target)
                return Result(true, "old default was none; the system put its fallback '${now.role}' in")
            Thread.sleep(150)
        }
        return Result(false, "expected role='${old.role}' ${old.values}, got role='${now?.role}' ${now?.values}")
    }

    private fun get(ctx: Context, key: String) = sh(ctx, "settings", "get", "secure", key).output.trim()

    private fun sh(ctx: Context, vararg argv: String): ShellResult = Shell.exec(ctx, *argv)

    private fun log(ctx: Context, msg: String) = AppLog.add(ctx, msg)
}
