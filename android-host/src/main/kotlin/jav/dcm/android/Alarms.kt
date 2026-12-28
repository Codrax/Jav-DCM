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

    /** "mon, wed", ["monday","friday"], "weekdays", "weekends", "every day" → java.util.Calendar days (Sunday = 1). */
    fun parseDays(a: JsonObject): List<Int> {
        val raw = when (val d = a["days"]) {
            null -> return emptyList()
            is JsonArray -> d.map { it.jsonPrimitive.content }
            else -> d.jsonPrimitive.content.split(',', ';', ' ', '/').filter { it.isNotBlank() }
        }.map { it.trim().lowercase(Locale.ROOT) }
        val out = sortedSetOf<Int>()
        for (w in raw) when {
            w in setOf("weekdays", "workdays") -> out += 2..6
            w in setOf("weekends", "weekend") -> out += listOf(1, 7)
            w in setOf("daily", "everyday", "every", "day", "all") -> out += 1..7
            w.length >= 3 && DAY_NAMES.indexOf(w.take(3)) >= 0 -> out += DAY_NAMES.indexOf(w.take(3)) + 1
            w.isEmpty() || w in setOf("none", "once") -> {}
            else -> throw ActionException("day \"$w\" isn't a weekday (mon … sun, weekdays, weekends)")
        }
        return out.toList()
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

    // ---------------------------------------------------------------- actions

    /** Why [verb] can't run on this phone, or null. */
    fun unavailable(ctx: Context, verb: String): String? = when (verb) {
        "createalarm" -> if (canCreate(ctx)) null else "the clock app doesn't take new alarms from other apps"
        "deletealarm" -> if (canDismiss(ctx)) null else "the clock app doesn't let other apps delete alarms"
        "editalarm" -> if (canCreate(ctx) && canDismiss(ctx)) null else "the clock app doesn't let other apps change alarms"
        else -> null
    }

    fun actions(ctx: Context) = mapOf(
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
                "note" to "Android lets other apps see only the next alarm; alarms set in the clock app by hand aren't listed here. " +
                    "setByJav may be out of date if they were changed in the clock app.",
                "clockApp" to appName(ctx, handler(ctx, AlarmClock.ACTION_SET_ALARM)),
            )
        },
        "createalarm" to act { a ->
            val (h, m) = parseTime(a.strOrNull("time") ?: throw ActionException("missing argument \"time\" (like 07:30)"))
            val label = a.strOrNull("label")?.trim().orEmpty()
            val days = parseDays(a)
            val r = set(ctx, h, m, label, days, a.strOrNull("vibrate")?.trim()?.lowercase()?.toBooleanStrictOrNull())
            saveMine(ctx, mine(ctx).filterNot { it.hour == h && it.minute == m && it.label.equals(label, true) } + Set(h, m, label, days))
            val now = java.time.ZonedDateTime.now()
            val t = jav.dcm.AlarmTimes.nextRing(now, h, m, days)
            result("set" to hhmm(h, m), "label" to label.ifBlank { null }, "repeats" to daysText(days),
                "rings" to jav.dcm.AlarmTimes.whenText(now, t), "in" to jav.dcm.AlarmTimes.inWords(java.time.Duration.between(now, t).toMillis()),
                "clockApp" to appName(ctx, handler(ctx, AlarmClock.ACTION_SET_ALARM)), "note" to r["via"].takeIf { r["opened"] == false })
        },
        "deletealarm" to act { a ->
            val all = a.boolOr("all", false)
            val t = a.strOrNull("time")?.takeIf { it.isNotBlank() }?.let(::parseTime)
            val label = a.strOrNull("label")?.trim()?.takeIf { it.isNotEmpty() }
            val r = dismiss(ctx, t?.first, t?.second, label, all)
            forget(ctx, t?.first, t?.second, label, all)
            result("deleted" to when { all -> "every alarm"; t != null -> hhmm(t.first, t.second); else -> label }, "via" to r["via"],
                "note" to "the clock app may ask on screen which alarm, when several match")
        },
        "editalarm" to act { a ->
            val old = a.strOrNull("time")?.takeIf { it.isNotBlank() }?.let(::parseTime)
            val oldLabel = a.strOrNull("label")?.trim()?.takeIf { it.isNotEmpty() }
            if (old == null && oldLabel == null) throw ActionException("say which alarm to change: its time or its label")
            val known = mine(ctx).firstOrNull { s -> (old == null || (s.hour == old.first && s.minute == old.second)) && (oldLabel == null || s.label.equals(oldLabel, true)) }
            val (h, m) = a.strOrNull("newTime")?.takeIf { it.isNotBlank() }?.let(::parseTime) ?: old ?: known?.let { it.hour to it.minute }
                ?: throw ActionException("missing \"newTime\": the alarm's current time isn't known")
            val label = a.strOrNull("newLabel")?.trim() ?: oldLabel ?: known?.label.orEmpty()
            // An empty `days` (the brain sends every key) keeps the repeats; "once" clears them.
            val days = if (a["days"] is JsonArray || !a.strOrNull("days").isNullOrBlank()) parseDays(a) else known?.days.orEmpty()
            dismiss(ctx, old?.first, old?.second, if (old == null) oldLabel else null, all = false)
            forget(ctx, old?.first, old?.second, oldLabel, all = false)
            set(ctx, h, m, label, days, null)
            saveMine(ctx, mine(ctx) + Set(h, m, label, days))
            val now = java.time.ZonedDateTime.now()
            val t = jav.dcm.AlarmTimes.nextRing(now, h, m, days)
            result("was" to (old?.let { hhmm(it.first, it.second) } ?: oldLabel), "now" to hhmm(h, m), "label" to label.ifBlank { null }, "repeats" to daysText(days),
                "rings" to jav.dcm.AlarmTimes.whenText(now, t), "in" to jav.dcm.AlarmTimes.inWords(java.time.Duration.between(now, t).toMillis()))
        },
    )
}
