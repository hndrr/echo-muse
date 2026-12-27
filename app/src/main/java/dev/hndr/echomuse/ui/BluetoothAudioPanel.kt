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
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import dev.hndr.echomuse.R
import dev.hndr.echomuse.audio.EarconPlayer
import dev.hndr.echomuse.audio.MicInput
import dev.hndr.echomuse.audio.MicStatus
import dev.hndr.echomuse.audio.hasHeadsetInput
import dev.hndr.echomuse.service.EchoMuseRuntime
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
        mode == BluetoothAudioMode.RECEIVE -> "音楽をヘッドフォンで聴くには送信モードに変更します。"
        output == null -> "初めて使うときは「新しいデバイスとペア設定する」を選びます。"
        else -> "接続が切れると本体から音が出ることがあります。"
    }
}

internal fun microphoneLabel(allowed: Boolean, status: MicStatus): String = when {
    !allowed -> "マイクの権限が必要です"
    status.muted -> "ミュート中"
    status.input == MicInput.HEADSET -> "ヘッドフォンマイクを使用中"
    status.input == MicInput.NONE && status.connecting -> "ヘッドフォンの入力を確認中"
    status.input == MicInput.NONE -> "入力を確認中"
    status.input == MicInput.OTHER -> "外部マイクを使用中"
    status.connecting -> "本体マイク使用中・接続待ち"
    status.silentHeadset -> "本体マイク使用中・ヘッドフォンは無音"
    status.unavailable -> "本体マイク使用中・ヘッドフォン入力不可"
    else -> "本体マイクを使用中"
}

internal fun microphoneHint(automatic: Boolean, status: MicStatus): String =
    if (automatic && status.switchUnavailable) {
        "本体のミュートが効かない場合があります。ヘッドフォン側でもミュートしてください。"
    } else {
        "ヘッドフォンマイクを使うと、「Hey Muse」の待ち受け中も再生音質が下がることがあります。"
    }

internal fun outputLabel(type: Int?, name: String?): String = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
        name?.takeIf { it.isNotBlank() } ?: "Bluetooth ヘッドフォン"
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "本体スピーカー"
    null -> "出力先を確認できませんでした"
    else -> name?.takeIf { it.isNotBlank() } ?: "外部機器"
}

