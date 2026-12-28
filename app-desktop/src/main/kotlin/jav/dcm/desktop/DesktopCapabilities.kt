package jav.dcm.desktop

import jav.dcm.ActionException
import jav.dcm.act
import jav.dcm.Capability
import jav.dcm.FilesystemCapability
import jav.dcm.DownloadInfo
import jav.dcm.DownloadListener
import jav.dcm.DownloadsCapability
import jav.dcm.Lengths
import jav.dcm.OwnTimersCapability
import jav.dcm.StopwatchCapability
import jav.dcm.TimerRing
import jav.dcm.b64
import jav.dcm.boolOr
import jav.dcm.intOr
import jav.dcm.longOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import jav.dcm.unb64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

val isWindows = System.getProperty("os.name").lowercase().contains("win")
private val isWayland = !isWindows && System.getenv("WAYLAND_DISPLAY") != null

fun has(cmd: String): Boolean = !isWindows && System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, cmd).canExecute() }

data class ExecResult(val exit: Int, val stdout: String, val stderr: String, val timedOut: Boolean)

/** Runs a process and collects its output (capped at [maxOut] chars each). */
suspend fun exec(cmd: List<String>, timeoutMs: Long = 30_000, cwd: File? = null, stdin: ByteArray? = null, maxOut: Int = 1_000_000): ExecResult =
    withContext(Dispatchers.IO) {
        val p = ProcessBuilder(cmd).apply { if (cwd != null) directory(cwd) }.start()
        if (stdin != null) p.outputStream.use { it.write(stdin) } else p.outputStream.close()
        val out = StringBuilder(); val err = StringBuilder()
        val tOut = Thread { p.inputStream.bufferedReader().use { r -> r.forEachLine { if (out.length < maxOut) out.appendLine(it) } } }.apply { start() }
        val tErr = Thread { p.errorStream.bufferedReader().use { r -> r.forEachLine { if (err.length < maxOut) err.appendLine(it) } } }.apply { start() }
        val done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) p.destroyForcibly()
        tOut.join(1_000); tErr.join(1_000)
        ExecResult(if (done) p.exitValue() else -1, out.toString(), err.toString(), !done)
    }

private suspend fun execOk(vararg cmd: String) {
    val r = exec(cmd.toList(), 15_000)
    if (r.exit != 0) throw ActionException("${cmd.first()} failed (${r.exit}): ${r.stderr.trim().ifEmpty { r.stdout.trim() }.take(300)}")
}

private fun shell(command: String) = if (isWindows) listOf("cmd", "/c", command) else listOf("/bin/sh", "-c", command)

private suspend fun powershell(script: String) = execOk("powershell", "-NoProfile", "-NonInteractive", "-Command", script)

private fun path(p: String): File = File(if (p == "~" || p.startsWith("~/")) System.getProperty("user.home") + p.drop(1) else p)

/** Commands terminal.run refuses even when the owner turned it on: wiping disks or the home folder, fork bombs. */
private val DANGEROUS = Regex("""rm\s+(-\w*\s+)*-\w*[rR]\w*\s+(-\w+\s+)*(/|~|\${'$'}HOME|/\*|~/\*)\s*($|;|&)|\bmkfs|\bdd\b.*\bof=/dev/|:\(\)\s*\{|>\s*/dev/sd|\bformat\s+[a-z]:""")

/**
 * Ends every process of the program called [name] (the executable's name, e.g. "waterfox", "steam"): asks first
 * (SIGTERM), forces what's still running after 3 s. Never this process or the ones that started it (Javy runs in java).
 */
private suspend fun endByName(name: String): kotlinx.serialization.json.JsonObject {
    val want = name.trim().lowercase().removeSuffix(".exe").replace(" ", "")
    if (want.length < 3) throw ActionException("name: the program's name, at least 3 letters")
    val me = ProcessHandle.current()
    val mine = generateSequence(me) { it.parent().orElse(null) }.map { it.pid() }.toSet()
    val user = System.getProperty("user.name")
    fun exe(p: ProcessHandle) = p.info().command().orElse("").substringAfterLast('/').substringAfterLast('\\').lowercase().removeSuffix(".exe")
    val hits = ProcessHandle.allProcesses().toList().filter { p ->
        p.pid() !in mine && p.info().user().orElse("").let { it == user || it.endsWith("\\$user") } &&
            exe(p).let { e -> e.isNotEmpty() && (e == want || (e.startsWith(want)) || e.replace("-", "").replace("_", "") == want) }
    }
    if (hits.isEmpty()) {
        val similar = ProcessHandle.allProcesses().toList().map { exe(it) }.filter { it.isNotEmpty() && (it.contains(want.take(4)) || want.contains(it)) }.distinct().take(5)
        throw ActionException("no running program called \"$name\"" + if (similar.isNotEmpty()) " (running: ${similar.joinToString()})" else "")
    }
    val names = hits.map { exe(it) }.distinct()
    hits.forEach { it.destroy() }
    delay(3_000)
    val forced = hits.filter { it.isAlive }.onEach { it.destroyForcibly() }
    return result("ended" to names.joinToString(), "processes" to hits.size, "forced" to forced.size.takeIf { it > 0 })
}

/** Capabilities of a Linux or Windows PC. They act as the logged-in user. */
private val desktopFiles = FilesystemCapability(File(System.getProperty("user.home")))

/** Unfinished downloads: the user's cache folder (owner: not in ~ itself; /tmp is RAM on many Linux systems). */
private fun downloadParts(): File = if (isWindows) File(System.getProperty("java.io.tmpdir"), "jav-downloads")
    else File(System.getenv("XDG_CACHE_HOME")?.ifBlank { null } ?: (System.getProperty("user.home") + "/.cache"), "jav/downloads")

/**
 * Download progress, one notification per download (owner: "use the KDE progress bar and one notification").
 * KDE: Plasma's job tracker (KdeJobs, the one Dolphin's transfers use): one entry with a real bar, size and speed, which
 * turns into "Finished" (with open buttons, from the destination) by itself. Elsewhere (GNOME,
 * XFCE…): one freedesktop notification replaced in place (notify-send -p / -r), the percentage in its text.
 * Windows: none yet.
 */
private object DesktopDownloadNotes : DownloadListener {
    private val ids = java.util.concurrent.ConcurrentHashMap<String, String>()     // download → notification id
    private val lastAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val kde by lazy { !isWindows && System.getenv("XDG_CURRENT_DESKTOP").orEmpty().contains("KDE", true) }

