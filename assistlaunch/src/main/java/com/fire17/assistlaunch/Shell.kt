package com.fire17.assistlaunch

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shizuku state as shown in the status line. */
enum class ShizukuState { NOT_INSTALLED, NOT_RUNNING, PERMISSION_NEEDED, DENIED, READY }

data class ShellResult(val code: Int, val output: String) {
    val ok: Boolean get() = code == 0 && output.lineSequence().none { it.startsWith("Error:") || it.contains("Exception") }
}

/**
 * Thin client over the official Shizuku API: state checks + a lazily bound UserService that runs
 * commands as the shell uid. Blocking calls ([exec]) must run off the main thread.
 */
object Shell {
    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    const val PERMISSION_REQUEST_CODE = 1717

    @Volatile private var service: IShellService? = null
    @Volatile private var latch = CountDownLatch(1)
    private val main = Handler(Looper.getMainLooper())

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                service = IShellService.Stub.asInterface(binder)
            }
            latch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            latch = CountDownLatch(1)
        }
    }

    private fun args(ctx: Context) = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, ShellService::class.java.name))
        .daemon(false)
        .processNameSuffix("shell")
        .debuggable(false)
        .version(BuildConfig.VERSION_CODE)

    fun state(ctx: Context): ShizukuState {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            val installed = runCatching { ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0) }.isSuccess
            return if (installed) ShizukuState.NOT_RUNNING else ShizukuState.NOT_INSTALLED
        }
        if (Shizuku.isPreV11()) return ShizukuState.NOT_RUNNING
        return when {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuState.READY
            Shizuku.shouldShowRequestPermissionRationale() -> ShizukuState.DENIED
            else -> ShizukuState.PERMISSION_NEEDED
        }
    }

    /** Waits (off main thread) up to [timeoutMs] for the Shizuku binder to arrive from the provider. */
    fun awaitBinder(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return true
            Thread.sleep(50)
        }
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    /** Runs argv as shell via Shizuku. Never call on the main thread. */
    fun exec(ctx: Context, vararg argv: String): ShellResult {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Shell.exec on main thread" }
        val st = state(ctx)
        if (st != ShizukuState.READY) return ShellResult(-10, "Shizuku not ready: $st")
        val svc = service ?: bind(ctx) ?: return ShellResult(-11, "Shizuku UserService did not connect")
        return try {
            parse(svc.exec(arrayOf(*argv)))
        } catch (t: Throwable) {
            service = null
            ShellResult(-12, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun bind(ctx: Context): IShellService? {
        val l = CountDownLatch(1).also { latch = it }
        main.post {
            runCatching { Shizuku.bindUserService(args(ctx), connection) }
                .onFailure { l.countDown() }
        }
        l.await(8, TimeUnit.SECONDS)
        return service
    }

    internal fun parse(raw: String?): ShellResult {
        if (raw == null) return ShellResult(-13, "null reply")
        val nl = raw.indexOf('\n')
        val code = (if (nl < 0) raw else raw.substring(0, nl)).trim().toIntOrNull() ?: -14
        val out = if (nl < 0) "" else raw.substring(nl + 1)
        return ShellResult(code, out.trim())
    }
}
