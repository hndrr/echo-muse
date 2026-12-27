package dev.hndr.echomuse.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.Ringtone
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.hndr.echomuse.R
import dev.hndr.echomuse.alarm.Alarm
import dev.hndr.echomuse.alarm.AlarmSound
import dev.hndr.echomuse.alarm.AlarmSounds
import dev.hndr.echomuse.alarm.AlarmVolume
import dev.hndr.echomuse.alarm.DeviceAlarms
import dev.hndr.echomuse.alarm.ringId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/** The ringing controls stay above the call screen while Muse is listening. */
internal class AlarmPanel(context: Context, private val scope: CoroutineScope) : FrameLayout(context) {
    private val device = DeviceAlarms.get(context)
    private var editing = false
    private var ring: String? = null
    private var soundPicker: FrameLayout? = null
    private var preview: Ringtone? = null
    private var previewJob: Job? = null
    private var volumeControl: AlarmVolumeControl? = null
    private var previewButton: TextView? = null
    private val endPreview = Runnable { stopPreview() }
    private val sounds by lazy { AlarmSounds.choices(context.applicationContext) }
    private val allDays = DayOfWeek.values().toSet()
    private val muted = 0xFFB4C1DF.toInt()

    init {
        setBackgroundColor(0xFF11172E.toInt())
        isClickable = true
        visibility = GONE
    }

    fun back(): Boolean {
        if (!isShown) return false
        if (ring == null) {
            when {
                soundPicker != null -> closeSoundPicker()
                editing -> showList()
                else -> visibility = GONE
            }
        }
        return true
    }

    fun handleKey(event: KeyEvent) = volumeControl?.handleKey(event) == true

    private fun volume(color: Int = mint, wide: Boolean = false) = AlarmVolumeControl(context).also { control ->
        volumeControl = control
        control.bind(device.volumePercent, color, wide) {
            device.changeVolume(it)
            preview?.volume = AlarmVolume.gain(it)
        }
    }

    // Keep the volume controls outside the scrollable rows on both list screens.
    private fun FrameLayout.placeVolumeBar() {
        place(View(context).apply { setBackgroundColor(0x29FFFFFF) }, 40, 377, 880, 1)
        place(volume(wide = true), 40, 395, 880, 64)
    }

    private fun LinearLayout.addRow(row: FrameLayout) {
        addView(row, LinearLayout.LayoutParams(MATCH_PARENT, 80).apply {
            if (childCount > 0) topMargin = 10
        })
    }

    private fun FrameLayout.placeRows(rows: LinearLayout) {
        place(ScrollView(context).apply { addView(rows) }, 40, 100, 880, 260)
        placeVolumeBar()
    }

    fun onCallStarted() {
        closeSoundPicker()
        if (ring == null) visibility = GONE
    }

    fun update(alarms: List<Alarm>) {
        val previous = ring
        ring = alarms.ringId()
        when {
            ring != null -> showRinging(alarms.firstNotNullOf { it.ringingSince }, ring)
            previous != null -> visibility = GONE
            isShown && !editing -> showList()
        }
    }

    private fun button(text: String, primary: Boolean = false, action: () -> Unit) =
        context.label(text, 21, true).apply {
            highlight(primary)
            setOnClickListener { action() }
        }

    private fun TextView.highlight(active: Boolean) {
        isSelected = active
        setTextColor(if (active) ink else Color.WHITE)
        background = if (active) roundedBg(mint, 30f) else roundedBg(0x14FFFFFF, 30f, 0x30FFFFFF, 1)
    }

    private fun title(text: String) {
        setBackgroundColor(0xFF11172E.toInt())
        removeAllViews()
        visibility = VISIBLE
        place(context.label(text, 30, true).apply { gravity = Gravity.CENTER_VERTICAL }, 44, 26, 352, 60)
    }

    private fun saveChanges(block: () -> Unit) {
        try {
            block()
        } catch (_: SecurityException) {
            Toast.makeText(context, "アラームとリマインダーを許可して再度お試しください", Toast.LENGTH_LONG).show()
            if (Build.VERSION.SDK_INT >= 31 && !device.canSchedule()) {
                try {
                    context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:${context.packageName}")))
                } catch (_: ActivityNotFoundException) {
                    // Some ROMs only expose this permission in the main Settings app.
                }
            }
        } catch (e: IOException) {
            Toast.makeText(context, e.message, Toast.LENGTH_LONG).show()
        }
    }