    private fun run(vararg cmd: String): String? = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); null } else if (p.exitValue() == 0) out else null
    }.getOrNull()

    override fun changed(d: DownloadInfo) {
        if (isWindows) return
        val now = System.currentTimeMillis()
        if (d.state == "downloading" && now - (lastAt[d.id] ?: 0) < 1_000) return
        lastAt[d.id] = now
        if (kde && KdeJobs.show(d)) { if (d.state != "downloading") lastAt.remove(d.id); return }
        notifySend(d)
    }

    private fun notifySend(d: DownloadInfo) {
        if (!has("notify-send")) return
        val r = DownloadsCapability::readable
        val (title, body) = when (d.state) {
            "downloading" -> "Downloading ${d.name}" to ((if (d.size > 0) "${d.percent} % · ${r(d.done)} of ${r(d.size)}" else r(d.done)) +
                (if (d.bytesPerSec > 0) " · ${r(d.bytesPerSec)}/s" else ""))
            "done" -> "Download finished" to "${d.name} is in ${File(d.path).parent}"
            "failed" -> "Download failed" to "${d.name}: ${d.error}"
            else -> "Download cancelled" to d.name
        }
        val cmd = mutableListOf("notify-send", "-p", "-a", "Javy", "-i", if (d.state == "failed") "dialog-error" else "folder-download",
            "-c", if (d.state == "downloading") "transfer" else "transfer.complete")
        ids[d.id]?.let { cmd += listOf("-r", it) }
        if (d.state == "downloading") cmd += listOf("-h", "int:value:${d.percent.coerceAtLeast(0)}", "-u", "low", "-h", "boolean:transient:true")
        cmd += listOf(title, body)
        run(*cmd.toTypedArray())?.lines()?.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.let { ids[d.id] = it }
        if (d.state != "downloading") { ids.remove(d.id); lastAt.remove(d.id) }
    }
}

