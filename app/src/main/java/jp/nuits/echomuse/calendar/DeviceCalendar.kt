package jp.nuits.echomuse.calendar

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

internal class DeviceCalendar(private val context: Context) {
    fun canRead() = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    suspend fun read(grid: MonthGrid, zone: ZoneId): List<AgendaItem> = withContext(Dispatchers.IO) {
        check(canRead())
        val columns = arrayOf(
            Instances.TITLE, Instances.BEGIN, Instances.END, Instances.ALL_DAY,
            Instances.STATUS, Instances.SELF_ATTENDEE_STATUS,
        )
        // Query expanded occurrences on calendars marked visible by the user.
        val cursor = Instances.query(context.contentResolver, columns, grid.beginMillis, grid.endMillis)
            ?: error("Calendar provider unavailable")
        cursor.use {
            val items = mutableListOf<AgendaItem>()
            while (it.moveToNext()) {
                if (it.getInt(4) == Events.STATUS_CANCELED ||
                    it.getInt(5) == Attendees.ATTENDEE_STATUS_DECLINED) continue
                items.add(AgendaItem(
                    title = it.getString(0)?.trim()?.takeIf(String::isNotEmpty) ?: "タイトルなし",
                    start = Instant.ofEpochMilli(it.getLong(1)),
                    end = Instant.ofEpochMilli(it.getLong(2)),
                    allDay = it.getInt(3) != 0,
                    zone = zone,
                ))
            }
            items.sortedWith(AgendaItem.order)
        }
    }
}
