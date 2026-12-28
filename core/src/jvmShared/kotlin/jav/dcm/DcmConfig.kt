package jav.dcm

import jav.link.Auth
import java.io.File

/**
 * The device's config. All optional: the device makes up its uuid and key on first start and listens for the
 * proxy, so the proxy's device list is enough. Set `proxy_host` only if the device should dial the proxy itself.
 */
data class DcmConfig(
    val uuid: String,
    val key: String,
    val name: String,
    /** Dial the proxy here (device → proxy). Empty = only wait for the proxy to connect. */
    val proxyHost: String = "",
    /** The proxy's HTTPS port (7720, WebSocket /device). 7721 = its old separate TLS device port. */
    val proxyPort: Int = 7720,
    /** Listen for the proxy (proxy → device). 0 = don't listen. */
    val listenHost: String = "0.0.0.0",
    val listenPort: Int = 7730,
    /** Capability id → on/off (the old switches; [levels] wins). Missing = the capability's default. */
    val capabilities: Map<String, Boolean> = emptyMap(),
    /**
     * Owner: Disable / Ask / Enable instead of switches. Key = a capability id ("filesystem") or one action
     * ("filesystem.delete"); value [Levels.OFF] / [Levels.ASK] / [Levels.ON]. Missing = [Levels.DEFAULTS], else the
     * capability's own default. Ask = the device shows a confirm popup before the action runs.
     */
    val levels: Map<String, String> = emptyMap(),
) {
    fun isEnabled(c: Capability, ask: Boolean = true) = level(c, ask) != Levels.OFF

    /**
     * The capability's level. [ask] = the host has a confirm popup (Javy): only then do the Ask defaults apply. Without
     * one (the CLI, the standalone Android app) an unset capability is on or off by its own default: power off and
     * reboot announced themselves as on there, their Ask default treated as on.
     */
    fun level(c: Capability, ask: Boolean = true): String = levels[c.id]?.let(Levels::norm)
        ?: capabilities[c.id]?.let { if (it) Levels.ON else Levels.OFF }
        ?: (if (ask) Levels.DEFAULTS[c.id] else null) ?: if (c.enabledByDefault) Levels.ON else Levels.OFF

    /**
     * One action's level: its own setting (else the default), never above its capability's. [ask] = the host can show a
     * confirm popup (Javy). Without one (the standalone DCM: switches, Enable / Disable only, owner) an action whose
     * default is Ask is off until the owner switches it on; the rest follow their capability.
     */
    fun actionLevel(c: Capability, verb: String, ask: Boolean = true): String {
        val cap = level(c, ask)
        if (cap == Levels.OFF) return Levels.OFF
        // Without a popup an Ask default is off (owner: the standalone DCM can't ask, so delete / write / kill … stay off
        // until switched on).
        val def = Levels.DEFAULTS["${c.id}.$verb"]
        val own = levels["${c.id}.$verb"]?.let(Levels::norm) ?: (if (!ask && def == Levels.ASK) Levels.OFF else def) ?: Levels.ON
        return Levels.lower(cap, own)
    }

    /** The proxy as one URL (owner: "make it url, so port is no longer separate"): https://host[:port], "" = only wait. */
    fun proxyUrl(): String = if (proxyHost.isBlank()) "" else "https://$proxyHost" + if (proxyPort == 443) "" else ":$proxyPort"

    /** [url]: https://host[:port] (443 without a port), wss://…, or a bare host[:port] (7720 without a port); "" = only wait. */
    fun withProxyUrl(url: String): DcmConfig {
        val t = url.trim()
        if (t.isEmpty()) return copy(proxyHost = "")
        if ("://" in t) {
            val u = t.trimEnd('/')
            val uri = runCatching { java.net.URI(u) }.getOrNull()?.takeIf { !it.host.isNullOrBlank() } ?: throw IllegalArgumentException("not a URL: $url")
            val port = uri.port.takeIf { it > 0 } ?: when (uri.scheme.lowercase()) { "http", "ws" -> 80; else -> 443 }
            return copy(proxyHost = uri.host, proxyPort = port)
        }
        val u = t.trimEnd('/')
        val port = u.substringAfterLast(':', "").toIntOrNull()
        val host = if (port != null) u.substringBeforeLast(':') else u
        require(Regex("[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:.]+]").matches(host) && (port == null || port in 1..65535)) { "not a URL: $url" }
        return copy(proxyHost = host.removePrefix("[").removeSuffix("]"), proxyPort = port ?: 7720)
    }

    /** The block to paste into the proxy's device list. */
    fun proxyEntry(hostHint: String? = null) = buildString {
        append("[$uuid]\nname=$name\n")
        if (hostHint != null) append("host=$hostHint\nport=$listenPort\n")
        append("key=$key\n")
    }

    companion object {
        fun fresh(name: String) = DcmConfig(uuid = Auth.newUuid(), key = Auth.newKey(), name = name)
    }
}

