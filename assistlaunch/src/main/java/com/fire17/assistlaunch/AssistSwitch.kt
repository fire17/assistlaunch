package com.fire17.assistlaunch

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * "Act as if X were my default assistant", v4 (Tami 17:52 + 17:55):
 *  - the person picks their REAL ("home") default once in the app; every tap is TEMPORARY and always ends with a
 *    verified restore to that home default (never to "whatever was there before the tap");
 *  - ONE serial worker with a "latest request" slot: a new tap (same or another assistant) cancels whatever the
 *    worker is doing (bind wait, trigger checks, restore) and starts over with the new target;
 *  - TAP(X): switch the role to X (skip if X holds it), fire the moment X is bound (trigger ladder, the method that
 *    worked last time first), and as soon as X is SHOWN restore home right away. If restoring turns out to close X's
 *    session on this phone, that is remembered and later taps wait for the session to close before restoring;
 *  - no session within ~1.5 s of the last trigger -> restore right away.
 *
 * Recipe + sources: notes/v2-default-switch.md. Every shell call runs as the shell uid via Shizuku.
 * The pending flag is committed BEFORE any change; app start restores it if the app died mid-way.
 */
object AssistSwitch {
    const val ROLE = "android.app.role.ASSISTANT"
    private const val PREFS = "assist_switch"
    private const val FLAG_DONT_KILL = "1" // RoleManager.MANAGE_HOLDERS_FLAG_DONT_KILL_APP
    private const val APPLY_TIMEOUT_MS = 8_000L   // cap for bind; we fire the moment it is bound
    private const val VERIFY_TIMEOUT_MS = 4_000L
    private const val CHECK_MS = 1_500L           // per-trigger "did a session appear?" window
    private const val SESSION_CAP_MS = 60_000L
    private const val POLL_MS = 60L
    private val SETTINGS = listOf("assistant", "voice_interaction_service", "voice_recognition_service")
    private const val PROBE = "settings get secure voice_interaction_service; echo '@@'; settings get secure assistant; " +
        "echo '@@'; dumpsys voiceinteraction | grep -E 'mComponent=|mBound=|Active session:|mShown=|No active implementation'"

    /**
     * Trigger ladder in Tami's/coordinator's order (17:5x). [SRC android-15.0.0_r1 PWM.java] notes:
     * long-press HOME (keycode 3) reaches launchAssistAction only if config_longPressOnHomeBehavior is ASSIST,
     * otherwise it may just go HOME; VOICE_ASSIST (intent or key) starts an ACTION_VOICE_ASSIST activity;
     * `am start -a ASSIST` resolves an activity; KEYCODE_ASSIST -> launchAssistAction (role holder's VIS session).
     */
    // v5 (live on Tami's Fold6, One UI / Android 15): KEYCODE_ASSIST is the one that works (Claude, ChatGPT shown).
    // longpress HOME opened Google Lens, VOICE_ASSIST (intent + key) did nothing, `am start ASSIST` left the
    // system app chooser on screen -> dropped. The rest stay only as later fallbacks for other devices.
    // v6 (Tami 18:11): NO stray screens, ever. KEYCODE_ASSIST worked for every assistant on his Fold6 (Alexa,
    // ChatGPT, Claude, Gemini, Google, Genie; shown 0.65-1.8 s). KEYCODE_VOICE_ASSIST is the single fallback (it opened
    // nothing before, so it is harmless). longpress HOME (Google Lens) and `am start VOICE_ASSIST` are NOT triggers any
    // more; long-press HOME is its own list entry, "Google Circle to Search" ([requestCircle]).
    private val TRIGGERS: List<Pair<String, Array<String>>> = listOf(
        "KEYCODE_ASSIST" to arrayOf("input", "keyevent", "KEYCODE_ASSIST"),
        "KEYCODE_VOICE_ASSIST" to arrayOf("input", "keyevent", "KEYCODE_VOICE_ASSIST"),
    )
    val CIRCLE_ARGV = listOf("input", "keyevent", "--longpress", "3")

