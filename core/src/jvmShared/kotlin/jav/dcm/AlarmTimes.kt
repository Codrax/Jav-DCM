package jav.dcm

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * When an alarm rings next and how far away that is (owner: "when asking what alarms I have, also tell me in how many
 * hours it will ring"). Days are java.util.Calendar's (Sunday = 1 … Saturday = 7), as Android's AlarmClock takes them.
 */
object AlarmTimes {
    /** The next time [hour]:[minute] comes after [now] on one of [days] (none = once: today if still ahead, else tomorrow). */
    fun nextRing(now: ZonedDateTime, hour: Int, minute: Int, days: List<Int> = emptyList()): ZonedDateTime {
        val today = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        for (d in 0..7) {
            val t = today.plusDays(d.toLong())
            if (!t.isAfter(now)) continue
            if (days.isEmpty() || calendarDay(t.dayOfWeek) in days) return t
        }
        return today.plusDays(1)
    }

    private fun calendarDay(d: DayOfWeek) = d.value % 7 + 1

    private val WEEKDAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
    private val MONTHS = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
    private fun month(w: String) = MONTHS.indexOfFirst { w.length >= 3 && it.startsWith(w) }.takeIf { it >= 0 }?.plus(1)

    /** Whether [s] names a day (a date, not a repeat): today, tomorrow, monday, 3 january, 2027-01-03, 3.1, in 5 days. */
    fun isDate(s: String) = runCatching { parseDate(ZonedDateTime.now(), s) }.isSuccess

    /**
     * The day an alarm is for (owner: "I can also specify the date"): "today", "tomorrow", "the day after tomorrow", "monday" /
     * "on monday" / "next monday" (the next one after today), "in 3 days", "3 january", "january 3rd 2027", "the 5th",
     * "2027-01-03", "3.1", "3/1/2027" (day first). A date without a year that has passed this year is next year's.
     */
    fun parseDate(now: ZonedDateTime, s: String): LocalDate {
        val x = s.trim().lowercase(Locale.ROOT).replace(Regex("""^(?:on|for)\s+"""), "").replace(Regex("""\s+"""), " ").trim().trimEnd('.', ',')
        val today = now.toLocalDate()
        fun bad(): Nothing = throw IllegalArgumentException("\"$s\" isn't a day like today, tomorrow, monday or 3 january")
        when (x) {
            "today", "tonight", "this morning", "this evening", "this afternoon" -> return today
            "tomorrow", "tomorrow morning", "tomorrow evening", "tomorrow night", "tomorrow afternoon" -> return today.plusDays(1)
            "the day after tomorrow", "day after tomorrow", "overmorrow" -> return today.plusDays(2)
        }
        Regex("""^in (\d{1,3}) days?$""").find(x)?.let { return today.plusDays(it.groupValues[1].toLong()) }
        Regex("""^(?:next |this |coming |the coming )?(\w+)$""").find(x)?.let { m ->
            val i = WEEKDAYS.indexOfFirst { w -> m.groupValues[1].length >= 3 && w.startsWith(m.groupValues[1]) }
            if (i >= 0) { var d = today.plusDays(1); while (d.dayOfWeek.value != i + 1) d = d.plusDays(1); return d }
        }
        fun ymd(y: Int?, mo: Int, d: Int): LocalDate {
            val v = runCatching { LocalDate.of(y ?: today.year, mo, d) }.getOrElse { bad() }
            return if (y == null && v.isBefore(today)) v.plusYears(1) else v
        }
        Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})$""").find(x)?.let { m -> return ymd(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }
        Regex("""^(\d{1,2})[./](\d{1,2})(?:[./](\d{2,4}))?$""").find(x)?.let { m ->
            val y = m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt()?.let { if (it < 100) it + 2000 else it }
            return ymd(y, m.groupValues[2].toInt(), m.groupValues[1].toInt())
        }
        val ord = """(\d{1,2})(?:st|nd|rd|th)?"""
        Regex("""^(?:the )?$ord(?: of)? ([a-z]+)(?:,? (\d{4}))?$""").find(x)?.let { m ->
            val mo = month(m.groupValues[2]) ?: bad()
            return ymd(m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt(), mo, m.groupValues[1].toInt())
        }
        Regex("""^([a-z]+) (?:the )?$ord(?:,? (\d{4}))?$""").find(x)?.let { m ->
            month(m.groupValues[1])?.let { mo -> return ymd(m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt(), mo, m.groupValues[2].toInt()) }
        }
        Regex("""^the $ord$""").find(x)?.let { m ->
            val d = m.groupValues[1].toInt()
            var v = runCatching { today.withDayOfMonth(d) }.getOrNull()
            if (v == null || v.isBefore(today)) v = runCatching { today.plusMonths(1).withDayOfMonth(d) }.getOrElse { bad() }
            return v!!
        }
        bad()
    }


    /** "2 hours 20 minutes", "45 minutes", "1 day 3 hours", "less than a minute". */
    fun inWords(ms: Long): String {
        val min = (ms + 59_999) / 60_000
        if (min <= 0) return "less than a minute"
        val d = min / 1440; val h = (min % 1440) / 60; val m = min % 60
        fun n(v: Long, w: String) = "$v $w" + if (v == 1L) "" else "s"
        return when {
            d > 0 -> listOfNotNull(n(d, "day"), h.takeIf { it > 0 }?.let { n(it, "hour") }).joinToString(" ")
            h > 0 -> listOfNotNull(n(h, "hour"), m.takeIf { it > 0 }?.let { n(it, "minute") }).joinToString(" ")
            else -> n(m, "minute")
        }
    }

    /** "today at 07:00", "tomorrow at 07:00", "Monday 29 December at 07:00". */
    fun whenText(now: ZonedDateTime, t: ZonedDateTime): String {
        val hm = t.format(DateTimeFormatter.ofPattern("HH:mm"))
        val days = java.time.temporal.ChronoUnit.DAYS.between(now.toLocalDate(), t.toLocalDate())
        return when (days) {
            0L -> "today at $hm"
            1L -> "tomorrow at $hm"
            else -> t.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH)) + " at $hm"
        }
    }
}