fun desktopCapabilities(): List<Capability> = listOf(
    object : Capability("info", "Device info", "OS, host, user, CPU, memory, battery") {
        override val actions = mapOf("get" to act { _ ->
            val os = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
            val battery = if (isWindows) null else File("/sys/class/power_supply").listFiles()
                ?.firstOrNull { it.name.startsWith("BAT") }?.let { File(it, "capacity").readText().trim().toIntOrNull() }
            result(
                "os" to "${System.getProperty("os.name")} ${System.getProperty("os.version")}", "arch" to System.getProperty("os.arch"),
                "host" to runCatching { InetAddress.getLocalHost().hostName }.getOrNull(), "user" to System.getProperty("user.name"),
                "cpus" to Runtime.getRuntime().availableProcessors(), "cpuLoad" to os?.cpuLoad,
                "memoryTotal" to os?.totalMemorySize, "memoryFree" to os?.freeMemorySize, "battery" to battery,
                "uptimeSeconds" to if (isWindows) null else File("/proc/uptime").readText().substringBefore(' ').toDouble().toLong(),
                "desktop" to (System.getenv("XDG_CURRENT_DESKTOP") ?: if (isWindows) "windows" else null),
                "elevated" to isElevated,
            )
        })
    },
    object : Capability("notify", "Notifications", "Show a notification on this device") {
        override fun unavailableReason() = if (!isWindows && !has("notify-send")) "notify-send not installed" else null
        override val actions = mapOf("show" to act { a ->
            val title = a.strOrNull("title") ?: "Jav"; val text = a.str("text")
            if (isWindows) {
                val esc = { s: String -> s.replace("'", "''") }
                powershell("Add-Type -AssemblyName System.Windows.Forms; \$n=New-Object System.Windows.Forms.NotifyIcon; " +
                    "\$n.Icon=[System.Drawing.SystemIcons]::Information; \$n.Visible=\$true; " +
                    "\$n.ShowBalloonTip(5000,'${esc(title)}','${esc(text)}',[System.Windows.Forms.ToolTipIcon]::Info); Start-Sleep 6; \$n.Dispose()")
            } else execOk("notify-send", "-a", "Jav", title, text)
            result("shown" to true)
        })
    },
    object : Capability("browser", "Browser", "Open a web page in the default browser") {
        override val actions = mapOf("open" to act { a ->
            val url = a.str("url")
            if (!url.startsWith("http://") && !url.startsWith("https://")) throw ActionException("only http(s) URLs")
            open(url)
            result("opened" to url)
        })
    },
    object : Capability("launch", "Launch", "Start programs and open files with their default app") {
        override val actions = mapOf(
            "app" to act { a ->
                // name: an installed app by its name ("Kate", "Waterfox"), never through a shell (the brain uses this).
                // command: a shell command line, for clients that know exactly what they run.
                val name = a.strOrNull("name")
                if (name != null) return@act launchByName(name)
                val command = a.str("command")
                withContext(Dispatchers.IO) { ProcessBuilder(shell(command)).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start() }
                result("started" to command)
            },
            "open" to act { a ->
                val f = path(a.str("path"))
                if (!f.exists()) throw ActionException("no such file: $f")
                open(f.absolutePath)
                result("opened" to f.absolutePath)
            },
        )
    },
    object : Capability("clipboard", "Clipboard", "Read and set the clipboard (text or an image)") {
        override val actions = mapOf(
            // {text} or {image: base64 PNG, mime} when the clipboard holds a picture (owner: share text or images).
            "get" to act { _ ->
                if (isWayland && has("wl-paste")) {
                    val types = exec(listOf("wl-paste", "--list-types"), 5_000).stdout.lines().map { it.trim() }
                    val img = listOf("image/png", "image/jpeg", "image/webp", "image/gif").firstOrNull { it in types }
                    if (img != null) {
                        val bytes = withContext(Dispatchers.IO) {
                            ProcessBuilder("wl-paste", "--type", img).start().let { p -> p.inputStream.use { it.readBytes() }.also { p.waitFor() } }
                        }
                        return@act result("image" to bytes.b64(), "mime" to img, "size" to bytes.size)
                    }
                    return@act result("text" to exec(listOf("wl-paste", "--no-newline"), 5_000).stdout)
                }
                withContext(Dispatchers.IO) {
                    val cb = Toolkit.getDefaultToolkit().systemClipboard
                    if (cb.isDataFlavorAvailable(DataFlavor.imageFlavor)) {
                        val im = cb.getData(DataFlavor.imageFlavor) as java.awt.Image
                        val bi = BufferedImage(im.getWidth(null), im.getHeight(null), BufferedImage.TYPE_INT_ARGB).also { it.createGraphics().apply { drawImage(im, 0, 0, null); dispose() } }
                        val out = java.io.ByteArrayOutputStream().also { ImageIO.write(bi, "png", it) }.toByteArray()
                        result("image" to out.b64(), "mime" to "image/png", "size" to out.size)
                    } else result("text" to cb.getData(DataFlavor.stringFlavor) as String)
                }
            },
            // {text} or {image: base64, mime?}.
            "set" to act { a ->
                val image = a.strOrNull("image")?.unb64()
                val mime = a.strOrNull("mime") ?: "image/png"
                val bytes = image ?: a.str("text").toByteArray()
                if (isWayland && has("wl-copy")) {
                    // wl-copy stays alive to serve the selection: start it detached.
                    val cmd = if (image != null) listOf("wl-copy", "--type", mime) else listOf("wl-copy")
                    withContext(Dispatchers.IO) { ProcessBuilder(cmd).start().apply { outputStream.use { it.write(bytes) } } }
                } else withContext(Dispatchers.IO) {
                    val cb = Toolkit.getDefaultToolkit().systemClipboard
                    if (image != null) {
                        val bi = ImageIO.read(java.io.ByteArrayInputStream(image)) ?: throw ActionException("not an image")
                        cb.setContents(object : java.awt.datatransfer.Transferable {
                            override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
                            override fun isDataFlavorSupported(f: DataFlavor) = f == DataFlavor.imageFlavor
                            override fun getTransferData(f: DataFlavor): Any = bi
                        }, null)
                    } else cb.setContents(StringSelection(String(bytes)), null)
                }
                result("set" to (if (image != null) "image" else "text"))
            },
        )
    },
    object : Capability("media", "Media & volume", "Play/pause/next/previous and the system volume") {
        override fun unavailableReason() = if (!isWindows && !has("playerctl") && !has("wpctl")) "needs playerctl / wpctl" else null
        override fun actionUnavailable(verb: String) = when (verb) {
            "shuffle", "repeat" -> if (isWindows || !has("playerctl")) "needs playerctl (MPRIS)" else null
            else -> null
        }
        override val actions = mapOf(
            "key" to act { a ->
                val key = a.str("key")
                if (isWindows) {
                    // Windows has no separate play / pause key: both toggle.
                    val vk = mapOf("play_pause" to 179, "play" to 179, "pause" to 179, "next" to 176, "previous" to 177, "stop" to 178)[key]
                        ?: throw ActionException("key: play|pause|play_pause|next|previous|stop")
                    powershell("(New-Object -ComObject WScript.Shell).SendKeys([char]$vk)")
                } else {
                    val cmd = mapOf("play_pause" to "play-pause", "play" to "play", "pause" to "pause", "next" to "next", "previous" to "previous", "stop" to "stop")[key]
                        ?: throw ActionException("key: play|pause|play_pause|next|previous|stop")
                    execOk("playerctl", cmd)
                }
                result("key" to key)
            },
            "volume" to act { a ->
                if (isWindows) {
                    // No volume API without native code: press the volume keys (2 % per press).
                    a.strOrNull("mute")?.let { powershell("(New-Object -ComObject WScript.Shell).SendKeys([char]173)") }
                    val change = a.intOr("change", 0)
                    if (change != 0) powershell("\$s=New-Object -ComObject WScript.Shell; 1..${kotlin.math.abs(change) / 2}|%{\$s.SendKeys([char]${if (change > 0) 175 else 174})}")
                    result("changed" to change)
                } else {
                    val sink = "@DEFAULT_AUDIO_SINK@"
                    a.strOrNull("level")?.toIntOrNull()?.let { execOk("wpctl", "set-volume", sink, "${it.coerceIn(0, 150) / 100.0}") }
                    a.intOr("change", 0).takeIf { it != 0 }?.let { execOk("wpctl", "set-volume", sink, "${kotlin.math.abs(it)}%${if (it > 0) "+" else "-"}") }
                    a.strOrNull("mute")?.let { execOk("wpctl", "set-mute", sink, if (it == "toggle") "toggle" else if (it.toBoolean()) "1" else "0") }
                    val now = exec(listOf("wpctl", "get-volume", sink), 5_000).stdout.trim()   // "Volume: 0.40 [MUTED]"
                    result("level" to now.substringAfter("Volume: ").substringBefore(' ').toDoubleOrNull()?.let { (it * 100).toInt() },
                        "muted" to now.contains("MUTED"))
                }
            },
            // Shuffle / repeat through MPRIS (playerctl); "like" has no MPRIS call, so it isn't offered here.
            "shuffle" to act { a ->
                if (isWindows || !has("playerctl")) throw ActionException("shuffle needs playerctl (MPRIS)")
                val v = when (a.strOrNull("on")?.lowercase()) { "true", "on" -> "On"; "false", "off" -> "Off"; else -> "Toggle" }
                execOk("playerctl", "shuffle", v)
                result("shuffle" to exec(listOf("playerctl", "shuffle"), 5_000).stdout.trim().ifBlank { v })
            },
            "repeat" to act { a ->
                if (isWindows || !has("playerctl")) throw ActionException("repeat needs playerctl (MPRIS)")
                val v = when (a.strOrNull("mode")?.lowercase()) { "off", "none", "false" -> "None"; "one", "track", "song", "this" -> "Track"; else -> "Playlist" }
                execOk("playerctl", "loop", v)
                result("repeat" to exec(listOf("playerctl", "loop"), 5_000).stdout.trim().ifBlank { v })
            },
            // What's playing (MPRIS players on Linux, the system media controls on Windows).
            "info" to act { _ -> mediaInfo() },
        )
    },
    object : Capability("process", "Processes", "Run commands as the user, list and stop processes") {
        override val actions = mapOf(
            "run" to act { a ->
                val r = exec(shell(a.str("command")), a.longOr("timeoutMs", 60_000), a.strOrNull("cwd")?.let(::path),
                    a.strOrNull("stdin")?.toByteArray())
                result("exit" to r.exit, "stdout" to r.stdout, "stderr" to r.stderr, "timedOut" to r.timedOut)
            },
            "list" to act { a ->
                val limit = a.intOr("limit", 100)
                val procs = ProcessHandle.allProcesses().toList()
                    .sortedByDescending { it.info().totalCpuDuration().orElse(java.time.Duration.ZERO) }
                    .take(limit).map { p ->
                        val i = p.info()
                        mapOf("pid" to p.pid(), "command" to i.command().orElse(null), "args" to i.arguments().map { it.joinToString(" ").take(200) }.orElse(null),
                            "user" to i.user().orElse(null), "cpuMs" to i.totalCpuDuration().map { it.toMillis() }.orElse(null))
                    }
                result("processes" to procs)
            },
            "kill" to act { a ->
                val pid = a.longOr("pid", -1)
                val p = ProcessHandle.of(pid).orElseThrow { ActionException("no process $pid") }
                val ok = if (a.boolOr("force", false)) p.destroyForcibly() else p.destroy()
                result("signalled" to ok)
            },
            // name: end a program by its name, every process of it (owner: terminate processes, not just close windows).
            "end" to act { a -> endByName(a.str("name")) },
        )
    },
    // Owner: "one for command line, to run commands (disabled by default)". Unlike process.run (for clients that call the
    // proxy directly), Jav itself may use this one, once the owner turns it on.
    object : Capability("terminal", "Command line", "Jav may run shell commands as you", enabledByDefault = false) {
        override val actions = mapOf("run" to act { a ->
            val cmd = a.str("command")
            if (DANGEROUS.containsMatchIn(cmd)) throw ActionException("refused: that command could wipe or break the system")
            val r = exec(shell(cmd), a.longOr("timeoutMs", 60_000), a.strOrNull("cwd")?.let(::path) ?: File(System.getProperty("user.home")), maxOut = 20_000)
            result("exit" to r.exit, "output" to r.stdout.trim().takeLast(4_000), "errors" to r.stderr.trim().takeLast(1_500).ifEmpty { null },
                "timedOut" to r.timedOut.takeIf { it })
        })
    },
    desktopFiles,
    DownloadsCapability(desktopFiles::resolveInHome, listener = DesktopDownloadNotes, partDir = downloadParts()),
    // Timers and a stopwatch of Jav's own (owner: "start timer/stopwatch too"; a PC has no clock app to hand them to).
    OwnTimersCapability(DesktopTimerRing),
    StopwatchCapability(),
    usageCapability(),
    object : Capability("screenshot", "Screenshot", "Capture the screen") {
        override fun unavailableReason() = when {
            isWayland && !has("spectacle") && !has("grim") && !has("gnome-screenshot") -> "Wayland: needs spectacle, grim or gnome-screenshot"
            !isWayland && GraphicsEnvironment.isHeadless() -> "no display"
            else -> null
        }
        private suspend fun capture(): BufferedImage = if (isWayland) {
                val tmp = Files.createTempFile("jav-shot", ".png").toFile()
                try {
                    when {
                        has("spectacle") -> execOk("spectacle", "-b", "-n", "-f", "-o", tmp.absolutePath)
                        has("grim") -> execOk("grim", tmp.absolutePath)
                        else -> execOk("gnome-screenshot", "-f", tmp.absolutePath)
                    }
                    ImageIO.read(tmp) ?: throw ActionException("screenshot tool wrote no image")
                } finally { tmp.delete() }
            } else withContext(Dispatchers.IO) {
                val bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
                    .map { it.defaultConfiguration.bounds }.reduce { acc, r -> acc.union(r) }
                Robot().createScreenCapture(Rectangle(bounds))
            }
        override val actions = mapOf(
            "take" to act { a ->
                val png = encodePng(jav.dcm.OwnWindows.without { capture() }, a.intOr("maxWidth", 1920))
                result("format" to "png", "width" to png.second, "height" to png.third, "base64" to png.first.b64())
            },
            // Saves to ~/Pictures/Screenshots and returns the path (what the brain uses: no image bytes for the model).
            "save" to act { _ ->
                val img = jav.dcm.OwnWindows.without { capture() }
                val dir = File(System.getProperty("user.home"), "Pictures/Screenshots").apply { mkdirs() }
                val f = File(dir, "Screenshot_" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".png")
                withContext(Dispatchers.IO) { ImageIO.write(img, "png", f) }
                result("path" to f.absolutePath, "width" to img.width, "height" to img.height)
            },
        )
    },
    object : Capability("input", "Keyboard input", "Type text and press key combinations into the focused window") {
        override fun unavailableReason() = when {
            isWindows -> null
            File("/dev/uinput").canWrite() && has("python3") -> null
            has("ydotool") || (isWayland && has("wtype")) || (!isWayland && has("xdotool")) -> null
            else -> "needs write access to /dev/uinput (input group, or run elevated) + python3, or ydotool / wtype / xdotool"
        }
        override val actions = mapOf(
            "text" to act { a -> typeInput(text = a.str("text"), keys = null, delayMs = a.intOr("delayMs", 12)) },
            "key" to act { a -> typeInput(text = null, keys = a.str("key"), delayMs = 12) },
        )
    },
    object : Capability("window", "Windows", "List windows; focus, close, minimize, maximize, move/resize; move to a virtual desktop (KDE only)") {
        override fun unavailableReason() = when {
            isWindows -> null
            System.getenv("XDG_CURRENT_DESKTOP")?.contains("KDE", true) != true -> "only KDE Plasma and Windows for now"
            !has("qdbus6") && !has("qdbus") -> "needs qdbus6"
            else -> null
        }
        override val actions = mapOf(
            "list" to act { a -> if (isWindows) winWindow("list", a) else
                kwin("result = {desktops: workspace.desktops.length, current: workspace.desktops.indexOf(workspace.currentDesktop) + 1, windows: workspace.windowList().filter(w => w.normalWindow).map(info)};", a) },
            "focus" to act { a -> if (isWindows) winWindow("focus", a) else
                kwin("var w = pick(); if (w.minimized) w.minimized = false; workspace.currentDesktop = w.desktops[0] || workspace.currentDesktop; workspace.activeWindow = w; result = info(w);", a) },
            // Owner: move windows to other desktops. match: the app or title ("this" / empty = the active window);
            // to (or desktop): a number (1 = first), a desktop's name, next or previous; follow: go there too.
            "desktop" to act { a ->
                if (isWindows) throw ActionException("moving windows between virtual desktops isn't supported on Windows: there's no public API for other apps' windows")
                val to = (a.strOrNull("to") ?: a.strOrNull("desktop"))?.trim()
                if (to.isNullOrEmpty()) throw ActionException("to: a desktop number (1 = first), its name, next or previous")
                kwin("var all = workspace.windowList().filter(function (w) { return w.normalWindow; }); " +
                    "var m = String(A.match || '').trim().toLowerCase(), w; " +
                    "if (!m || m == 'this' || m == 'this window' || m == 'current' || m == 'active' || m == 'it') { w = workspace.activeWindow; if (!w || !w.normalWindow) throw 'no active window'; } else w = pick(); " +
                    "var ds = workspace.desktops, here = ds.indexOf(w.desktops.length ? w.desktops[0] : workspace.currentDesktop), t = String(A.to !== undefined ? A.to : A.desktop).trim().toLowerCase(), n = -1; " +
                    "if (t == 'next' || t == 'right') n = (here + 1) % ds.length; else if (t == 'previous' || t == 'prev' || t == 'left' || t == 'back') n = (here - 1 + ds.length) % ds.length; " +
                    "else if (/^[0-9]+$/.test(t)) n = parseInt(t) - 1; " +
                    "else { for (var k = 0; k < ds.length; k++) if (String(ds[k].name).toLowerCase() == t || String(ds[k].name).toLowerCase().indexOf(t) >= 0) { n = k; break; } } " +
                    "if (n < 0 || n >= ds.length) throw 'no desktop \"' + t + '\" (there are ' + ds.length + ')'; " +
                    "w.desktops = [ds[n]]; if (A.follow) { workspace.currentDesktop = ds[n]; workspace.activeWindow = w; } " +
                    "result = {window: String(w.caption), app: String(w.resourceClass), desktop: n + 1, name: String(ds[n].name)};", a)
            },
            // Every window of the matching app, like clicking X (the app may still ask to save).
            "close" to act { a -> if (isWindows) winWindow("close", a) else
                kwin("var m = String(A.match || '').toLowerCase(); if (!m) throw 'give \"match\" (app or title text)'; " +
                    "var hit = workspace.windowList().filter(function (w) { return w.normalWindow && (hits(w)); }); " +
                    "if (!hit.length) throw 'no window matches \"' + A.match + '\"'; var names = hit.map(function (w) { return String(w.caption); }); " +
                    "hit.forEach(function (w) { w.closeWindow(); }); result = {closed: names.length, windows: names};", a) },
            "minimize" to act { a -> if (isWindows) winWindow("minimize", a) else kwin("var w = pick(); w.minimized = A.on !== false; result = info(w);", a) },
            "maximize" to act { a -> if (isWindows) winWindow("maximize", a) else kwin("var w = pick(); w.setMaximize(A.on !== false, A.on !== false); result = info(w);", a) },
            "geometry" to act { a -> if (isWindows) winWindow("geometry", a) else
                kwin("var w = pick(); var g = w.frameGeometry; w.frameGeometry = {x: A.x !== undefined ? A.x : g.x, y: A.y !== undefined ? A.y : g.y, " +
                    "width: A.width !== undefined ? A.width : g.width, height: A.height !== undefined ? A.height : g.height}; result = info(w);", a)
            },
        )
    },
    // Owner: "switch desktops". KDE through a KWin script (same runner as windows); Windows has no public API for it.
    object : Capability("desktops", "Virtual desktops", "List the virtual desktops and switch to one (KDE only)") {
        override fun unavailableReason() = when {
            isWindows -> "switching virtual desktops isn't supported on Windows yet"
            System.getenv("XDG_CURRENT_DESKTOP")?.contains("KDE", true) != true -> "only KDE Plasma for now"
            !has("qdbus6") && !has("qdbus") -> "needs qdbus6"
            else -> null
        }
        private val list = "function all() { return workspace.desktops.map(function (d, i) { return {number: i + 1, name: String(d.name)}; }); } "
        override val actions = mapOf(
            "list" to act { a -> kwin(list + "result = {current: workspace.desktops.indexOf(workspace.currentDesktop) + 1, desktops: all()};", a) },
            // to: a number (1-based), a desktop's name, "next" or "previous" (wraps around).
            "switch" to act { a ->
                if (a.strOrNull("to").isNullOrBlank()) throw ActionException("to: a desktop number, its name, next or previous")
                kwin(list + "var ds = workspace.desktops, i = ds.indexOf(workspace.currentDesktop), t = String(A.to).trim().toLowerCase(), n = -1; " +
                    "if (t == 'next' || t == 'right') n = (i + 1) % ds.length; else if (t == 'previous' || t == 'prev' || t == 'left' || t == 'back') n = (i - 1 + ds.length) % ds.length; " +
                    "else if (/^[0-9]+$/.test(t)) n = parseInt(t) - 1; " +
                    "else { for (var k = 0; k < ds.length; k++) if (String(ds[k].name).toLowerCase() == t || String(ds[k].name).toLowerCase().indexOf(t) >= 0) { n = k; break; } } " +
                    "if (n < 0 || n >= ds.length) throw 'no desktop \"' + A.to + '\" (there are ' + ds.length + ')'; " +
                    "workspace.currentDesktop = ds[n]; result = {current: n + 1, name: String(ds[n].name), desktops: ds.length};", a)
            },
        )
    },
    object : Capability("lock", "Lock screen", "Lock the session") {
        override val actions = mapOf("screen" to act { _ ->
            if (isWindows) execOk("rundll32.exe", "user32.dll,LockWorkStation") else execOk("loginctl", "lock-session")
            result("locked" to true)
        })
    },
    // Sleep (owner: "not only shutdown/reboot"): on by default, it's undone by a key press. It starts 1.5 s after the
    // answer, so the reply still reaches the proxy before the network goes down.
    object : Capability("sleep", "Sleep", "Put the device to sleep (suspend)") {
        override fun unavailableReason() = if (!isWindows && !has("systemctl")) "needs systemctl (systemd)" else null
        override val actions = mapOf("now" to act { _ ->
            val cmd = if (isWindows) listOf("powershell", "-NoProfile", "-NonInteractive", "-Command",
                "Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.Application]::SetSuspendState('Suspend', \$false, \$false)")
                else listOf("systemctl", "suspend")
            Thread { Thread.sleep(1_500); runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start().waitFor() } }.apply { isDaemon = true }.start()
            result("sleeping" to true)
        })
    },
    object : Capability("poweroff", "Power off", "Shut the device down", enabledByDefault = false) {
        override val actions = mapOf("now" to act { _ ->
            if (isWindows) execOk("shutdown", "/s", "/t", "0") else execOk("systemctl", "poweroff")
            result("poweringOff" to true)
        })
    },
    object : Capability("reboot", "Reboot", "Restart the device", enabledByDefault = false) {
        override val actions = mapOf("now" to act { _ ->
            if (isWindows) execOk("shutdown", "/r", "/t", "0") else execOk("systemctl", "reboot")
            result("rebooting" to true)
        })
    },
    // ---- administrative: only when the DCM runs elevated (sudo / root / "Run as administrator")
    object : Capability("services", "System services", "List, start, stop, restart, enable and disable services (systemd / Windows services)",
        enabledByDefault = false, requiresElevation = true) {
        override val actions = mapOf(
            "list" to act { _ ->
                val r = if (isWindows) exec(listOf("powershell", "-NoProfile", "-Command", "Get-Service | ForEach-Object { \"\$(\$_.Name)`t\$(\$_.Status)`t\$(\$_.DisplayName)\" }"), 30_000)
                        else exec(listOf("systemctl", "list-units", "--type=service", "--all", "--no-legend", "--plain", "--no-pager"), 30_000)
                if (r.exit != 0) throw ActionException("listing services failed: ${r.stderr.trim().take(300)}")
                val rows = r.stdout.lines().filter { it.isNotBlank() }.map { l ->
                    if (isWindows) l.split('\t').let { mapOf("name" to it[0], "state" to it.getOrNull(1), "description" to it.getOrNull(2)) }
                    else l.trim().split(Regex("\\s+"), limit = 5).let { mapOf("name" to it[0], "state" to it.getOrNull(3), "description" to it.getOrNull(4)) }
                }
                result("services" to rows)
            },
            "status" to act { a ->
                val name = serviceName(a.str("name"))
                val r = if (isWindows) exec(listOf("sc", "query", name), 15_000) else exec(listOf("systemctl", "status", "--no-pager", "-n", "20", name), 15_000)
                result("name" to name, "exit" to r.exit, "output" to r.stdout.ifBlank { r.stderr })
            },
            "control" to act { a ->
                val name = serviceName(a.str("name"))
                val op = a.str("op")
                if (op !in setOf("start", "stop", "restart", "enable", "disable")) throw ActionException("op: start|stop|restart|enable|disable")
                if (isWindows) when (op) {
                    "start", "stop" -> execOk("sc", op, name)
                    "restart" -> powershell("Restart-Service -Name '$name' -Force")
                    "enable" -> execOk("sc", "config", name, "start=", "auto")
                    "disable" -> execOk("sc", "config", name, "start=", "disabled")
                } else execOk("systemctl", op, name)
                result("name" to name, "op" to op, "done" to true)
            },
        )
    },
    object : Capability("packages", "Software packages", "Install, remove and upgrade system packages (pacman / apt / dnf / zypper / winget)",
        enabledByDefault = false, requiresElevation = true) {
        override fun unavailableReason() = if (packageManager() == null) "no supported package manager" else null
        override val actions = mapOf(
            "install" to act { a -> pkgRun("install", packageNames(a)) },
            "remove" to act { a -> pkgRun("remove", packageNames(a)) },
            "upgrade" to act { _ -> pkgRun("upgrade", emptyList()) },
        )
    },
)

