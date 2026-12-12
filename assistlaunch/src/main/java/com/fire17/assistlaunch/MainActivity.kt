package com.fire17.assistlaunch

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var defaultLine: TextView
    private lateinit var list: ListView
    private var items: List<Assistant> = emptyList()
    private var askedPermission = false
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView

    private val binderReceived = Shizuku.OnBinderReceivedListener { main.post { refreshShizuku(askIfNeeded = true) } }
    private val binderDead = Shizuku.OnBinderDeadListener { main.post { refreshShizuku(askIfNeeded = false) } }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == Shell.PERMISSION_REQUEST_CODE) {
            main.post {
                if (result != PackageManager.PERMISSION_GRANTED) toast("Shizuku permission denied")
                refreshShizuku(askIfNeeded = false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        defaultLine = findViewById(R.id.defaultLine)
        list = findViewById(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> switchTo(items[pos]) }
        list.setOnItemLongClickListener { _, _, pos, _ -> showMenu(items[pos]); true }
        status.setOnClickListener { refreshShizuku(askIfNeeded = true) }
        logText = findViewById(R.id.logText)
        logScroll = findViewById(R.id.logScroll)
        findViewById<Button>(R.id.toggleLog).setOnClickListener {
            val show = logScroll.visibility != View.VISIBLE
            logScroll.visibility = if (show) View.VISIBLE else View.GONE
            list.visibility = if (show) View.GONE else View.VISIBLE
            if (show) refreshLog()
        }
        logText.setOnLongClickListener { AppLog.clear(this); true }
        findViewById<Button>(R.id.triggerCurrent).setOnClickListener { runSwitch("Trigger current default") { AssistSwitch.triggerCurrent(this) } }
        AppLog.listener = { main.post { if (logScroll.visibility == View.VISIBLE) refreshLog() } }

        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        status.text = "Shizuku: checking…"
        loadList()
    }

    override fun onResume() {
        super.onResume()
        refreshShizuku(askIfNeeded = false)
    }

    override fun onDestroy() {
        AppLog.listener = null
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        io.shutdown()
        super.onDestroy()
    }

    private fun loadList() {
        io.execute {
            val loaded = runCatching { AssistantRepository.load(this) }
            main.post {
                loaded.onSuccess { items = it; adapter.notifyDataSetChanged() }
                    .onFailure { toast("Could not list assistants: ${it.message}") }
                if (loaded.getOrNull()?.isEmpty() == true) toast("No assistants found")
                refreshShizuku(askIfNeeded = false)
            }
        }
    }

    private fun refreshShizuku(askIfNeeded: Boolean) {
        val st = Shell.state(this)
        status.text = when (st) {
            ShizukuState.NOT_INSTALLED -> "⚠ Shizuku is not installed. Direct launches still work; Shizuku-only ones won't."
            ShizukuState.NOT_RUNNING -> "⚠ Shizuku is not running. Open the Shizuku app and start it, then tap here."
            ShizukuState.PERMISSION_NEEDED -> "Shizuku is running. Tap here to grant permission."
            ShizukuState.DENIED -> "⚠ Shizuku permission denied. Allow Assistant Launcher in the Shizuku app, then tap here."
            ShizukuState.READY -> "✓ Shizuku ready (shell). ${items.size} assistants. Tap = use as the assistant (temporary default switch). Long-press = open app / more."
        }
        if (st == ShizukuState.PERMISSION_NEEDED && (askIfNeeded || !askedPermission)) {
            askedPermission = true
            runCatching { Shizuku.requestPermission(Shell.PERMISSION_REQUEST_CODE) }
                .onFailure { toast("Shizuku permission request failed: ${it.message}") }
        }
        if (st == ShizukuState.READY) {
            // Crash safety: if an earlier switch never restored, put the old default back first.
            if (AssistSwitch.hasPending(this) && !AssistSwitch.isBusy) runSwitch("Restore pending default") {
                AssistSwitch.restoreOnStart(this) ?: AssistSwitch.Result(true, "nothing pending or a switch is running")
            } else readDefault()
        } else defaultLine.text = "Default assistant: (needs Shizuku to read)"
    }

    /** Tap: act as if [a] were the default assistant (temporary role switch -> system assist -> restore). */
    private fun switchTo(a: Assistant) {
        if (Shell.state(this) != ShizukuState.READY) {
            toast("Needs Shizuku. Long-press → Open app works without it.")
            return
        }
        val role = a.rolePkg
        if (role == null) {
            toast("${a.name} can't be a system assistant (no VoiceInteractionService / ASSIST activity). Long-press → Open app.")
            return
        }
        toast("${a.name}: switching default…")
        runSwitch(a.name) { AssistSwitch.switchAndTrigger(this, role, a.name) }
    }

    private fun runSwitch(what: String, block: () -> AssistSwitch.Result) {
        Thread {
            val r = runCatching(block).getOrElse { AssistSwitch.Result(false, it.toString()) }
            AppLog.add(this, "$what: ${if (r.ok) "OK" else "FAILED"}: ${r.message}")
            main.post {
                toast("$what: ${if (r.ok) "✓" else "✗"} ${r.message}" +
                    if (AssistSwitch.hasPending(this)) "\n⚠ OLD DEFAULT NOT RESTORED (see Log)" else "")
                readDefault()
            }
        }.start()
    }

    private fun refreshLog() {
        logText.text = AppLog.read(this).ifBlank { "(log is empty; long-press to clear)" }
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun readDefault() {
        io.execute {
            val (pkg, raw) = runCatching { AssistantRepository.readDefault(this) }
                .getOrElse { null to "error: ${it.message}" }
            main.post {
                items.forEach { it.isDefault = pkg != null && (it.pkg == pkg || it.rolePkg == pkg) }
                val name = items.firstOrNull { it.isDefault }?.name ?: pkg
                defaultLine.text = if (name != null) "Default assistant: $name" else "Default assistant: none ($raw)"
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun launch(a: Assistant) {
        val ready = Shell.state(this) == ShizukuState.READY
        io.execute {
            val o = runCatching { Launcher.launch(this, a, ready) }
                .getOrElse { Launcher.Outcome(false, null, it.toString()) }
            main.post {
                if (!o.ok) showError(a, o.error ?: "unknown error")
            }
        }
    }

    private fun showError(a: Assistant, err: String) {
        Toast.makeText(this, "${a.name}: launch failed", Toast.LENGTH_SHORT).show()
        AlertDialog.Builder(this)
            .setTitle("Couldn't open ${a.name}")
            .setMessage(err)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showMenu(a: Assistant) {
        val opts = arrayOf("Open app", "Add to home screen (opens app)", "Details")
        AlertDialog.Builder(this)
            .setTitle(a.name)
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> launch(a)
                    1 -> pinShortcut(a)
                    2 -> AlertDialog.Builder(this)
                        .setTitle(a.name)
                        .setMessage(
                            "Package: ${a.pkg}\nAssistant-role package: ${a.rolePkg ?: "(none: can't be the system assistant)"}\nFound via: ${a.source}\nDefault: ${if (a.isDefault) "yes" else "no"}\n\n" +
                                "Launch routes, tried in order:\n" +
                                a.routes.joinToString("\n") { "• " + it.label + ": " + (it.amArgs?.joinToString(" ") ?: it.intent?.component?.flattenToShortString() ?: it.intent?.action ?: "") }
                        )
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
            .show()
    }

    private fun pinShortcut(a: Assistant) {
        val sm = getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) {
            toast("This launcher doesn't support pinned shortcuts")
            return
        }
        val icon = a.icon?.let { runCatching { Icon.createWithBitmap(it.toBitmapCompat(192)) }.getOrNull() }
            ?: Icon.createWithResource(this, R.mipmap.ic_launcher)
        val info = ShortcutInfo.Builder(this, "assistant:" + a.id)
            .setShortLabel(a.name)
            .setIcon(icon)
            .setIntent(
                Intent(this, ShortcutLaunchActivity::class.java)
                    .setAction(Intent.ACTION_VIEW)
                    .putExtra(ShortcutLaunchActivity.EXTRA_ID, a.id)
            )
            .build()
        runCatching { sm.requestPinShortcut(info, null) }
            .onFailure { toast("Pin failed: ${it.message}") }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_assistant, parent, false)
            val a = items[position]
            v.findViewById<ImageView>(R.id.icon).setImageDrawable(a.icon)
            v.findViewById<TextView>(R.id.name).text = a.name
            val shz = if (a.routes.firstOrNull()?.viaShizuku == true) " · Shizuku first" else ""
            v.findViewById<TextView>(R.id.detail).text = "${a.pkg}\n${a.source}$shz"
            v.findViewById<View>(R.id.badge).visibility = if (a.isDefault) View.VISIBLE else View.GONE
            return v
        }
    }
}

private fun Drawable.toBitmapCompat(size: Int): Bitmap {
    val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    val old = copyBounds()
    setBounds(0, 0, size, size)
    draw(c)
    bounds = old
    return b
}
