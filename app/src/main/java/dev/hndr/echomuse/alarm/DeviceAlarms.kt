package dev.hndr.echomuse.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.Ringtone
import android.os.Build
import android.util.Log
import dev.hndr.echomuse.BuildConfig
import dev.hndr.echomuse.R
import dev.hndr.echomuse.audio.AlarmAudioRoute
import dev.hndr.echomuse.service.EchoMuseService
import dev.hndr.echomuse.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.IOException
import java.time.ZonedDateTime

internal class DeviceAlarms private constructor(context: Context) : AlarmActions {
    private val preferences = context.getSharedPreferences("alarms", Context.MODE_PRIVATE)
    private val manager = context.getSystemService(AlarmManager::class.java)!!
    private val notifications = context.getSystemService(NotificationManager::class.java)!!
    private var screenVisible = false
    private val fire = PendingIntent.getBroadcast(
        context, 0, Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.FIRE),
        PendingIntent.FLAG_IMMUTABLE,
    )
    private val timeout = PendingIntent.getBroadcast(
        context, 0, Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.TIMEOUT),
        PendingIntent.FLAG_IMMUTABLE,
    )
    private val show = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).setAction(SHOW_ALARMS),
        PendingIntent.FLAG_IMMUTABLE,
    )
    private val entries = MutableStateFlow(load())
    val alarms = entries.asStateFlow()
    val audioRoute = AlarmAudioRoute()
    private var sound: Ringtone? = null
    private var quiet = false
    var volumePercent = AlarmVolume.clamp(preferences.getInt("volume", AlarmVolume.DEFAULT))
        private set

    fun changeVolume(percent: Int) {
        volumePercent = AlarmVolume.clamp(percent)
        preferences.edit().putInt("volume", volumePercent).apply()
        sound?.volume = AlarmVolume.gain(volumePercent, quiet)
    }

    private fun load(): List<Alarm> {
        val array = JSONArray(preferences.getString("list", "[]") ?: "[]")
        return List(array.length()) { Alarm.fromJson(array.getJSONObject(it)) }
    }

    fun canSchedule(): Boolean = Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()

    private fun schedule(list: List<Alarm>, allowRemoval: Boolean = false) {
        val next = list.mapNotNull { it.scheduledAt }.minOrNull()
        val stop = list.nextAutoStop()
        if ((next != null || stop != null) && !canSchedule()) {
            if (allowRemoval) return
            throw SecurityException("Exact alarms disabled")
        }
        if (next == null) {
            manager.cancel(fire)
        } else {
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(next, show), fire)
        }
        // A timeout must not replace the user's next alarm in the system UI.
        if (stop == null) {
            manager.cancel(timeout)
        } else {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, stop, timeout)
        }
    }

    // All changes, including edits from a voice command, take the same lock.
    private fun commit(list: List<Alarm>, allowRemoval: Boolean = false) {
        val previous = entries.value
        schedule(list, allowRemoval)
        if (previous == list) return
        val json = JSONArray(list.map { it.toJson() })
        if (!preferences.edit().putString("list", json.toString()).commit()) {
            schedule(previous, allowRemoval)
            throw IOException("アラームを保存できませんでした")
        }
        entries.value = list
    }

    @Synchronized
    override fun save(alarm: Alarm, original: Alarm?): Alarm {
        val list = entries.value.toMutableList()
        if (original != null) {
            val index = list.indexOf(original)
            if (index < 0) throw IOException("アラームが変更されました。一覧から開き直してください")
            list[index] = alarm
        } else {
            val existing = list.firstOrNull {
                it.time == alarm.time && it.days == alarm.days && it.date == alarm.date && it.nextAt == alarm.nextAt
            }
            if (existing != null) {
                schedule(list)
                return existing
            }
            list.add(alarm)
        }
        commit(list, allowRemoval = !alarm.enabled)
        return alarm
    }

    @Synchronized
    fun delete(alarm: Alarm) {
        commit(entries.value.filterNot { it.id == alarm.id }, allowRemoval = true)
    }

    override fun currentRingId() = entries.value.ringId()

    @Synchronized
    override fun dismiss(ringId: String, snooze: Boolean): Boolean {
        val updated = entries.value.dismissRing(ringId, System.currentTimeMillis(), snooze) ?: return false
        commit(updated, allowRemoval = !snooze)
        return true
    }

    @Synchronized
    fun refresh(clockChanged: Boolean = false) {
        val now = ZonedDateTime.now()
        val updated = entries.value.map {
            val alarm = if (clockChanged) it.reschedule(now) else it
            alarm.advance(now)
        }
        try {
            // Expired rings still have to be cleared if exact alarm access was revoked.
            commit(updated, allowRemoval = true)
        } catch (e: Exception) {
            Log.e("EchoMuse", "Could not restore alarm schedule", e)
        }
    }

    fun setScreenVisible(visible: Boolean) {
        screenVisible = visible
        if (visible) notifications.cancel(NOTICE_ID)
    }

    // Android can block background activity launches, e.g. after BOOT_COMPLETED.
    // The ringtone is managed separately so the notification must stay silent.
    fun updateNotice(context: Context, ringing: Boolean) {
        if (!ringing || screenVisible) {
            notifications.cancel(NOTICE_ID)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!notifications.areNotificationsEnabled()) return
        val channel = NotificationChannel("alarm", "アラーム", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
        }
        notifications.createNotificationChannel(channel)
        val notice = Notification.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_alarm)
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentTitle("アラーム")
            .setContentText("タップして一時停止・停止")
            .setOngoing(true)
            .setContentIntent(show)
            .setFullScreenIntent(show, true)
            .build()
        notifications.notify(NOTICE_ID, notice)
    }

    // Called on the main thread, independently of the lifetime of a Muse call.
    fun play(context: Context, ringing: Boolean, quiet: Boolean) {
        this.quiet = quiet
        if (!ringing) {
            sound?.stop()
            sound = null
            return
        }
        val uri = entries.value.firstOrNull { it.ringingSince != null }?.soundUri
        val ringtone = sound ?: AlarmSounds.ringtone(context, uri)?.apply {
            isLooping = true
            sound = this
        } ?: return
        ringtone.volume = AlarmVolume.gain(volumePercent, quiet)
        if (!ringtone.isPlaying) ringtone.play()
    }

    companion object {
        private const val NOTICE_ID = 1002
        const val SHOW_ALARMS = "dev.hndr.echomuse.SHOW_ALARMS"
        @Volatile private var instance: DeviceAlarms? = null

        fun get(context: Context): DeviceAlarms = instance ?: synchronized(this) {
            instance ?: DeviceAlarms(context.applicationContext).also { instance = it }
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val changed = intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED
        DeviceAlarms.get(context).refresh(changed)
        if (intent.action == FIRE) EchoMuseService.start(context)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED && BuildConfig.BUILD_TYPE == "personal") {
            // Android may suppress background activity starts. The installer also offers Open.
            try {
                context.startActivity(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (_: SecurityException) {
                Log.i("EchoMuse", "Open Echo Muse from the installer to resume")
            }
        }
    }

    companion object {
        const val FIRE = "dev.hndr.echomuse.FIRE_ALARM"
        const val TIMEOUT = "dev.hndr.echomuse.ALARM_TIMEOUT"
    }
}