private suspend fun open(target: String) {
    when {
        isWindows -> execOk("cmd", "/c", "start", "", target)
        has("xdg-open") -> withContext(Dispatchers.IO) { ProcessBuilder("xdg-open", target).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectErrorStream(true).start() }
        Desktop.isDesktopSupported() -> withContext(Dispatchers.IO) {
            if (target.contains("://")) Desktop.getDesktop().browse(URI(target)) else Desktop.getDesktop().open(File(target))
        }
        else -> throw ActionException("no way to open things here")
    }
}

/** PNG, scaled down to [maxWidth]. Returns (bytes, width, height). */
fun encodePng(src: BufferedImage, maxWidth: Int): Triple<ByteArray, Int, Int> {
    val img = if (maxWidth in 1 until src.width) {
        val h = src.height * maxWidth / src.width
        BufferedImage(maxWidth, h, BufferedImage.TYPE_INT_RGB).also {
            val g = it.createGraphics()
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(src, 0, 0, maxWidth, h, null); g.dispose()
        }
    } else src
    val out = ByteArrayOutputStream()
    ImageIO.write(img, "png", out)
    return Triple(out.toByteArray(), img.width, img.height)
}

// ---- elevation

/** True if this process runs as root (Linux/macOS) or with administrator rights (Windows). */
val isElevated: Boolean by lazy {
    if (isWindows) runCatching {
        ProcessBuilder("net", "session").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0
    }.getOrDefault(false)
    else runCatching {
        File("/proc/self/status").readLines().first { it.startsWith("Uid:") }.split(Regex("\\s+"))[2] == "0"   // effective uid
    }.getOrElse { System.getProperty("user.name") == "root" }
}

