package jav.dcm.android

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.AlarmClock
import jav.dcm.ActionException
import jav.dcm.act
import jav.dcm.boolOr
import jav.dcm.result
import jav.dcm.strOrNull
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Alarms (owner: "like Bixby, Google Assistant … on Samsung Clock, Google Clock or the stock clock"; view, edit, delete (ask),
 * create, each greyed out where the phone can't). Android's AlarmClock intents, which every clock app answers:
 * SET_ALARM (silent, EXTRA_SKIP_UI) and DISMISS_ALARM (by time, label or all). Reading the clock's list isn't possible for
 * other apps (Samsung's alarm provider is signature|privileged, AppFunctions need a system signature): viewalarms gives the
 * next alarm (AlarmManager.getNextAlarmClock) and the alarms Jav set itself. editalarm = dismiss the old one + set the new.
 */
object PhoneAlarms {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dcm_alarms", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /** The clock app that takes [action] from other apps, or null. */
    fun handler(ctx: Context, action: String): String? = runCatching {
        ctx.packageManager.resolveActivity(Intent(action), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }.getOrNull()

    fun canCreate(ctx: Context) = handler(ctx, AlarmClock.ACTION_SET_ALARM) != null
    fun canDismiss(ctx: Context) = handler(ctx, AlarmClock.ACTION_DISMISS_ALARM) != null

    private fun appName(ctx: Context, pkg: String?): String? = pkg?.let { p ->
        runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(p, 0)).toString() }.getOrDefault(p)
    }

    // ---------------------------------------------------------------- what Jav set

    private data class Set(val hour: Int, val minute: Int, val label: String, val days: List<Int>)

    // ---------------------------------------------------------------- alarms for a later day

    /**
     * An alarm for a day more than 24 h away. The clock apps' SET_ALARM has no date (it rings the next time that hour comes),
     * so Jav keeps it (prefs "later") and puts it in the clock app during the day before it rings (`AlarmLater`, an
     * inexact AlarmManager window from 23 h to 3 h before).
     */
    private data class Later(val at: Long, val hour: Int, val minute: Int, val label: String, val vibrate: Boolean?)

    private fun later(ctx: Context): List<Later> = runCatching {
        (json.parseToJsonElement(prefs(ctx).getString("later", "[]")!!) as JsonArray).map { e ->
            val o = e as JsonObject
            Later(o["at"]!!.jsonPrimitive.content.toLong(), o["hour"]!!.jsonPrimitive.content.toInt(), o["minute"]!!.jsonPrimitive.content.toInt(),
                o["label"]?.jsonPrimitive?.content.orEmpty(), o["vibrate"]?.jsonPrimitive?.content?.toBooleanStrictOrNull())
        }
    }.getOrDefault(emptyList())

    private fun saveLater(ctx: Context, list: List<Later>) {
        val arr = JsonArray(list.sortedBy { it.at }.map { l -> JsonObject(mapOf("at" to JsonPrimitive(l.at), "hour" to JsonPrimitive(l.hour),
            "minute" to JsonPrimitive(l.minute), "label" to JsonPrimitive(l.label), "vibrate" to JsonPrimitive(l.vibrate?.toString() ?: ""))) })
        prefs(ctx).edit().putString("later", arr.toString()).apply()
        scheduleLater(ctx)
    }

    private const val LATER_WINDOW_START = 23 * 3_600_000L
    private const val LATER_WINDOW_LENGTH = 20 * 3_600_000L

    /** The AlarmManager window for the soonest kept alarm (none = cancelled). Also after a reboot (alarms are cleared then). */
    fun scheduleLater(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = android.app.PendingIntent.getBroadcast(ctx, 7731, Intent(ctx, AlarmLater::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val next = later(ctx).minByOrNull { it.at }
        if (next == null) { am.cancel(pi); return }
        val start = maxOf(System.currentTimeMillis() + 1_000, next.at - LATER_WINDOW_START)
        am.setWindow(AlarmManager.RTC_WAKEUP, start, minOf(LATER_WINDOW_LENGTH, maxOf(60_000L, next.at - 3_600_000L - start)), pi)
    }

    /** Puts every kept alarm due within 24 h into the clock app; ones already past are dropped. */
    suspend fun catchUp(ctx: Context) {
        val now = System.currentTimeMillis()
        val all = later(ctx)
        val (due, rest) = all.partition { it.at - now < 24 * 3_600_000L }
        for (l in due) if (l.at > now) runCatching {
            set(ctx, l.hour, l.minute, l.label, emptyList(), l.vibrate)
            saveMine(ctx, mine(ctx).filterNot { it.hour == l.hour && it.minute == l.minute && it.label.equals(l.label, true) } + Set(l.hour, l.minute, l.label, emptyList()))
        }
        if (due.isNotEmpty() || all.isNotEmpty()) saveLater(ctx, rest)
    }

    private fun mine(ctx: Context): List<Set> = runCatching {
        (json.parseToJsonElement(prefs(ctx).getString("set", "[]")!!) as JsonArray).map { e ->
            val o = e as JsonObject
            Set(o["hour"]!!.jsonPrimitive.content.toInt(), o["minute"]!!.jsonPrimitive.content.toInt(), o["label"]?.jsonPrimitive?.content.orEmpty(),
                (o["days"] as? JsonArray)?.map { it.jsonPrimitive.content.toInt() }.orEmpty())
        }
    }.getOrDefault(emptyList())

    private fun saveMine(ctx: Context, list: List<Set>) {
        val arr = JsonArray(list.map { s -> JsonObject(mapOf("hour" to JsonPrimitive(s.hour), "minute" to JsonPrimitive(s.minute),
            "label" to JsonPrimitive(s.label), "days" to JsonArray(s.days.map { JsonPrimitive(it) }))) })
        prefs(ctx).edit().putString("set", arr.toString()).apply()
    }

    private fun forget(ctx: Context, hour: Int?, minute: Int?, label: String?, all: Boolean) {
        saveMine(ctx, if (all) emptyList() else mine(ctx).filterNot { s ->
            (hour == null || (s.hour == hour && s.minute == minute)) && (label == null || s.label.equals(label, true))
        })
    }

    // ---------------------------------------------------------------- parsing

    /** "07:30", "7:30", "7", "7am", "7:30 pm", "19.30" → (hour 0–23, minute). */
    fun parseTime(s: String): Pair<Int, Int> {
        val m = Regex("""^\s*(\d{1,2})(?:[:.h](\d{2}))?\s*([ap])?\.?\s*m?\.?\s*$""", RegexOption.IGNORE_CASE).find(s)
            ?: throw ActionException("time \"$s\" isn't a time of day like 07:30")
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        when (m.groupValues[3].lowercase()) {
            "p" -> if (h < 12) h += 12
            "a" -> if (h == 12) h = 0
        }
        if (h !in 0..23 || min !in 0..59) throw ActionException("time \"$s\" isn't a time of day like 07:30")
        return h to min
    }

    private val DAY_NAMES = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")

    /** The repeat text as given (`repeat`; `days` read the same), or "" (= rings once, owner: no repeats unless asked). */
    private fun repeatText(a: JsonObject): String = when (val d = a["repeat"] ?: a["days"]) {
        null -> ""
        is JsonArray -> d.joinToString(", ") { it.jsonPrimitive.content }
        else -> d.jsonPrimitive.content
    }.trim()

    /** "mon, wed", "every monday and friday", "weekdays", "weekends", "every day" → java.util.Calendar days (Sunday = 1). */
    fun parseDays(text: String): List<Int> {
        val raw = text.lowercase(Locale.ROOT).replace("every day", "daily").split(',', ';', ' ', '/')
            .map { it.trim() }.filter { it.isNotBlank() && it !in setOf("every", "each", "on", "and", "&", "repeat", "repeats", "repeating") }
        val out = sortedSetOf<Int>()
        for (w in raw) when {
            w in setOf("weekdays", "workdays", "weekday", "workday") -> out += 2..6
            w in setOf("weekends", "weekend") -> out += listOf(1, 7)
            w in setOf("daily", "everyday", "all") -> out += 1..7
            w.length >= 3 && DAY_NAMES.indexOf(w.take(3)) >= 0 -> out += DAY_NAMES.indexOf(w.take(3)) + 1
            w in setOf("none", "once", "no", "never") -> {}
            else -> throw ActionException("repeat \"$text\" isn't a set of weekdays (mon … sun, weekdays, weekends, every day)")
        }
        return out.toList()
    }

    /**
     * The day and the repeats an alarm was asked for (owner: "unless I ask them to repeat … they should not"; "I can also
     * specify the date"; "for repeating alarms specifying the date does not make sense"). A day put in `repeat` ("today",
     * "tomorrow", "3 january": the model mixes them up) counts as the date.
     */
    private fun dateAndDays(a: JsonObject, dateKey: String, now: java.time.ZonedDateTime): Pair<java.time.LocalDate?, List<Int>?> {
        var rep = repeatText(a)
        var dateText = a.strOrNull(dateKey)?.trim().orEmpty()
        if (rep.isNotEmpty() && dateText.isEmpty() && !rep.lowercase().let { it.startsWith("every") || it.startsWith("each") || it.endsWith("s") } &&
            Regex("""\d|today|tonight|tomorrow""", RegexOption.IGNORE_CASE).containsMatchIn(rep) && jav.dcm.AlarmTimes.isDate(rep)) { dateText = rep; rep = "" }
        val days = if (rep.isEmpty()) null else parseDays(rep)
        val date = dateText.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("none", "next") }?.let { t ->
            runCatching { jav.dcm.AlarmTimes.parseDate(now, t) }.getOrElse { throw ActionException(it.message ?: "bad date") }
        }
        if (date != null && !days.isNullOrEmpty()) throw ActionException("a repeating alarm has no date: give either the date or the repeat days")
        return date to days
    }

    private fun hhmm(h: Int, m: Int) = "%02d:%02d".format(h, m)
    private fun daysText(days: List<Int>) = when (days.toSet()) {
        emptySet<Int>() -> "once"
        (1..7).toSet() -> "every day"
        (2..6).toSet() -> "weekdays"
        setOf(1, 7) -> "weekends"
        else -> days.joinToString(", ") { DAY_NAMES[it - 1] }
    }

    // ---------------------------------------------------------------- the clock app

    private suspend fun set(ctx: Context, h: Int, m: Int, label: String, days: List<Int>, vibrate: Boolean?): Map<String, Any?> {
        val i = Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        var am = "-a ${AlarmClock.ACTION_SET_ALARM} --ei ${AlarmClock.EXTRA_HOUR} $h --ei ${AlarmClock.EXTRA_MINUTES} $m --ez ${AlarmClock.EXTRA_SKIP_UI} true"
        if (label.isNotBlank()) { i.putExtra(AlarmClock.EXTRA_MESSAGE, label); am += " --es ${AlarmClock.EXTRA_MESSAGE} ${shellQuote(label)}" }
        if (days.isNotEmpty()) { i.putExtra(AlarmClock.EXTRA_DAYS, ArrayList(days)); am += " --eial ${AlarmClock.EXTRA_DAYS} ${days.joinToString(",")}" }
        if (vibrate != null) { i.putExtra(AlarmClock.EXTRA_VIBRATE, vibrate); am += " --ez ${AlarmClock.EXTRA_VIBRATE} $vibrate" }
        return ctx.openActivity(i, am, "Set the alarm at ${hhmm(h, m)}")
    }

    private suspend fun dismiss(ctx: Context, hour: Int?, minute: Int?, label: String?, all: Boolean): Map<String, Any?> {
        val i = Intent(AlarmClock.ACTION_DISMISS_ALARM)
        var am = "-a ${AlarmClock.ACTION_DISMISS_ALARM}"
        when {
            all -> { i.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_ALL)
                am += " --es ${AlarmClock.EXTRA_ALARM_SEARCH_MODE} ${AlarmClock.ALARM_SEARCH_MODE_ALL}" }
            hour != null -> {
                val pm = hour >= 12
                // A 24 h EXTRA_HOUR plus IS_PM: clocks read one or the other.
                i.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_TIME).putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute ?: 0).putExtra(AlarmClock.EXTRA_IS_PM, pm)
                am += " --es ${AlarmClock.EXTRA_ALARM_SEARCH_MODE} ${AlarmClock.ALARM_SEARCH_MODE_TIME} --ei ${AlarmClock.EXTRA_HOUR} $hour" +
                    " --ei ${AlarmClock.EXTRA_MINUTES} ${minute ?: 0} --ez ${AlarmClock.EXTRA_IS_PM} $pm"
            }
            label != null -> { i.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_LABEL).putExtra(AlarmClock.EXTRA_MESSAGE, label)
                am += " --es ${AlarmClock.EXTRA_ALARM_SEARCH_MODE} ${AlarmClock.ALARM_SEARCH_MODE_LABEL} --es ${AlarmClock.EXTRA_MESSAGE} ${shellQuote(label)}" }
            else -> throw ActionException("say which alarm: its time, its label, or all: true")
        }
        return ctx.openActivity(i, am, "Delete an alarm")
    }

    private fun vibrateArg(a: JsonObject): Boolean? = when (a.strOrNull("vibrate")?.trim()?.lowercase()) {
        "true", "yes", "on" -> true
        "false", "no", "off" -> false
        else -> null
    }

    /**
     * Sets the alarm: on [date] (once), or the next time [h]:[m] comes (once or on [days]). A date more than a day away is kept
     * and put in the clock app the day before (`Later`); one that is already past is refused.
     */
    private suspend fun place(ctx: Context, now: java.time.ZonedDateTime, h: Int, m: Int, label: String, days: List<Int>,
                              date: java.time.LocalDate?, vibrate: Boolean?): Map<String, Any?> {
        val next = jav.dcm.AlarmTimes.nextRing(now, h, m, days)
        val ring = date?.atTime(h, m)?.atZone(now.zone) ?: next
        if (!ring.isAfter(now)) throw ActionException("${jav.dcm.AlarmTimes.whenText(now, ring)} is already past")
        val info = mapOf("set" to hhmm(h, m), "label" to label.ifBlank { null }, "repeats" to daysText(days),
            "rings" to jav.dcm.AlarmTimes.whenText(now, ring), "in" to jav.dcm.AlarmTimes.inWords(java.time.Duration.between(now, ring).toMillis()),
            "clockApp" to appName(ctx, handler(ctx, AlarmClock.ACTION_SET_ALARM)))
        if (date != null && ring.isAfter(next)) {
            saveLater(ctx, later(ctx).filterNot { it.at == ring.toInstant().toEpochMilli() && it.label.equals(label, true) } +
                Later(ring.toInstant().toEpochMilli(), h, m, label, vibrate))
            return info + ("note" to "kept by Jav: it goes into the clock app the day before")
        }
        val r = set(ctx, h, m, label, days, vibrate)
        saveMine(ctx, mine(ctx).filterNot { it.hour == h && it.minute == m && it.label.equals(label, true) } + Set(h, m, label, days))
        return info + ("note" to r["via"].takeIf { r["opened"] == false })
    }

    // ---------------------------------------------------------------- actions

    /** Why [verb] can't run on this phone, or null. */
    fun unavailable(ctx: Context, verb: String): String? = when (verb) {
        "createalarm" -> if (canCreate(ctx)) null else "the clock app doesn't take new alarms from other apps"
        "deletealarm" -> if (canDismiss(ctx)) null else "the clock app doesn't let other apps delete alarms"
        "editalarm" -> if (canCreate(ctx) && canDismiss(ctx)) null else "the clock app doesn't let other apps change alarms"
        else -> null
    }

    fun actions(ctx: Context) = run { scheduleLater(ctx) }.let { actionMap(ctx) }

    private fun actionMap(ctx: Context) = mapOf(
        "viewalarms" to act { _ ->
            val next = ctx.getSystemService(AlarmManager::class.java)?.nextAlarmClock
            val now = java.time.ZonedDateTime.now()
            val at = next?.let { Instant.ofEpochMilli(it.triggerTime).atZone(ZoneId.systemDefault()) }
            val fromApp = next?.showIntent?.creatorPackage
            // When each rings and how long until then (owner: "tell me in how many hours it will ring").
            fun ring(t: java.time.ZonedDateTime) = mapOf("rings" to jav.dcm.AlarmTimes.whenText(now, t),
                "in" to jav.dcm.AlarmTimes.inWords(java.time.Duration.between(now, t).toMillis()))
            result(
                "next" to at?.let { mapOf("time" to it.format(DateTimeFormatter.ofPattern("HH:mm")), "app" to appName(ctx, fromApp)) + ring(it) },
                "setByJav" to mine(ctx).map { s -> s to jav.dcm.AlarmTimes.nextRing(now, s.hour, s.minute, s.days) }.sortedBy { it.second }
                    .map { (s, t) -> mapOf("time" to hhmm(s.hour, s.minute), "label" to s.label.ifBlank { null }, "repeats" to daysText(s.days)) + ring(t) },
                "later" to later(ctx).map { l -> val t = Instant.ofEpochMilli(l.at).atZone(ZoneId.systemDefault())
                    mapOf("time" to hhmm(l.hour, l.minute), "label" to l.label.ifBlank { null }, "repeats" to "once") + ring(t) },
                "note" to "Android lets other apps see only the next alarm; `later` are alarms for a later day, put in the clock app the day before; alarms set in the clock app by hand aren't listed here. " +
                    "setByJav may be out of date if they were changed in the clock app.",
                "clockApp" to appName(ctx, handler(ctx, AlarmClock.ACTION_SET_ALARM)),
            )
        },
        "createalarm" to act { a ->
            val (h, m) = parseTime(a.strOrNull("time") ?: throw ActionException("missing argument \"time\" (like 07:30)"))
            val label = a.strOrNull("label")?.trim().orEmpty()
            val now = java.time.ZonedDateTime.now()
            val (date, d) = dateAndDays(a, "date", now)
            val days = d.orEmpty()
            val vibrate = vibrateArg(a)
            result(*place(ctx, now, h, m, label, days, date, vibrate).toList().toTypedArray())
        },
        "deletealarm" to act { a ->
            val all = a.boolOr("all", false)
            val t = a.strOrNull("time")?.takeIf { it.isNotBlank() }?.let(::parseTime)
            val label = a.strOrNull("label")?.trim()?.takeIf { it.isNotEmpty() }
            if (!all && t == null && label == null) throw ActionException("say which alarm: its time, its label, or all: true")
            fun hits(hh: Int, mm: Int, l: String) = (t == null || (hh == t.first && mm == t.second)) && (label == null || l.equals(label, true))
            val kept = later(ctx)
            val laterHits = if (all) kept else kept.filter { hits(it.hour, it.minute, it.label) }
            if (laterHits.isNotEmpty()) saveLater(ctx, kept - laterHits.toSet())
            // Only kept for a later day (not in the clock app yet): nothing to dismiss there.
            val inClock = all || mine(ctx).any { hits(it.hour, it.minute, it.label) } || laterHits.isEmpty()
            val r = if (inClock) dismiss(ctx, t?.first, t?.second, label, all) else emptyMap()
            forget(ctx, t?.first, t?.second, label, all)
            result("deleted" to when { all -> "every alarm"; t != null -> hhmm(t.first, t.second); else -> label }, "via" to r["via"],
                "note" to "the clock app may ask on screen which alarm, when several match".takeIf { inClock })
        },
        "editalarm" to act { a ->
            val old = a.strOrNull("time")?.takeIf { it.isNotBlank() }?.let(::parseTime)
            val oldLabel = a.strOrNull("label")?.trim()?.takeIf { it.isNotEmpty() }
            if (old == null && oldLabel == null) throw ActionException("say which alarm to change: its time or its label")
            fun hits(hh: Int, mm: Int, l: String) = (old == null || (hh == old.first && mm == old.second)) && (oldLabel == null || l.equals(oldLabel, true))
            val known = mine(ctx).firstOrNull { hits(it.hour, it.minute, it.label) }
            val keptOld = later(ctx).firstOrNull { hits(it.hour, it.minute, it.label) }
            val (h, m) = a.strOrNull("newTime")?.takeIf { it.isNotBlank() }?.let(::parseTime) ?: old
                ?: known?.let { it.hour to it.minute } ?: keptOld?.let { it.hour to it.minute }
                ?: throw ActionException("missing \"newTime\": the alarm's current time isn't known")
            val label = a.strOrNull("newLabel")?.trim()?.takeIf { it.isNotEmpty() } ?: oldLabel ?: known?.label ?: keptOld?.label.orEmpty()
            val now = java.time.ZonedDateTime.now()
            val (date0, d) = dateAndDays(a, "newDate", now)
            // No new repeat given keeps the old one's ("once" clears them); no new date keeps a kept alarm's day.
            val days = d ?: known?.days.orEmpty()
            val date = date0 ?: if (d == null && keptOld != null) Instant.ofEpochMilli(keptOld.at).atZone(ZoneId.systemDefault()).toLocalDate() else null
            if (keptOld != null) saveLater(ctx, later(ctx) - keptOld)
            if (keptOld == null || known != null) dismiss(ctx, old?.first, old?.second, if (old == null) oldLabel else null, all = false)
            forget(ctx, old?.first, old?.second, oldLabel, all = false)
            result(*(place(ctx, now, h, m, label, days, date, keptOld?.vibrate) +
                ("was" to (old?.let { hhmm(it.first, it.second) } ?: oldLabel))).toList().toTypedArray())
        },
    )
}

