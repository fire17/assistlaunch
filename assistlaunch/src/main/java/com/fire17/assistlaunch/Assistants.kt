package com.fire17.assistlaunch

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

/** One launch route. [viaShizuku] routes run `am start` as shell; the others use startActivity. */
data class Route(val label: String, val viaShizuku: Boolean, val intent: Intent?, val amArgs: List<String>?)

data class Assistant(
    val id: String,              // stable key, used by pinned shortcuts
    val name: String,
    val pkg: String,
    val icon: Drawable?,
    val source: String,          // "catalog", "ASSIST", "VoiceInteractionService" (comma-joined)
    val routes: List<Route>,
    var isDefault: Boolean = false,
    /** Package that can hold the ASSISTANT role (has a VoiceInteractionService or an ASSIST activity), or null. */
    val rolePkg: String? = null,
) {
    /** Top group: can be the system assistant (role switch), or the special Circle to Search entry. */
    val isSystemAssistant: Boolean get() = rolePkg != null || id == AssistantRepository.CIRCLE_ID
}

/**
 * Builds the list the way SwitchAI's catalog does (known package -> voice activity), intersected with
 * installed packages, plus every other installed app that handles ACTION_ASSIST or ships a
 * VoiceInteractionService (the two ways AOSP's AssistantRoleBehavior qualifies an app).
 */
object AssistantRepository {
    const val VIS_ACTION = "android.service.voice.VoiceInteractionService"
    const val CIRCLE_ID = "special:circle-to-search"

    fun load(ctx: Context): List<Assistant> {
        val pm = ctx.packageManager
        fun installed(p: String?) = p != null && runCatching { pm.getApplicationInfo(p, 0) }.isSuccess

        val assistActs = pm.queryIntentActivities(Intent(Intent.ACTION_ASSIST), PackageManager.MATCH_ALL)
            .groupBy { it.activityInfo.packageName }
        val visPkgs = pm.queryIntentServices(Intent(VIS_ACTION), PackageManager.MATCH_ALL)
            .map { it.serviceInfo.packageName }.toSet()

        val out = LinkedHashMap<String, Assistant>()

        for (e in Catalog.entries) {
            val mainOk = installed(e.pkg)
            val shzOk = e.shizukuPkg != null && installed(e.shizukuPkg)
            if (!mainOk && !shzOk) continue
            val routes = mutableListOf<Route>()
            if (shzOk) routes += shizukuRoute("voice screen (Shizuku)", e.shizukuPkg!!, e.shizukuActivity!!)
            if (mainOk) {
                if (e.activity != null) {
                    routes += Route("direct", false, Intent().setComponent(ComponentName(e.pkg, e.activity)), null)
                }
                routes += genericRoutes(pm, e.pkg, assistActs[e.pkg]?.firstOrNull()?.activityInfo?.name)
                if (e.activity != null) routes += shizukuRoute("direct (Shizuku)", e.pkg, e.activity)
            }
            val iconPkg = if (mainOk) e.pkg else e.shizukuPkg!!
            val src = buildList {
                add("catalog")
                if (assistActs.containsKey(iconPkg)) add("ASSIST")
                if (iconPkg in visPkgs) add("VoiceInteractionService")
            }.joinToString(", ")
            val id = "cat:" + e.name
            // Gemini's role holder is the Google app (shizukuPkg), not the Gemini app: prefer a VIS package.
            val cands = listOfNotNull(e.pkg, e.shizukuPkg).filter { installed(it) }
            val rolePkg = cands.firstOrNull { it in visPkgs } ?: cands.firstOrNull { assistActs.containsKey(it) }
            out[id] = Assistant(id, e.name, iconPkg, icon(pm, iconPkg), src, routes, rolePkg = rolePkg)
        }

        val covered = out.values.map { it.pkg }.toMutableSet()
        Catalog.entries.forEach { e -> if (installed(e.pkg)) covered += e.pkg }
        for (pkg in (assistActs.keys + visPkgs).sorted()) {
            if (pkg in covered || pkg == ctx.packageName) continue
            val act = assistActs[pkg]?.firstOrNull()?.activityInfo
            val routes = mutableListOf<Route>()
            if (act != null) {
                routes += Route("assist activity", false, Intent(Intent.ACTION_ASSIST).setComponent(ComponentName(pkg, act.name)), null)
            }
            routes += genericRoutes(pm, pkg, null)
            routes += Route(
                "ASSIST intent (Shizuku)", true, null,
                listOf("am", "start", "-a", Intent.ACTION_ASSIST, "-p", pkg, "-f", FLAGS),
            )
            val src = buildList {
                if (act != null) add("ASSIST")
                if (pkg in visPkgs) add("VoiceInteractionService")
            }.joinToString(", ")
            val id = "pkg:$pkg"
            out[id] = Assistant(id, label(pm, pkg), pkg, icon(pm, pkg), src, routes, rolePkg = pkg)
        }
        // v6: "Google Circle to Search" (Lens): long-press HOME, no role switch (AssistSwitch.requestCircle).
        val gsa = "com.google.android.googlequicksearchbox"
        if (installed(gsa)) {
            out[CIRCLE_ID] = Assistant(CIRCLE_ID, "Google Circle to Search", gsa, icon(pm, gsa), "long-press HOME (no role switch)",
                listOf(Route("long-press HOME (Shizuku)", true, null, AssistSwitch.CIRCLE_ARGV)), rolePkg = null)
        }
        // v8 (Tami 18:19): real assistants (can hold the ASSISTANT role, + Circle to Search) pinned on top;
        // the rest ("Opens the app") below. Alphabetical inside each group.
        return out.values.sortedWith(compareBy<Assistant>({ if (it.isSystemAssistant) 0 else 1 }, { it.name.lowercase() }))
    }

