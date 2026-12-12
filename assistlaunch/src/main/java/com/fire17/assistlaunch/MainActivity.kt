package com.fire17.assistlaunch

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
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
        findViewById<Button>(R.id.triggerCurrent).setOnClickListener { AssistSwitch.requestHome(this) { r -> report("My real default", r) } }
        defaultLine.setOnClickListener { pickHome() }
        AppLog.listener = { main.post { if (logScroll.visibility == View.VISIBLE) refreshLog() } }
        genieBtn = findViewById(R.id.genie)
        genieBtn.setOnClickListener { showGenie() }
        if (Binding.isBound(this) && LinkService.enabled(this)) Link.start(this)

        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        status.text = "Shizuku: checking…"
        loadList()
    }

    override fun onResume() {
        super.onResume()
        refreshShizuku(askIfNeeded = false)
        LinkService.start(this)
        Link.onChange = { main.post { renderGenieBtn() } }
        renderGenieBtn()
    }

    override fun onPause() {
        Link.onChange = null
        super.onPause()
    }

    // ------------------------------------------------------------ Genie Link (pair screen, from Storage Genie)
    private lateinit var genieBtn: Button

    private fun renderGenieBtn() {
        genieBtn.text = when {
            !Binding.isBound(this) -> "Connect my genie"
            !LinkService.enabled(this) -> "Genie: stopped"
            Link.online -> "Genie ✓"
            else -> "Genie…"
        }
    }

    private fun showGenie() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        LinkService.enable(this)
        Link.start(this)
        renderGenieBtn()
        val b = AlertDialog.Builder(this).setTitle("Connect my genie")
        if (!Binding.isBound(this)) {
            Binding.freshCodeIfStale(this)
            val code = Binding.code(this)
            b.setMessage("Your code: ${code.chunked(3).joinToString(" ")}\n\n" +
                "Tap \"Share with my genie\" and send it in your own chat with your genie. The code works once, for 30 minutes.\n\n" +
                "Your genie will be able to READ this app's state and log (no changes). A notification shows while it is connected; tap Stop there to end it.")
                .setPositiveButton("Share with my genie") { _, _ -> shareLine() }
                .setNegativeButton(android.R.string.cancel, null)
        } else {
            b.setMessage("Connected to ${Binding.genie(this) ?: "your genie"}.\nLink: ${if (Link.online) "online" else "starting…"}" +
                "\n\nYour genie can read this app's state and log (read-only).")
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton("Forget my genie") { _, _ ->
                    AlertDialog.Builder(this).setMessage("Forget your genie? It will no longer be able to connect until you share a new code.")
                        .setPositiveButton("Forget") { _, _ -> Binding.forget(this); AppLog.add(this, "genie link: forgotten by the user"); renderGenieBtn() }
                        .setNegativeButton(android.R.string.cancel, null).show()
                }
        }
        b.show()
    }

    private fun shareLine() {
        val line = Binding.pairingLine(this)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, line), "Share with my genie"))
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
            // Crash safety: if an earlier temporary switch never restored, put the home default back first.
            AssistSwitch.restoreOnStart(this) { r -> report("Restore pending default", r) }
            readDefault()
        } else defaultLine.text = "My real default: (needs Shizuku to read)"
    }

    /** Tap: act as if [a] were the default assistant (temporary role switch -> system assist -> restore). */
    private fun switchTo(a: Assistant) {
        if (Shell.state(this) != ShizukuState.READY) {
            toast("Needs Shizuku. Long-press → Open app works without it.")
            return
        }
        if (a.id == AssistantRepository.CIRCLE_ID) {
            AssistSwitch.requestCircle(this) { r -> report(a.name, r) }
            return
        }
        val role = a.rolePkg
        if (role == null) {
            // v8 (Tami 18:19): never "not available". No assistant role -> best direct launch, no role switch:
            // catalog voice/assistant activity (Shizuku `am start` if needed) -> ASSIST activity -> the app itself.
            launch(a)
            return
        }
        // Newest tap wins: this cancels whatever the previous tap is still doing.
        AssistSwitch.request(this, role, a.name) { r -> report(a.name, r) }
    }

    /** Called on the worker thread with the honest result of one tap. */
    private fun report(what: String, r: AssistSwitch.Result) {
        if (r.message == "replaced by a newer tap") return
        AppLog.add(this, "$what: ${if (r.ok) "OK" else "FAILED"}: ${r.message}")
        main.post {
            if (isFinishing) return@post
            val warn = if (!AssistSwitch.isBusy && AssistSwitch.hasPending(this)) "\n⚠ REAL DEFAULT NOT RESTORED (see Log)" else ""
            if (!r.ok || warn.isNotEmpty()) toast("$what: ✗ ${r.message}$warn")
            readDefault()
        }
    }

    // ------------------------------------------------------------ "My real default" (home default) picker
    private fun pickHome() {
        if (Shell.state(this) != ShizukuState.READY) { toast("Needs Shizuku"); return }
        val cands = items.filter { it.rolePkg != null }.distinctBy { it.rolePkg }
        io.execute {
            val cur = AssistSwitch.homeDefault(this)
            // Also offer the current role holder even if it isn't in the list (e.g. com.fire17.genie).
            val extra = runCatching { AssistantRepository.readDefault(this).first }.getOrNull()
            main.post {
                val pkgs = (cands.map { it.rolePkg!! } + listOfNotNull(cur, extra)).filter { it.isNotEmpty() }.distinct() + ""
                val names = pkgs.map { p -> if (p.isEmpty()) "None" else (cands.firstOrNull { it.rolePkg == p }?.name ?: p) + if (p == cur) "  ✓" else "" }
                AlertDialog.Builder(this).setTitle("My real default assistant")
                    .setItems(names.toTypedArray()) { _, i ->
                        val pkg = pkgs[i]
                        AssistSwitch.setHomeDefault(this, pkg)
                        toast("Real default: ${names[i].removeSuffix("  ✓")}. Taps are temporary and always come back to it.")
                        // Put the real default in place now (same worker, so it can't race a tap).
                        AssistSwitch.restoreOnStart(this) { r -> report("Restore real default", r) }
                        readDefault()
                    }.show()
            }
        }
    }

    private fun refreshLog() {
        logText.text = AppLog.read(this).ifBlank { "(log is empty; long-press to clear)" }
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun readDefault() {
        io.execute {
            // First run: pre-fill the home default from the current role holder.
            val home = runCatching { AssistSwitch.ensureHome(this) }.getOrNull()
            val (pkg, _) = runCatching { AssistantRepository.readDefault(this) }.getOrElse { null to "" }
            main.post {
                items.forEach { it.isDefault = it.id != AssistantRepository.CIRCLE_ID && home != null && home.isNotEmpty() && (it.pkg == home || it.rolePkg == home) }
                val hn = when {
                    home == null -> "(unknown)"
                    home.isEmpty() -> "None"
                    else -> items.firstOrNull { it.isDefault }?.name ?: home
                }
                val now = if (pkg != null && pkg != home && !AssistSwitch.isBusy) "  ·  now: $pkg" else ""
                defaultLine.text = "My real default: $hn  (tap to change)$now"
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun launch(a: Assistant) {
        val ready = Shell.state(this) == ShizukuState.READY
        io.execute {
            val t = System.currentTimeMillis()
            val o = runCatching { Launcher.launch(this, a, ready) }
                .getOrElse { Launcher.Outcome(false, null, it.toString()) }
            AppLog.add(this, "=== ${a.name} (${a.pkg}): direct launch, no role switch: " +
                (if (o.ok) "opened via '${o.route}'" else "FAILED: ${o.error?.replace('\n', ';')}") +
                " in ${System.currentTimeMillis() - t}ms")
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
            val sec = v.findViewById<TextView>(R.id.section)
            val first = position == 0 || items[position - 1].isSystemAssistant != a.isSystemAssistant
            sec.visibility = if (first) View.VISIBLE else View.GONE
            sec.text = if (a.isSystemAssistant) "System assistant" else "Opens the app"
            v.findViewById<ImageView>(R.id.icon).setImageDrawable(a.icon)
            v.findViewById<TextView>(R.id.name).text = a.name
            val shz = if (a.routes.firstOrNull()?.viaShizuku == true) " · Shizuku first" else ""
            v.findViewById<TextView>(R.id.detail).text = when {
                a.id == AssistantRepository.CIRCLE_ID -> "Lens, select on screen · no default switch"
                a.rolePkg != null -> "${a.pkg}\n${a.source}"
                else -> "${a.pkg}\nopens ${a.routes.firstOrNull()?.label ?: "the app"}$shz"
            }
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