@android.annotation.SuppressLint("ViewConstructor")
internal class BluetoothAudioPanel(
    private val activity: Activity,
    private val scope: CoroutineScope,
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
    private var test: Job? = null
    private val detail = action("機器の設定") { openDeviceSettings() }
    private val callTest = action("通話音テスト") { testOutput(AudioAttributes.USAGE_ASSISTANT) }
    private val mediaTest = action("Webチャット音") { testOutput(AudioAttributes.USAGE_MEDIA) }
    private val micTest = action("マイクテスト") { testMicrophone() }
    private val connect = action("", primary = true) {
        if (radioState() != BluetoothAdapter.STATE_OFF || !open(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))) {
            openBluetoothSettings()
        }
    }
    private val micState = line(18).apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val micHint = line(18)
    private val builtIn = action("本体マイク") { EchoMuseRuntime.setAutomaticMic(false); refreshMic() }
    private val automatic = action("自動切り替え") { EchoMuseRuntime.setAutomaticMic(true); refreshMic() }
    private val meter = View(context).apply {
        background = roundedBg(mint, 3f)
        pivotX = 0f
        scaleX = 0f
    }
    private val meterTick = object : Runnable {
        override fun run() {
            if (!isShown) return
            val volume = EchoMuseRuntime.inputLevel
            meter.scaleX = (kotlin.math.sqrt(volume / 4000f)).coerceIn(0f, 1f)
            postDelayed(this, 80)
        }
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
        place(radio, 426, 23, 228, 50)
        place(action(if (hasModePicker) "モード変更" else "音の設定") {
            if (!open(if (hasModePicker) roleIntent else Intent(Settings.ACTION_SOUND_SETTINGS))) {
                openBluetoothSettings()
            }
        }, 674, 22, 166, 52)
        place(View(context).apply { background = roundedBg(0x12FFFFFF, 18f, 0x2BFFFFFF, 1) }, 40, 86, 880, 94)
        place(ImageView(context).apply {
            setImageResource(R.drawable.ic_headphones)
            setColorFilter(SettingsColors.muted)
        }, 60, 111, 40, 40)
        place(title, 115, 91, 417, 42)
        place(hint, 115, 130, 420, 42)
        place(detail, 548, 104, 169, 58)
        place(connect, 730, 104, 168, 58)
        place(line(22, true).apply { text = "音声テスト" }, 62, 191, 170, 56)
        place(callTest, 248, 191, 197, 55)
        place(mediaTest, 458, 191, 219, 55)
        place(micTest, 690, 191, 208, 55)
        place(View(context).apply { background = roundedBg(0x12FFFFFF, 18f, 0x2BFFFFFF, 1) }, 40, 260, 880, 125)
        place(line(22, true).apply { text = "マイク入力" }, 62, 269, 135, 34)
        place(View(context).apply { background = roundedBg(0x32FFFFFF, 3f) }, 205, 283, 165, 6)
        place(meter, 205, 283, 165, 6)
        place(micState, 62, 303, 410, 34)
        place(builtIn, 484, 275, 190, 56)
        place(automatic, 686, 275, 212, 56)
        place(micHint, 62, 341, 836, 34)
        place(line(22, true).apply { text = "メディア音量" }, 42, 395, 178, 64)
        place(quieter, 241, 400, 54, 54)
        place(slider, 310, 396, 443, 62)
        place(louder, 768, 400, 54, 54)
        place(level, 836, 399, 84, 56)
    }

    fun refreshMic() {
        val state = EchoMuseRuntime.state.value
        builtIn.selectSetting(!state.automaticMic)
        automatic.selectSetting(state.automaticMic)
        micHint.text = microphoneHint(state.automaticMic || state.checkingHeadset, state.micStatus)
        micState.text = microphoneLabel(state.hasMicPermission, state.micStatus)
        micState.setTextColor(if (state.micStatus.muted) 0xFFFFB5AD.toInt() else mint)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        removeCallbacks(meterTick)
        if (isVisible) post(meterTick) else cancelTest()
    }

    private fun line(size: Int, bold: Boolean = false) = context.label("", size, bold).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        maxLines = if (bold) 1 else 2
        ellipsize = TextUtils.TruncateAt.END
        if (!bold) setTextColor(0xFFC2CEE5.toInt())
    }

    private fun action(text: String, primary: Boolean = false, onTap: () -> Unit) =
        context.label(text, 21, true).apply {
            styleButton(if (primary) SettingsButton.PRIMARY else SettingsButton.ACTION)
            setOnClickListener { onTap() }
        }

    // The Android 11 Settings app may otherwise resume the last unrelated subpage.
    private fun open(intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun openBluetoothSettings() {
        if (!open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))) {
            notify("Bluetooth 設定を開けませんでした")
        }
    }

    private fun outputs() = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()

    private fun openDeviceSettings() {
        val devices = outputs()
        val device = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val address = device?.address
        if (!address.isNullOrBlank()) {
            // LineageOS 18.1 exposes the device's phone and media switches here.
            val intent = Intent("com.android.settings.BLUETOOTH_DEVICE_DETAIL_SETTINGS")
                .setPackage("com.android.settings")
                .putExtra(":settings:show_fragment_args", Bundle().apply {
                    putString("device_address", address)
                })
            if (open(intent)) return
        }
        openBluetoothSettings()
    }

    fun cancelTest() {
        test?.cancel()
        test = null
    }

    private fun runTest(block: suspend () -> String) {
        if (test?.isActive == true) return
        test = scope.launch {
            val controls = listOf(callTest, mediaTest, micTest, builtIn, automatic)
            controls.forEach { it.isEnabled = false; it.alpha = .55f }
            try {
                val result = block()
                if (isShown) notify(result)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (isShown) notify("テストを実行できませんでした。接続を確認してください")
            } finally {
                controls.forEach { it.isEnabled = true; it.alpha = 1f }
            }
        }
    }

    private fun testOutput(usage: Int) = runTest {
        if (audio == null || audio.isStreamMute(AudioManager.STREAM_MUSIC) ||
            audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            return@runTest "メディア音量を上げてください"
        }
        val route = EarconPlayer.testOutput(usage)
        val label = if (usage == AudioAttributes.USAGE_ASSISTANT) "通話" else "Webチャット"
        val destination = outputLabel(route?.type, route?.productName?.toString())
        android.util.Log.i("EchoMic", "Output test usage=$usage type=${route?.type}")
        "$label　$destination"
    }

    private fun testMicrophone() = runTest {
        val initial = EchoMuseRuntime.state.value
        if (!initial.hasMicPermission) return@runTest "マイクの権限が必要です"
        if (initial.hardwareMicMuted) return@runTest "ミュート中です"
        val scoInput = audio?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } == true
        if (!activity.hasHeadsetInput(scoInput)) {
            return@runTest "「機器の設定」で「電話」の接続を確認してください"
        }
        EchoMuseRuntime.checkHeadset(true)
        try {
            notify("ヘッドフォンに話しかけてください。録音は保存・送信されません")
            // Ignore a previous failure until the capture loop has handled this new request.
            var started = false
            repeat(110) {
                delay(100)
                val state = EchoMuseRuntime.state.value
                val status = state.micStatus
                if (!state.hasMicPermission || status.muted) return@runTest "マイクテストを中止しました"
                if (status.input == MicInput.HEADSET) return@runTest "ヘッドフォンマイクの入力を確認しました"
                if (status.connecting || !status.unavailable) started = true
                if (started && status.silentHeadset) return@runTest "マイクを検出しましたが、音声が届きません"
                if (started && status.unavailable && status.input == MicInput.BUILT_IN) {
                    return@runTest "ヘッドフォンマイクに切り替えられませんでした"
                }
            }
            "ヘッドフォンマイクの入力を確認できませんでした"
        } finally {
            EchoMuseRuntime.checkHeadset(false)
        }
    }

    private fun radioState(): Int? {
        if (Build.VERSION.SDK_INT >= 31 &&
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
        return try { manager?.adapter?.state } catch (_: SecurityException) { null }
    }

    fun refresh() {
        val mask = try {
            Settings.Global.getLong(context.contentResolver, "bluetooth_disabled_profiles", -1L)
        } catch (_: SecurityException) { null }
        refreshMic()
        val devices = outputs()
        val media = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val headset = media ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val state = BluetoothAudioState(radioState(), bluetoothAudioMode(mask), headset?.productName?.toString())
        val enabled = state.radio == BluetoothAdapter.STATE_ON
        radio.text = when (state.radio) {
            BluetoothAdapter.STATE_ON -> "●  Bluetooth オン"
            BluetoothAdapter.STATE_OFF -> "○  Bluetooth オフ"
            else -> ""
        }
        radio.setTextColor(if (enabled) mint else 0xFFC2CEE5.toInt())
        title.text = if (enabled && headset != null) outputLabel(headset.type, state.output) else state.title
        hint.text = when {
            !enabled -> state.hint
            media != null -> "送信モード　·　メディアの音声に接続済み"
            state.mode == BluetoothAudioMode.RECEIVE -> "受信モード　·　ヘッドフォンへの送信はオフ"
            headset != null -> "通話のみ接続　·　「メディアの音声」をオンに"
            state.mode == BluetoothAudioMode.SEND -> "送信モード　·　接続先を選んでください"
            else -> state.hint
        }
        connect.text = if (state.radio == BluetoothAdapter.STATE_OFF) "オンにする" else "接続先を選ぶ"
        connect.isEnabled = state.radio == null || enabled || state.radio == BluetoothAdapter.STATE_OFF
        connect.alpha = if (connect.isEnabled) 1f else .5f
        detail.isEnabled = enabled && headset != null
        detail.alpha = if (detail.isEnabled) 1f else .5f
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