    private const val FLAGS = "0x10000000" // FLAG_ACTIVITY_NEW_TASK

    private fun shizukuRoute(label: String, pkg: String, act: String) =
        Route(label, true, null, listOf("am", "start", "-n", "$pkg/$act", "-f", FLAGS))

    private fun genericRoutes(pm: PackageManager, pkg: String, assistAct: String?): List<Route> = buildList {
        if (assistAct != null) {
            add(Route("ASSIST intent", false, Intent(Intent.ACTION_ASSIST).setComponent(ComponentName(pkg, assistAct)), null))
        }
        pm.getLaunchIntentForPackage(pkg)?.let { add(Route("app", false, it, null)) }
    }

    private fun label(pm: PackageManager, pkg: String): String =
        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

    private fun icon(pm: PackageManager, pkg: String): Drawable? =
        runCatching { pm.getApplicationIcon(pkg) }.getOrNull()

    /**
     * Reads the current default assistant via Shizuku (read-only). Returns the package or null.
     * `settings get secure assistant` holds a component ("pkg/cls"); for VIS assistants it may be
     * empty, so `voice_interaction_service` and the ASSISTANT role are checked too.
     */
    fun readDefault(ctx: Context): Pair<String?, String> {
        val log = StringBuilder()
        fun pkgOf(v: String) = v.trim().takeIf { it.isNotEmpty() && it != "null" }?.substringBefore('/')
        val a = Shell.exec(ctx, "settings", "get", "secure", "assistant")
        log.append("assistant=").append(a.output.ifBlank { "(empty)" })
        if (a.code == 0) pkgOf(a.output)?.let { return it to log.toString() }
        val v = Shell.exec(ctx, "settings", "get", "secure", "voice_interaction_service")
        log.append("; voice_interaction_service=").append(v.output.ifBlank { "(empty)" })
        if (v.code == 0) pkgOf(v.output)?.let { return it to log.toString() }
        val r = Shell.exec(ctx, "cmd", "role", "get-role-holders", "--user", "0", "android.app.role.ASSISTANT")
        log.append("; role=").append(r.output.ifBlank { "(empty)" })
        if (r.code == 0) r.output.trim().split(';').firstOrNull()?.takeIf { it.isNotBlank() }?.let { return it to log.toString() }
        return null to log.toString()
    }

}

object Launcher {
    data class Outcome(val ok: Boolean, val route: String?, val error: String?)

    /** Tries routes in order; Shizuku routes only when Shizuku is READY. Call off the main thread. */
    fun launch(ctx: Context, a: Assistant, shizukuReady: Boolean): Outcome {
        val errors = mutableListOf<String>()
        for (r in a.routes) {
            if (r.viaShizuku) {
                if (!shizukuReady) { errors += "${r.label}: Shizuku not ready"; continue }
                val res = Shell.exec(ctx, *r.amArgs!!.toTypedArray())
                if (res.ok) return Outcome(true, r.label, null)
                errors += "${r.label}: ${res.output.lineSequence().firstOrNull { it.isNotBlank() } ?: "exit ${res.code}"}"
            } else {
                val i = Intent(r.intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(i)
                    return Outcome(true, r.label, null)
                } catch (t: Throwable) {
                    errors += "${r.label}: ${t.javaClass.simpleName}: ${t.message}"
                }
            }
        }
        return Outcome(false, null, errors.joinToString("\n").ifBlank { "no launch route" })
    }
}
