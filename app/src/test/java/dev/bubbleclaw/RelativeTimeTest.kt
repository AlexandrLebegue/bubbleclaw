package dev.bubbleclaw

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class RelativeTimeTest {

    private val utc = TimeZone.getTimeZone("UTC")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(year, month - 1, day, hour, minute)
        }.timeInMillis

    private val now = at(2026, 12, 17, 15, 30) // Thursday

    @Test
    fun recentTimes() {
        assertEquals("à l'instant", RelativeTime.format(now - 20_000, now, utc))
        assertEquals("à l'instant", RelativeTime.format(now + 5_000, now, utc))
        assertEquals("il y a 5 min", RelativeTime.format(now - 5 * 60_000, now, utc))
        assertEquals("il y a 59 min", RelativeTime.format(now - 59 * 60_000, now, utc))
    }

    @Test
    fun todayYesterdayAndThisWeek() {
        assertEquals("09:05", RelativeTime.format(at(2026, 12, 17, 9, 5), now, utc))
        assertEquals("hier 18:40", RelativeTime.format(at(2026, 12, 16, 18, 40), now, utc))
        assertEquals("lun. 08:00", RelativeTime.format(at(2026, 12, 14, 8, 0), now, utc))
    }

    @Test
    fun olderDates() {
        assertEquals("2 déc.", RelativeTime.format(at(2026, 12, 2, 10, 0), now, utc))
        assertEquals("3 mars 2025", RelativeTime.format(at(2025, 3, 3, 10, 0), now, utc))
    }
}