    fun showList() {
        if (ring != null) return
        closeSoundPicker()
        editing = false
        title("アラーム")
        place(button("閉じる") { back() }, 788, 26, 130, 58)
        val alarms = device.alarms.value.sortedBy { it.time }
        if (alarms.isEmpty()) {
            place(ImageView(context).apply {
                setImageResource(R.drawable.ic_alarm)
                setColorFilter(mint)
            }, 447, 114, 66, 66)
            place(context.label("アラームはありません", 25).apply { setTextColor(muted) }, 100, 191, 760, 50)
            place(button("＋ アラームを追加", true) { edit(null) }, 333, 262, 294, 66)
            placeVolumeBar()
            return
        }
        place(button("＋ 追加", true) { edit(null) }, 626, 26, 148, 58)
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (alarm in alarms) {
            val row = FrameLayout(context).apply {
                background = roundedBg(0x10FFFFFF, 22f)
                place(context.label(alarm.time.toString(), 42, true).apply {
                    setTextColor(if (alarm.enabled) Color.WHITE else muted)
                }, 14, 0, 174, 80)
                val details = if (alarm.snoozeAt != null) {
                    "一時停止中　" + formatClock(alarm.snoozeAt)
                } else if (alarm.date != null && alarm.enabled) {
                    alarm.date.format(DateTimeFormatter.ofPattern("M月d日", Locale.JAPAN)) + "　1回だけ"
                } else dayLabel(alarm.days)
                place(context.label(details, 21).apply { gravity = Gravity.CENTER_VERTICAL }, 218, 0, 360, 80)
                place(button("編集") { edit(alarm) }, 586, 12, 120, 56)
                place(button(if (alarm.enabled) "オン" else "オフ", alarm.enabled) {
                    saveChanges {
                        val updated = if (alarm.enabled) {
                            alarm.copy(nextAt = null, snoozeAt = null)
                        } else Alarm.create(alarm.time, alarm.days, ZonedDateTime.now(),
                            id = alarm.id, soundUri = alarm.soundUri)
                        device.save(updated, alarm)
                    }
                }, 730, 12, 120, 56)
                setOnClickListener { edit(alarm) }
            }
            rows.addRow(row)
        }
        placeRows(rows)
    }

    private fun dayLabel(days: Set<DayOfWeek>): String = when (days) {
        emptySet<DayOfWeek>() -> "1回だけ"
        allDays -> "毎日"
        else -> days.sorted().joinToString("・") { it.getDisplayName(TextStyle.SHORT, Locale.JAPAN) }
    }

    private fun picker(initial: Int, max: Int, description: String) = NumberPicker(context).apply {
        minValue = 0
        maxValue = max
        displayedValues = Array(max + 1) { it.toString().padStart(2, '0') }
        value = initial
        wrapSelectorWheel = true
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        setTextSize(44f)
        setTextColor(Color.WHITE)
        contentDescription = description
    }

    private fun edit(original: Alarm?) {
        editing = true
        title(if (original == null) "アラームを追加" else "アラームを編集")
        var sound = sounds.firstOrNull { it.uri == original?.soundUri } ?: sounds.first()
        val soundButton = button("") {}
        fun updateSound() {
            soundButton.text = context.getString(R.string.alarm_sound_choice, sound.title)
        }
        soundButton.isSingleLine = true
        soundButton.ellipsize = TextUtils.TruncateAt.END
        soundButton.setOnClickListener {
            chooseSound(sound) { selected ->
                sound = selected
                updateSound()
            }
        }
        updateSound()
        place(soundButton, 408, 26, 508, 58)
        val time = original?.time ?: LocalTime.now().plusMinutes(5)
        val hour = picker(time.hour, 23, "時")
        val minute = picker(time.minute, 59, "分")
        place(hour, 50, 94, 132, 250)
        place(context.label(":", 46, true), 180, 94, 36, 250)
        place(minute, 218, 94, 132, 250)
        val days = original?.days?.toMutableSet() ?: mutableSetOf()
        val summary = context.label("", 24, true).apply { gravity = Gravity.CENTER_VERTICAL }
        place(summary, 410, 111, 510, 48)
        val buttons = mutableMapOf<DayOfWeek, TextView>()
        fun refreshDays() {
            summary.text = dayLabel(days)
            buttons.forEach { (day, view) -> view.highlight(day in days) }
        }
        for (day in allDays) {
            val view = button(day.getDisplayName(TextStyle.SHORT, Locale.JAPAN)) {
                if (!days.add(day)) days.remove(day)
                refreshDays()
            }
            buttons[day] = view
            place(view, 407 + 74 * day.ordinal, 175, 64, 64)
        }
        place(button("1回だけ") { days.clear(); refreshDays() }, 407, 260, 148, 56)
        place(button("平日") {
            days.clear()
            days.addAll(allDays.take(5))
            refreshDays()
        }, 570, 260, 128, 56)
        place(button("毎日") { days.addAll(allDays); refreshDays() }, 714, 260, 128, 56)
        refreshDays()

        if (original != null) {
            place(button("削除") {
                saveChanges {
                    device.delete(original)
                    showList()
                }
            }.apply { setTextColor(0xFFFF9999.toInt()) }, 44, 370, 132, 66)
        }
        place(button("キャンセル") { showList() }, 495, 370, 194, 66)
        place(button("保存", true) {
            saveChanges {
                val now = ZonedDateTime.now()
                val selected = LocalTime.of(hour.value, minute.value)
                val date = original?.date?.takeIf {
                    original.enabled && days.isEmpty() && it.isAfter(now.toLocalDate())
                }
                val alarm = Alarm.create(selected, days.toSet(), now, date, soundUri = sound.uri)
                device.save(if (original != null) alarm.copy(id = original.id) else alarm, original)
                showList()
            }
        }, 706, 370, 210, 66)
    }

