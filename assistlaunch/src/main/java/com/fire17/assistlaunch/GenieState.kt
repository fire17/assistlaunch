package com.fire17.assistlaunch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Answers for the Genie Link's READ-ONLY verbs (ping/state/log/diag). Runs on an IO thread. */
object GenieState {
    private val SETTINGS = listOf("assistant", "voice_interaction_service", "voice_recognition_service")

    fun shizuku(ctx: Context): JSONObject {
        val st = Shell.state(ctx)
        return JSONObject()
            .put("installed", st != ShizukuState.NOT_INSTALLED)
            .put("running", st != ShizukuState.NOT_INSTALLED && st != ShizukuState.NOT_RUNNING)
            .put("permission", st == ShizukuState.READY)
            .put("state", st.name)
    }

    fun state(ctx: Context): JSONObject {
        val o = JSONObject().put("ok", true).put("t", System.currentTimeMillis())
            .put("shizuku", shizuku(ctx)).put("switch_running", AssistSwitch.isBusy)
        if (Shell.state(ctx) == ShizukuState.READY) {
            val r = Shell.exec(ctx, "cmd", "role", "get-role-holders", "--user", "0", AssistSwitch.ROLE)
            o.put("role_holders", JSONObject().put("exit", r.code).put("raw", r.output)
                .put("holders", JSONArray(r.output.split(';').map { it.trim() }.filter { it.isNotEmpty() })))
            val s = JSONObject()
            for (k in SETTINGS) {
                val v = Shell.exec(ctx, "settings", "get", "secure", k)
                s.put(k, if (v.code == 0) v.output.trim() else "ERROR(${v.code}): ${v.output.take(200)}")
            }
            o.put("settings", s)
        } else o.put("role_holders", JSONObject.NULL).put("settings", JSONObject.NULL)
            .put("note", "Shizuku not ready: role/settings unreadable")
        o.put("pending_snapshot", AssistSwitch.pendingSnapshot(ctx) ?: JSONObject.NULL)
        o.put("switch_info", AssistSwitch.infoJson(ctx))
        val list = JSONArray()
        runCatching { AssistantRepository.load(ctx) }.onSuccess { all ->
            all.forEach { a ->
                list.put(JSONObject().put("name", a.name).put("pkg", a.pkg).put("role_pkg", a.rolePkg ?: JSONObject.NULL)
                    .put("source", a.source))
            }
        }.onFailure { o.put("assistants_error", it.toString()) }
        return o.put("assistants", list)
    }

    fun log(ctx: Context, tail: Int, since: Long): JSONObject {
        val n = tail.coerceIn(1, 2000)
        val rows = AppLog.rows(ctx).filter { it.optLong("t") >= since }
        val out = rows.takeLast(n)
        return JSONObject().put("ok", true).put("rows", JSONArray(out)).put("total", rows.size)
            .put("truncated", rows.size > out.size).put("now", System.currentTimeMillis())
    }

    fun diag(ctx: Context, max: Int): JSONObject {
        if (Shell.state(ctx) != ShizukuState.READY)
            return JSONObject().put("error", "shizuku_not_ready").put("shizuku", shizuku(ctx))
        val t0 = System.currentTimeMillis()
        val role = Shell.exec(ctx, "cmd", "role", "get-role-holders", "--user", "0", AssistSwitch.ROLE)
        val vi = Shell.exec(ctx, "dumpsys", "voiceinteraction")
        val text = vi.output
        // One UI session signals (v4 prep): voice-interaction windows + the top resumed activity.
        val win = Shell.exec(ctx, "sh", "-c", "dumpsys window windows | grep -E 'Window #|ty=VOICE_INTERACTION|ty=2031|isVisible=|mCurrentFocus'")
        val top = Shell.exec(ctx, "sh", "-c", "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -5")
        return JSONObject().put("ok", true)
            .put("window_lines", JSONObject().put("exit", win.code).put("out", win.output.take(20_000)))
            .put("top_activity", JSONObject().put("exit", top.code).put("out", top.output.take(2_000)))
            .put("role_holders", JSONObject().put("exit", role.code).put("out", role.output.take(4000)))
            .put("dumpsys_voiceinteraction", JSONObject().put("exit", vi.code).put("bytes", text.length)
                .put("truncated", text.length > max).put("out", text.take(max)))
            .put("took_ms", System.currentTimeMillis() - t0)
    }
}