private fun serviceName(n: String): String {
    if (!Regex("[A-Za-z0-9@._:-]+").matches(n)) throw ActionException("bad service name")
    return n
}

private fun packageNames(a: kotlinx.serialization.json.JsonObject): List<String> {
    val names = (a["packages"] as? kotlinx.serialization.json.JsonArray)?.map { it.toString().trim('"') } ?: listOf(a.str("package"))
    names.forEach { if (!Regex("[A-Za-z0-9@._+:-]+").matches(it)) throw ActionException("bad package name: $it") }
    return names
}

private fun packageManager(): String? = when {
    isWindows -> "winget"   // assumed present on Windows 10/11
    has("pacman") -> "pacman"
    has("apt-get") -> "apt-get"
    has("dnf") -> "dnf"
    has("zypper") -> "zypper"
    else -> null
}

private suspend fun pkgRun(op: String, names: List<String>): kotlinx.serialization.json.JsonObject {
    val pm = packageManager() ?: throw ActionException("no supported package manager")
    val cmd: List<String> = when (pm) {
        "pacman" -> when (op) { "install" -> listOf("pacman", "-S", "--noconfirm", "--needed"); "remove" -> listOf("pacman", "-R", "--noconfirm"); else -> listOf("pacman", "-Syu", "--noconfirm") }
        "apt-get" -> when (op) { "install" -> listOf("apt-get", "install", "-y"); "remove" -> listOf("apt-get", "remove", "-y"); else -> listOf("sh", "-c", "apt-get update && apt-get upgrade -y") }
        "dnf" -> when (op) { "install" -> listOf("dnf", "install", "-y"); "remove" -> listOf("dnf", "remove", "-y"); else -> listOf("dnf", "upgrade", "-y") }
        "zypper" -> when (op) { "install" -> listOf("zypper", "-n", "install"); "remove" -> listOf("zypper", "-n", "remove"); else -> listOf("zypper", "-n", "update") }
        else -> when (op) {
            "install" -> listOf("winget", "install", "--silent", "--accept-package-agreements", "--accept-source-agreements", "--id")
            "remove" -> listOf("winget", "uninstall", "--silent", "--id")
            else -> listOf("winget", "upgrade", "--all", "--silent", "--accept-package-agreements", "--accept-source-agreements")
        }
    }
    val env = if (pm == "apt-get") mapOf("DEBIAN_FRONTEND" to "noninteractive") else emptyMap()
    val outputs = if (pm == "winget" && names.size > 1) names.map { exec(cmd + it, 600_000) } else listOf(execEnv(cmd + names, env))
    val failed = outputs.firstOrNull { it.exit != 0 }
    return result("manager" to pm, "op" to op, "packages" to names, "ok" to (failed == null),
        "output" to outputs.joinToString("\n") { (it.stdout + it.stderr).takeLast(4000) })
}

