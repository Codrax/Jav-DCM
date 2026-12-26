package jav.dcm.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import jav.dcm.DcmConfigFile
import jav.dcm.DcmEngine
import jav.dcm.LogLevel
import jav.dcm.debugui.DcmDebugScreen
import jav.link.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.time.LocalTime
import kotlin.system.exitProcess

private const val USAGE = """
Jav DCM (device control module): lets the Jav proxy (CAP) act on this PC, as this user.

  --debug-ui              open the realtime debug window
  --dir <folder>          where dcm.conf, the TLS key and the action log live
                          (default: ~/.config/jav-dcm, Windows: %APPDATA%\jav-dcm)
  --name <name>           device name
  --proxy <url>           dial the proxy: https://proxy.example (port inside the URL), "" = only wait for the proxy
  --listen <port>         listen port for the proxy (default 7730, 0 = off)
                          (these three are saved in dcm.conf)
  --pairing               print the block for the proxy's device list and exit
  --render-png <file>     after 3 s, render the debug UI offscreen to a PNG and exit
"""

fun main(args: Array<String>) {
    val opts = parseArgs(args)
    // The release is a CLI (owner): no debug window there.
    val release = System.getProperty("jav.release") == "true"
    if ("help" in opts) { println(USAGE.trimIndent().lines().filter { !release || ("debug" !in it && "render-png" !in it) }.joinToString("\n")); return }
    if (release && ("debug-ui" in opts || "render-png" in opts)) { System.err.println("The release has no debug window: it runs in the terminal."); exitProcess(2) }

    val dir = File(opts["dir"] ?: defaultDir())
    val confFile = File(dir, "dcm.conf")
    val caps = desktopCapabilities()
    val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("pc")
    var (config, created) = DcmConfigFile.load(confFile, host)
    val given = config
    opts["name"]?.trim()?.takeIf { it.isNotEmpty() }?.let { config = config.copy(name = it) }
    opts["listen"]?.let { l -> config = config.copy(listenPort = l.toIntOrNull()?.takeIf { it in 0..65535 } ?: run { System.err.println("--listen: a port, 0..65535"); exitProcess(2) }) }
    opts["proxy"]?.let { p -> config = runCatching { config.withProxyUrl(p) }.getOrElse { System.err.println("--proxy: ${it.message}"); exitProcess(2) } }
    if (created || config != given) DcmConfigFile.save(confFile, config, caps)   // options are kept for the next start
    sudoOwn(dir, confFile)

    if ("pairing" in opts) { print(config.proxyEntry()); return }

    val identity = TlsIdentity.loadOrCreate(File(dir, "dcm-tls.p12"), "jav-dcm ${config.uuid}")
    val auditLog = File(dir, "dcm-actions.log").apply { if (!exists()) createNewFile() }
    sudoOwn(File(dir, "dcm-tls.p12"), auditLog)
    val engine = DcmEngine(
        config, identity, if (isWindows) "windows" else "linux", caps,
        saveConfig = { DcmConfigFile.save(confFile, it, caps); sudoOwn(confFile) },   // a save replaces the file: give it back under sudo
        // Audit trail of everything the proxy made this device do (on disk; arguments only, never results).
        elevated = { isElevated },
        onAction = { r -> runCatching { auditLog.appendText("${java.time.Instant.ofEpochMilli(r.time)}\t${if (r.ok) "ok" else "ERR"}\t${r.action}\t${r.args}\t${r.error ?: ""}\n") } },
    )
    if (created) {
        engine.log(LogLevel.INFO, "First start: made a new identity in $confFile")
        println("\nAdd this device to the proxy's device list (cap.conf):\n\n" + config.proxyEntry() +
            "# optional, so the proxy connects to this device:\n# host=<this PC's address>\n# port=${config.listenPort}\n")
    }

    // Logs to stdout (headless use: systemd, Windows service wrapper, terminal).
    CoroutineScope(Dispatchers.Default).launch {
        engine.logEvents.collect { e -> if (e.level != LogLevel.DEBUG || "verbose" in opts) println("${LocalTime.now().toString().take(12)} ${e.level.name.padEnd(5)} ${e.message}") }
    }
    engine.start()
    Runtime.getRuntime().addShutdownHook(Thread { engine.close() })

    opts["render-png"]?.let { out ->
        Thread.sleep(3_000)
        runBlocking { runCatching { engine.run("info.get", kotlinx.serialization.json.JsonObject(emptyMap())) } }
        val scene = androidx.compose.ui.ImageComposeScene(760, 1100, androidx.compose.ui.unit.Density(1f)) { DcmDebugScreen(engine) }
        scene.render(0)
        val img = scene.render(1_000_000_000)
        File(out).writeBytes(img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
        scene.close()
        println("Rendered $out")
        exitProcess(0)
    }

    if ("debug-ui" in opts) {
        application {
            Window(onCloseRequest = ::exitApplication, title = "Jav · DCM · debug", state = rememberWindowState(width = 760.dp, height = 980.dp)) {
                DcmDebugScreen(engine)
            }
        }
        exitProcess(0)
    } else {
        Thread.currentThread().join()
    }
}

/**
 * Under sudo, use the invoking user's folder (same uuid/key/TLS identity: the same device, just elevated),
 * and give the files back to that user so a normal run can still read them.
 */
private fun defaultDir(): String {
    val sudoUser = System.getenv("SUDO_USER")?.takeIf { !isWindows && it.isNotBlank() && it != "root" }
    if (sudoUser != null) {
        val home = runCatching { File("/etc/passwd").readLines().first { it.startsWith("$sudoUser:") }.split(':')[5] }.getOrNull()
        if (home != null) return "$home/.config/jav-dcm"
    }
    return userDir()
}

private fun sudoOwn(vararg files: File) {
    val uid = System.getenv("SUDO_UID") ?: return
    val gid = System.getenv("SUDO_GID") ?: uid
    if (isWindows || !isElevated) return
    runCatching { ProcessBuilder(listOf("chown", "$uid:$gid") + files.filter { it.exists() }.map { it.absolutePath }).start().waitFor() }
}

private fun userDir(): String =
    if (isWindows) (System.getenv("APPDATA") ?: System.getProperty("user.home")) + "\\jav-dcm"
    else (System.getenv("XDG_CONFIG_HOME")?.ifBlank { null } ?: (System.getProperty("user.home") + "/.config")) + "/jav-dcm"

private fun parseArgs(args: Array<String>): Map<String, String> {
    val flags = setOf("debug-ui", "help", "pairing", "verbose")
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i].removePrefix("--")
        if (a in flags || a == "h") { out[if (a == "h") "help" else a] = ""; i++ }
        else { out[a] = args.getOrElse(i + 1) { "" }; i += 2 }
    }
    return out
}
