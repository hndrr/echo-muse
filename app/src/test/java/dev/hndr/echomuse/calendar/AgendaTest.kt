package dev.hndr.echomuse.calendar

import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class AgendaTest {
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val west = ZoneId.of("America/Los_Angeles")
    private val date = LocalDate.parse("2026-12-23")

    @Test fun readPermissionDoesNotOverrideTheLockScreen() {
        for (granted in listOf(true, false)) {
            assertEquals(CalendarAccess.LOCKED, calendarAccess(true, true, granted))
            assertEquals(CalendarAccess.LOCKED, calendarAccess(true, false, granted))
            assertEquals(CalendarAccess.LOCKED, calendarAccess(false, true, granted))
        }
    }

    @Test fun onlyAnUnlockedDeviceWithPermissionCanReadEvents() {
        assertEquals(CalendarAccess.NEEDS_PERMISSION, calendarAccess(false, false, false))
        assertEquals(CalendarAccess.ALLOWED, calendarAccess(false, false, true))
    }

    @Test fun gridStartsOnSundayAndFitsSixWeekMonths() {
        val dates = MonthGrid(YearMonth.of(2026, 8), tokyo).dates
        assertEquals(42, dates.size)
        assertEquals(DayOfWeek.SUNDAY, dates.first().dayOfWeek)
        assertEquals(LocalDate.parse("2026-07-26"), dates.first())
        assertEquals(LocalDate.parse("2026-08-31"), dates[36])
        assertEquals(LocalDate.parse("2026-09-05"), dates.last())
        assertEquals(1, MonthGrid(YearMonth.of(2026, 2), tokyo).dates.first().dayOfMonth)
        assertTrue(LocalDate.parse("2028-02-29") in MonthGrid(YearMonth.of(2028, 2), tokyo).dates)
    }

    @Test fun queryIncludesUtcAndLocalDaysAcrossYearBoundary() {
        val month = YearMonth.of(2026, 12)
        val eastGrid = MonthGrid(month, tokyo)
        val westGrid = MonthGrid(month, west)
        assertEquals(Instant.parse("2026-11-28T15:00:00Z"), Instant.ofEpochMilli(eastGrid.beginMillis))
        assertEquals(Instant.parse("2027-01-10T00:00:00Z"), Instant.ofEpochMilli(eastGrid.endMillis))
        assertEquals(Instant.parse("2026-11-29T00:00:00Z"), Instant.ofEpochMilli(westGrid.beginMillis))
        assertEquals(Instant.parse("2027-01-10T08:00:00Z"), Instant.ofEpochMilli(westGrid.endMillis))
    }

    @Test fun allDayUsesUtcDatesRegardlessOfDeviceZone() {
        for (zone in listOf(west, tokyo)) {
            val item = AgendaItem("休み", Instant.parse("2026-12-23T00:00:00Z"),
                Instant.parse("2026-12-25T00:00:00Z"), true, zone)
            assertFalse(item.occursOn(date.minusDays(1)))
            assertTrue(item.occursOn(date))
            assertTrue(item.occursOn(date.plusDays(1)))
            assertFalse(item.occursOn(date.plusDays(2)))
            assertEquals("終日", item.timeLabel(date))
        }
    }

    private val overnight = AgendaItem("夜間", Instant.parse("2026-12-23T14:30:00Z"),
        Instant.parse("2026-12-23T16:00:00Z"), false, tokyo)

    @Test fun splitsOvernightAtLocalMidnight() {
        assertTrue(overnight.occursOn(date))
        assertTrue(overnight.occursOn(date.plusDays(1)))
        assertEquals("23:30 – 24:00", overnight.timeLabel(date))
        assertEquals("00:00 – 01:00", overnight.timeLabel(date.plusDays(1)))
        val untilMidnight = overnight.copy(end = Instant.parse("2026-12-23T15:00:00Z"))
        assertFalse(untilMidnight.occursOn(date.plusDays(1)))
        assertEquals("23:30 – 24:00", untilMidnight.timeLabel(date))
    }

    @Test fun zeroDurationIsListedOnceAtItsStart() {
        val reminder = overnight.copy(end = overnight.start)
        assertTrue(reminder.occursOn(date))
        assertFalse(reminder.occursOn(date.plusDays(1)))
        assertEquals("23:30", reminder.timeLabel(date))
    }

    @Test fun allDayBeforeChronologicalTimedEvents() {
        val allDay = overnight.copy(start = Instant.parse("2026-12-23T00:00:00Z"),
            end = Instant.parse("2026-12-24T00:00:00Z"), allDay = true)
        val early = overnight.copy(start = Instant.parse("2026-12-22T22:00:00Z"))
        assertEquals(listOf(allDay, early, overnight), listOf(overnight, early, allDay).sortedWith(AgendaItem.order))
    }
}
