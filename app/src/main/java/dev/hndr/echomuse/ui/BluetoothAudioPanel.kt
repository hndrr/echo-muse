package dev.hndr.echomuse.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import dev.hndr.echomuse.R
import java.text.NumberFormat

internal enum class BluetoothAudioMode { SEND, RECEIVE, UNKNOWN }

// EchoParts switches between A2DP source (profile 2) and sink (profile 11).
// Don't infer the role just from the radio state, or write privileged settings.
internal fun bluetoothAudioMode(disabled: Long?): BluetoothAudioMode {
    if (disabled == null || disabled < 0) return BluetoothAudioMode.UNKNOWN
    val source = 1L shl BluetoothProfile.A2DP
    val sink = 1L shl 11
    return when (disabled and (source or sink)) {
        sink -> BluetoothAudioMode.SEND
        source -> BluetoothAudioMode.RECEIVE
        else -> BluetoothAudioMode.UNKNOWN
    }
}

internal data class BluetoothAudioState(
    val radio: Int?,
    val mode: BluetoothAudioMode,
    val output: String?,
) {
    val title get() = when (radio) {
        BluetoothAdapter.STATE_OFF -> "Bluetooth はオフです"
        BluetoothAdapter.STATE_TURNING_ON -> "Bluetooth を起動中"
        BluetoothAdapter.STATE_TURNING_OFF -> "Bluetooth を停止中"
        BluetoothAdapter.STATE_ON -> when {
            mode == BluetoothAudioMode.RECEIVE -> "スピーカーとして待ち受け中"
            output == null -> "ヘッドフォン未接続"
            else -> output.ifBlank { "Bluetooth オーディオ" } + " に接続中"
        }
        else -> "Bluetooth の状態を確認できません"
    }
    val hint get() = when {
        radio == BluetoothAdapter.STATE_OFF -> "接続するには Bluetooth をオンにしてください。"
        radio == null -> "Android の設定で接続状況を確認してください。"
        radio != BluetoothAdapter.STATE_ON -> "切り替えが終わるまでお待ちください。"
        mode == BluetoothAudioMode.RECEIVE -> "ヘッドフォンを使うには送信モードに変更します。"
        output == null -> "初めて使うときは「新しいデバイスとペア設定する」を選びます。"
        else -> "接続が切れると本体から音が出ることがあります。"
    }
}

