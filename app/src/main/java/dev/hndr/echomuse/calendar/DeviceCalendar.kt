package dev.hndr.echomuse.calendar

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

internal enum class CalendarAccess { LOCKED, NEEDS_PERMISSION, ALLOWED }

internal fun calendarAccess(deviceLocked: Boolean, keyguardLocked: Boolean, permissionGranted: Boolean) = when {
    deviceLocked || keyguardLocked -> CalendarAccess.LOCKED
    !permissionGranted -> CalendarAccess.NEEDS_PERMISSION
    else -> CalendarAccess.ALLOWED
}

internal class DeviceCalendar(private val context: Context) {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)

    // The standby activity can be visible over the keyguard even after a dismissal request.
    val access: CalendarAccess
        get() = keyguard?.let {
            calendarAccess(
                deviceLocked = it.isDeviceLocked,
                keyguardLocked = it.isKeyguardLocked,
                permissionGranted = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
                    PackageManager.PERMISSION_GRANTED,
            )
        } ?: CalendarAccess.LOCKED

    suspend fun read(grid: MonthGrid, zone: ZoneId): List<AgendaItem> = withContext(Dispatchers.IO) {
        check(access == CalendarAccess.ALLOWED)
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
