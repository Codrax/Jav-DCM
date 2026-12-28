package jav.dcm

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** How long, for timers: "10 minutes", "1 hour 30 minutes", "1h30m", "90s", "2.5 hours", "10" (minutes) → seconds. */
object Lengths {
    fun parse(s: String): Long {
        val x = s.trim().lowercase().replace(Regex("""\band\b|,"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (x.isEmpty()) throw ActionException("missing the length, like 10 minutes")
        x.toDoubleOrNull()?.let { return check((it * 60).toLong(), s) }
        if (x in setOf("half an hour", "half hour", "a half hour")) return 1800
        if (x in setOf("an hour", "one hour", "a hour")) return 3600
        if (x in setOf("a minute", "one minute")) return 60
        val piece = Regex("""(\d+(?:\.\d+)?|half an?|an?|one)\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)(?![a-z])""")
        val parts = piece.findAll(x).toList()
        if (parts.isEmpty() || piece.replace(x, "").isNotBlank()) throw ActionException("\"$s\" isn't a length like 10 minutes or 1h30m")
        var total = 0.0
        for (p in parts) {
            val n = when (val v = p.groupValues[1]) { "a", "an", "one" -> 1.0; "half a", "half an" -> 0.5; else -> v.toDouble() }
            total += n * when (p.groupValues[2].first()) { 'h' -> 3600; 'm' -> 60; else -> 1 }
        }
        return check(total.toLong(), s)
    }

    private fun check(sec: Long, s: String): Long {
        if (sec <= 0) throw ActionException("\"$s\" is no time at all")
        if (sec > 24 * 3600) throw ActionException("timers go up to 24 hours")
        return sec
    }

    /** "1 h 05 min", "4 min 10 s", "35 s". */
    fun text(ms: Long): String {
        val s = (ms + 999) / 1000
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return when {
            h > 0 -> "$h h" + if (m > 0) " ${m.toString().padStart(2, '0')} min" else ""
            m > 0 -> "$m min" + if (sec > 0) " $sec s" else ""
            else -> "$sec s"
        }
    }

    /** "1:05:03", "4:10.2" for a stopwatch. */
    fun clock(ms: Long): String {
        val h = ms / 3_600_000; val m = (ms % 3_600_000) / 60_000; val s = (ms % 60_000) / 1000; val t = (ms % 1000) / 100
        return (if (h > 0) "$h:${m.toString().padStart(2, '0')}" else "$m") + ":${s.toString().padStart(2, '0')}.$t"
    }
}

/** What the stopwatch shows, for the host's visible sign (the phone's notification with a running clock). */
fun interface StopwatchListener { fun changed(running: Boolean, elapsedMs: Long, startedAtMs: Long) }

/**
 * Jav's own stopwatch (owner: "add the ability to start timer/stopwatch too"; the clock apps take timers from other apps
 * but no stopwatch, and theirs can't be read). One per device: start (from zero), lap, stop (keeps the time), resume, reset, status.
 */
class StopwatchCapability(private val now: () -> Long = System::currentTimeMillis, var listener: StopwatchListener? = null) :
    Capability("stopwatch", "Stopwatch", "Start, lap, stop and read a stopwatch") {
    private var runningSince: Long? = null
    private var kept = 0L
    private val laps = mutableListOf<Long>()

    private fun elapsed() = kept + (runningSince?.let { now() - it } ?: 0)
    private fun report(vararg more: Pair<String, Any?>) = result(
        "running" to (runningSince != null), "time" to Lengths.clock(elapsed()), "inWords" to Lengths.text(elapsed()),
        "laps" to laps.mapIndexed { i, l -> "lap ${i + 1}: ${Lengths.clock(l)}" }.ifEmpty { null }, *more)
    private fun tell() = listener?.changed(runningSince != null, elapsed(), now() - elapsed())

    override val actions: Map<String, Action> = mapOf(
        "start" to act { _ -> synchronized(this) { kept = 0; laps.clear(); runningSince = now(); tell(); report() } },
        "lap" to act { _ -> synchronized(this) {
            if (runningSince == null) throw ActionException("the stopwatch isn't running")
            val total = elapsed(); val lap = total - laps.sum(); laps += lap
            report("lap" to Lengths.clock(lap))
        } },
        "stop" to act { _ -> synchronized(this) {
            val since = runningSince ?: throw ActionException(if (kept > 0) "the stopwatch is already stopped at ${Lengths.clock(kept)}" else "the stopwatch isn't running")
            kept += now() - since; runningSince = null; tell(); report()
        } },
        "resume" to act { _ -> synchronized(this) { if (runningSince == null) { runningSince = now(); tell() }; report() } },
        "reset" to act { _ -> synchronized(this) { val r = report(); kept = 0; laps.clear(); runningSince = null; tell(); r } },
        "status" to act { _ -> synchronized(this) { report() } },
    )
}

/** A timer ringing: the host makes it heard and seen (the PC: a notification and a sound). */
fun interface TimerRing { fun ring(label: String, lengthSec: Long) }

/**
 * Jav's own timers (the PC: no clock app to hand them to; the phone uses the clock app's, Alarms.kt). Several at once:
 * settimer {length, label?}, viewtimers, stoptimer {label? | all?} (the soonest one when neither).
 */
class OwnTimersCapability(private val ring: TimerRing, private val now: () -> Long = System::currentTimeMillis) :
    Capability("timer", "Timers", "Set timers, see how long is left, stop them") {
    private class T(val id: Int, val label: String, val lengthSec: Long, val endsAt: Long, val job: Job)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val timers = ConcurrentHashMap<Int, T>()
    private val ids = AtomicInteger(0)

    private fun info(t: T) = mapOf("label" to t.label.ifBlank { null }, "length" to Lengths.text(t.lengthSec * 1000),
        "left" to Lengths.text(maxOf(0, t.endsAt - now())), "endsAt" to java.time.Instant.ofEpochMilli(t.endsAt).atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")))

    override val actions: Map<String, Action> = mapOf(
        "settimer" to act { a ->
            val sec = Lengths.parse(a.strOrNull("length") ?: throw ActionException("missing \"length\", like 10 minutes"))
            val label = a.strOrNull("label")?.trim().orEmpty()
            val id = ids.incrementAndGet()
            val job = scope.launch { delay(sec * 1000); timers.remove(id); ring.ring(label, sec) }
            val t = T(id, label, sec, now() + sec * 1000, job)
            timers[id] = t
            result(*info(t).toList().toTypedArray())
        },
        "viewtimers" to act { _ -> result("timers" to timers.values.sortedBy { it.endsAt }.map(::info)) },
        "stoptimer" to act { a ->
            val label = a.strOrNull("label")?.trim()?.takeIf { it.isNotEmpty() }
            val all = a.boolOr("all", false)
            val hit = when {
                all -> timers.values.toList()
                label != null -> timers.values.filter { SearchText.matches(it.label, label) }
                else -> listOfNotNull(timers.values.minByOrNull { it.endsAt })
            }
            if (hit.isEmpty()) throw ActionException(if (label != null) "no timer called \"$label\"" else "no timer is running")
            hit.forEach { it.job.cancel(); timers.remove(it.id) }
            result("stopped" to hit.map(::info))
        },
    )
}