/** Disable / Ask / Enable (owner), and the defaults (owner: "kill, delete and stuff are Ask; android and the command line disabled"). */
object Levels {
    const val OFF = "off"
    const val ASK = "ask"
    const val ON = "on"
    val ALL = listOf(OFF, ASK, ON)

    fun norm(v: String): String = when (v.trim().lowercase()) {
        "off", "false", "no", "0", "disable", "disabled" -> OFF
        "ask", "confirm", "prompt" -> ASK
        else -> ON
    }

    fun lower(a: String, b: String) = if (ALL.indexOf(a) <= ALL.indexOf(b)) a else b

    val DEFAULTS: Map<String, String> = mapOf(
        "filesystem.delete" to ASK, "filesystem.write" to ASK, "android.deletetask" to ASK, "calendar.deleteevent" to ASK,
        "contacts.createcontact" to ASK, "contacts.editcontact" to ASK, "contacts.deletecontact" to OFF,
        // Sending for the owner (owner: "email.send (default no)", "message.send (default disabled)"); Ask = the brain's popup.
        "email.send" to OFF, "email.reply" to OFF, "message.send" to OFF, "tasks.deletetask" to ASK,
        // Deleting mail and chat messages (owner, 2026-12-27: "make it no by default").
        "email.delete" to OFF, "message.delete" to OFF,
        "process.kill" to ASK, "process.end" to ASK,
        "process.run" to OFF, "terminal" to OFF, "terminal.run" to OFF,
        "services.control" to ASK, "packages.install" to ASK, "packages.remove" to ASK, "packages.upgrade" to ASK,
        "android-install" to OFF, "android-install.apk" to OFF,
        "poweroff" to ASK, "reboot" to ASK,
        // Alarms (owner: "delete alarms (ask)").
        "alarm.deletealarm" to ASK,
    )
}

/** Minimal INI: `[section]`, `key=value`, `#`/`;` comments. Shared format with the proxy's config. */
object Ini {
    fun parse(text: String): Map<String, Map<String, String>> {
        val out = linkedMapOf<String, MutableMap<String, String>>()
        var section = ""
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) { section = line.substring(1, line.length - 1).trim(); continue }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            out.getOrPut(section) { linkedMapOf() }[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
        }
        return out
    }
}

