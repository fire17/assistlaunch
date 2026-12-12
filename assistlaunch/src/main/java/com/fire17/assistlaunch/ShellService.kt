package com.fire17.assistlaunch

import androidx.annotation.Keep
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService: this class is instantiated by Shizuku in a separate process that runs as
 * the shell uid. Same pattern as SwitchAI's ShizukuService (GPL-3.0), generalised to any argv.
 */
@Keep
class ShellService : IShellService.Stub() {

    override fun exec(argv: Array<String>): String {
        if (argv.isEmpty()) return "-1\nempty argv"
        return try {
            val p = ProcessBuilder(*argv).redirectErrorStream(true).start()
            val out = StringBuilder()
            val reader = Thread {
                p.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        if (out.length < MAX_OUT) out.append(buf, 0, minOf(n, MAX_OUT - out.length))
                    }
                }
            }.apply { start() }
            val done = p.waitFor(10, TimeUnit.SECONDS)
            if (!done) {
                p.destroyForcibly()
                reader.join(500)
                return "-2\ntimeout after 10s\n$out"
            }
            reader.join(1000)
            "${p.exitValue()}\n$out"
        } catch (t: Throwable) {
            "-1\n${t.javaClass.simpleName}: ${t.message}"
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    private companion object {
        const val MAX_OUT = 210_000 // chars; diag needs ~200 KB of dumpsys (binder limit ~1 MB, UTF-16)
    }
}