private suspend fun execEnv(cmd: List<String>, env: Map<String, String>): ExecResult =
    if (env.isEmpty()) exec(cmd, 600_000) else exec(listOf("env") + env.map { "${it.key}=${it.value}" } + cmd, 600_000)

// ---- keyboard input

private val uinputScript: File by lazy {
    Files.createTempFile("jav-dcm-keyboard", ".py").toFile().apply {
        deleteOnExit()
        writeBytes(object {}.javaClass.getResourceAsStream("/jav/dcm/desktop/uinput_keyboard.py")!!.readBytes())
    }
}

/** "ctrl+s" → SendKeys "^s" (Windows). */
private fun sendKeysCombo(combo: String): String {
    val parts = combo.lowercase().split('+').map { it.trim() }
    val mods = parts.dropLast(1).joinToString("") { when (it) { "ctrl" -> "^"; "shift" -> "+"; "alt" -> "%"; else -> throw ActionException("modifier: ctrl/shift/alt") } }
    val k = parts.last()
    val key = when { k.length == 1 -> k; k.matches(Regex("f\\d+")) -> "{${k.uppercase()}}"; else -> "{${k.uppercase()}}" }
    return mods + key
}

private suspend fun typeInput(text: String?, keys: String?, delayMs: Int): kotlinx.serialization.json.JsonObject {
    when {
        isWindows -> {
            val esc = { s: String -> s.replace(Regex("[+^%~(){}\\[\\]]")) { "{${it.value}}" }.replace("'", "''").replace("\n", "{ENTER}") }
            val arg = if (text != null) esc(text) else sendKeysCombo(keys!!)
            powershell("Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SendKeys]::SendWait('$arg')")
        }
        File("/dev/uinput").canWrite() && has("python3") -> {
            val req = kotlinx.serialization.json.buildJsonObject {
                if (text != null) put("text", kotlinx.serialization.json.JsonPrimitive(text))
                if (keys != null) put("keys", kotlinx.serialization.json.JsonPrimitive(keys))
                put("delay", kotlinx.serialization.json.JsonPrimitive(delayMs / 1000.0))
            }
            val r = exec(listOf("python3", "-I", uinputScript.absolutePath), 120_000, stdin = req.toString().toByteArray())
            if (r.exit != 0) throw ActionException(r.stderr.trim().lines().lastOrNull() ?: "typing failed")
        }
        has("ydotool") -> if (text != null) execOk("ydotool", "type", text) else execOk("ydotool", "key", keys!!)
        isWayland && has("wtype") -> if (text != null) execOk("wtype", text) else throw ActionException("key combos need ydotool or /dev/uinput")
        has("xdotool") -> if (text != null) execOk("xdotool", "type", "--delay", "$delayMs", text) else execOk("xdotool", "key", keys!!)
        else -> throw ActionException("no way to send input here")
    }
    return result("typed" to (text?.length ?: 0), "keys" to keys)
}

// ---- KDE windows (KWin scripting over D-Bus; the script prints its result to the journal with a marker)

