package jp.nuits.echomuse.alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri

internal data class AlarmSound(val uri: String?, val title: String)

internal object AlarmSounds {
    private val defaultUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

    fun choices(context: Context): List<AlarmSound> {
        val actual = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
        val name = actual?.let { RingtoneManager.getRingtone(context, it)?.getTitle(context) }
        val sounds = mutableListOf(AlarmSound(null, name?.let { "標準（$it）" } ?: "標準"))
        val manager = RingtoneManager(context)
        manager.setType(RingtoneManager.TYPE_ALARM)
        manager.cursor.use { cursor ->
            while (cursor.moveToNext()) {
                val title = cursor.getString(RingtoneManager.TITLE_COLUMN_INDEX) ?: continue
                val uri = manager.getRingtoneUri(cursor.position) ?: continue
                sounds.add(AlarmSound(uri.toString(), title))
            }
        }
        return sounds
    }

    fun ringtone(context: Context, soundUri: String?): Ringtone? {
        val selected = soundUri?.let { RingtoneManager.getRingtone(context, Uri.parse(it)) }
        val ringtone = selected ?: RingtoneManager.getRingtone(context, defaultUri) ?: return null
        ringtone.audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        return ringtone
    }
}