    /** One request = one tap. target null = "just restore the home default" (app start). */
    private class Req(val target: String?, val label: String, val gen: Int, val done: (Result) -> Unit)
    private val slot = AtomicReference<Req?>(null)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "assist-switch").apply { isDaemon = true } }
    private val gen = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    @Volatile private var t0 = 0L
    /** The role holder the worker itself last verified (after bind or after restore); null = unknown, read it. */
    @Volatile private var knownRole: String? = null
    @Volatile private var migrated = false
    private fun ms() = System.currentTimeMillis() - t0

    data class Snapshot(val role: String, val values: Map<String, String>)
    data class Result(val ok: Boolean, val message: String)
    enum class Outcome { SHOWN, NO_SESSION, CAP, ACTIVITY }

    /** Thrown inside a job's waits when a newer tap arrived. */
    private class Preempted : RuntimeException()
    private fun checkGen(my: Int) { if (gen.get() != my) throw Preempted() }
    private fun nap(my: Int, millis: Long) {
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) { checkGen(my); Thread.sleep(minOf(30L, end - System.currentTimeMillis()).coerceAtLeast(1)) }
        checkGen(my)
    }

    val isBusy: Boolean get() = running.get()

    // ---------------------------------------------------------------- home default (the person's REAL default)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The chosen real default package; "" = None; null = not chosen yet. */
    fun homeDefault(ctx: Context): String? = prefs(ctx).let { if (it.getBoolean("home_set", false)) it.getString("home", "") else null }

    fun setHomeDefault(ctx: Context, pkg: String) {
        // Choosing (or re-choosing) the home default also re-learns whether restore closes a session.
        prefs(ctx).edit().putBoolean("home_set", true).putString("home", pkg).commit()
        AppLog.add(ctx, "home default set to '${pkg.ifEmpty { "(none)" }}'")
    }

    /**
     * First time: pre-fill the home default from the pending snapshot (if a temp switch is active) or the current
     * role holder. Runs off the main thread. Returns the home default.
     */
    fun ensureHome(ctx: Context): String {
        homeDefault(ctx)?.let { return it }
        val p = prefs(ctx)
        val pkg = if (p.getBoolean("pending", false)) p.getString("role", "") ?: "" else read(ctx).role
        setHomeDefault(ctx, pkg)
        return pkg
    }

    fun lastTrigger(ctx: Context): String? = prefs(ctx).getString("trigger_ok", null)

    // ---------------------------------------------------------------- public entry points

    /**
     * The main entry: queue a tap. Returns at once; [done] runs on the worker thread with the honest result.
     * A newer request cancels the running one (its waits throw [Preempted]) and replaces any queued one.
     */
    fun request(ctx: Context, target: String, label: String, done: (Result) -> Unit) = submit(ctx, target, label, done)

    /** "Trigger my real default": target = the home default. */
    fun requestHome(ctx: Context, done: (Result) -> Unit) = submit(ctx, "", "My real default", done, home = true)

    /** App start: restore a pending temporary switch (crash recovery), unless a tap is already queued/running. */
    fun restoreOnStart(ctx: Context, done: (Result) -> Unit) {
        if (!hasPending(ctx) || running.get() || slot.get() != null) return
        submit(ctx, null, "Restore pending", done)
    }

    private fun submit(ctx: Context, target: String?, label: String, done: (Result) -> Unit, home: Boolean = false) {
        val app = ctx.applicationContext
        val g = gen.incrementAndGet()
        val req = Req(if (home) HOME else target, label, g, done)
        slot.getAndSet(req)?.done?.invoke(Result(true, "replaced by a newer tap"))
        worker.execute { drain(app) }
    }

    private const val HOME = "\u0000home"
    private const val CIRCLE = "\u0000circle"

    /**
     * "Google Circle to Search" (Lens, select on screen): long-press HOME with NO role switch. Independent of the
     * default assistant (it opened Lens while Claude held the role, v4 log). Same worker, so it also preempts / is
     * preempted by taps, and if an earlier tap left a temporary assistant in place it still restores the home default.
     */
    fun requestCircle(ctx: Context, done: (Result) -> Unit) = submit(ctx, CIRCLE, "Google Circle to Search", done)

    private fun drain(ctx: Context) {
        val r = slot.getAndSet(null) ?: return
        if (r.gen != gen.get()) { r.done(Result(true, "replaced by a newer tap")); return }
        running.set(true)
        t0 = System.currentTimeMillis()
        if (!migrated) { migrated = true; prefs(ctx).edit().remove("restore_closes").apply() } // v4 false-learning flag
        val res = try {
            when (r.target) {
                null -> restoreJob(ctx, r.gen)
                CIRCLE -> circleJob(ctx, r.gen)
                else -> job(ctx, r.gen, r.target, r.label)
            }
        } catch (t: Throwable) { Result(false, t.toString()) } finally { running.set(false) }
        r.done(res)
    }

    private const val GSA = "com.google.android.googlequicksearchbox"
    private const val CIRCLE_WAIT_MS = 1_200L

    /**
     * v9 (Tami 18:27 "sometimes Google works, sometimes it doesn't"): Lens runs inside the Google app process. Restoring
     * the role away from the Google app (after a Google/Gemini temp switch) can kill that process, so Lens died right
     * after appearing. Now: restore FIRST (verified), wait 300 ms, THEN long-press HOME; no restore after Lens is up.
     * If a Lens/Google activity is already on top, BACK first (+250 ms): a long-press is swallowed while Lens is open.
 * If nothing new shows within 1.2 s, the long-press is sent once more (covers the first-tap miss).
     */
    private fun circleJob(ctx: Context, my: Int): Result {
        log(ctx, "=== tap #$my Google Circle to Search (long-press HOME, no role switch)")
        try {
            if (hasPending(ctx)) {
                log(ctx, "+${ms()}ms a temporary assistant is still in place: restoring the home default FIRST")
                val r = restoreHome(ctx, my)
                log(ctx, "+${ms()}ms restore before Lens: ${if (r.ok) "OK" else "FAILED"}: ${r.message}")
                nap(my, 300)
            }
            for (attempt in 1..2) {
                checkGen(my)
                var before = topActivity(ctx)
                // v9 (tap #13 miss): a long-press is swallowed while the previous Lens is still open/closing.
                // If a Google app activity (Lens) is on top, close it first with BACK.
                if (before.contains("$GSA/")) {
                    val b = sh(ctx, "input", "keyevent", "4")
                    log(ctx, "+${ms()}ms Google activity already on top ($before): BACK exit ${b.code}, waiting 250 ms")
                    nap(my, 250)
                    before = topActivity(ctx)
                }
                val r = sh(ctx, *CIRCLE_ARGV.toTypedArray())
                log(ctx, "+${ms()}ms long-press HOME attempt $attempt: exit ${r.code}" +
                    (if (r.output.isNotBlank()) " ${r.output.lines().first().take(160)}" else ""))
                if (r.code != 0) return Result(false, "Circle to Search: long-press HOME failed (${r.code}): ${r.output.take(160)}")
                val end = System.currentTimeMillis() + CIRCLE_WAIT_MS
                var top = before
                while (System.currentTimeMillis() < end) {
                    top = topActivity(ctx)
                    if (top != before) { log(ctx, "+${ms()}ms SHOWN (attempt $attempt): top activity now $top"); return Result(true, "Circle to Search opened") }
                    nap(my, POLL_MS)
                }
                log(ctx, "+${ms()}ms attempt $attempt: no new top activity in ${CIRCLE_WAIT_MS}ms; top '$top'")
            }
            return Result(false, "Circle to Search did not appear after 2 long-presses (see Log)")
        } catch (p: Preempted) {
            log(ctx, "+${ms()}ms cancelled by a newer tap"); return Result(true, "replaced by a newer tap")
        } finally {
            log(ctx, "=== done +${ms()}ms")
        }
    }

    /**
     * v9: never restore while ANY Google app activity is on top (Lens / Gemini / Google run in that process and a role
     * change away from it can kill it). Waits (150 ms poll, 10 min cap, preemptable) until it leaves the top.
     */
    private fun waitGoogleNotTop(ctx: Context, my: Int) {
        val start = System.currentTimeMillis()
        var top = topActivity(ctx)
        if (!top.contains("$GSA/")) return
        log(ctx, "+${ms()}ms restore held: a Google app activity is on top ($top)")
        while (top.contains("$GSA/") && System.currentTimeMillis() - start < CLOSE_CAP_MS) {
            nap(my, CLOSE_POLL_MS)
            top = topActivity(ctx)
        }
        log(ctx, "+${ms()}ms Google app left the top after ${System.currentTimeMillis() - start}ms (top '$top'): restoring")
    }

    private fun restoreJob(ctx: Context, my: Int): Result {
        log(ctx, "=== pending temporary switch found on start: restoring the home default")
        return try { restoreHome(ctx, my).also { log(ctx, "=== done +${ms()}ms: restore ${if (it.ok) "OK" else "FAILED"}: ${it.message}") } }
        catch (p: Preempted) { log(ctx, "+${ms()}ms restore preempted by a tap"); Result(true, "replaced by a newer tap") }
    }

    private fun job(ctx: Context, my: Int, rawTarget: String, label: String): Result {
        var preempted = false
        var mustRestore = hasPending(ctx)
        var shownVia: String? = null
        var lastTarget = ""
        try {
            val home = ensureHome(ctx)
            val target = if (rawTarget == HOME) home else rawTarget
            lastTarget = target
            log(ctx, "=== tap #$my $label (${target.ifEmpty { "(none)" }}), home='${home.ifEmpty { "(none)" }}'")
            if (target.isEmpty()) return Result(false, "Your real default is None: nothing to open. Pick one at the top.")
            // Baseline top activity, read in parallel so it never delays the trigger (v5 speed).
            val baseF = CompletableFuture.supplyAsync { runCatching { topActivity(ctx) }.getOrDefault("") }
            // v5 speed: no 4-call snapshot read before the switch. The worker remembers the role it last verified
            // (after bind / after restore); only when it doesn't know does it read the role (1 shell call).
            val cached = knownRole
            val curRole = cached ?: readRole(ctx)
            log(ctx, "+${ms()}ms current role='$curRole'${if (cached != null) " (known)" else " (read)"}")
            if (target != home) { savePending(ctx, home, target); mustRestore = true }
            var isVis = false
            var holds = curRole == target
            if (holds) {
                // Confirm cheaply that the target really is the active assistant (the role may have changed outside the app).
                val p = probe(ctx)
                isVis = p.vis.startsWith("$target/")
                holds = isVis || p.asst.startsWith("$target/")
                if (!holds) log(ctx, "+${ms()}ms known role was stale (vis='${p.vis}'): switching")
            }
            if (!holds) {
                knownRole = null
                val add = sh(ctx, "cmd", "role", "add-role-holder", "--user", "0", ROLE, target, FLAG_DONT_KILL)
                log(ctx, "+${ms()}ms add-role-holder $target exit ${add.code} ${add.output.take(200)}")
                checkGen(my)
                if (add.code != 0) return Result(false, "Could not make $label the assistant (add-role-holder ${add.code}): ${add.output.take(200)}")
                isVis = awaitApplied(ctx, my, target)
                    ?: return Result(false, "$label was not ready within ${APPLY_TIMEOUT_MS / 1000}s")
                knownRole = target
            } else log(ctx, "+${ms()}ms $target already holds the role")
            if (target == home) { clearPending(ctx); mustRestore = false }
            val baselineTop = runCatching { baseF.get(1, TimeUnit.SECONDS) }.getOrDefault("")
            val (via, sig) = fireLadder(ctx, my, target, isVis, baselineTop)
            if (via == null) {
                log(ctx, "+${ms()}ms NO session from any trigger (each checked ${CHECK_MS}ms)")
                return Result(false, "$label did NOT appear: no trigger opened it on this phone (see Log).")
            }
            shownVia = via
            // v7 (Tami 18:16: "Google and ChatGPT ... disappeared after they opened"): a real VoiceInteractionSession
            // (Google/Gemini, ChatGPT) belongs to the CURRENT role holder, so restoring the role kills it. Activity-based
            // assistants (Claude's AppOnlyAssistantOverlay, Alexa) survive the restore. Deterministic, no learning.
            if (mustRestore && sig != null && !sig.startsWith("activity")) {
                log(ctx, "+${ms()}ms restore: after session closes (shown via $sig)")
                val out = awaitClose(ctx, my, target, sig, baselineTop, isVis)
                log(ctx, "+${ms()}ms session wait ended: $out")
            } else if (mustRestore) log(ctx, "+${ms()}ms restore: immediate (activity)")
            return Result(true, "$label opened (via $via)")
        } catch (p: Preempted) {
            preempted = true
            log(ctx, "+${ms()}ms cancelled by a newer tap (no restore in between)")
            return Result(true, "replaced by a newer tap")
        } catch (t: Throwable) {
            log(ctx, "+${ms()}ms error: $t")
            return Result(false, t.toString())
        } finally {
            if (!preempted && mustRestore) {
                val wasShown = shownVia != null
                val r = try { waitGoogleNotTop(ctx, my); restoreHome(ctx, my) } catch (p: Preempted) {
                    log(ctx, "+${ms()}ms restore cancelled by a newer tap"); null
                } catch (t: Throwable) { Result(false, "restore threw $t") }
                if (r != null) {
                    log(ctx, "=== done +${ms()}ms: restore ${if (r.ok) "OK" else "FAILED"}: ${r.message}")
                    if (wasShown && r.ok) checkSessionAfterRestore(ctx, lastTarget)
                }
            } else if (!preempted) log(ctx, "=== done +${ms()}ms (on the home default)")
        }
    }

    /**
     * Logs whether the temp assistant is still on screen right after the restore (diagnostic only).
     * v4 "learned" from one sample that restore closes the session and then waited for close: wrong (Tami had just
     * closed it himself). v5: no learning; restore always runs right after SHOWN (Tami 17:55 spec).
     */
    private fun checkSessionAfterRestore(ctx: Context, target: String) {
        val w = voiceWindow(ctx); val top = topActivity(ctx); val p = probe(ctx)
        val alive = w.first || p.hasSession() || (target.isNotEmpty() && top.contains("$target/"))
        log(ctx, "+${ms()}ms after restore: session ${if (alive) "STILL OPEN" else "GONE"} (window=${w.first}, " +
            "voiceinteraction session=${p.hasSession()}, top='$top')")
    }

    fun hasPending(ctx: Context) = prefs(ctx).getBoolean("pending", false)

    /** For the Genie Link `state` verb (read-only). */
    fun pendingSnapshot(ctx: Context): JSONObject? {
        val p = prefs(ctx)
        if (!p.getBoolean("pending", false)) return null
        return JSONObject().put("home", p.getString("role", "")).put("target", p.getString("target", ""))
            .put("at", p.getLong("at", 0L))
    }

    fun infoJson(ctx: Context): JSONObject = JSONObject()
        .put("home_default", homeDefault(ctx) ?: JSONObject.NULL)
        .put("trigger_ok", lastTrigger(ctx) ?: JSONObject.NULL)
        .put("known_role", knownRole ?: JSONObject.NULL)

    // ---------------------------------------------------------------- steps

    private fun readRole(ctx: Context): String {
        val role = sh(ctx, "cmd", "role", "get-role-holders", "--user", "0", ROLE)
        check(role.code == 0) { "get-role-holders failed: ${role.output}" }
        return role.output.trim().split(';').firstOrNull { it.isNotBlank() } ?: ""
    }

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

    private fun savePending(ctx: Context, home: String, target: String) {
        check(prefs(ctx).edit().putBoolean("pending", true).putString("role", home).putString("target", target)
            .putLong("at", System.currentTimeMillis()).commit()) { "could not write snapshot" }
    }

    private fun clearPending(ctx: Context) = prefs(ctx).edit().putBoolean("pending", false).commit()

    /** Remembers the home default's settings (seen while it held the role), for the restore fallback. */
    private fun saveHomeValues(ctx: Context, s: Snapshot) {
        val e = prefs(ctx).edit().putString("home_vals_for", s.role)
        s.values.forEach { (k, v) -> e.putString("home_$k", v) }
        e.apply()
    }

    private fun isVisNow(ctx: Context, target: String): Boolean =
        sh(ctx, "settings", "get", "secure", "voice_interaction_service").output.trim().startsWith("$target/")

    private data class Probe(val vis: String, val asst: String, val dump: String) {
        fun bound(target: String) = dump.lines().any { it.trimStart().startsWith("mComponent=$target/") } &&
            dump.lines().any { it.trimStart().startsWith("mBound=true mService=") && !it.contains("mService=null") }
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
        if (parts.size < 3) return Probe(get(ctx, "voice_interaction_service"), get(ctx, "assistant"), sh(ctx, "dumpsys", "voiceinteraction").output)
        return Probe(parts[0].trim(), parts[1].trim(), parts[2].trim())
    }

    /** Polls until [target] holds the role and (if it has a VIS) is bound. true = VIS, false = ASSIST activity, null = timeout. */
    private fun awaitApplied(ctx: Context, my: Int, target: String): Boolean? {
        val start = System.currentTimeMillis()
        var applied = false
        var polls = 0
        var last: Probe? = null
        while (System.currentTimeMillis() - start < APPLY_TIMEOUT_MS) {
            checkGen(my)
            val p = probe(ctx); polls++; last = p
            if (p.vis.startsWith("$target/")) {
                if (!applied) { applied = true; log(ctx, "+${ms()}ms switch applied: vis='${p.vis}'") }
                if (p.bound(target)) { log(ctx, "+${ms()}ms bound (${System.currentTimeMillis() - start}ms after add, $polls polls)"); return true }
            } else if (p.asst.startsWith("$target/") && (p.vis.isEmpty() || p.vis == "null")) {
                log(ctx, "+${ms()}ms applied: ASSIST activity ${p.asst} (no VIS)"); return false
            }
            nap(my, POLL_MS)
        }
        log(ctx, "+${ms()}ms TIMEOUT: not bound within ${APPLY_TIMEOUT_MS}ms ($polls polls); last ${last?.brief()}")
        return null
    }

    /** Tries the remembered trigger first, then the ladder; each gets [CHECK_MS] to produce a session signal. */
    private fun fireLadder(ctx: Context, my: Int, target: String, isVis: Boolean, baselineTop: String): Pair<String?, String?> {
        val remembered = lastTrigger(ctx)?.takeIf { r -> TRIGGERS.any { it.first == r } }
        val order = TRIGGERS.sortedBy { if (it.first == remembered) 0 else 1 }
        for ((i, t) in order.withIndex()) {
            checkGen(my)
            val r = sh(ctx, *t.second)
            log(ctx, "+${ms()}ms trigger ${i + 1}/${order.size} ${t.first}${if (t.first == remembered) " (remembered)" else ""}: exit ${r.code}" +
                (if (r.output.isNotBlank()) " ${r.output.lines().first().take(160)}" else ""))
            if (r.code != 0) continue
            val end = System.currentTimeMillis() + CHECK_MS
            while (System.currentTimeMillis() < end) {
                val (sig, detail) = sessionSignal(ctx, target, isVis, baselineTop)
                if (sig != null) {
                    log(ctx, "+${ms()}ms SHOWN via ${t.first}: $sig")
                    if (t.first != remembered) prefs(ctx).edit().putString("trigger_ok", t.first).apply()
                    return t.first to sig
                }
                if (System.currentTimeMillis() + POLL_MS >= end) log(ctx, "+${ms()}ms ${t.first}: nothing in ${CHECK_MS}ms; $detail")
                nap(my, POLL_MS)
            }
        }
        if (remembered != null) prefs(ctx).edit().remove("trigger_ok").apply()
        return null to null
    }

    /**
     * Any sign the assistant is on screen. One UI may not set mShown or may use its own window, so:
     *  1. dumpsys voiceinteraction: "Active session:" (with or without mShown=true)
     *  2. dumpsys window windows: a visible TYPE_VOICE_INTERACTION (2031) window
     *  3. the top resumed activity became the target's (it was not before the trigger)
     */
    private fun sessionSignal(ctx: Context, target: String, isVis: Boolean, baselineTop: String): Pair<String?, String> {
        val p = if (isVis) probe(ctx) else null
        if (p != null && p.shown()) return "voiceinteraction mShown=true" to p.brief()
        val w = voiceWindow(ctx)
        if (w.first) return "window VOICE_INTERACTION visible" to w.second
        val top = topActivity(ctx)
        if (top.contains("$target/") && top != baselineTop) return "activity $top" to top
        if (p != null && p.hasSession()) return "voiceinteraction Active session" to p.brief()
        return null to "window=[${w.second}] top='$top'${if (p != null) " " + p.brief() else ""}"
    }

    private fun voiceWindow(ctx: Context): Pair<Boolean, String> {
        val r = sh(ctx, "sh", "-c", "dumpsys window windows | grep -E 'Window #|ty=VOICE_INTERACTION|ty=2031|VoiceInteractionSession|isVisible='")
        var inVoice = false
        var visible = false
        val raw = StringBuilder()
        for (l in r.output.lines()) {
            val t = l.trim()
            if (t.startsWith("Window #")) { inVoice = t.contains("VoiceInteractionSession"); if (inVoice) raw.append(t.take(160)).append(" | "); continue }
            if (t.contains("ty=VOICE_INTERACTION") || t.contains("ty=2031")) { inVoice = true; raw.append(t.take(160)).append(" | ") }
            if (inVoice && t.contains("isVisible=")) { raw.append(t.take(80)).append(" | "); if (t.contains("isVisible=true")) visible = true }
        }
        return visible to raw.toString().take(400)
    }

    private fun topActivity(ctx: Context): String =
        sh(ctx, "sh", "-c", "dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'").output.trim().take(200)

    private const val CLOSE_POLL_MS = 150L
    private const val CLOSE_CAP_MS = 10 * 60_000L

    private const val OFFSCREEN_MS = 2_000L

    /**
     * v7: the session was shown via voice interaction. Wait (poll [CLOSE_POLL_MS]) until it closes, then the caller
     * restores at once. A newer tap preempts via [nap]; [CLOSE_CAP_MS] is the last backstop.
     * v10 (Tami 18:42, Gemini held for 7 min 46 s): One UI can keep reporting mShown=true after the user closed the
     * assistant. So it is ALSO treated as closed when, for [OFFSCREEN_MS] continuously, neither the target's nor any
     * Google app activity is on top (our own app / the launcher on top counts as "not on screen") AND no
     * voice-interaction window is visible. Applies to every voice-session assistant (Gemini, Google, ChatGPT, …).
     */
    private fun awaitClose(ctx: Context, my: Int, target: String, firstSig: String, baselineTop: String, isVis: Boolean): Outcome {
        val start = System.currentTimeMillis()
        var lastSig = firstSig
        var offSince = 0L
        while (true) {
            val el = System.currentTimeMillis() - start
            val p = if (isVis) probe(ctx) else null
            val w = voiceWindow(ctx)
            val top = topActivity(ctx)
            val targetTop = top.contains("$target/") || top.contains("$GSA/")
            val sig = when {
                p != null && p.shown() -> "voiceinteraction mShown=true"
                w.first -> "window VOICE_INTERACTION visible"
                targetTop && top != baselineTop -> "activity $top"
                p != null && p.hasSession() -> "voiceinteraction Active session"
                else -> null
            }
            if (sig == null) { log(ctx, "+${ms()}ms session closed (${el}ms open; last via $lastSig) top='$top'"); return Outcome.SHOWN }
            if (sig != lastSig) { log(ctx, "+${ms()}ms still open via $sig"); lastSig = sig }
            // v10: off-screen rule (mShown can stay true on One UI after the user closed it).
            if (!targetTop && !w.first) {
                if (offSince == 0L) offSince = System.currentTimeMillis()
                else if (System.currentTimeMillis() - offSince >= OFFSCREEN_MS) {
                    log(ctx, "+${ms()}ms session treated as closed: $target not on screen for ${OFFSCREEN_MS / 1000} s " +
                        "($sig still reported; top='$top')")
                    return Outcome.SHOWN
                }
            } else offSince = 0L
            if (el > CLOSE_CAP_MS) { log(ctx, "+${ms()}ms still open at the ${CLOSE_CAP_MS / 60_000} min cap: restoring (this closes it)"); return Outcome.CAP }
            nap(my, CLOSE_POLL_MS)
        }
    }

    /** Puts the HOME default back, verifies, retries once, then falls back to its remembered settings. */
    private fun restoreHome(ctx: Context, my: Int): Result {
        val p = prefs(ctx)
        val home = homeDefault(ctx) ?: p.getString("role", "") ?: ""
        val temp = p.getString("target", "") ?: ""
        knownRole = null
        for (attempt in 1..2) {
            checkGen(my)
            val r = if (home.isNotEmpty()) sh(ctx, "cmd", "role", "add-role-holder", "--user", "0", ROLE, home, FLAG_DONT_KILL)
            else sh(ctx, "cmd", "role", "remove-role-holder", "--user", "0", ROLE, temp, FLAG_DONT_KILL)
            log(ctx, "+${ms()}ms restore #$attempt: role -> '${home.ifEmpty { "(none)" }}' exit ${r.code} ${r.output.take(200)}")
            val v = verifyHome(ctx, my, home, temp)
            if (v.ok) { clearPending(ctx); knownRole = home.ifEmpty { null }; log(ctx, "+${ms()}ms verified: ${v.message}"); return v }
            log(ctx, "+${ms()}ms verify #$attempt FAILED: ${v.message}")
        }
        if (p.getString("home_vals_for", null) == home) {
            for (k in SETTINGS) {
                if (k == "voice_recognition_service" && home.isNotEmpty()) continue
                val v = p.getString("home_$k", "null") ?: "null"
                val r = if (v == "null") sh(ctx, "settings", "delete", "secure", k) else sh(ctx, "settings", "put", "secure", k, v)
                log(ctx, "+${ms()}ms fallback: settings $k='$v' exit ${r.code}")
            }
        } else log(ctx, "+${ms()}ms no remembered settings for '$home': no settings fallback")
        val v = verifyHome(ctx, my, home, temp)
        if (v.ok) clearPending(ctx)
        return v
    }

    private fun verifyHome(ctx: Context, my: Int, home: String, temp: String): Result {
        val deadline = System.currentTimeMillis() + VERIFY_TIMEOUT_MS
        var now: Snapshot? = null
        while (System.currentTimeMillis() < deadline) {
            now = runCatching { read(ctx) }.getOrNull()
            if (now != null) {
                val a = now.values["assistant"] ?: ""; val v = now.values["voice_interaction_service"] ?: ""
                if (home.isNotEmpty() && now.role == home && (v.startsWith("$home/") || a.startsWith("$home/"))) {
                    saveHomeValues(ctx, now) // for the settings fallback; free here (already read)
                    return Result(true, "home default is back: '$home'")
                }
                if (home.isEmpty() && now.role.isEmpty()) return Result(true, "home default (none) is back")
                if (home.isEmpty() && now.role.isNotEmpty() && now.role != temp)
                    return Result(true, "home was none; the system put its fallback '${now.role}' in")
            }
            nap(my, 100)
        }
        return Result(false, "expected role='$home', got role='${now?.role}' ${now?.values}")
    }

    private fun get(ctx: Context, key: String) = sh(ctx, "settings", "get", "secure", key).output.trim()
    private fun sh(ctx: Context, vararg argv: String): ShellResult = Shell.exec(ctx, *argv)
    private fun log(ctx: Context, msg: String) = AppLog.add(ctx, msg)
}