@android.annotation.SuppressLint("ViewConstructor")
internal class BluetoothAudioPanel(
    private val activity: Activity,
    private val notify: (String) -> Unit,
) : FrameLayout(activity) {
    private val manager = activity.getSystemService(BluetoothManager::class.java)
    private val audio = activity.getSystemService(AudioManager::class.java)
    private val roleIntent = Intent().setClassName("org.lineageos.echoparts", "org.lineageos.echoparts.BluetoothAudioActivity")
    private val hasModePicker = activity.packageManager.resolveActivity(roleIntent, 0)?.activityInfo?.exported == true
    private val percent = NumberFormat.getPercentInstance()
    private val radio = context.label("", 19, true)
    private val title = line(26, true)
    private val hint = line(18)
    private val mode = line(23, true)
    private val guide = line(18)
    private val connect = action("", primary = true) {
        if (radioState() == BluetoothAdapter.STATE_OFF) open(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        else open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }
    private val level = context.label("", 20, true)
    private val slider = SeekBar(context).apply {
        contentDescription = "メディア音量"
        progressTintList = ColorStateList.valueOf(mint)
        thumbTintList = ColorStateList.valueOf(mint)
        progressBackgroundTintList = ColorStateList.valueOf(0x44FFFFFF)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser) setVolume(value)
            }
            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = updateVolume()
        })
    }
    private val quieter = action("−") { setVolume(slider.progress - 1) }.apply { contentDescription = "音量を下げる" }
    private val louder = action("＋") { setVolume(slider.progress + 1) }.apply { contentDescription = "音量を上げる" }

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(0xFF11172E.toInt())
        place(context.label("Bluetooth 音声", 28, true), 198, 22, 211, 52)
        place(radio, 594, 23, 250, 50)
        place(View(context).apply { background = roundedBg(0x149AF4E3, 23f, 0x409AF4E3, 1) }, 40, 96, 880, 138)
        place(ImageView(context).apply {
            setImageResource(R.drawable.ic_headphones)
            setColorFilter(mint)
        }, 64, 118, 40, 40)
        place(title, 117, 115, 524, 45)
        place(hint, 67, 160, 580, 59)
        place(connect, 666, 133, 228, 64)
        place(mode, 42, 251, 620, 42)
        place(guide, 42, 294, 624, 52)
        val change = action(if (hasModePicker) "モードを変更" else "Android の設定") {
            open(if (hasModePicker) roleIntent else Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
        place(change, 685, 266, 235, 58)
        place(View(context).apply { setBackgroundColor(0x2BFFFFFF) }, 40, 359, 880, 1)
        place(line(22, true).apply { text = "メディア音量" }, 42, 374, 178, 64)
        place(quieter, 241, 379, 54, 54)
        place(slider, 310, 375, 443, 62)
        place(louder, 768, 379, 54, 54)
        place(level, 836, 378, 84, 56)
    }

    private fun line(size: Int, bold: Boolean = false) = context.label("", size, bold).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        maxLines = if (bold) 1 else 2
        ellipsize = TextUtils.TruncateAt.END
        if (!bold) setTextColor(0xFFC2CEE5.toInt())
    }

    private fun action(text: String, primary: Boolean = false, onTap: () -> Unit) =
        context.label(text, 21, true).apply {
            setTextColor(if (primary) ink else mint)
            background = if (primary) roundedBg(mint, 32f) else roundedBg(0x149AF4E3, 30f, 0x409AF4E3, 1)
            setOnClickListener { onTap() }
        }

    private fun open(intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            notify("この端末では設定画面を開けません")
        } catch (_: SecurityException) {
            notify("Android の設定で Bluetooth を確認してください")
        }
    }

    private fun radioState(): Int? {
        if (Build.VERSION.SDK_INT >= 31 &&
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
        return try { manager?.adapter?.state } catch (_: SecurityException) { null }
    }

    fun refresh() {
        val mask = if (hasModePicker) try {
            Settings.Global.getLong(context.contentResolver, "bluetooth_disabled_profiles", -1L)
        } catch (_: SecurityException) { null } else null
        val headset = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val state = BluetoothAudioState(radioState(), bluetoothAudioMode(mask), headset?.productName?.toString())
        val enabled = state.radio == BluetoothAdapter.STATE_ON
        radio.text = when (state.radio) {
            BluetoothAdapter.STATE_ON -> "●  Bluetooth オン"
            BluetoothAdapter.STATE_OFF -> "○  Bluetooth オフ"
            else -> ""
        }
        radio.setTextColor(if (enabled) mint else 0xFFC2CEE5.toInt())
        title.text = state.title
        hint.text = state.hint
        connect.text = when (state.radio) {
            BluetoothAdapter.STATE_OFF -> "オンにする"
            BluetoothAdapter.STATE_ON -> "接続先を選ぶ"
            else -> "Android の設定"
        }
        connect.isEnabled = state.radio == null || enabled || state.radio == BluetoothAdapter.STATE_OFF
        connect.alpha = if (connect.isEnabled) 1f else .5f
        mode.text = when (state.mode) {
            BluetoothAudioMode.SEND -> "送信モード　／　ヘッドフォン・スピーカーへ"
            BluetoothAudioMode.RECEIVE -> "受信モード　／　Echo Show で再生"
            BluetoothAudioMode.UNKNOWN -> "Bluetooth の音声モード"
        }
        guide.text = if (hasModePicker) "「Mode」で送信は「Source」、受信は「Speaker」を選びます。"
            else "Android の接続設定でオーディオ機器を確認してください。"
        if (!slider.isPressed) updateVolume()
    }

    private fun setVolume(value: Int) {
        if (audio == null || audio.isVolumeFixed) return
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, value.coerceIn(slider.min, slider.max), 0)
        } catch (_: SecurityException) {
            notify("Android の設定で音量を調整してください")
        }
        updateVolume()
    }

    private fun updateVolume() {
        val stream = AudioManager.STREAM_MUSIC
        slider.max = audio?.getStreamMaxVolume(stream) ?: 0
        slider.min = audio?.getStreamMinVolume(stream) ?: 0
        slider.progress = audio?.getStreamVolume(stream) ?: 0
        val adjustable = audio != null && !audio.isVolumeFixed && slider.max > slider.min
        slider.isEnabled = adjustable
        quieter.isEnabled = adjustable && slider.progress > slider.min
        louder.isEnabled = adjustable && slider.progress < slider.max
        level.text = if (slider.max > 0) percent.format(slider.progress.toDouble() / slider.max) else "—"
    }
}
