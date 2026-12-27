package jav.dcm.android

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import jav.dcm.ActionException
import jav.dcm.act
import jav.dcm.intOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The phone's calendar (owner: "view events, edit them, delete them", as complete as the tasks): Android's
 * CalendarContract, so every calendar the phone syncs (Google, DAVx5, Samsung). Capability `calendar`: viewcalendars,
 * viewevents, viewevent, createevent, editevent, deleteevent (owner's names); reminders are a list per event ("10m, 1h, 1d" before it), added, removed or replaced.
 * Dates are local "YYYY-MM-DD" (all day) or "YYYY-MM-DDTHH:MM".
 */
object PhoneCalendar {
    data class Cal(val id: Long, val name: String, val account: String, val writable: Boolean, val visible: Boolean, val primary: Boolean)
    private data class Ev(val id: Long, val calendarId: Long, val title: String, val begin: Long, val end: Long, val allDay: Boolean,
                          val location: String?, val notes: String?, val recurring: Boolean)

    private val zone get() = ZoneId.systemDefault()
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dcm_calendar", Context.MODE_PRIVATE)
    /** The calendar new events go to (owner: picked in Javy's Settings); 0 = not picked. */
    fun defaultCalendar(ctx: Context): Long = prefs(ctx).getLong("default", 0L)
    fun setDefaultCalendar(ctx: Context, id: Long) = prefs(ctx).edit().putLong("default", id).apply()

    fun calendars(ctx: Context): List<Cal> {
        val out = mutableListOf<Cal>()
        runCatching {
            ctx.contentResolver.query(Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME,
                Calendars.CALENDAR_ACCESS_LEVEL, Calendars.VISIBLE, Calendars.IS_PRIMARY), null, null, null)?.use { c ->
                while (c.moveToNext()) out += Cal(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty(),
                    c.getInt(3) >= Calendars.CAL_ACCESS_CONTRIBUTOR, c.getInt(4) != 0, !c.isNull(5) && c.getInt(5) != 0)
            }
        }
        return out
    }
    fun writableCalendars(ctx: Context) = calendars(ctx).filter { it.writable }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() || it == ' ' }.replace(Regex(" +"), " ").trim()
    private fun given(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("none", "all", "any") }

    private fun namedCalendar(ctx: Context, n: String, writable: Boolean): Cal {
        val all = calendars(ctx).filter { !writable || it.writable }
        return all.firstOrNull { norm(it.name) == norm(n) } ?: all.firstOrNull { norm(it.name).contains(norm(n)) }
            ?: all.firstOrNull { norm(it.account).contains(norm(n)) }
            ?: throw ActionException("no calendar called \"$n\" (calendars: ${all.joinToString { it.name }})")
    }

    /** Where a new event goes: the one named, else the one picked in Settings, else the primary writable one. */
    private fun calendarFor(ctx: Context, named: String?): Cal {
        given(named)?.let { return namedCalendar(ctx, it, writable = true) }
        val all = writableCalendars(ctx)
        defaultCalendar(ctx).takeIf { it != 0L }?.let { id -> all.firstOrNull { it.id == id }?.let { return it } }
        return all.firstOrNull { it.primary && it.visible } ?: all.firstOrNull { it.visible } ?: all.firstOrNull()
            ?: throw ActionException("no calendar on this phone can take new events")
    }

    /** "2026-12-27" → (ms at local midnight, all day) · "2026-12-27T17:00" → (ms, false). */
    private fun parse(s: String): Pair<Long, Boolean> {
        val t = s.trim().replace(' ', 'T')
        // Lenient (owner's log: a brain asked for 2026-12-33): days past the month's end roll over.
        runCatching { return LocalDate.parse(t, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(java.time.format.ResolverStyle.LENIENT)).atStartOfDay(zone).toInstant().toEpochMilli() to true }
        runCatching { return LocalDateTime.parse(if (t.count { it == ':' } == 1) "$t:00" else t, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.withResolverStyle(java.time.format.ResolverStyle.LENIENT)).atZone(zone).toInstant().toEpochMilli() to false }
        throw ActionException("can't read the date \"$s\": use YYYY-MM-DD or YYYY-MM-DDTHH:MM")
    }

    private fun fmt(ms: Long, allDay: Boolean): String = if (allDay)
        Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate().toString()   // all-day events are stored at UTC midnight
    else Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))

    /** Local midnight of an all-day date → the UTC midnight Android stores all-day events at. */
    private fun utcDay(localMs: Long) = Instant.ofEpochMilli(localMs).atZone(zone).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    /** "10m", "10 minutes", "1h", "1 hour", "2d", "1 week", "at start" / "0" → minutes before. */
    private fun minutes(s: String): Int {
        val t = s.trim().lowercase()
        if (t in setOf("0", "at start", "when it starts", "at the start", "on time")) return 0
        val m = Regex("""^(\d+(?:\.\d+)?)\s*([a-z]*)""").find(t) ?: throw ActionException("can't read the reminder \"$s\": use 10m, 1h, 1d")
        val n = m.groupValues[1].toDouble()
        val per = when (m.groupValues[2].trimEnd('s')) { "", "m", "min", "minute", "mins" -> 1; "h", "hr", "hour" -> 60; "d", "day" -> 1440; "w", "week" -> 10080
            else -> throw ActionException("can't read the reminder \"$s\": use 10m, 1h, 1d") }
        return (n * per).toInt()
    }
    private fun minutesList(s: String?) = s?.split(Regex("[,;]| and ")).orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.map(::minutes).distinct()
    private fun label(min: Int) = when { min == 0 -> "at start"; min % 10080 == 0 -> "${min / 10080}w"; min % 1440 == 0 -> "${min / 1440}d"
        min % 60 == 0 -> "${min / 60}h"; else -> "${min}m" } + if (min == 0) "" else " before"

    private fun reminders(ctx: Context, event: Long): List<Pair<Long, Int>> {
        val out = mutableListOf<Pair<Long, Int>>()
        ctx.contentResolver.query(Reminders.CONTENT_URI, arrayOf(Reminders._ID, Reminders.MINUTES), "${Reminders.EVENT_ID} = ?",
            arrayOf(event.toString()), null)?.use { c -> while (c.moveToNext()) out += c.getLong(0) to c.getInt(1) }
        return out
    }
    private fun addReminder(ctx: Context, event: Long, min: Int) {
        ctx.contentResolver.insert(Reminders.CONTENT_URI, ContentValues().apply {
            put(Reminders.EVENT_ID, event); put(Reminders.MINUTES, min); put(Reminders.METHOD, Reminders.METHOD_ALERT)
        })
        ctx.contentResolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, event), ContentValues().apply { put(Events.HAS_ALARM, 1) }, null, null)
    }
    private fun removeReminder(ctx: Context, id: Long) = ctx.contentResolver.delete(ContentUris.withAppendedId(Reminders.CONTENT_URI, id), null, null)

    /** Occurrences between [from] and [to] (recurring events once per occurrence), soonest first. */
    private fun instances(ctx: Context, from: Long, to: Long): List<Ev> {
        val uri = Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, from); ContentUris.appendId(it, to) }.build()
        val out = mutableListOf<Ev>()
        ctx.contentResolver.query(uri, arrayOf(Instances.EVENT_ID, Instances.CALENDAR_ID, Instances.TITLE, Instances.BEGIN, Instances.END,
            Instances.ALL_DAY, Instances.EVENT_LOCATION, Instances.DESCRIPTION, Instances.RRULE), null, null, "${Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext()) out += Ev(c.getLong(0), c.getLong(1), c.getString(2).orEmpty(), c.getLong(3), c.getLong(4), c.getInt(5) != 0,
                c.getString(6)?.takeIf { it.isNotBlank() }, c.getString(7)?.takeIf { it.isNotBlank() }, !c.getString(8).isNullOrBlank())
        } ?: throw ActionException("the calendar didn't answer")
        return out
    }

    private fun matches(e: Ev, q: String): Boolean {
        val words = norm(q).split(' ').filter { it.isNotEmpty() }
        val hay = norm(e.title + " " + (e.location ?: "") + " " + (e.notes ?: ""))
        return words.all { it in hay }
    }

    /** An event by its title (or a part of it) or id: the next one from now, else the latest past one (a year each way). */
    private fun resolve(ctx: Context, which: String, calendar: String?): Ev {
        val now = System.currentTimeMillis()
        val only = given(calendar)?.let { namedCalendar(ctx, it, writable = false) }
        val all = instances(ctx, now - 365L * 86_400_000, now + 365L * 86_400_000).filter { only == null || it.calendarId == only.id }
        which.trim().toLongOrNull()?.let { id -> all.firstOrNull { it.id == id }?.let { return it } }
        val exact = all.filter { norm(it.title) == norm(which) }
        val pool = exact.ifEmpty { all.filter { matches(it, which) } }.distinctBy { it.id }
        val pick = pool.filter { it.end >= now }.minByOrNull { it.begin } ?: pool.maxByOrNull { it.begin }
        val distinctTitles = pool.map { norm(it.title) }.distinct()
        return when {
            pick == null -> throw ActionException("no event matches \"$which\"")
            distinctTitles.size > 1 && exact.isEmpty() ->
                throw ActionException("several events match \"$which\": ${pool.take(6).joinToString { "\"${it.title}\" (${fmt(it.begin, it.allDay)})" }}. Which one?")
            else -> pick
        }
    }

    private fun Ev.map(ctx: Context, names: Map<Long, String>) = buildMap<String, Any?> {
        put("title", title); put("start", fmt(begin, allDay))
        if (!allDay) put("end", fmt(end, false)) else if (end - begin > 86_400_000) put("end", fmt(end - 86_400_000, true))
        if (allDay) put("all_day", true)
        location?.let { put("location", it) }
        notes?.let { put("notes", it.take(300)) }
        put("calendar", names[calendarId])
        reminders(ctx, id).map { label(it.second) }.takeIf { it.isNotEmpty() }?.let { put("reminders", it) }
        if (recurring) put("repeats", true)
    }

    /** Start / end / all-day into [v] from "start" and "end" ([old]: the event being changed, for a new start keeping its length). */
    private fun ContentValues.times(a: JsonObject, old: Ev?) {
        val start = a.strOrNull("start")?.trim()?.takeIf { it.isNotEmpty() }?.let(::parse)
        val end = a.strOrNull("end")?.trim()?.takeIf { it.isNotEmpty() }?.let(::parse)
        if (start == null && (end == null || old == null)) return
        val allDay = start?.second ?: old?.allDay ?: false
        val s = start?.first ?: old?.let { if (it.allDay) Instant.ofEpochMilli(it.begin).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli() else it.begin }!!
        val length = old?.let { it.end - it.begin } ?: if (allDay) 86_400_000L else 3_600_000L
        var e = end?.first?.let { if (allDay) it + 86_400_000L else it } ?: (s + length)
        if (e <= s) e = s + if (allDay) 86_400_000L else 3_600_000L
        put(Events.ALL_DAY, if (allDay) 1 else 0)
        if (allDay) { put(Events.DTSTART, utcDay(s)); put(Events.DTEND, utcDay(e - 1) + 86_400_000L); put(Events.EVENT_TIMEZONE, "UTC") }
        else { put(Events.DTSTART, s); put(Events.DTEND, e); put(Events.EVENT_TIMEZONE, zone.id) }
    }

    /** Text fields: empty = not given (the brain's grammar sends every key), "none" clears. */
    private fun ContentValues.texts(a: JsonObject) {
        a.strOrNull("title")?.trim()?.takeIf { it.isNotEmpty() }?.let { put(Events.TITLE, it) }
        a.strOrNull("location")?.trim()?.takeIf { it.isNotEmpty() }?.let { put(Events.EVENT_LOCATION, if (it == "none") "" else it) }
        a.strOrNull("notes")?.trim()?.takeIf { it.isNotEmpty() }?.let { put(Events.DESCRIPTION, if (it == "none") "" else it) }
    }

    fun actions(ctx: Context) = mapOf(
        // Every calendar on the phone, which can take events, and where new ones go.
        "viewcalendars" to act { _ ->
            val (all, target) = withContext(Dispatchers.IO) { calendars(ctx) to runCatching { calendarFor(ctx, null) }.getOrNull() }
            result("calendars" to all.map { c -> buildMap<String, Any?> {
                put("name", c.name); put("account", c.account)
                if (!c.writable) put("read_only", true)
                if (!c.visible) put("hidden", true)
                if (c.id == target?.id) put("new_events_go_here", true)
            } })
        },
        // from? to? (dates; default today … 7 days on), search?, calendar?
        "viewevents" to act { a ->
            val today = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            val from = a.strOrNull("from")?.trim()?.takeIf { it.isNotEmpty() }?.let { parse(it).first } ?: today
            val to = a.strOrNull("to")?.trim()?.takeIf { it.isNotEmpty() }?.let { val (ms, day) = parse(it); if (day) ms + 86_400_000L else ms }
                ?: (from + 7 * 86_400_000L)
            val q = a.strOrNull("search")?.trim().orEmpty()
            val only = withContext(Dispatchers.IO) { given(a.strOrNull("calendar"))?.let { namedCalendar(ctx, it, writable = false) } }
            val names = withContext(Dispatchers.IO) { calendars(ctx) }.associate { it.id to it.name }
            val hits = withContext(Dispatchers.IO) { instances(ctx, from, to) }
                .filter { (only == null || it.calendarId == only.id) && (q.isEmpty() || matches(it, q)) }
            result("events" to withContext(Dispatchers.IO) { hits.take(a.intOr("limit", 40).coerceIn(1, 100)).map { it.map(ctx, names) } },
                "total" to hits.size, "from" to fmt(from, false), "to" to fmt(to, false))
        },
        // event (its title), calendar? — one event, every detail (notes in full).
        "viewevent" to act { a ->
            val (ev, names) = withContext(Dispatchers.IO) { resolve(ctx, a.str("event"), a.strOrNull("calendar")) to calendars(ctx).associate { it.id to it.name } }
            val notes = ev.notes
            result("event" to withContext(Dispatchers.IO) { ev.map(ctx, names) + listOfNotNull(notes?.let { "notes" to it.take(3000) }) })
        },
        // title, start, end?, location?, notes?, reminders? ("10m, 1h"), calendar?
        "createevent" to act { a ->
            val title = a.str("title").trim().ifEmpty { throw ActionException("missing argument \"title\"") }
            val v = ContentValues().apply { texts(a); times(a, null) }
            if (!v.containsKey(Events.DTSTART)) throw ActionException("missing argument \"start\"")
            val cal = withContext(Dispatchers.IO) { calendarFor(ctx, a.strOrNull("calendar")) }
            v.put(Events.TITLE, title); v.put(Events.CALENDAR_ID, cal.id)
            val uri = withContext(Dispatchers.IO) { ctx.contentResolver.insert(Events.CONTENT_URI, v) } ?: throw ActionException("the calendar didn't save it")
            val id = ContentUris.parseId(uri)
            val mins = minutesList(a.strOrNull("reminders")?.takeIf { it.trim().lowercase() != "none" })
            withContext(Dispatchers.IO) { mins.forEach { addReminder(ctx, id, it) } }
            result("created" to title, "start" to a.str("start"), "calendar" to cal.name, "reminders" to mins.map(::label))
        },
        // event (its title), calendar? (only that one), then what changes: title?, start?, end?, location?, notes? ("none"
        // clears), move_to? (another calendar), reminders? (replace them all; "none" removes all), add_reminders?, remove_reminders?
        "editevent" to act { a ->
            val ev = withContext(Dispatchers.IO) { resolve(ctx, a.str("event"), a.strOrNull("calendar")) }
            val v = ContentValues().apply { texts(a); times(a, ev) }
            given(a.strOrNull("move_to"))?.let { n -> v.put(Events.CALENDAR_ID, withContext(Dispatchers.IO) { namedCalendar(ctx, n, writable = true) }.id) }
            val replace = a.strOrNull("reminders")?.trim()?.takeIf { it.isNotEmpty() }
            val add = minutesList(a.strOrNull("add_reminders"))
            val remove = a.strOrNull("remove_reminders")?.trim()?.takeIf { it.isNotEmpty() }
            if (v.size() == 0 && replace == null && add.isEmpty() && remove == null)
                throw ActionException("nothing to change: give title, start, end, location, notes, move_to or reminders")
            withContext(Dispatchers.IO) {
                if (v.size() > 0 && ctx.contentResolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, ev.id), v, null, null) == 0)
                    throw ActionException("the calendar didn't change \"${ev.title}\" (a read-only calendar?)")
                val have = reminders(ctx, ev.id)
                when {
                    replace != null -> { have.forEach { removeReminder(ctx, it.first) }
                        if (replace.lowercase() != "none") minutesList(replace).forEach { addReminder(ctx, ev.id, it) } }
                    remove != null -> { val gone = if (remove.lowercase() in setOf("all", "every", "everything")) have.map { it.second } else minutesList(remove)
                        have.filter { it.second in gone }.forEach { removeReminder(ctx, it.first) } }
                }
                val now = reminders(ctx, ev.id).map { it.second }
                add.filter { it !in now }.forEach { addReminder(ctx, ev.id, it) }
            }
            result("changed" to ev.title, "repeats" to ev.recurring, "reminders" to withContext(Dispatchers.IO) { reminders(ctx, ev.id) }.map { label(it.second) },
                "fields" to v.keySet().sorted())
        },
        // event (its title), calendar? — the whole event (every occurrence of a repeating one).
        "deleteevent" to act { a ->
            val ev = withContext(Dispatchers.IO) { resolve(ctx, a.str("event"), a.strOrNull("calendar")) }
            val n = withContext(Dispatchers.IO) { ctx.contentResolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, ev.id), null, null) }
            if (n == 0) throw ActionException("the calendar didn't delete \"${ev.title}\" (a read-only calendar?)")
            result("deleted" to ev.title, "start" to fmt(ev.begin, ev.allDay), "repeats" to ev.recurring)
        },
    )

    @Suppress("unused") private val keep = CalendarContract.AUTHORITY
}