private val KWIN_PRELUDE = """
function info(w) { return {id: String(w.internalId), app: String(w.resourceClass), title: String(w.caption),
  desktops: w.desktops.map(function (d) { return workspace.desktops.indexOf(d) + 1; }), active: w === workspace.activeWindow,
  minimized: w.minimized, x: w.frameGeometry.x, y: w.frameGeometry.y, width: w.frameGeometry.width, height: w.frameGeometry.height}; }
// Forgiving window names (owner: case, spaces, symbols, accents, "&" / "and" don't matter): A.mk is the match run through
// jav.dcm.SearchText.key on the Kotlin side; jk() does the same to a window's class and title.
function jk(s) { s = String(s); try { s = s.normalize('NFD').replace(/[\u0300-\u036f]/g, ''); } catch (e) {}
  return s.toLowerCase().split(/[^a-z0-9\u00c0-\u024f\u0370-\uffff]+/).filter(function (w) { return w && w != 'and'; }).join(''); }
function hits(w) { var k = String(A.mk || ''); return k.length > 0 && (jk(w.resourceClass).indexOf(k) >= 0 || jk(w.caption).indexOf(k) >= 0); }
function pick() {
  var all = workspace.windowList().filter(function (w) { return w.normalWindow; });
  if (A.id) { var byId = all.filter(function (w) { return String(w.internalId) === A.id; }); if (byId.length) return byId[0]; throw 'no window ' + A.id; }
  var m = String(A.match || '').toLowerCase(); if (!m) throw 'give "match" (app or title text) or "id"';
  var hit = all.filter(function (w) { return hits(w); });
  if (!hit.length) throw 'no window matches "' + A.match + '"';
  return hit[0];
}
"""

