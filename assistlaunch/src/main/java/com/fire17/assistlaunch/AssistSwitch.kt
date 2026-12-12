package com.fire17.assistlaunch

import android.content.Context
import org.json.JSONObject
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
    // v3 (Google/Gemini stuck, notes/v2-default-switch.md "Google/Gemini stuck"): these are CAPS, not delays.
    // We poll every POLL_MS and fire the moment the new holder is bound; the caps only matter when it is slow.
    // The Google app's VIS (+ its hotword service) can take several seconds to bind cold, so 3 s was too short.
    private const val APPLY_TIMEOUT_MS = 8_000L
    private const val VERIFY_TIMEOUT_MS = 4_000L
    private const val SHOW_TIMEOUT_MS = 8_000L
    private const val SESSION_CAP_MS = 60_000L
    private const val POLL_MS = 60L
    // One shell round trip per poll: both settings + only the dumpsys lines we parse (the full Google dump
    // can be bigger than the shell output cap, and "Active session:" is printed LAST, so it got cut off).
    private const val PROBE = "settings get secure voice_interaction_service; echo '@@'; settings get secure assistant; " +
        "echo '@@'; dumpsys voiceinteraction | grep -E 'mComponent=|mBound=|Active session:|mShown=|No active implementation'"
    private val SETTINGS = listOf("assistant", "voice_interaction_service", "voice_recognition_service")

    private val busy = AtomicBoolean(false)
    @Volatile private var t0 = 0L
    private fun ms() = System.currentTimeMillis() - t0

    /** Old state. `settings get` prints the literal "null" for an unset key; we keep it raw. */
    data class Snapshot(val role: String, val values: Map<String, String>)

    data class Result(val ok: Boolean, val message: String)

    // ---------------------------------------------------------------- public entry points

    /** Plain system assistant call, no switch: whatever is the default right now. */
    fun triggerCurrent(ctx: Context): Result {
        val s = System.currentTimeMillis()
        val r = sh(ctx, "input", "keyevent", "KEYCODE_ASSIST")
        log(ctx, "KEYCODE_ASSIST (current default) exit ${r.code} in ${System.currentTimeMillis() - s}ms")
        return if (r.code == 0) Result(true, "Assist key sent (current default)")
        else Result(false, "input keyevent failed: ${r.output}")
    }

    /** The main feature. Blocking (up to ~75 s); call off the main thread. */
    fun switchAndTrigger(ctx: Context, target: String, label: String): Result {
        if (!busy.compareAndSet(false, true)) return Result(false, "A switch is already running")
        try {
            t0 = System.currentTimeMillis()
            log(ctx, "=== $label ($target): temporary switch start")
            // A leftover snapshot means an earlier run never finished: restore it first.
            restorePending(ctx)?.let { if (!it.ok) return Result(false, "Previous restore failed, not switching: ${it.message}") }

            val old = read(ctx)
            log(ctx, "+${ms()}ms old: role='${old.role}' ${old.values}")
            if (old.role == target) {
                log(ctx, "$target is already the default: just triggering")
                return triggerCurrent(ctx).also { log(ctx, it.message) }
            }
            save(ctx, old, target)
            log(ctx, "+${ms()}ms snapshot saved")

            var triggered = false
            try {
                val add = sh(ctx, "cmd", "role", "add-role-holder", "--user", "0", ROLE, target, FLAG_DONT_KILL)
                log(ctx, "+${ms()}ms add-role-holder $target exit ${add.code} ${add.output.take(200)}")
                if (add.code != 0) return Result(false, "add-role-holder failed (${add.code}): ${add.output}")

                val vis = awaitApplied(ctx, target)
                if (vis == null) return Result(false, "switch not applied within ${APPLY_TIMEOUT_MS}ms")

                val t = sh(ctx, "input", "keyevent", "KEYCODE_ASSIST")
                if (t.code != 0) { log(ctx, "+${ms()}ms KEYCODE_ASSIST FAILED exit ${t.code} ${t.output}"); return Result(false, "trigger failed: ${t.output}") }
                triggered = true
                log(ctx, "+${ms()}ms assist fired (KEYCODE_ASSIST)")
                awaitSessionEnd(ctx, isVis = vis, target = target)
                return Result(true, "$label was shown as the assistant")
            } finally {
                val r = runCatching { restore(ctx, old, target) }.getOrElse { Result(false, "restore threw $it") }
                if (!triggered) log(ctx, "(restored after a failed step)")
                AppLog.add(ctx, "=== done +${ms()}ms: restore ${if (r.ok) "OK" else "FAILED"}: ${r.message}")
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
        t0 = System.currentTimeMillis()
        try { return restorePending(ctx) } finally { busy.set(false) }
    }

    val isBusy: Boolean get() = busy.get()

    /** The saved-but-not-restored snapshot, for the Genie Link `state` verb (read-only). */
    fun pendingSnapshot(ctx: Context): JSONObject? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.getBoolean("pending", false)) return null
        val o = JSONObject().put("role", p.getString("role", "")).put("target", p.getString("target", ""))
            .put("at", p.getLong("at", 0L))
        SETTINGS.forEach { o.put(it, p.getString(it, "null")) }
        return o
    }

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

    /** One poll: (voice_interaction_service, assistant, filtered dumpsys lines). */
    private data class Probe(val vis: String, val asst: String, val dump: String) {
        /** impl-level mComponent (2-space indent) and its own "mBound=true mService=" line. */
        fun bound(target: String) = dump.lines().any { it.trimStart().startsWith("mComponent=$target/") } &&
            dump.lines().any { it.trimStart().startsWith("mBound=true mService=") && !it.contains("mService=null") }
        /** "Active session:" block present with mShown=true after it. */
        fun shown(): Boolean {
            val ls = dump.lines(); val i = ls.indexOfFirst { it.contains("Active session:") }
            return i >= 0 && ls.drop(i + 1).any { it.contains("mShown=true") }
        }
        fun hasSession() = dump.contains("Active session:")
        fun brief() = "vis='$vis' assistant='$asst' dump=[${dump.lines().joinToString(" | ") { it.trim() }.take(400)}]"
    }

    private fun probe(ctx: Context): Probe {
        val r = sh(ctx, "sh", "-c", PROBE)
        val parts = r.output.split("@@")
        if (parts.size < 3) {
            // Fallback (sh/grep unavailable?): the old three-call path with the full dump.
            return Probe(get(ctx, "voice_interaction_service"), get(ctx, "assistant"), sh(ctx, "dumpsys", "voiceinteraction").output)
        }
        return Probe(parts[0].trim(), parts[1].trim(), parts[2].trim())
    }

    /**
     * Polls (every [POLL_MS], one shell round trip each) until the RoleObserver in system_server has
     * rewritten the secure settings for [target] AND the new VIS is bound. Returns true if the target is a
     * VoiceInteractionService (bound), false if it is an ASSIST-activity assistant, null on timeout.
     */
    private fun awaitApplied(ctx: Context, target: String): Boolean? {
        val start = System.currentTimeMillis()
        val deadline = start + APPLY_TIMEOUT_MS
        var appliedLogged = false
        var polls = 0
        var last: Probe? = null
        while (System.currentTimeMillis() < deadline) {
            val p = probe(ctx); polls++; last = p
            if (p.vis.startsWith("$target/")) {
                if (!appliedLogged) { appliedLogged = true; log(ctx, "+${ms()}ms switch applied: vis='${p.vis}' assistant='${p.asst}'") }
                if (p.bound(target)) {
                    log(ctx, "+${ms()}ms bound: ${p.vis} (${System.currentTimeMillis() - start}ms after add, $polls polls)")
                    return true
                }
            } else if (p.asst.startsWith("$target/") && (p.vis.isEmpty() || p.vis == "null")) {
                log(ctx, "+${ms()}ms applied: ASSIST activity ${p.asst} (no VIS)")
                return false
            }
            Thread.sleep(POLL_MS)
        }
        log(ctx, "+${ms()}ms TIMEOUT: not bound within ${APPLY_TIMEOUT_MS}ms ($polls polls); last ${last?.brief()}")
        return null
    }

    /** VIS: wait for "Active session ... mShown=true" to appear, then to go away (cap 60 s). */
    private fun awaitSessionEnd(ctx: Context, isVis: Boolean, target: String) {
        if (!isVis) {
            // An ASSIST activity is a normal task; it survives the role change. Give it a moment to start.
            Thread.sleep(1_500)
            log(ctx, "+${ms()}ms ASSIST-activity assistant: restoring after 1.5 s")
            return
        }
        val start = System.currentTimeMillis()
        var seen = false
        var sessionObj = false
        var lastTop = ""
        while (true) {
            val el = System.currentTimeMillis() - start
            val p = probe(ctx)
            val shown = p.shown()
            if (p.hasSession() && !sessionObj) { sessionObj = true; log(ctx, "+${ms()}ms session object created (shown=$shown)") }
            if (shown && !seen) { seen = true; log(ctx, "+${ms()}ms session shown (${el}ms after assist)") }
            if (seen && !shown) {
                // Gemini (Google app) can hand its VIS session off to its own overlay/activity and hide the session
                // at once. Restoring then would remove the Google app from the role and may kill it mid-use.
                // So: while the target still owns the top resumed activity, keep waiting.
                val top = topActivity(ctx)
                if (top != lastTop) { lastTop = top; log(ctx, "+${ms()}ms top activity: $top") }
                if (top.contains("$target/") && el <= SESSION_CAP_MS) { Thread.sleep(300); continue }
                log(ctx, "+${ms()}ms session ended (${el}ms after assist; ${if (p.hasSession()) "hidden" else "finished"}; top='$top')"); return
            }
            if (!seen && el > SHOW_TIMEOUT_MS) {
                log(ctx, "+${ms()}ms NO session shown within ${SHOW_TIMEOUT_MS}ms: KEYCODE_ASSIST may be handled by One UI itself; last ${p.brief()}")
                return
            }
            if (el > SESSION_CAP_MS) { log(ctx, "+${ms()}ms session still open at the ${SESSION_CAP_MS / 1000}s cap: restoring anyway (this closes it)"); return }
            Thread.sleep(if (seen) 300 else POLL_MS)
        }
    }

    /** The top resumed activity's component line (empty if unreadable). */
    private fun topActivity(ctx: Context): String {
        val r = sh(ctx, "sh", "-c", "dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'")
        return r.output.trim().take(200)
    }

    /** Puts [old] back, verifies, retries once, falls back to writing the settings directly. */
    private fun restore(ctx: Context, old: Snapshot, target: String): Result {
        for (attempt in 1..2) {
            val r = if (old.role.isNotEmpty()) {
                sh(ctx, "cmd", "role", "add-role-holder", "--user", "0", ROLE, old.role, FLAG_DONT_KILL)
            } else {
                sh(ctx, "cmd", "role", "remove-role-holder", "--user", "0", ROLE, target, FLAG_DONT_KILL)
            }
            log(ctx, "+${ms()}ms restore #$attempt: role -> '${old.role.ifEmpty { "(none)" }}' exit ${r.code} ${r.output.take(200)}")
            val v = verify(ctx, old, target)
            if (v.ok) { clearSnapshot(ctx); log(ctx, "+${ms()}ms verified: ${v.message}"); return v }
            log(ctx, "+${ms()}ms verify #$attempt FAILED: ${v.message}")
        }
        // Role is back but settings differ (or the role step keeps failing): write the old settings directly.
        for ((k, v) in old.values) {
            if (k == "voice_recognition_service" && old.role.isNotEmpty()) continue // written by VIMS from the VIS
            val r = if (v == "null") sh(ctx, "settings", "delete", "secure", k) else sh(ctx, "settings", "put", "secure", k, v)
            log(ctx, "+${ms()}ms fallback: settings ${k}='$v' exit ${r.code}")
        }
        val v = verify(ctx, old, target)
        if (v.ok) clearSnapshot(ctx)
        return v
    }

    private fun verify(ctx: Context, old: Snapshot, target: String): Result {
        val deadline = System.currentTimeMillis() + VERIFY_TIMEOUT_MS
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
            Thread.sleep(100)
        }
        return Result(false, "expected role='${old.role}' ${old.values}, got role='${now?.role}' ${now?.values}")
    }

    private fun get(ctx: Context, key: String) = sh(ctx, "settings", "get", "secure", key).output.trim()

    private fun sh(ctx: Context, vararg argv: String): ShellResult = Shell.exec(ctx, *argv)

    private fun log(ctx: Context, msg: String) = AppLog.add(ctx, msg)
}