/** dcm.conf (desktop CLI, Javy on the PC, and on Android in the app's private files). */
object DcmConfigFile {
    fun load(file: File, defaultName: String): Pair<DcmConfig, Boolean> {
        if (!file.isFile) return DcmConfig.fresh(defaultName) to true
        val ini = Ini.parse(file.readText())
        val d = ini["dcm"].orEmpty()
        var created = false
        val cfg = DcmConfig(
            uuid = d["uuid"]?.takeIf(Auth::isUuid) ?: Auth.newUuid().also { created = true },
            key = d["key"]?.takeIf { it.length >= 16 } ?: Auth.newKey().also { created = true },
            name = d["name"]?.ifBlank { null } ?: defaultName,
            proxyHost = d["proxy_host"].orEmpty(),   // the old two keys; `proxy` (a URL) wins below
            // 7721 was the proxy's old device port: the same proxy answers on 7720 (WebSocket /device).
            proxyPort = (d["proxy_port"]?.toIntOrNull() ?: 7720).let { if (it == LEGACY_DEVICE_PORT) 7720 else it },
            listenHost = d["listen_host"]?.ifBlank { null } ?: "0.0.0.0",
            listenPort = d["listen_port"]?.toIntOrNull() ?: 7730,
            capabilities = ini["capabilities"].orEmpty().mapValues { (_, v) -> v.lowercase() in setOf("true", "yes", "on", "1") },
            levels = ini["levels"].orEmpty().mapValues { (_, v) -> Levels.norm(v) },
        )
        val withUrl = d["proxy"]?.let { u -> runCatching { cfg.withProxyUrl(u) }.getOrNull() } ?: cfg
        return withUrl to created
    }

    /**
     * Capabilities the owner set are written as lines; the rest as a commented-out default (`#poweroff=off`), so a file
     * written by one host doesn't pin another's default ([ask]: the host has a confirm popup, see [DcmConfig.level]).
     */
    /** [extra]: a module's own sections, written after [levels] (Jav-Email's / Jav-Matrix's [notifications]). */
    fun save(file: File, c: DcmConfig, all: List<Capability>, ask: Boolean = true, extra: String = "") {
        file.absoluteFile.parentFile?.mkdirs()
        // Written beside, then renamed: a crash mid-write never leaves a half file (it holds the identity).
        val tmp = File(file.absoluteFile.parentFile, file.name + ".tmp")
        tmp.writeText(buildString {
            appendLine("# Jav device control (DCM). Everything here is optional except uuid/key, which are made up on first start.")
            appendLine("# Add this device to the proxy's device list (cap.conf):")
            c.proxyEntry().lines().filter { it.isNotBlank() }.forEach { appendLine("#   $it") }
            appendLine("#   host=<this device's address>   (optional: then the proxy connects to it)")
            appendLine()
            appendLine("[dcm]")
            appendLine("uuid=${c.uuid}")
            appendLine("key=${c.key}")
            appendLine("name=${c.name}")
            appendLine("# Dial the proxy yourself: its URL, e.g. https://proxy.example (port inside the URL; empty = wait for the proxy):")
            appendLine("proxy=${c.proxyUrl()}")
            appendLine("# Where the proxy can reach this device (0 = don't listen):")
            appendLine("listen_host=${c.listenHost}")
            appendLine("listen_port=${c.listenPort}")
            appendLine()
            appendLine("# What the proxy may make this device do: off, ask (the owner confirms on a screen first) or on.")
            appendLine("# A capability (filesystem=on) or one action (filesystem.delete=ask); an action is never above its capability.")
            appendLine("# Lines starting with # are the defaults: remove the # and change the value to set one.")
            appendLine("[levels]")
            for (cap in all) {
                appendLine("# ${cap.title}: ${cap.description}")
                val set = cap.id in c.levels || cap.id in c.capabilities
                appendLine((if (set) "" else "#") + "${cap.id}=${c.level(cap, ask)}")
                for (verb in cap.actions.keys.sorted()) {
                    val k = "${cap.id}.$verb"
                    // What the owner set; every other action commented with its default (owner: "should it not have
                    // email.send, …"), so all of them can be seen and switched. Without a popup the Ask defaults show as
                    // off (#filesystem.delete=off): "ask" is never written for a host that can't ask.
                    c.levels[k]?.let { appendLine("$k=${Levels.norm(it)}") }
                        ?: appendLine("#$k=${Levels.DEFAULTS[k]?.let { d -> if (!ask && d == Levels.ASK) Levels.OFF else d } ?: Levels.ON}")
                }
            }
            if (extra.isNotBlank()) { appendLine(); appendLine(extra.trimEnd()) }
        })
        runCatching { java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE) }
            .getOrElse { java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
    }
}
