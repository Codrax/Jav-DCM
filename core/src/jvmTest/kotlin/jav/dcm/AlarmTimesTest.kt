package jav.dcm

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class AlarmTimesTest {
    private val zone = ZoneId.of("Europe/Bucharest")
    // Monday 28 December 2026, 04:40.
    private val now = ZonedDateTime.of(2026, 12, 28, 4, 40, 0, 0, zone)

    @Test fun onceLaterTodayOrTomorrow() {
        assertEquals(ZonedDateTime.of(2026, 12, 28, 7, 0, 0, 0, zone), AlarmTimes.nextRing(now, 7, 0))
        assertEquals(ZonedDateTime.of(2026, 12, 29, 4, 0, 0, 0, zone), AlarmTimes.nextRing(now, 4, 0))
        assertEquals("today at 07:00", AlarmTimes.whenText(now, AlarmTimes.nextRing(now, 7, 0)))
        assertEquals("tomorrow at 04:00", AlarmTimes.whenText(now, AlarmTimes.nextRing(now, 4, 0)))
    }

    @Test fun repeatingDays() {
        // Weekends only (Sunday = 1, Saturday = 7): Saturday 2 January.
        assertEquals(ZonedDateTime.of(2027, 1, 2, 9, 0, 0, 0, zone), AlarmTimes.nextRing(now, 9, 0, listOf(1, 7)))
        // Mondays, already past today: next Monday.
        assertEquals(ZonedDateTime.of(2027, 1, 4, 4, 0, 0, 0, zone), AlarmTimes.nextRing(now, 4, 0, listOf(2)))
        assertEquals("Saturday 2 January at 09:00", AlarmTimes.whenText(now, AlarmTimes.nextRing(now, 9, 0, listOf(1, 7))))
    }

    @Test fun inWords() {
        assertEquals("2 hours 20 minutes", AlarmTimes.inWords(140 * 60_000L))
        assertEquals("1 hour", AlarmTimes.inWords(60 * 60_000L))
        assertEquals("45 minutes", AlarmTimes.inWords(45 * 60_000L - 30_000))
        assertEquals("1 day 3 hours", AlarmTimes.inWords((27 * 60 + 10) * 60_000L))
        assertEquals("less than a minute", AlarmTimes.inWords(0))
    }

    @Test fun dates() {
        fun d(t: String) = AlarmTimes.parseDate(now, t).toString()
        assertEquals("2026-12-28", d("today"))
        assertEquals("2026-12-29", d("tomorrow"))
        assertEquals("2026-12-30", d("the day after tomorrow"))
        // Today is a Monday: "on Monday" is next week's, never a repeat.
        assertEquals("2027-01-04", d("on Monday"))
        assertEquals("2027-01-01", d("friday"))
        assertEquals("2027-01-01", d("next Friday"))
        assertEquals("2027-01-03", d("3 January"))
        assertEquals("2027-01-03", d("January 3rd"))
        assertEquals("2026-12-31", d("the 31st of December"))
        assertEquals("2027-03-05", d("2027-03-05"))
        assertEquals("2027-01-03", d("3.1"))
        assertEquals("2027-02-14", d("14/2/2027"))
        assertEquals("2027-01-05", d("the 5th"))
        assertEquals("2027-01-07", d("in 10 days"))
        for (t in listOf("every monday", "weekdays", "soon", "31 february")) kotlin.test.assertFailsWith<IllegalArgumentException>(t) { AlarmTimes.parseDate(now, t) }
    }
}
