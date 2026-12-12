package com.fire17.assistlaunch

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/** Invisible trampoline for pinned shortcuts: find the assistant by id, launch it, finish. */
class ShortcutLaunchActivity : Activity() {
    companion object { const val EXTRA_ID = "assistant_id" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID)
        val app = applicationContext
        Thread {
            // The Shizuku binder arrives asynchronously from the provider at process start.
            Shell.awaitBinder(1500)
            val ready = Shell.state(app) == ShizukuState.READY
            val a = runCatching { AssistantRepository.load(app) }.getOrNull()?.firstOrNull { it.id == id }
            val o = when {
                a == null -> Launcher.Outcome(false, null, "Assistant not installed anymore ($id)")
                else -> runCatching { Launcher.launch(app, a, ready) }.getOrElse { Launcher.Outcome(false, null, it.toString()) }
            }
            runOnUiThread {
                if (!o.ok) Toast.makeText(app, "Launch failed: ${o.error}", Toast.LENGTH_LONG).show()
                finish()
            }
        }.start()
    }
}
