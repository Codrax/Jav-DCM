package jav.dcm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Thrown by an action for a clean error message to the caller. */
class ActionException(message: String) : Exception(message)

typealias Action = suspend (args: JsonObject) -> JsonObject

/**
 * A named group of actions the device can be allowed to do ("filesystem", "process", "android-call", …).
 * Actions are called "<capability>.<verb>", e.g. "process.run". The owner enables capabilities in the config
 * (desktop) or the app (Android); only enabled + available ones are announced and runnable.
 */
abstract class Capability(
    val id: String,
    val title: String,
    val description: String,
    /** Off unless the owner turns it on (power, calls, messages, installs…). */
    val enabledByDefault: Boolean = true,
    /** Only usable when the DCM itself runs elevated (sudo / root / Windows administrator). */
    val requiresElevation: Boolean = false,
) {
    /** verb → implementation. */
    abstract val actions: Map<String, Action>

    /** Null if usable right now, otherwise why not ("needs Shizuku", "permission not granted", "not on Wayland"…). */
    open fun unavailableReason(): String? = null

    /**
     * Null if [verb] works here, else why not (owner: alarms, "each enabled / grayed out if supported": the clock app
     * may take new alarms but not dismiss them). Such an action isn't announced and is refused.
     */
    open fun actionUnavailable(verb: String): String? = null

    /** Called when the owner turns it on (Android asks for runtime permissions here). */
    open fun onEnabled() {}
}

@Serializable
data class CapabilityInfo(
    val id: String,
    val title: String,
    val description: String,
    val actions: List<String>,
    val enabled: Boolean,
    val available: Boolean,
    val reason: String? = null,
    /** Needs the DCM to run elevated. */
    val admin: Boolean = false,
    /** off / ask / on ([Levels]). */
    val level: String = "on",
    /** Every action ("filesystem.delete") → its level; [actions] leaves out the "off" ones. */
    val actionLevels: Map<String, String> = emptyMap(),
    /** Actions this device can't do ("alarm.deletealarm" → why); left out of [actions], shown greyed out. */
    val unavailableActions: Map<String, String> = emptyMap(),
)

/** An "ask" action waiting for the owner's OK (a popup on the device). */
data class ConfirmRequest(val action: String, val args: kotlinx.serialization.json.JsonObject, val text: String, val device: String,
                          val timeoutMs: Long = 60_000) {
    companion object {
        private fun kotlinx.serialization.json.JsonObject.s(k: String) =
            (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString || it.toString() != "null" }?.content
        private fun kotlinx.serialization.json.JsonObject.list(k: String) =
            (this[k] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty()

        /** What the popup asks, in plain words: "Delete 3 files? …". */
        fun describe(action: String, a: kotlinx.serialization.json.JsonObject): String = when (action) {
            "filesystem.delete" -> {
                val paths = a.list("paths").ifEmpty { listOfNotNull(a.s("path")) }
                if (paths.size == 1) "Delete ${paths[0]}?" else "Delete these ${paths.size} files and folders?\n" + paths.joinToString("\n")
            }
            "filesystem.write" -> "Replace everything in ${a.s("path")}?"
            "filesystem.move" -> "Move ${a.s("from")} to ${a.s("to")}?"
            "process.kill" -> "End process ${a.s("pid")}?"
            "process.end" -> "End ${a.s("name")} (every process of it)?"
            "launch.close" -> "Close ${a.s("name")}?"
            "alarm.deletealarm" -> {
                // The brain sends every key: empty = not given.
                val time = a.s("time")?.takeIf { it.isNotBlank() }; val label = a.s("label")?.takeIf { it.isNotBlank() }
                when {
                    a.s("all") == "true" -> "Delete every alarm?"
                    time != null -> "Delete the alarm at $time" + (label?.let { " ($it)" } ?: "") + "?"
                    else -> "Delete the alarm \"$label\"?"
                }
            }
            "process.run", "terminal.run" -> "Run this command?\n${a.s("command")}"
            "services.control" -> "${a.s("action")?.replaceFirstChar { it.uppercase() } ?: "Change"} the service ${a.s("name")}?"
            "packages.install", "packages.remove", "packages.upgrade" -> "${action.substringAfter('.').replaceFirstChar { it.uppercase() }} ${a.s("name") ?: a.list("names").joinToString()}?"
            else -> if (action.startsWith("poweroff.")) "Turn this device off?" else if (action.startsWith("sleep.")) "Put this device to sleep?" else if (action.startsWith("reboot.")) "Restart this device?" else
                "Allow $action" + (if (a.isEmpty()) "" else " (" + a.entries.joinToString(", ") { (k, v) -> "$k: ${v.toString().trim('"').take(80)}" } + ")") + "?"
        }
    }
}

// ---- small helpers for action arguments and results

fun JsonObject.str(name: String): String = this[name]?.jsonPrimitive?.content ?: throw ActionException("missing argument \"$name\"")
fun JsonObject.strOrNull(name: String): String? = this[name]?.jsonPrimitive?.content
fun JsonObject.intOr(name: String, default: Int): Int = this[name]?.jsonPrimitive?.intOrNull ?: default
fun JsonObject.longOr(name: String, default: Long): Long = this[name]?.jsonPrimitive?.longOrNull ?: default
fun JsonObject.boolOr(name: String, default: Boolean): Boolean = this[name]?.jsonPrimitive?.booleanOrNull ?: default

fun result(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((k, v) in pairs) put(k, v.toJson())
}

fun Any?.toJson(): JsonElement = when (this) {
    null -> kotlinx.serialization.json.JsonNull
    is JsonElement -> this
    is String -> JsonPrimitive(this)
    is Number -> JsonPrimitive(this)
    is Boolean -> JsonPrimitive(this)
    is Map<*, *> -> JsonObject(entries.associate { (k, v) -> k.toString() to v.toJson() })
    is Iterable<*> -> kotlinx.serialization.json.JsonArray(map { it.toJson() })
    is Array<*> -> kotlinx.serialization.json.JsonArray(map { it.toJson() })
    else -> JsonPrimitive(toString())
}

/** Base64 for binary results (screenshots, files). */
fun ByteArray.b64(): String = java.util.Base64.getEncoder().encodeToString(this)
fun String.unb64(): ByteArray = java.util.Base64.getDecoder().decode(this)

/** Marks a lambda as a suspend [Action] (Kotlin doesn't infer suspend lambdas in map literals). */
fun act(f: suspend (args: JsonObject) -> JsonObject): Action = f