private suspend fun kwin(body: String, args0: JsonObject): JsonObject {
    val args = (args0["match"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        ?.let { JsonObject(args0 + ("mk" to kotlinx.serialization.json.JsonPrimitive(jav.dcm.SearchText.key(it)))) } ?: args0
    val marker = "JAVDCM" + java.util.UUID.randomUUID().toString().replace("-", "")
    val js = "var A = $args; var result = null;\n$KWIN_PRELUDE\ntry { $body print('$marker' + JSON.stringify({ok: true, data: result})); }\n" +
        "catch (e) { print('$marker' + JSON.stringify({ok: false, error: String(e)})); }\n"
    val file = Files.createTempFile("jav-kwin", ".js").toFile()
    val qdbus = if (has("qdbus6")) "qdbus6" else "qdbus"
    val since = java.time.LocalDateTime.now().minusSeconds(2).toString().replace('T', ' ').take(19)
    try {
        file.writeText(js)
        val load = exec(listOf(qdbus, "org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.loadScript", file.absolutePath, marker), 10_000)
        val id = load.stdout.trim().toIntOrNull() ?: throw ActionException("KWin refused the script: ${load.stderr.trim()}")
        exec(listOf(qdbus, "org.kde.KWin", "/Scripting/Script$id", "org.kde.kwin.Script.run"), 10_000)
        var line: String? = null
        for (i in 0 until 20) {
            delay(100)
            line = exec(listOf("journalctl", "--user", "--since", since, "-o", "cat", "--no-pager", "-g", marker), 10_000)
                .stdout.lines().lastOrNull { it.contains(marker) }
            if (line != null) break
        }
        exec(listOf(qdbus, "org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.unloadScript", marker), 10_000)
        line ?: throw ActionException("KWin ran the script but its result wasn't found in the journal")
        val res = jav.link.LinkJson.parseToJsonElement(line.substringAfter(marker)) as JsonObject
        if (res["ok"].toString() != "true") throw ActionException(res["error"]?.toString()?.trim('"') ?: "KWin script failed")
        return when (val d = res["data"]) { is JsonObject -> d; else -> result("result" to d) }
    } finally { file.delete() }
}

// ---- Windows windows (Win32 through a bundled PowerShell script)

private val windowsWindowScript: File by lazy {
    Files.createTempFile("jav-dcm-window", ".ps1").toFile().apply {
        deleteOnExit()
        writeBytes(object {}.javaClass.getResourceAsStream("/jav/dcm/desktop/windows_window.ps1")!!.readBytes())
    }
}

private suspend fun winWindow(op: String, args: JsonObject): JsonObject {
    val req = kotlinx.serialization.json.buildJsonObject {
        put("op", kotlinx.serialization.json.JsonPrimitive(op)); put("args", args)
    }
    val r = exec(listOf("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", windowsWindowScript.absolutePath),
        30_000, stdin = req.toString().toByteArray())
    val line = r.stdout.lines().lastOrNull { it.trim().startsWith("{") }
        ?: throw ActionException("window script failed (${r.exit}): ${r.stderr.trim().take(300)}")
    val res = jav.link.LinkJson.parseToJsonElement(line) as JsonObject
    if (res["ok"].toString() != "true") throw ActionException(res["error"]?.toString()?.trim('"') ?: "window script failed")
    return res["data"] as? JsonObject ?: result()
}

// ---- media.info ------------------------------------------------------------------------------------

private suspend fun mediaInfo(): JsonObject {
    val players = if (isWindows) windowsMedia() else linuxMedia()
    return result("players" to players, "playing" to players.firstOrNull { it["state"] == "playing" })
}

/** playerctl lists every MPRIS player (browsers, Spotify, mpv…). */
private suspend fun linuxMedia(): List<Map<String, Any?>> {
    if (!has("playerctl")) throw ActionException("needs playerctl")
    val sep = "\u001f"
    val fmt = listOf("playerName", "status", "artist", "title", "album", "position", "mpris:length").joinToString(sep) { "{{$it}}" }
    val r = exec(listOf("playerctl", "-a", "metadata", "--format", fmt), 5_000)
    if (r.exit != 0 && r.stdout.isBlank()) return emptyList()   // "No players found"
    return r.stdout.lines().filter { it.contains(sep) }.map { line ->
        val f = line.split(sep)
        fun g(i: Int) = f.getOrNull(i)?.trim()?.ifEmpty { null }
        mapOf(
            "app" to g(0), "state" to g(1)?.lowercase(), "artist" to g(2), "title" to g(3), "album" to g(4),
            "positionMs" to g(5)?.toLongOrNull()?.div(1000), "durationMs" to g(6)?.toLongOrNull()?.div(1000),
        )
    }
}

/** Windows.Media.Control (the media overlay's sessions) through WinRT from Windows PowerShell 5.1. Untested on Windows. */
private suspend fun windowsMedia(): List<Map<String, Any?>> {
    val script = """
Add-Type -AssemblyName System.Runtime.WindowsRuntime
${'$'}asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | ? { ${'$'}_.Name -eq 'AsTask' -and ${'$'}_.GetParameters().Count -eq 1 -and ${'$'}_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Await(${'$'}op, [Type]${'$'}t) { ${'$'}task = ${'$'}asTask.MakeGenericMethod(${'$'}t).Invoke(${'$'}null, @(${'$'}op)); ${'$'}task.Wait(-1) | Out-Null; ${'$'}task.Result }
[Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager,Windows.Media.Control,ContentType=WindowsRuntime] | Out-Null
${'$'}mgr = Await ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])
${'$'}out = @()
foreach (${'$'}s in ${'$'}mgr.GetSessions()) {
  ${'$'}p = Await (${'$'}s.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])
  ${'$'}i = ${'$'}s.GetPlaybackInfo(); ${'$'}t = ${'$'}s.GetTimelineProperties()
  ${'$'}out += [pscustomobject]@{ app = ${'$'}s.SourceAppUserModelId; state = ${'$'}i.PlaybackStatus.ToString().ToLower(); title = ${'$'}p.Title; artist = ${'$'}p.Artist; album = ${'$'}p.AlbumTitle;
    positionMs = [long]${'$'}t.Position.TotalMilliseconds; durationMs = [long]${'$'}t.EndTime.TotalMilliseconds }
}
ConvertTo-Json -InputObject @(${'$'}out) -Compress
""".trimIndent()
    val r = exec(listOf("powershell", "-NoProfile", "-NonInteractive", "-Command", script), 15_000)
    if (r.exit != 0) throw ActionException("media info: ${r.stderr.trim().take(300)}")
    val arr = kotlinx.serialization.json.Json.parseToJsonElement(r.stdout.trim().ifEmpty { "[]" }) as? kotlinx.serialization.json.JsonArray ?: return emptyList()
    return arr.map { e ->
        (e as JsonObject).mapValues { (_, v) -> (v as? kotlinx.serialization.json.JsonPrimitive)?.let { if (it.isString) it.content else it.content.toLongOrNull() } }
    }
}

// ---- launch.app {name} ------------------------------------------------------------------------------

private class DesktopEntry(val id: String, val name: String, val file: File)

/** Installed apps (Linux .desktop entries that show in menus), system and user, flatpak included. */
private fun desktopEntries(): List<DesktopEntry> {
    val home = System.getProperty("user.home")
    val dirs = listOf("$home/.local/share/applications", "$home/.local/share/flatpak/exports/share/applications",
        "/var/lib/flatpak/exports/share/applications", "/usr/local/share/applications", "/usr/share/applications")
    return dirs.map(::File).filter { it.isDirectory }.flatMap { d ->
        d.walkTopDown().filter { it.isFile && it.name.endsWith(".desktop") }.mapNotNull { f ->
            val lines = runCatching { f.readLines() }.getOrNull() ?: return@mapNotNull null
            val main = lines.dropWhile { it.trim() != "[Desktop Entry]" }.drop(1).takeWhile { !it.startsWith("[") }
            fun v(k: String) = main.firstOrNull { it.startsWith("$k=") }?.substringAfter('=')?.trim()
            if (v("Type") != "Application" || v("NoDisplay") == "true" || v("Hidden") == "true" || v("Exec") == null) return@mapNotNull null
            DesktopEntry(f.relativeTo(d).path.replace('/', '-').removeSuffix(".desktop"), v("Name") ?: return@mapNotNull null, f)
        }.toList()
    }.distinctBy { it.id }
}

private suspend fun launchByName(name: String): JsonObject {
    val want = name.trim().lowercase()
    if (want.isEmpty()) throw ActionException("no app name")
    if (isWindows) {
        // Only a plain program name: Start-Process resolves it (App Paths, PATH). No shell syntax gets through.
        if (!Regex("[A-Za-z0-9 ._+-]{1,60}").matches(name)) throw ActionException("not an app name: $name")
        powershell("Start-Process '${name.replace("'", "''")}'")
        return result("started" to name)
    }
    val entries = withContext(Dispatchers.IO) { desktopEntries() }
    // Forgiving names (owner: case, spaces, symbols, accents, "&" / "and" don't matter): "libre office writer" = LibreOffice Writer.
    val k = jav.dcm.SearchText.key(name)
    fun key(l: String) = jav.dcm.SearchText.key(l)
    val pick = entries.firstOrNull { key(it.name) == k }
        ?: entries.firstOrNull { key(it.id.substringAfterLast('.')) == k }
        ?: entries.filter { k.isNotEmpty() && key(it.name).startsWith(k) }.minByOrNull { it.name.length }
        ?: entries.filter { k.isNotEmpty() && (key(it.name).contains(k) || key(it.id).contains(k)) }.minByOrNull { it.name.length }
        ?: entries.filter { e -> jav.dcm.SearchText.words(name).let { w -> w.isNotEmpty() && w.all { it in key(e.name) } } }.minByOrNull { it.name.length }
    if (pick != null) {
        execOk("gio", "launch", pick.file.absolutePath)
        return result("started" to pick.name, "app" to pick.id)
    }
    // Not in the menus: a single program name on the PATH, started directly (no shell).
    if (Regex("[a-z0-9._+-]{1,40}").matches(want) && has(want)) {
        withContext(Dispatchers.IO) { ProcessBuilder(want).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start() }
        return result("started" to want)
    }
    val close = entries.filter { e -> want.split(' ').any { it.length >= 3 && e.name.lowercase().contains(it.take(3)) } }.map { it.name }.distinct().take(5)
    throw ActionException("no app called \"$name\" on this computer" + if (close.isNotEmpty()) " (similar: ${close.joinToString()})" else "")
}

/** A PC timer ringing: a notification that stays (critical) and the freedesktop alarm sound three times; Windows: a balloon + beeps. */
private object DesktopTimerRing : TimerRing {
    override fun ring(label: String, lengthSec: Long) {
        val title = if (label.isBlank()) "Timer done" else "Timer done: $label"
        val text = "${Lengths.text(lengthSec * 1000)} are up"
        Thread {
            runCatching {
                if (isWindows) {
                    val esc = { s: String -> s.replace("'", "''") }
                    ProcessBuilder("powershell", "-NoProfile", "-Command", "Add-Type -AssemblyName System.Windows.Forms; \$n=New-Object System.Windows.Forms.NotifyIcon; " +
                        "\$n.Icon=[System.Drawing.SystemIcons]::Information; \$n.Visible=\$true; \$n.ShowBalloonTip(10000,'${esc(title)}','${esc(text)}',[System.Windows.Forms.ToolTipIcon]::Info); " +
                        "1..3 | % { [console]::beep(880,300); Start-Sleep -Milliseconds 300 }; Start-Sleep 8; \$n.Dispose()").start().waitFor()
                    return@runCatching
                }
                if (has("notify-send")) ProcessBuilder("notify-send", "-u", "critical", "-a", "Jav", "-i", "alarm-symbolic", title, text)
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                val sound = listOf("/usr/share/sounds/freedesktop/stereo/alarm-clock-elapsed.oga", "/usr/share/sounds/freedesktop/stereo/complete.oga").firstOrNull { File(it).exists() }
                val player = listOf("pw-play", "paplay").firstOrNull(::has)
                if (sound != null && player != null) repeat(3) { ProcessBuilder(player, sound).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() }
                else if (has("canberra-gtk-play")) ProcessBuilder("canberra-gtk-play", "-i", "alarm-clock-elapsed").start().waitFor()
            }
        }.apply { isDaemon = true }.start()
    }
}
