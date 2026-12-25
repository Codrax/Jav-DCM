package jav.dcm.android

import android.content.pm.PackageManager
import jav.dcm.ActionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku

/**
 * Optional Shizuku: commands run as the shell user (uid 2000), or root if Shizuku was started with root.
 * The owner turns it on in the app; Shizuku asks them to allow this app once.
 */
object ShizukuShell {
    const val REQUEST_CODE = 7730

    /** Running, and this app is allowed. */
    fun ready(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun running(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isRoot(): Boolean = ready() && runCatching { Shizuku.getUid() == 0 }.getOrDefault(false)

    /** Why Shizuku can't be used right now, or null. */
    fun problem(enabled: Boolean): String? = when {
        !enabled -> "needs Shizuku (turn it on in this app)"
        !running() -> "Shizuku isn't running (start it in the Shizuku app)"
        !ready() -> "Shizuku hasn't allowed this app yet"
        else -> null
    }

    fun requestPermission() {
        runCatching { if (running() && !ready()) Shizuku.requestPermission(REQUEST_CODE) }
    }

    // Shizuku 13 made newProcess private (it wants a UserService); it still exists and works for short commands.
    private val newProcess by lazy {
        Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
            .apply { isAccessible = true }
    }

    fun process(command: String): Process {
        if (!ready()) throw ActionException("Shizuku isn't ready")
        return newProcess.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
    }
}

class ProcResult(val exit: Int, val stdout: ByteArray, val stderr: String, val timedOut: Boolean) {
    val text get() = stdout.toString(Charsets.UTF_8)
}

/** Waits for [p], feeding [stdin] and collecting output (stdout capped at [maxOut] bytes). */
suspend fun collect(p: Process, timeoutMs: Long, stdin: ByteArray? = null, maxOut: Int = 32 shl 20): ProcResult = withContext(Dispatchers.IO) {
    val out = java.io.ByteArrayOutputStream()
    val err = StringBuilder()
    val tIn = Thread { runCatching { p.outputStream.use { o -> if (stdin != null) o.write(stdin) } } }.apply { start() }
    val tOut = Thread {
        runCatching {
            val buf = ByteArray(64 shl 10)
            p.inputStream.use { i -> while (true) { val n = i.read(buf); if (n < 0) break; if (out.size() < maxOut) out.write(buf, 0, n) } }
        }
    }.apply { start() }
    val tErr = Thread { runCatching { p.errorStream.bufferedReader().use { r -> r.forEachLine { if (err.length < 100_000) err.appendLine(it) } } } }.apply { start() }
    val done = waitFor(p, timeoutMs)
    if (!done) p.destroy()
    tIn.join(1_000); tOut.join(2_000); tErr.join(1_000)
    ProcResult(if (done) p.exitValue() else -1, out.toByteArray(), err.toString(), !done)
}

/**
 * Process.waitFor(timeout) polls exitValue() and expects IllegalThreadStateException while it runs, but
 * Shizuku's remote process throws IllegalArgumentException("process hasn't exited"): poll ourselves.
 */
private fun waitFor(p: Process, timeoutMs: Long): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        try { p.exitValue(); return true } catch (_: RuntimeException) {}
        if (System.currentTimeMillis() >= deadline) return false
        Thread.sleep(20)
    }
}

/** Runs a shell command through Shizuku; fails on a non-zero exit. */
suspend fun shizuku(command: String, timeoutMs: Long = 20_000, stdin: ByteArray? = null): ProcResult {
    val r = withTimeout(timeoutMs + 5_000) { collect(ShizukuShell.process(command), timeoutMs, stdin) }
    if (r.exit != 0) throw ActionException("`${command.take(60)}` failed (${r.exit}): ${r.stderr.trim().ifEmpty { r.text.trim() }.take(300)}")
    return r
}

fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
