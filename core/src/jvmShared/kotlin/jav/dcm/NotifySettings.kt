package jav.dcm

import java.io.File

/**
 * A module's `[notifications]` section in its conf (owner: "configurable of course, pick how often to check and
 * enable/disable this altogether for each module in the conf"): `enabled` (default on) and `every` (30s, 5m, 1h; default
 * [defaultEvery]). New things go to the proxy's notification bucket with [DcmEngine.notify].
 */
data class NotifySettings(val enabled: Boolean = true, val every: String = "5m") {
    val everyMs: Long get() = parse(every) ?: 300_000L

    /** The section as written into the conf. */
    fun section(what: String) = """
        |# $what as notifications (into the proxy's notification bucket, for Jav's recaps when you're back):
        |# enabled = on / off, every = how often to check (30s, 5m, 1h).
        |[notifications]
        |enabled=${if (enabled) "on" else "off"}
        |every=$every
    """.trimMargin()

    companion object {
        fun load(conf: File, defaultEvery: String = "5m"): NotifySettings {
            val sec = if (conf.isFile) Ini.parse(conf.readText())["notifications"] else null
            val on = sec?.get("enabled")?.trim()?.lowercase()?.let { it !in setOf("off", "false", "no", "0") } ?: true
            val every = sec?.get("every")?.trim()?.takeIf { parse(it) != null } ?: defaultEvery
            return NotifySettings(on, every)
        }

        /** "30s", "5m", "1h", "90" (seconds); at least 10 s. */
        fun parse(s: String): Long? {
            val m = Regex("""^(\d+)\s*(s|sec|secs|seconds?|m|min|mins|minutes?|h|hours?)?$""", RegexOption.IGNORE_CASE).find(s.trim()) ?: return null
            val n = m.groupValues[1].toLong()
            val ms = when (m.groupValues[2].lowercase().firstOrNull()) { 'm' -> n * 60_000; 'h' -> n * 3_600_000; else -> n * 1_000 }
            return ms.coerceAtLeast(10_000)
        }
    }
}
