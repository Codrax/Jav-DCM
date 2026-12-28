package jav.dcm

import java.time.DayOfWeek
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
