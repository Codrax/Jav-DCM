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
    /** Capability id → on/off. Missing = the capability's default. */
    val capabilities: Map<String, Boolean> = emptyMap(),
) {
    fun isEnabled(c: Capability) = capabilities[c.id] ?: c.enabledByDefault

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

/** dcm.conf on desktop. */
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
            proxyHost = d["proxy_host"].orEmpty(),
            // 7721 was the proxy's old device port: the same proxy answers on 7720 (WebSocket /device).
            proxyPort = (d["proxy_port"]?.toIntOrNull() ?: 7720).let { if (it == LEGACY_DEVICE_PORT) 7720 else it },
            listenHost = d["listen_host"]?.ifBlank { null } ?: "0.0.0.0",
            listenPort = d["listen_port"]?.toIntOrNull() ?: 7730,
            capabilities = ini["capabilities"].orEmpty().mapValues { (_, v) -> v.lowercase() in setOf("true", "yes", "on", "1") },
        )
        return cfg to created
    }

    fun save(file: File, c: DcmConfig, all: List<Capability>) {
        file.absoluteFile.parentFile?.mkdirs()
        file.writeText(buildString {
            appendLine("# Jav device control (DCM). Everything here is optional except uuid/key, which are made up on first start.")
            appendLine("# Add this device to the proxy's device list (cap.conf):")
            c.proxyEntry().lines().filter { it.isNotBlank() }.forEach { appendLine("#   $it") }
            appendLine("#   host=<this device's address>   (optional: then the proxy connects to it)")
            appendLine()
            appendLine("[dcm]")
            appendLine("uuid=${c.uuid}")
            appendLine("key=${c.key}")
            appendLine("name=${c.name}")
            appendLine("# Dial the proxy yourself (optional; leave empty to wait for the proxy):")
            appendLine("proxy_host=${c.proxyHost}")
            appendLine("proxy_port=${c.proxyPort}")
            appendLine("# Where the proxy can reach this device (0 = don't listen):")
            appendLine("listen_host=${c.listenHost}")
            appendLine("listen_port=${c.listenPort}")
            appendLine()
            appendLine("# What the proxy may make this device do. true/false.")
            appendLine("[capabilities]")
            for (cap in all) {
                appendLine("# ${cap.title}: ${cap.description}")
                appendLine("${cap.id}=${c.isEnabled(cap)}")
            }
        })
    }
}