/** Puts the alarms Jav kept for a later day into the clock app once they're within a day (PhoneAlarms.catchUp); a reboot reschedules. */
class AlarmLater : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) { PhoneAlarms.scheduleLater(app); return }
        val done = goAsync()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try { PhoneAlarms.catchUp(app) } finally { done.finish() }
        }
    }
}

/**
 * Timers in the clock app (owner: "start timer/stopwatch too"): SET_TIMER with EXTRA_SKIP_UI. Other apps can't read the clock's
 * timers, so viewtimers lists the ones Jav set (prefs "dcm_alarms" "timers"; stale if changed in the clock app). Android lets
 * other apps stop only a ringing timer (DISMISS_TIMER): for a running one stoptimer opens the clock's timers (SHOW_TIMERS).
 */
object PhoneTimers {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dcm_alarms", Context.MODE_PRIVATE)
    private class T(val endsAt: Long, val label: String, val lengthSec: Long)

    private fun mine(ctx: Context): List<T> = runCatching {
        (Json.parseToJsonElement(prefs(ctx).getString("timers", "[]")!!) as JsonArray).map { e ->
            val o = e as JsonObject
            T(o["endsAt"]!!.jsonPrimitive.content.toLong(), o["label"]?.jsonPrimitive?.content.orEmpty(), o["lengthSec"]!!.jsonPrimitive.content.toLong())
        }
    }.getOrDefault(emptyList())

