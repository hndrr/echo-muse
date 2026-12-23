package jp.nuits.echomuse.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class MonthGrid(val month: YearMonth, zone: ZoneId) {
    private val first = month.atDay(1).let { it.minusDays(it.dayOfWeek.value % 7L) }
    val dates = List(42) { first.plusDays(it.toLong()) }

    // Android stores all-day events at UTC midnight, timed events as instants.
    // Include both boundaries so neither kind disappears at the edge of the grid.
    val beginMillis = minOf(first.atStartOfDay(zone).toInstant(), first.atStartOfDay(ZoneOffset.UTC).toInstant())
        .toEpochMilli()
    private val after = first.plusDays(42)
    val endMillis = maxOf(after.atStartOfDay(zone).toInstant(), after.atStartOfDay(ZoneOffset.UTC).toInstant())
        .toEpochMilli()
}

internal data class AgendaItem(
    val title: String,
    val start: Instant,
    val end: Instant,
    val allDay: Boolean,
    val zone: ZoneId,
) {
    private val eventZone = if (allDay) ZoneOffset.UTC else zone
    private val firstDay = start.atZone(eventZone).toLocalDate()
    private val lastDay = (if (end > start) end.minusMillis(1) else start).atZone(eventZone).toLocalDate()

    fun occursOn(date: LocalDate) = date in firstDay..lastDay

    fun timeLabel(date: LocalDate): String {
        if (allDay) return "終日"
        val from = if (date > firstDay) "00:00" else clock.format(start.atZone(zone))
        if (end <= start) return from
        val until = if (end.atZone(zone).toLocalDate() > date) "24:00" else clock.format(end.atZone(zone))
        return "$from – $until"
    }

    companion object {
        private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.JAPAN)
        val order = compareByDescending<AgendaItem> { it.allDay }.thenBy { it.start }.thenBy { it.end }
    }
}