    fun stopPreview() {
        removeCallbacks(endPreview)
        previewJob?.cancel()
        previewJob = null
        preview?.stop()
        preview = null
        device.audioRoute.previewing = false
        previewButton?.text = "試聴"
        previewButton = null
    }

    private fun closeSoundPicker() {
        stopPreview()
        soundPicker?.let { removeView(it) }
        soundPicker = null
    }

    private fun chooseSound(selected: AlarmSound, onSelected: (AlarmSound) -> Unit) {
        val panel = FrameLayout(context).apply {
            isClickable = true
            setBackgroundColor(0xFF11172E.toInt())
            place(context.label("アラーム音", 30, true).apply { gravity = Gravity.CENTER_VERTICAL }, 44, 26, 352, 60)
            place(button("戻る") { closeSoundPicker() }, 788, 26, 130, 58)
        }
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (sound in sounds) {
            val row = FrameLayout(context).apply {
                background = roundedBg(if (sound == selected) 0x199AF4E3 else 0x10FFFFFF, 20f)
                place(context.label(sound.title, 23, true).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }, 28, 0, 506, 80)
                val listen = button("試聴") {}
                listen.setOnClickListener {
                    val playing = previewButton === listen
                    stopPreview()
                    if (!playing && device.alarms.value.ringId() == null) {
                        previewButton = listen
                        listen.text = "停止"
                        device.audioRoute.previewing = true
                        previewJob = scope.launch {
                            device.audioRoute.awaitSpeaker()
                            preview = AlarmSounds.ringtone(context, sound.uri)?.apply {
                                volume = AlarmVolume.gain(device.volumePercent)
                                isLooping = false
                                play()
                            }
                            this@AlarmPanel.postDelayed(endPreview, 3000L)
                        }
                    }
                }
                place(listen, 548, 12, 130, 56)
                val active = sound == selected
                place(button(if (active) "選択中" else "選択", active) {
                    onSelected(sound)
                    closeSoundPicker()
                }, 696, 12, 156, 56)
            }
            rows.addRow(row)
        }
        panel.placeRows(rows)
        soundPicker = panel
        addView(panel, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    // UI-only preview for the existing ADB preview command. Never schedule or play a sound.
    fun previewRinging() {
        if (device.currentRingId() == null) showRinging(System.currentTimeMillis(), null)
    }

    private fun showRinging(since: Long, id: String?) {
        closeSoundPicker()
        editing = false
        removeAllViews()
        visibility = VISIBLE
        fun dismiss(snooze: Boolean) {
            if (id == null) visibility = GONE
            else saveChanges { device.dismiss(id, snooze) }
        }
        setBackgroundColor(0xFF08080A.toInt())
        val orange = 0xFFFFA01A.toInt()
        place(context.label("アラーム", 24), 100, 12, 760, 38)
        place(context.label(formatClock(since), 102, true), 80, 43, 800, 115)
        place(volume(orange), 222, 161, 516, 60)
        place(context.label("一時停止", 29, true).apply {
            background = roundedBg(orange, 42f)
            setTextColor(0xFF181208.toInt())
            contentDescription = "一時停止、5分後に再び鳴らす"
            setOnClickListener { dismiss(true) }
        }, 301, 242, 358, 84)
        place(SlideToStop(context).apply {
            setOnClickListener { dismiss(false) }
        }, 222, 348, 516, 96)
    }

    private fun formatClock(millis: Long): String =
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
}