    /** Kept until 10 minutes after they rang (a ringing one can still be stopped). */
    private fun save(ctx: Context, list: List<T>) {
        val now = System.currentTimeMillis()
        prefs(ctx).edit().putString("timers", JsonArray(list.filter { it.endsAt > now - 600_000 }.sortedBy { it.endsAt }.map { t ->
            JsonObject(mapOf("endsAt" to JsonPrimitive(t.endsAt), "label" to JsonPrimitive(t.label), "lengthSec" to JsonPrimitive(t.lengthSec)))
        }).toString()).apply()
    }

    private fun info(t: T, now: Long) = mapOf("label" to t.label.ifBlank { null }, "length" to jav.dcm.Lengths.text(t.lengthSec * 1000),
        "left" to if (t.endsAt > now) jav.dcm.Lengths.text(t.endsAt - now) else "done",
        "endsAt" to Instant.ofEpochMilli(t.endsAt).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ss")))

    fun unavailable(ctx: Context, verb: String): String? = when (verb) {
        "settimer" -> if (PhoneAlarms.handler(ctx, AlarmClock.ACTION_SET_TIMER) != null) null else "the clock app doesn't take timers from other apps"
        "stoptimer" -> if (PhoneAlarms.handler(ctx, AlarmClock.ACTION_DISMISS_TIMER) != null || PhoneAlarms.handler(ctx, AlarmClock.ACTION_SHOW_TIMERS) != null) null
            else "the clock app doesn't let other apps stop timers"
        else -> null
    }

    fun actions(ctx: Context) = mapOf(
        "settimer" to act { a ->
            val sec = jav.dcm.Lengths.parse(a.strOrNull("length") ?: throw ActionException("missing \"length\", like 10 minutes"))
            val label = a.strOrNull("label")?.trim().orEmpty()
            val i = Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, sec.toInt()).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            var am = "-a ${AlarmClock.ACTION_SET_TIMER} --ei ${AlarmClock.EXTRA_LENGTH} $sec --ez ${AlarmClock.EXTRA_SKIP_UI} true"
            if (label.isNotBlank()) { i.putExtra(AlarmClock.EXTRA_MESSAGE, label); am += " --es ${AlarmClock.EXTRA_MESSAGE} ${shellQuote(label)}" }
            val r = ctx.openActivity(i, am, "Start a ${jav.dcm.Lengths.text(sec * 1000)} timer")
            val now = System.currentTimeMillis()
            val t = T(now + sec * 1000, label, sec)
            save(ctx, mine(ctx) + t)
            result(*(info(t, now) + ("note" to r["via"].takeIf { r["opened"] == false })).toList().toTypedArray())
        },
        "viewtimers" to act { _ ->
            val now = System.currentTimeMillis()
            result("timers" to mine(ctx).map { info(it, now) }, "note" to "only the timers Jav set; ones changed in the clock app aren't seen")
        },
        "stoptimer" to act { a ->
            val now = System.currentTimeMillis()
            val label = a.strOrNull("label")?.trim()?.takeIf { it.isNotEmpty() }
            val all = a.boolOr("all", false)
            val list = mine(ctx)
            val hit = when {
                all -> list
                label != null -> list.filter { jav.dcm.SearchText.matches(it.label, label) }
                else -> listOfNotNull(list.filter { it.endsAt <= now }.maxByOrNull { it.endsAt } ?: list.minByOrNull { it.endsAt })
            }
            val ringing = hit.filter { it.endsAt <= now }
            val running = hit.filter { it.endsAt > now }
            if (ringing.isNotEmpty() || hit.isEmpty()) ctx.openActivity(Intent(AlarmClock.ACTION_DISMISS_TIMER), "-a ${AlarmClock.ACTION_DISMISS_TIMER}", "Stop the timer")
            save(ctx, list - ringing.toSet())
            if (running.isNotEmpty()) {
                ctx.openActivity(Intent(AlarmClock.ACTION_SHOW_TIMERS), "-a ${AlarmClock.ACTION_SHOW_TIMERS}", "Show the timers")
                result("stopped" to ringing.map { info(it, now) }, "stillRunning" to running.map { info(it, now) },
                    "note" to "Android doesn't let other apps cancel a running timer: the clock app's timers are open on the phone, cancel it there")
            } else result("stopped" to ringing.map { info(it, now) }.ifEmpty { null }, "note" to "a ringing timer was stopped".takeIf { hit.isEmpty() })
        },
    )
}
