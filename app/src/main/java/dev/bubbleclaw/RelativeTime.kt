package dev.bubbleclaw

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Short French "when" labels for the conversation list: "il y a 5 min", "hier 18:40"… */
object RelativeTime {

    fun format(then: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val delta = now - then
        if (delta < MINUTE) return "à l'instant"
        if (delta < HOUR) return "il y a ${delta / MINUTE} min"
        val calendar = Calendar.getInstance(zone, Locale.FRANCE).apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val today = calendar.timeInMillis
        calendar.add(Calendar.DAY_OF_YEAR, -1)
        val yesterday = calendar.timeInMillis
        calendar.add(Calendar.DAY_OF_YEAR, -5)
        val weekAgo = calendar.timeInMillis
        val time = pattern("HH:mm", zone).format(Date(then))
        return when {
            then >= today -> time
            then >= yesterday -> "hier $time"
            then >= weekAgo -> pattern("EEE", zone).format(Date(then)) + " " + time
            sameYear(then, now, zone) -> pattern("d MMM", zone).format(Date(then))
            else -> pattern("d MMM yyyy", zone).format(Date(then))
        }
    }

    private fun sameYear(a: Long, b: Long, zone: TimeZone): Boolean {
        val ca = Calendar.getInstance(zone).apply { timeInMillis = a }
        val cb = Calendar.getInstance(zone).apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
    }

    private fun pattern(value: String, zone: TimeZone) =
        SimpleDateFormat(value, Locale.FRANCE).apply { timeZone = zone }

    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
}
