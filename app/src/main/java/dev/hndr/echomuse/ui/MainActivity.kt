package dev.hndr.echomuse.ui

import android.Manifest
import dev.hndr.echomuse.R
import dev.hndr.echomuse.alarm.DeviceAlarms
import dev.hndr.echomuse.audio.WebChatPause
import dev.hndr.echomuse.youtube.PlaybackHandoff
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.hndr.echomuse.service.ChatAction
import dev.hndr.echomuse.service.ChatTargets
import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.hndr.echomuse.service.AccountReach
import dev.hndr.echomuse.service.CallPhase
import dev.hndr.echomuse.service.CallPreferences
import dev.hndr.echomuse.service.OpeningMode
import dev.hndr.echomuse.service.CommandPermissions
import dev.hndr.echomuse.service.EchoMuseRuntime
import dev.hndr.echomuse.service.EchoMuseService
import dev.hndr.echomuse.service.EchoMuseUiState
import dev.hndr.echomuse.service.ErrorSeverity
import dev.hndr.echomuse.service.MediaAccessService
import dev.hndr.echomuse.service.PairingAccount
import dev.hndr.echomuse.service.ScreenStage
import dev.hndr.echomuse.service.WakeTest
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.GadgetStateStore
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class PerimeterFrameView(context: android.content.Context) : View(context) {
    enum class SignalMode {
        OFF,
        CONNECTING,
        LISTENING,
        THINKING,
        SPEAKING,
        WARNING,
        ERROR,
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val strokeWidthPx = dp(9f)
    private var mode: SignalMode = SignalMode.OFF
    private var dimFactor: Float = 1f
    private var countdownEnd = 0L
    private val border = Path()
    private val remainingBorder = Path()
    private val measure = PathMeasure()
    private var phaseStartMs = System.currentTimeMillis()

    fun setCountdown(seconds: Int) {
        if (seconds == 0 && countdownEnd == 0L) return
        if (seconds > 0 && countdownEnd != 0L) return
        countdownEnd = if (seconds == 0) 0L else android.os.SystemClock.uptimeMillis() + seconds * 1000L
        invalidate()
    }

    fun setSignal(newMode: SignalMode, nightDim: Boolean) {
        val changed = mode != newMode || dimFactor != (if (nightDim) 0.55f else 1f)
        mode = newMode
        dimFactor = if (nightDim) 0.55f else 1f
        if (changed) {
            phaseStartMs = System.currentTimeMillis()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (mode == SignalMode.OFF) return

        val now = System.currentTimeMillis()
        val t = (now - phaseStartMs) / 1000.0
        val half = strokeWidthPx / 2f
        rect.set(half, half, width - half, height - half)

        val baseColor = when (mode) {
            SignalMode.OFF -> return
            SignalMode.CONNECTING -> 0xFF38BDF8.toInt()
            SignalMode.LISTENING -> 0xFF00D4FF.toInt()
            SignalMode.THINKING -> 0xFFA78BFA.toInt()
            SignalMode.SPEAKING -> 0xFF34D399.toInt()
            SignalMode.WARNING -> 0xFFF59E0B.toInt()
            SignalMode.ERROR -> 0xFFEF4444.toInt()
        }

        val pulse = when (mode) {
            SignalMode.CONNECTING -> (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 2 * PI / 1.4))).toFloat()
            SignalMode.SPEAKING -> (0.65 + 0.35 * (0.5 + 0.5 * sin(t * 2 * PI / 0.9))).toFloat()
            SignalMode.THINKING -> 0.55f
            else -> 0.95f
        }
        val alpha = (255 * pulse * dimFactor).toInt().coerceIn(40, 255)
        strokePaint.strokeWidth = strokeWidthPx
        strokePaint.color = (baseColor and 0x00FFFFFF) or (alpha shl 24)
        if (countdownEnd != 0L && mode == SignalMode.LISTENING) {
            val fraction = ((countdownEnd - android.os.SystemClock.uptimeMillis()) / 5000f).coerceIn(0f, 1f)
            border.rewind()
            border.addRoundRect(rect, dp(10f), dp(10f), Path.Direction.CW)
            measure.setPath(border, true)
            remainingBorder.rewind()
            measure.getSegment(0f, measure.length * fraction, remainingBorder, true)
            strokePaint.color = 0x40FFD38A
            canvas.drawPath(border, strokePaint)
            strokePaint.color = 0xFFFFD38A.toInt()
            canvas.drawPath(remainingBorder, strokePaint)
            if (fraction > 0f) postInvalidateDelayed(33L)
            return
        }
        canvas.drawRoundRect(rect, dp(10f), dp(10f), strokePaint)

        if (mode == SignalMode.THINKING) {
            val cycle = ((t % 1.2) / 1.2).toFloat()
            val pos = if (cycle < 0.5f) cycle * 2f else (1f - cycle) * 2f
            val bandW = width * 0.28f
            val left = pos * (width - bandW)
            sweepPaint.color = (0xFFC4B5FD.toInt() and 0x00FFFFFF) or ((240 * dimFactor).toInt() shl 24)
            canvas.drawRoundRect(left, 0f, left + bandW, strokeWidthPx * 1.15f, dp(4f), dp(4f), sweepPaint)
        }

        if (mode == SignalMode.CONNECTING || mode == SignalMode.THINKING || mode == SignalMode.SPEAKING) {
            postInvalidateDelayed(33L)
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class StageVisualizerView(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var phase: CallPhase = CallPhase.LISTENING
    private var smoothedLevel = 0.15f

    fun updateState(callPhase: CallPhase, micRms: Int) {
        phase = callPhase
        val norm = (micRms / 1800f).coerceIn(0.08f, 1.0f)
        smoothedLevel = smoothedLevel * 0.55f + norm * 0.45f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val t = System.currentTimeMillis() / 1000.0

        when (phase) {
            CallPhase.LISTENING -> {
                paint.color = Color.WHITE
                val barW = dp(9f)
                val gap = dp(9f)
                val maxH = dp(112f).coerceAtMost(height * 0.78f)
                val minH = dp(22f)
                val weights = floatArrayOf(0.55f, 0.85f, 1.0f, 0.82f, 0.52f)
                val totalW = weights.size * barW + (weights.size - 1) * gap
                var x = cx - totalW / 2f
                for (i in weights.indices) {
                    val wave = (0.85 + 0.15 * sin(t * 7.0 + i * 0.9)).toFloat()
                    val h = (minH + (maxH - minH) * smoothedLevel * weights[i] * wave).coerceIn(minH, maxH)
                    canvas.drawRoundRect(x, cy - h / 2f, x + barW, cy + h / 2f, barW / 2f, barW / 2f, paint)
                    x += barW + gap
                }
                postInvalidateDelayed(40L)
            }
            CallPhase.THINKING -> {
                val r = dp(12f)
                val gap = dp(34f)
                for (i in -1..1) {
                    val pulse = (0.35 + 0.65 * (0.5 + 0.5 * sin(t * 5.0 - i * 0.85))).toFloat()
                    val alpha = (255 * pulse).toInt().coerceIn(60, 255)
                    paint.color = (0xFFA78BFA.toInt() and 0x00FFFFFF) or (alpha shl 24)
                    val radius = r * (0.8f + 0.3f * pulse)
                    canvas.drawCircle(cx + i * gap, cy, radius, paint)
                }
                postInvalidateDelayed(40L)
            }
            else -> {
                val r = dp(24f)
                val pulse = (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 4.0))).toFloat()
                paint.color = (0xFF38BDF8.toInt() and 0x00FFFFFF) or ((220 * pulse).toInt() shl 24)
                canvas.drawCircle(cx, cy, r * (0.85f + 0.2f * pulse), paint)
                postInvalidateDelayed(40L)
            }
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var clockJob: Job? = null

    // Keep the 960-wide drawing coordinates. Show 8 has an extra 120 units of height.
    private val canvasHeight by lazy {
        val bounds = windowManager.maximumWindowMetrics.bounds
        (960 * bounds.height() / bounds.width()).coerceIn(480, 600)
    }
    private lateinit var rootFrame: FrameLayout
    private lateinit var headsetTouchSounds: HeadsetTouchSounds
    private var commandBanner: TextView? = null
    private var accountBanner: TextView? = null
    private lateinit var perimeterView: PerimeterFrameView
    private lateinit var dimScrimView: View

    private lateinit var standbyContainer: FrameLayout
    private lateinit var suspendedPanel: FrameLayout
    private lateinit var callContainer: FrameLayout
    private lateinit var webContainer: FrameLayout
    private var webPanel: WebChatPanel? = null
    private var duoPanel: DuoChatPanel? = null
    private lateinit var household: HouseholdPanel
    private lateinit var duoSetup: DuoSetup
    private lateinit var duoButton: TextView
    private val chatSettings by lazy {
        WebChatSettings(this, ::showCommandResult) { renderSettings(EchoMuseRuntime.state.value) }
    }
    private lateinit var setupContainer: FrameLayout
    private lateinit var settingsOverlay: FrameLayout
    private lateinit var alarmPanel: AlarmPanel
    private lateinit var youtube: YouTubePanel
    private var playbackHandoff: Job? = null
    private lateinit var weatherPanel: WeatherPanel
    private lateinit var calendarPanel: CalendarPanel
    private lateinit var alarmButton: TextView
    private lateinit var accountOverlay: FrameLayout
    private lateinit var accountName: TextView
    private lateinit var bluetoothBack: TextView
    private var bluetoothFromSetup = false
    private lateinit var setupAccounts: TextView
    private var accountsShownFor = ""
    private var accountsShownRevision = 0
    private var showReaches = emptyList<(EchoMuseUiState) -> Unit>()
    private var shownAccountMessage = 0L to ""

    private lateinit var micState: TextView
    private lateinit var talk: TextView
    private val standbyLayout by lazy { StandbyLayout(canvasHeight) }
    private lateinit var walk: StandbyMotion
    private lateinit var clockTextView: TextView
    private lateinit var dateTextView: TextView
    private lateinit var pinnedNoticeView: TextView
    private lateinit var standbyNightBtn: TextView
    private lateinit var standbyPrimaryCard: CharacterCard
    private lateinit var standbyCircle: FrameLayout
    private lateinit var standbyAccounts: FrameLayout
    private var otherAccounts = emptyList<PairingAccount>()
    private var shownAccountsKey: Any? = null
    private var showBadgeReaches = emptyList<(EchoMuseUiState) -> Unit>()
    private lateinit var standbyAvatarImage: ImageView
    private lateinit var standbyAvatarVideo: TextureView
    private lateinit var standbyTitleBlock: LinearLayout
    private lateinit var standbyPrimaryTitle: TextView
    private lateinit var standbyWifiHint: TextView

    private lateinit var callHeaderText: TextView
    private lateinit var callLiveVideoView: TextureView
    private lateinit var callLiveVideoCover: View
    private lateinit var callAvatarImage: ImageView
    private lateinit var stageVisualizer: StageVisualizerView
    private lateinit var captionScrollView: ScrollView
    private lateinit var captionTextView: TextView
    private lateinit var jumpLatestBtn: TextView
    private lateinit var bargeInBtn: TextView
    private lateinit var callName: TextView
    private lateinit var callMode: TextView

    private var loadedStillKey: String? = null
    private var loadedStillBitmap: Bitmap? = null
    private lateinit var callAvatarVideo: TextureView
    private var clipPlayer: MediaPlayer? = null
    private var clipTarget: TextureView? = null
    private var playingClip: File? = null
    private var playingAssets: AvatarAssets? = null
    private var resumed = false
    private val updates by lazy {
        updateSource()?.let { source ->
            UpdatePanel(this, source) {
                resumed && !isFinishing && !isDestroyed &&
                    !EchoMuseRuntime.state.value.effectiveStage.isConversation &&
                    DeviceAlarms.get(this).currentRingId() == null && !alarmPanel.isShown && !youtube.active
            }
        }
    }
    private var callLiveSurface: Surface? = null
    private var lastLiveVideoW: Int = 0
    private var lastLiveVideoH: Int = 0

    private lateinit var setupStepHeader: TextView
    private lateinit var setupCloseBtn: TextView
    private lateinit var setupTitle: TextView
    private lateinit var setupStatus: TextView
    private lateinit var setupPrimaryBtn: TextView
    private lateinit var setupSecondaryBtn: TextView
    private lateinit var setupHelpTitle: TextView
    private lateinit var setupHelp: TextView

    private lateinit var tokenStatus: TextView
    private lateinit var pairStatus: TextView
    private lateinit var wakeSwitch: android.widget.Switch
    private lateinit var callSettings: FrameLayout
    private lateinit var callPages: CallSettingsPages
    private lateinit var recordingTest: TextView
    private lateinit var bluetoothAudio: BluetoothAudioPanel
    private val topicDrafts by lazy { InterruptedTopicDrafts.restore(lastNonConfigurationInstance) }
    private var openingTopics: OpeningTopicsPanel? = null
    private var topicsButton: TextView? = null
    private lateinit var callSummary: TextView
    private var greetingButtons = emptyMap<Boolean, TextView>()
    private var greetingPending: TextView? = null
    private var nudgeButtons = emptyMap<Int, TextView>()
    private var shortVoiceButtons = emptyMap<Boolean, TextView>()
    private var sendPauseButtons = emptyMap<Int, TextView>()
    private lateinit var modeButtons: Map<TalkMode, TextView>
    private var destinationButtons = emptyMap<Boolean, TextView>()
    private var sideOptions: LinearLayout? = null
    private var sideButtons = emptyMap<Boolean, TextView>()
    private lateinit var tapAreaButtons: List<TextView>
    private lateinit var chatButton: TextView
    private lateinit var chatLabel: TextView
    private var chatDialog: AlertDialog? = null
    private var chatDialogOwner = ""
    private var endConfirmation: Pair<Long, AlertDialog>? = null
    private lateinit var sensitivityRow: LinearLayout
    private lateinit var sensitivityValue: TextView
    private lateinit var tuning: WakeTuning
    private val presets = mapOf(
        WakeTest.LOW to R.string.settings_sensitivity_low,
        WakeTest.DEFAULT to R.string.settings_sensitivity_default,
        WakeTest.HIGH to R.string.settings_sensitivity_high,
    )

    private var talkButtonOnly = true

    private var userScrolledUp = false
    private var lastAutoScrollResetJob: Job? = null
    private var lastRenderedTranscript = ""

    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
        private const val REQ_PERMISSIONS = 2001
        private const val REQ_CALENDAR = 2002
        private const val STANDBY_TITLE_LINES = 7
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureScreenUnlockedAndAwake()

        EchoMuseRuntime.initialize(this)

        buildLayout()
        applyImmersiveFullscreen()
        window.decorView.post { applyImmersiveFullscreen() }
        requestRuntimePermissionsIfNeeded()

        uiScope.launch {
            EchoMuseRuntime.state.collect { st ->
                renderState(st)
            }
        }
        uiScope.launch {
            DeviceAlarms.get(this@MainActivity).alarms.collect { alarms ->
                if (alarms.any { it.ringingSince != null }) {
                    youtube.dismiss()
                    updates?.interrupt()
                    if (weatherPanel.isShown) weatherPanel.close()
                    if (calendarPanel.isShown) calendarPanel.close()
                }
                alarmPanel.update(alarms)
                val next = alarms.mapNotNull { it.scheduledAt }.minOrNull()
                alarmButton.icon(R.drawable.ic_alarm, 26, if (next == null) Color.WHITE else mint)
                alarmButton.contentDescription = if (next == null) getString(R.string.settings_alarm) else {
                    val at = java.time.Instant.ofEpochMilli(next).atZone(java.time.ZoneId.systemDefault())
                    "アラーム　次回 " + TIME_FMT.format(at)
                }
            }
        }
        uiScope.launch {
            EchoMuseRuntime.micMessages.collect { if (resumed) showCommandResult(it) }
        }
        uiScope.launch {
            EchoMuseRuntime.alarmPreview.collect {
                youtube.dismiss()
                alarmPanel.previewRinging()
            }
        }
        if (intent.action == DeviceAlarms.SHOW_ALARMS) alarmPanel.showList()
        clockJob = uiScope.launch {
            while (isActive) {
                updateClockText()
                if (resumed && hasWindowFocus()) calendarPanel.checkForChanges()
                if (resumed && bluetoothAudio.isShown) bluetoothAudio.refresh()
                if (resumed && standbyContainer.isShown) weatherPanel.refreshIfDue(uiScope)
                val standby = resumed && hasWindowFocus() && standbyVisible()
                if (resumed) household.tick(standby, DeviceAlarms.get(this@MainActivity).currentRingId() != null)
                updates?.tick(standby && !household.occupied)
                walk.tick(standby && !household.occupied, EchoMuseRuntime.state.value.nightDimEnabled)
                delay(1000L)
            }
        }
        // The service must call startForeground on this same main thread within seconds.
        // Finish building the display before starting that clock on slow devices.
        if (Build.VERSION.SDK_INT < 34) EchoMuseService.start(this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.action == DeviceAlarms.SHOW_ALARMS) {
            youtube.dismiss()
            alarmPanel.showList()
        }
        ensureScreenUnlockedAndAwake()
        applyImmersiveFullscreen()
    }

    private fun ensureScreenUnlockedAndAwake() {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStart() {
        super.onStart()
        DeviceAlarms.get(this).setScreenVisible(true)
    }

    override fun onStop() {
        // A singleTask wake intent also pauses the visible Activity. Only stop on exit.
        playbackHandoff?.cancel()
        youtube.close()
        household.shutdown()
        EchoMuseRuntime.leaveWebChatScreen()
        weatherPanel.stop()
        DeviceAlarms.get(this).setScreenVisible(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        EchoMuseRuntime.foregroundMedia = ::handleMedia
        // Android 14+ checks microphone permission and foreground state when the service starts.
        if (Build.VERSION.SDK_INT >= 34) EchoMuseService.start(this)
        if (bluetoothAudio.isShown) bluetoothAudio.refresh()
        updates?.resume()
        shownAccountsKey = null
        renderState(EchoMuseRuntime.state.value)
        calendarPanel.refresh()
        applyImmersiveFullscreen()
        EchoMuseRuntime.boot.screenResumed()
        EchoMuseRuntime.refreshPermissions()
        EchoMuseRuntime.requestAccountChecks()
        val permissions = EchoMuseRuntime.commandPermissions
        permissions.openSettings = ::openCommandSettings
        val command = permissions.takeOnReturn() ?: return
        uiScope.launch {
            val message = withContext(Dispatchers.IO) {
                command.retry(SystemClock.elapsedRealtime(), this@MainActivity) { name, params, owner ->
                    EchoMuseRuntime.executeDeviceCommand(name, params, owner)
                }
            }
            showCommandResult(message)
        }
    }

    private fun openCommandSettings(command: CommandPermissions.Pending): Boolean {
        val intent = if (command.brightness) {
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(this, MediaAccessService::class.java).flattenToString(),
            )
        }
        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun standbyVisible() = standbyContainer.isShown && !youtube.active && !settingsOverlay.isShown &&
        !accountOverlay.isShown && !duoSetup.isShown && !alarmPanel.isShown && !weatherPanel.isShown && !calendarPanel.isShown

    private fun TextView.useDefaultBannerSize() {
        setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 23f)
        setPadding(24, 12, 24, 12)
        maxWidth = 864
    }

    // A result can outlive a screen change or a swap of the two standby columns.
    private fun positionStandbyOverlays(): Boolean {
        // The hint wraps to two lines in English. Reserve its measured lines
        // before ellipsizing a long exception, even without a command result.
        val hintLines = if (standbyWifiHint.visibility == View.VISIBLE) standbyWifiHint.lineCount else 0
        val titleLines = STANDBY_TITLE_LINES - hintLines
        if (standbyPrimaryTitle.maxLines != titleLines) {
            standbyPrimaryTitle.maxLines = titleLines
            return false
        }
        val banner = commandBanner
        val standby = banner != null && standbyVisible() && !household.occupied
        walk.positionTitle(standbyTitleBlock, standby && standbyTitleBlock.isShown)
        if (banner == null) return true
        val layout = banner.layoutParams as FrameLayout.LayoutParams
        val height = if (standby) standbyLayout.bannerHeight else WRAP_CONTENT
        if (layout.height != height) {
            if (standby) {
                banner.maxWidth = standbyLayout.columnWidth
                banner.setPadding(16, 0, 16, 0)
                banner.setAutoSizeTextTypeUniformWithConfiguration(17, 23, 1, TypedValue.COMPLEX_UNIT_PX)
            } else {
                banner.translationX = 0f
                banner.translationY = 0f
                banner.scaleX = 1f
                banner.scaleY = 1f
                banner.useDefaultBannerSize()
            }
            layout.height = height
            banner.layoutParams = layout
            return false // Measure the new bounds before drawing.
        }
        if (standby) walk.positionBanner(banner)
        return true
    }

    private fun showCommandResult(message: String) {
        commandBanner?.let { rootFrame.removeView(it) }
        val banner = label(message, 23, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, 25f)
            useDefaultBannerSize()
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        commandBanner = banner
        val layout = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        layout.bottomMargin = 32
        rootFrame.addView(banner, layout)
        banner.postDelayed({
            if (commandBanner === banner) {
                rootFrame.removeView(banner)
                commandBanner = null
            }
        }, 5_000L)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyImmersiveFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (resumed && ::calendarPanel.isInitialized && calendarPanel.visibility == View.VISIBLE) {
            if (hasFocus) calendarPanel.checkForChanges() else calendarPanel.clearContent()
        }
        if (hasFocus) applyImmersiveFullscreen()
    }

    private suspend fun handleMedia(
        name: String, params: JSONObject, owner: String, paired: () -> Boolean,
    ): JSONObject? {
        val runtime = EchoMuseRuntime
        if (name == "youtube.play" || name == "media.play" || name == "media.next" || name == "media.previous") {
            runtime.checkPlaybackAvailable()
        }
        if (name.startsWith("media.") && !youtube.hasPlayer) return null
        val before = runtime.state.value
        val chat = before.webChat
        val call = runtime.callGeneration
        fun available(): Boolean {
            val st = runtime.state.value
            return resumed && paired() && st.isPaired && st.pairedOwnerKey == owner &&
                st.suspendedVmId == null && st.wakePauseId == null && st.effectiveStage != ScreenStage.SETUP &&
                (st.webChat == null || st.webChat === chat) && (runtime.callGeneration == 0L || runtime.callGeneration == call) &&
                chat?.duo == null && chat?.testOnly != true && !alarmPanel.isShown && !household.occupied &&
                !settingsOverlay.isShown && !accountOverlay.isShown && !duoSetup.isShown &&
                !weatherPanel.isShown && !calendarPanel.isShown && DeviceAlarms.get(this).currentRingId() == null
        }
        if (!available()) throw CommandFailure("busy", "Return to the Echo Muse home screen")
        val result = youtube.command(name, params, owner, ::available) ?: return null
        if (name == "media.now_playing") return result
        playbackHandoff?.cancel()
        if (youtube.hasPlayer && (chat != null || call != 0L)) {
            // Wait for the reply to finish. Never hang up a later conversation.
            playbackHandoff = uiScope.launch {
                // Include replies that finish while youtube.command is still looking up the video.
                val handoff = PlaybackHandoff(before.videoReplyEndMs)
                while (isActive && youtube.hasPlayer && runtime.state.value.webChat === chat &&
                    runtime.callGeneration == call && runtime.state.value.pairedOwnerKey == owner) {
                    val now = SystemClock.elapsedRealtime()
                    val ready = if (chat != null) {
                        val panel = webPanel?.takeIf { resumed && it.session === chat }
                        handoff.webReady(now, panel?.phase, panel?.recording == true, panel?.lastSpeech ?: 0L)
                    } else {
                        val current = runtime.state.value
                        handoff.ready(now, resumed && current.callPhase == CallPhase.LISTENING,
                            lastSpeech = maxOf(runtime.lastCallSpeech, current.voiceTurnEndMs),
                            videoReplyEndMs = current.videoReplyEndMs)
                    }
                    if (ready) {
                        if (chat != null) runtime.endWebChat(chat) else runtime.hangupCall("youtube", expectedCall = call)
                        break
                    }
                    delay(100)
                }
            }
        }
        return result
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (alarmPanel.back()) return
        if (youtube.isShown) return youtube.dismiss()
        if (household.back()) return
        if (calendarPanel.isShown) {
            calendarPanel.close()
            return
        }
        if (weatherPanel.back(uiScope)) return
        if (duoSetup.isShown) return duoSetup.close()
        if (accountOverlay.isShown) {
            closeAccounts()
            return
        }
        if (::settingsOverlay.isInitialized && settingsOverlay.visibility == View.VISIBLE) {
            if (tuning.isShown) {
                EchoMuseRuntime.endWakeTuning()
                return
            }
            openingTopics?.takeIf { it.isShown }?.let {
                it.back()
                return
            }
            if (bluetoothAudio.isShown) {
                closeBluetoothAudio()
                return
            }
            if (callSettings.isShown) {
                callSettings.visibility = View.GONE
                return
            }
            settingsOverlay.visibility = View.GONE
            return
        }
        val st = EchoMuseRuntime.state.value
        when (st.effectiveStage) {
            ScreenStage.WEB_CHAT -> {
                st.webChat?.let { EchoMuseRuntime.endWebChat(it) }
                return
            }
            ScreenStage.CALL -> {
                EchoMuseRuntime.hangupCall("back_button")
                return
            }
            ScreenStage.SETUP -> {
                if (st.setupOverrideStep != null && st.hasSdkToken && st.isPaired) {
                    EchoMuseRuntime.openSetupStep(null)
                    return
                }
            }
            ScreenStage.STANDBY -> {
                // Ignore Back on STANDBY so the resident display never leaves the screen.
                return
            }
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::alarmPanel.isInitialized && alarmPanel.handleKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        resumed = false
        EchoMuseRuntime.foregroundMedia = null
        youtube.detachPlayer()
        calendarPanel.clearContent()
        alarmPanel.stopPreview()
        bluetoothAudio.cancelTest()
        if (EchoMuseRuntime.state.value.wakeTuning) EchoMuseRuntime.endWakeTuning()
        EchoMuseRuntime.commandPermissions.openSettings = null
        super.onPause()
        walk.stop()
        releaseClip()
    }

    override fun onRetainNonConfigurationInstance(): Any {
        // Retain only draft values, never the panel, its callbacks or a saved-state copy of the text.
        openingTopics?.interrupt()
        return topicDrafts
    }

    override fun onDestroy() {
        updates?.interrupt()
        duoSetup.close()
        closeWebPanel()
        releaseClip()
        EchoMuseRuntime.attachVideoSurface(null)
        callLiveSurface?.release()
        callLiveSurface = null
        clockJob?.cancel()
        chatDialog?.dismiss()
        endConfirmation?.second?.dismiss()
        uiScope.cancel()
        headsetTouchSounds.restore()
        super.onDestroy()
    }

    private fun applyImmersiveFullscreen() {
        window.insetsController?.let { ctrl ->
            ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val required = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        val needed = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            EchoMuseRuntime.refreshPermissions()
        }
    }

    private fun requestCalendarAccess() {
        val permission = Manifest.permission.READ_CALENDAR
        if (getPreferences(MODE_PRIVATE).getBoolean("calendarDenied", false) &&
            !shouldShowRequestPermissionRationale(permission)) {
            val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            try {
                startActivity(settings)
                return
            } catch (_: ActivityNotFoundException) {
                // Some system images have no app settings screen.
            }
        }
        requestPermissions(arrayOf(permission), REQ_CALENDAR)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CALENDAR) {
            val denied = grantResults.firstOrNull() == PackageManager.PERMISSION_DENIED
            getPreferences(MODE_PRIVATE).edit().putBoolean("calendarDenied", denied).apply()
            if (resumed) calendarPanel.refresh()
            return
        }
        EchoMuseRuntime.refreshPermissions()
    }

    private fun buildLayout() {
        talkButtonOnly = getPreferences(MODE_PRIVATE).getBoolean("talkButtonOnly", true)
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(0xFF11172E.toInt())
        }

        household = HouseholdPanel(this, uiScope, ::showCommandResult, { loadedStillBitmap }) {
            standbyPrimaryCard.cancelSwipe()
            EchoMuseRuntime.cancelSwitch()
            walk.stop()
            settingsOverlay.visibility = View.GONE
        }
        weatherPanel = WeatherPanel(this)
        calendarPanel = CalendarPanel(this)
        standbyContainer = buildStandbyLayout()
        callContainer = buildCallLayout()
        setupContainer = buildSetupLayout()
        suspendedPanel = buildSuspendedLayout()
        settingsOverlay = buildSettingsOverlay()
        accountOverlay = FrameLayout(this).apply {
            setBackgroundColor(0xFF11172E.toInt())
            isClickable = true
            visibility = View.GONE
        }

        perimeterView = PerimeterFrameView(this)
        dimScrimView = View(this).apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = false
        }

        fun addScreen(screen: FrameLayout) {
            val margin = (canvasHeight - 480) / 2
            if (margin > 0) screen.setPadding(0, margin, 0, margin)
            rootFrame.addView(screen, MATCH_PARENT, MATCH_PARENT)
        }

        rootFrame.addView(standbyContainer, MATCH_PARENT, MATCH_PARENT)
        addScreen(callContainer)
        webContainer = FrameLayout(this)
        addScreen(webContainer)
        addScreen(setupContainer)
        addScreen(suspendedPanel)
        addScreen(weatherPanel)
        addScreen(calendarPanel)
        addScreen(settingsOverlay)
        addScreen(accountOverlay)
        duoSetup = DuoSetup(this, uiScope) { open ->
            standbyAccounts.visibility = if (open) View.INVISIBLE else View.VISIBLE
        }
        addScreen(duoSetup)
        addScreen(household)
        rootFrame.addView(perimeterView, MATCH_PARENT, MATCH_PARENT)
        rootFrame.addView(dimScrimView, MATCH_PARENT, MATCH_PARENT)
        youtube = YouTubePanel(this, canvasHeight) { renderState(EchoMuseRuntime.state.value) }
        rootFrame.addView(youtube, MATCH_PARENT, MATCH_PARENT)
        alarmPanel = AlarmPanel(this, uiScope)
        addScreen(alarmPanel)

        // Scale views and touch coordinates together without distorting video or circles.
        val display = FrameLayout(this).apply {
            setBackgroundColor(0xFF11172E.toInt())
            addView(rootFrame, FrameLayout.LayoutParams(960, canvasHeight, Gravity.CENTER))
            addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                val scale = minOf((r - l) / 960f, (b - t).toFloat() / canvasHeight)
                rootFrame.scaleX = scale
                rootFrame.scaleY = scale
            }
        }
        rootFrame.viewTreeObserver.addOnPreDrawListener(::positionStandbyOverlays)
        headsetTouchSounds = HeadsetTouchSounds(rootFrame)
        setContentView(display)
        updateClockText()
    }

    private fun TextView.icon(id: Int, size: Int, color: Int = Color.WHITE) {
        val image = getDrawable(id)!!.mutate()
        image.setTint(color)
        image.setBounds(0, 0, size, size)
        compoundDrawablePadding = 10
        setCompoundDrawables(image, null, null, null)
    }

    private fun roundButton(id: Int, description: String, action: () -> Unit) = label("", 1).apply {
        background = roundedBg(0x12FFFFFF, 27f, 0x2BFFFFFF, 1)
        icon(id, 26)
        setPadding(14, 0, 14, 0)
        contentDescription = description
        setOnClickListener { action() }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) walk.touch(true)
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            walk.touch(false)
        }
        return handled
    }

    private fun buildSuspendedLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        addView(ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, MATCH_PARENT, MATCH_PARENT)
        addView(View(context).apply { setBackgroundColor(0xB509152D.toInt()) }, MATCH_PARENT, MATCH_PARENT)
        place(label(getString(R.string.app_name), 24, true).apply {
            icon(R.drawable.ic_wave, 34, mint)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
        }, 36, 24, 240, 54)
        place(roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            openSettings()
        }, 866, 24, 54, 54)
        place(label(getString(R.string.suspended_title), 46, true), 0, 91, 960, 66)
        place(label(getString(R.string.suspended_subtitle), 30), 0, 170, 960, 54)
        place(label("muse.ai", 88, true).apply { setTextColor(mint) }, 0, 230, 960, 114)
        place(label(getString(R.string.suspended_footer), 24), 0, 383, 960, 48)
    }

    private fun buildStandbyLayout() = FrameLayout(this).apply {
        val lake = ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
            translationX = 55f
        }
        place(lake, -67, -34, 1094, canvasHeight + 68)
        val shade = View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x000A1536, 0x9E0A1536.toInt(), 0xBB0B1639.toInt()))
            alpha = 0f
        }
        place(shade, 240, 0, 720, canvasHeight)
        val layout = standbyLayout
        val panel = FrameLayout(context)
        addView(panel, MATCH_PARENT, MATCH_PARENT)
        val header = FrameLayout(context)
        panel.place(header, layout.side, layout.edge, layout.columnWidth, layout.headerHeight)
        val brand = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            accountName = label("Echo Muse", 22, true).apply {
                icon(R.drawable.ic_wave, 32, mint)
                maxWidth = 194
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                contentDescription = "アカウントを切り替える"
                setOnClickListener { showAccounts() }
            }
            addView(accountName, WRAP_CONTENT, MATCH_PARENT)
            micState = label("", 17, true).apply { setPadding(12, 0, 0, 0) }
            addView(micState)
        }
        header.place(brand, 0, 0, 241, 54)
        chatLabel = label("", 17, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(SettingsColors.muted)
        }
        header.place(chatLabel, 4, 56, 430, 24)
        alarmButton = roundButton(R.drawable.ic_alarm, getString(R.string.settings_alarm)) { alarmPanel.showList() }
        header.place(alarmButton, 248, 0, 54, 54)
        standbyNightBtn = roundButton(R.drawable.ic_moon, getString(R.string.cd_night_mode)) { EchoMuseRuntime.toggleNightDim() }
        header.place(standbyNightBtn, 316, 0, 54, 54)
        val gear = roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            walk.stop()
            openSettings()
        }
        header.place(gear, 384, 0, 54, 54)
        val clock = FrameLayout(context).apply {
            clockTextView = label("", layout.timeSize).apply {
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                letterSpacing = -0.04f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            place(clockTextView, 0, 0, layout.columnWidth, layout.summaryTop)
            dateTextView = label("", 23).apply {
                background = roundedBg(0x550B142C, 29f, 0x30FFFFFF, 1)
                icon(R.drawable.ic_calendar, 25, mint)
                setPadding(15, 0, 6, 0)
                isSingleLine = true
                setOnClickListener { calendarPanel.open(uiScope, ::requestCalendarAccess) }
            }
            place(dateTextView, 5, layout.summaryTop, 226, 58)
            place(weatherPanel.summary, 241, layout.summaryTop, 202, 58)
            weatherPanel.summary.setOnClickListener { weatherPanel.open(uiScope) }
            pinnedNoticeView = label("", 17).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            place(pinnedNoticeView, 5, layout.summaryTop + 60, layout.columnWidth, 48)
        }
        panel.place(clock, layout.side - 5, layout.clockTop, layout.columnWidth + 5, layout.clockHeight)
        val portrait = FrameLayout(context)
        panel.place(portrait, layout.portraitLeft, layout.portraitTop, layout.portraitWidth, layout.portraitHeight)
        // Leaves room for the badges on the outer side.
        standbyCircle = FrameLayout(context).apply {
            background = roundedBg(0x17FFFFFF, 196f)
            pivotX = 0f
            pivotY = 196f
        }
        portrait.place(standbyCircle, 0, layout.circleTop, layout.circleSize, layout.circleSize)
        val rim = View(context).apply { background = roundedBg(0x75FFFFFF, 187f) }
        standbyCircle.place(rim, 9, 9, 374, 374)
        standbyPrimaryCard = CharacterCard(context, uiScope, ::neighborAccount,
            { EchoMuseRuntime.state.value.reachOf(it) }) { account ->
            // Draw the new character before the preview that covers it goes away.
            EchoMuseRuntime.switchAccount(account).also { if (it) renderState(EchoMuseRuntime.state.value) }
        }.apply {
            background = roundedBg(Color.WHITE, 184f)
            outlineProvider = roundedOutline(184f)
            clipToOutline = true
        }
        standbyCircle.place(standbyPrimaryCard, 12, 12, 368, 368)
        standbyAvatarImage = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        standbyPrimaryCard.content.place(standbyAvatarImage, 17, 33, 335, 335)
        standbyAvatarVideo = avatarVideo()
        standbyPrimaryCard.content.place(standbyAvatarVideo, 17, 33, 335, 335)
        // Keep the Wi-Fi hint visible even when an exception message is truncated.
        standbyPrimaryTitle = label("", 23, true).apply {
            setTextColor(ink)
            maxLines = STANDBY_TITLE_LINES
            ellipsize = TextUtils.TruncateAt.END
        }
        standbyWifiHint = label(getString(R.string.standby_long_press_wifi), 23, true).apply {
            setTextColor(ink)
            visibility = View.GONE
        }
        standbyTitleBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 0, 44, 0)
            addView(standbyPrimaryTitle, MATCH_PARENT, WRAP_CONTENT)
            addView(standbyWifiHint, MATCH_PARENT, WRAP_CONTENT)
        }
        standbyPrimaryCard.content.addView(standbyTitleBlock,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        updates?.let {
            standbyCircle.addView(it.badge, FrameLayout.LayoutParams(134, 48, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = 24
            })
        }
        // The badges sit in the corners outside the circle, on the outer side of the screen.
        standbyAccounts = RoundButtons(context)
        portrait.place(standbyAccounts, layout.badgeLeft, 0, layout.badgeSize, layout.portraitHeight)
        talk = label("", 25, true).apply {
            setTextColor(ink)
        }
        portrait.place(household.badge, (layout.portraitWidth - 228) / 2, layout.householdTop, 228, 48)
        household.attachPortrait(standbyPrimaryCard)
        val actions = FrameLayout(context)
        actions.place(talk, 0, 0, layout.columnWidth, layout.actionsHeight)
        duoButton = label("キャラトーク", 21, true).apply {
            background = roundedBg(0xDD27355C.toInt(), 37f, 0x88C7D5FF.toInt(), 2)
            setOnClickListener {
                if (otherAccounts.isEmpty()) return@setOnClickListener
                standbyPrimaryCard.cancelSwipe()
                EchoMuseRuntime.cancelSwitch()
                walk.stop()
                duoSetup.open(EchoMuseRuntime.selectedAccount(), otherAccounts)
            }
        }
        actions.place(duoButton, 252, 0, 186, layout.actionsHeight)
        panel.place(actions, layout.side, layout.actionsTop, layout.columnWidth, layout.actionsHeight)
        walk = StandbyMotion(layout, panel, lake, shade, portrait, standbyCircle, standbyAccounts,
            household.badge, clock, actions, header)
    }

    private fun buildCallLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setBackgroundColor(0xFF11172E.toInt())
        callName = label("", 24, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            icon(R.drawable.ic_wave, 34, mint)
        }
        place(callName, 484, 28, 236, 54)
        callMode = label("", 18).apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
        }
        place(callMode, 724, 28, 196, 54)
        val orb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = 396f
            setGradientCenter(.65f, .28f)
            colors = intArrayOf(0xFFD3FFF7.toInt(), 0xFF47C9D6.toInt(), 0xFF6158C7.toInt(), 0xFFFFABAF.toInt())
        }
        val callBodyFrame = FrameLayout(context).apply {
            outlineProvider = roundedOutline(210f)
            clipToOutline = true
        }
        place(callBodyFrame, 30, 30, 420, 420)
        callLiveVideoView = TextureView(context).apply {
            visibility = View.GONE
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    callLiveSurface?.release()
                    val surf = Surface(st)
                    callLiveSurface = surf
                    EchoMuseRuntime.attachVideoSurface(surf)
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    EchoMuseRuntime.attachVideoSurface(null)
                    callLiveSurface?.release()
                    callLiveSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        val videoBackdrop = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(videoBackdrop, MATCH_PARENT, MATCH_PARENT)
        callBodyFrame.place(callLiveVideoView, 35, 35, 350, 350)
        callLiveVideoCover = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(callLiveVideoCover, MATCH_PARENT, MATCH_PARENT)
        callAvatarImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
        }
        callBodyFrame.place(callAvatarImage, 19, 38, 382, 382)
        callAvatarVideo = avatarVideo()
        callBodyFrame.place(callAvatarVideo, 19, 38, 382, 382)
        stageVisualizer = StageVisualizerView(context).apply { background = orb }
        callBodyFrame.addView(stageVisualizer, MATCH_PARENT, MATCH_PARENT)
        callHeaderText = label("", 23, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(mint)
        }
        place(callHeaderText, 484, 88, 436, 58)
        captionScrollView = ScrollView(context).apply {
            setPadding(0, 6, 0, 6)
            isVerticalScrollBarEnabled = true
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_MOVE || ev.action == MotionEvent.ACTION_DOWN) {
                    userScrolledUp = true
                    jumpLatestBtn.visibility = View.VISIBLE
                    scheduleAutoScrollResume()
                }
                false
            }
            captionTextView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setLineSpacing(dp(6).toFloat(), 1.15f)
                setTextColor(0xFFFFFFFF.toInt())
            }
            addView(captionTextView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        place(captionScrollView, 484, 146, 436, 220)
        jumpLatestBtn = TextView(context).apply {
            text = getString(R.string.call_jump_latest)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF0B0E14.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(0xFF38BDF8.toInt(), dp(20).toFloat())
            visibility = View.GONE
            setOnClickListener {
                userScrolledUp = false
                visibility = View.GONE
                captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }
        place(jumpLatestBtn, 739, 308, 176, 54)
        bargeInBtn = label(getString(R.string.call_barge_in), 22, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, 32f)
            setOnClickListener {
                if (EchoMuseRuntime.state.value.callPhase == CallPhase.SPEAKING) EchoMuseRuntime.bargeInCall()
            }
        }
        place(bargeInBtn, 484, 382, 190, 64)
        val hangup = label(getString(R.string.call_hangup), 23, true).apply {
            background = roundedBg(0xFFFA686D.toInt(), 32f)
            setTextColor(0xFF240D14.toInt())
            icon(R.drawable.ic_phone, 26, 0xFF240D14.toInt())
            setPadding(30, 0, 30, 0)
            setOnClickListener { EchoMuseRuntime.hangupCall() }
        }
        place(hangup, 766, 382, 154, 64)
    }

    private fun buildSetupLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setupStepHeader = label("", 30, true).apply { gravity = Gravity.CENTER_VERTICAL }
        place(setupStepHeader, 40, 28, 392, 54)
        place(menuButton(getString(R.string.settings_bluetooth)) {
            openSettings()
            openBluetoothAudio(fromSetup = true)
        }, 442, 28, 194, 54)
        setupAccounts = menuButton(getString(R.string.settings_switch_account)) { showAccounts() }
        place(setupAccounts, 650, 28, 190, 54)
        setupCloseBtn = roundButton(R.drawable.ic_close, getString(R.string.cd_back_to_standby)) { EchoMuseRuntime.openSetupStep(null) }
        place(setupCloseBtn, 866, 28, 54, 54)
        setupTitle = label("", 26, true)
        place(setupTitle, 40, 94, 880, 44)
        setupStatus = label("", 20).apply { setTextColor(mint) }
        place(setupStatus, 40, 140, 880, 74)
        setupHelpTitle = label("", 20, true)
        place(setupHelpTitle, 40, 218, 880, 36)
        setupHelp = label("", 19).apply {
            setTextColor(0xFFD4DAEF.toInt())
            setLineSpacing(6f, 1f)
        }
        place(setupHelp, 40, 256, 880, 108)
        val actions = LinearLayout(context).apply { gravity = Gravity.CENTER }
        setupSecondaryBtn = label("", 20, true).apply {
            background = roundedBg(0x12FFFFFF, 30f, 0x2BFFFFFF, 1)
            setPadding(26, 0, 26, 0)
        }
        actions.addView(setupSecondaryBtn, LinearLayout.LayoutParams(WRAP_CONTENT, 60).apply { marginEnd = 16 })
        setupPrimaryBtn = label("", 20, true).apply {
            setTextColor(ink)
            setPadding(30, 0, 30, 0)
        }
        actions.addView(setupPrimaryBtn, WRAP_CONTENT, 60)
        place(actions, 40, 380, 880, 60)
    }

    private fun settingsButtonBackground() = roundedBg(0xFF415576.toInt(), 24f, 0xFF7389A9.toInt(), 2)
    private fun settingsPanel() = FrameLayout(this).apply { background = roundedBg(0xFF253555.toInt(), 22f) }

    private fun menuButton(
        title: String,
        role: SettingsButton = SettingsButton.NAVIGATE,
        action: () -> Unit,
    ) = label(title, 20, true).apply {
        styleButton(role)
        setOnClickListener { action() }
    }

    private fun closeAccounts() {
        // Leaving this screen or choosing the current account means staying with it.
        EchoMuseRuntime.cancelSwitch()
        accountOverlay.visibility = View.GONE
        renderState(EchoMuseRuntime.state.value)
    }

    private fun showAccounts() = with(accountOverlay) {
        standbyPrimaryCard.cancelSwipe()
        removeAllViews()
        walk.stop()
        standbyContainer.visibility = View.GONE
        visibility = View.VISIBLE
        val current = EchoMuseRuntime.state.value
        accountsShownFor = current.pairedOwnerKey
        accountsShownRevision = current.accountsRevision
        showReaches = emptyList()
        EchoMuseRuntime.requestAccountChecks()
        place(label(getString(R.string.settings_accounts), 30, true), 40, 28, 160, 54)
        place(roundButton(R.drawable.ic_close, "閉じる", ::closeAccounts), 866, 28, 54, 54)
        if (current.isPaired) {
            place(menuButton("＋ アカウントを追加", SettingsButton.ACTION) {
                settingsOverlay.visibility = View.GONE
                EchoMuseRuntime.addAccount()
                closeAccounts()
            }, 580, 28, 260, 54)
        }
        val list = LinearLayout(context).apply { gravity = Gravity.CENTER_HORIZONTAL }
        var selected: View? = null
        for (account in EchoMuseRuntime.availableAccounts()) {
            val active = account.store.loadPairing()?.pairingId == current.pairedOwnerKey
            val card = accountCard(account, active)
            if (active) selected = card
            list.addView(card, LinearLayout.LayoutParams(264, MATCH_PARENT).apply { setMargins(10, 0, 10, 0) })
        }
        val scroll = HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(30, 0, 30, 0)
            addView(list, MATCH_PARENT, MATCH_PARENT)
        }
        place(scroll, 0, 116, 960, 340)
        scroll.post { selected?.let { scroll.scrollTo(it.left + it.width / 2 - 450, 0) } }
    }

    private fun accountCard(account: PairingAccount, active: Boolean) = FrameLayout(this).apply {
        val name = account.label().let { if (it == account.identity.bleName) "Muse" else it }
        contentDescription = "$name、選択中"
        val avatar = AccountAvatar(context, 240).apply {
            makeRound(if (active) mint else 0x40FFFFFF, if (active) 8 else 2)
            show(account, uiScope)
        }
        place(avatar, 12, 0, 240, 240)
        if (active) {
            place(label("選択中", 19, true).apply {
                setTextColor(ink)
                background = roundedBg(mint, 18f)
            }, 82, 214, 100, 36)
        } else {
            val status = label("", 19, true).apply { setTextColor(ink) }
            place(status, 52, 214, 160, 36)
            val showReach = { st: EchoMuseUiState ->
                val reach = st.reachOf(account)
                avatar.showReach(reach)
                status.text = reach.text
                status.background = roundedBg(reachColor(reach), 18f)
                contentDescription = "$name に切り替える、${reach.text}"
            }
            showReach(EchoMuseRuntime.state.value)
            showReaches += showReach
        }
        place(label(name, 27, true).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, 0, 256, 264, 42)
        place(label(account.identity.bleName, 17).apply { setTextColor(0xFFB4C1DF.toInt()) }, 0, 300, 264, 30)
        setOnClickListener {
            settingsOverlay.visibility = View.GONE
            // Stay here while checking an account that was not reachable.
            if (active || EchoMuseRuntime.switchAccount(account)) closeAccounts()
        }
    }

    // Swiping left brings in the next account, swiping right the previous one.
    private fun neighborAccount(next: Boolean) = if (next) otherAccounts.firstOrNull() else otherAccounts.lastOrNull()

    private fun renderAccountBadges(st: EchoMuseUiState) {
        val key = st.pairedOwnerKey to st.accountsRevision
        if (shownAccountsKey == key) {
            showBadgeReaches.forEach { it(st) }
            return
        }
        shownAccountsKey = key
        showBadgeReaches = emptyList()
        otherAccounts = EchoMuseRuntime.otherAccounts()
        val size = standbyLayout.badgeSize
        walk.badgesShown = otherAccounts.isNotEmpty()
        standbyAccounts.removeAllViews()
        fun badge(account: PairingAccount, y: Int) {
            val name = account.label()
            val avatar = AccountAvatar(this, size, animated = true).apply {
                show(account, uiScope)
                setOnClickListener {
                    standbyPrimaryCard.cancelSwipe() // The last choice wins.
                    EchoMuseRuntime.switchAccount(account)
                }
            }
            standbyAccounts.place(avatar, 0, y, size, size)
            val mark = ImageView(this).apply { setPadding(6, 6, 6, 6) }
            standbyAccounts.place(mark, size - 36, if (y == 0) 0 else y + size - 36, 36, 36)
            val showReach = { state: EchoMuseUiState ->
                val reach = state.reachOf(account)
                avatar.showReach(reach)
                avatar.makeRound(reachColor(reach), 3)
                avatar.contentDescription = "$name に切り替える、${reach.text}"
                mark.background = roundedBg(reachColor(reach), 18f, ink, 2)
                mark.setImageResource(when (reach) {
                    AccountReach.READY -> R.drawable.ic_check
                    AccountReach.UNKNOWN -> R.drawable.ic_more
                    AccountReach.SUSPENDED -> R.drawable.ic_moon
                    AccountReach.UNREACHABLE -> R.drawable.ic_close
                })
                mark.setColorFilter(ink)
            }
            showReach(st)
            showBadgeReaches += showReach
        }
        otherAccounts.firstOrNull()?.let { badge(it, standbyLayout.badgeBottom) }
        if (otherAccounts.size == 2) badge(otherAccounts[1], 0)
        if (otherAccounts.size > 2) {
            standbyAccounts.place(label("+${otherAccounts.size - 1}", 38, true).apply {
                background = roundedBg(0xB50B142C.toInt(), 58f, mint, 3)
                contentDescription = "ほかのアカウントを選ぶ"
                setOnClickListener { showAccounts() }
            }, 0, 0, size, size)
        }
    }

    private fun openSettings() {
        // The settings belong to the current account, so it must not change behind them.
        standbyPrimaryCard.cancelSwipe()
        EchoMuseRuntime.cancelSwitch()
        renderSettings(EchoMuseRuntime.state.value)
        bluetoothAudio.visibility = View.GONE
        callSettings.visibility = View.GONE
        settingsOverlay.visibility = View.VISIBLE
    }

    private fun openBluetoothAudio(fromSetup: Boolean = false) {
        bluetoothFromSetup = fromSetup
        bluetoothBack.setBackTarget(when {
            fromSetup -> getString(R.string.settings_setup)
            callSettings.isShown -> getString(R.string.settings_calls)
            else -> getString(R.string.settings_title)
        })
        bluetoothAudio.refresh()
        bluetoothAudio.visibility = View.VISIBLE
    }

    private fun closeBluetoothAudio() {
        bluetoothAudio.visibility = View.GONE
        if (bluetoothFromSetup) settingsOverlay.visibility = View.GONE
    }

    private fun buildSettingsOverlay() = FrameLayout(this).apply {
        val overlay = this
        setBackgroundColor(0xFF11172E.toInt())
        visibility = View.GONE
        isClickable = true
        place(label(getString(R.string.settings_title), 22, true), 12, 28, 98, 54)
        bluetoothAudio = BluetoothAudioPanel(this@MainActivity, uiScope, ::showCommandResult)
        bluetoothBack = menuButton(getString(R.string.settings_title), SettingsButton.BACK) { closeBluetoothAudio() }
        bluetoothAudio.place(bluetoothBack, 40, 22, 148, 52)
        bluetoothAudio.place(roundButton(R.drawable.ic_close, getString(R.string.cd_close)) { overlay.visibility = View.GONE }, 866, 21, 54, 54)
        if (chatSettings.available) place(menuButton(getString(R.string.settings_household), action = household::show), 119, 30, 184, 50)
        updates?.let { place(menuButton(getString(R.string.settings_check_updates), SettingsButton.ACTION, it::open), 314, 30, 168, 50) }
        place(menuButton(getString(R.string.settings_alarm)) { alarmPanel.showList() }, 500, 30, 156, 50)
        place(menuButton(getString(R.string.settings_accounts)) { showAccounts() }, 674, 30, 168, 50)
        place(roundButton(R.drawable.ic_close, getString(R.string.cd_close)) { overlay.visibility = View.GONE }, 866, 28, 54, 54)
        fun settingsEntry(title: String, y: Int, x: Int = 40, width: Int = 880) = FrameLayout(context).apply {
            background = navigationBackground(18f)
            place(label(title, 25, true).apply {
                setTextColor(SettingsColors.navigation)
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
            }, 24, 0, 204, 76)
            overlay.place(this, x, y, width, 76)
        }
        val entry = settingsEntry(getString(R.string.settings_calls), 104)
        callSummary = label("", 20).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        entry.place(callSummary, 150, 0, 706, 76)
        settingsEntry(getString(R.string.settings_bluetooth), 192, width = 430).setOnClickListener { openBluetoothAudio() }
        settingsEntry(getString(R.string.youtube_title), 192, 490, 430).setOnClickListener {
            val st = EchoMuseRuntime.state.value
            if (st.pairedOwnerKey.isBlank() || !st.isPaired || st.effectiveStage != ScreenStage.STANDBY) {
                showCommandResult(getString(R.string.youtube_pair))
            } else {
                overlay.visibility = View.GONE
                youtube.showLibrary(st.pairedOwnerKey)
                renderState(st)
            }
        }
        callSettings = FrameLayout(context).apply {
            setBackgroundColor(0xFF11172E.toInt())
            isClickable = true
            visibility = View.GONE
            place(menuButton(getString(R.string.settings_title), SettingsButton.BACK) { callSettings.visibility = View.GONE }, 40, 12, 144, 52)
            place(label(getString(R.string.settings_calls), 27, true), 196, 12, 132, 52)
            place(roundButton(R.drawable.ic_close, getString(R.string.cd_close)) { overlay.visibility = View.GONE }, 866, 11, 54, 54)
        }
        entry.setOnClickListener { callSettings.visibility = View.VISIBLE }
        val headerActions = LinearLayout(context).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            addView(menuButton(getString(R.string.settings_bluetooth)) { openBluetoothAudio() }, 190, 52)
            recordingTest = menuButton(getString(R.string.settings_recording_test), SettingsButton.ACTION, chatSettings::testRecognition)
            addView(recordingTest, LinearLayout.LayoutParams(136, 52).apply { marginStart = 16 })
        }
        callSettings.place(headerActions, 500, 12, 342, 52)
        val modeTop = 76
        val modeHeight = 60
        callPages = CallSettingsPages(context)
        callSettings.place(callPages, 0, modeTop + modeHeight, 960, 480 - modeTop - modeHeight)
        val buttonHeight = 48
        var rows = callSettings
        var rowHeight = modeHeight
        var nextY = modeTop
        fun line(title: String) = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(title, 22).apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        fun row(title: String): LinearLayout {
            val y = nextY
            nextY += rowHeight
            val line = line(title)
            rows.place(line, 40, y, 880, rowHeight)
            rows.place(View(context).apply { setBackgroundColor(0x21FFFFFF) }, 40, y, 880, 1)
            return line
        }
        fun LinearLayout.option(
            name: String, padding: Int = 24, role: SettingsButton = SettingsButton.OPTION, action: () -> Unit,
        ): TextView {
            val button = label(name, 19, true).apply {
                setPadding(padding, 0, padding, 0)
                styleButton(role)
                setOnClickListener { action() }
            }
            addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, buttonHeight).apply { marginStart = 14 })
            return button
        }
        val callTarget = line(getString(R.string.settings_call_target))
        callPages.destination.addView(callTarget, MATCH_PARENT, MATCH_PARENT)
        chatButton = callTarget.option("", role = SettingsButton.NAVIGATE) { showChatPicker() }.apply {
            maxWidth = 544
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            val arrow = requireNotNull(context.getDrawable(R.drawable.ic_expand_more)).mutate()
            arrow.setTint(SettingsColors.navigation)
            arrow.setBounds(0, 0, 24, 24)
            setCompoundDrawablesRelative(null, null, arrow, null)
            compoundDrawablePadding = 12
        }
        val modes = row(getString(R.string.settings_row_call_mode))
        modeButtons = TalkMode.entries.filter { it != TalkMode.WEB || chatSettings.available }.associateWith { mode ->
            modes.option(getString(mode.title)) {
                if (mode != TalkMode.WEB) EchoMuseRuntime.setVideoCallMode(mode == TalkMode.VIDEO)
                chatSettings.select(mode == TalkMode.WEB)
            }
        }
        if (chatSettings.available) {
            fun chatRow(title: String) = line(title).also {
                callPages.conversation.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            }
            fun invitationRow(title: String) = line(title).also {
                callPages.invitations.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            }
            val destination = chatRow("使用するスレッド")
            destinationButtons = mapOf(
                false to destination.option("メインチャット") { chatSettings.selectSideChat(false) },
                true to destination.option("サイドチャット") { chatSettings.selectSideChat(true) },
            )
            val policy = chatRow("サイドチャットの開始方法")
            sideOptions = policy
            sideButtons = mapOf(
                true to policy.option("毎回新規") { chatSettings.selectNewSideChat(true) },
                false to policy.option("前回の続き") { chatSettings.selectNewSideChat(false) },
            )
            val sendPause = chatRow("話し終わってから送信まで")
            sendPauseButtons = WebChatPause.choicesMs.associateWith { ms ->
                val seconds = (ms / 1000.0).toString().removeSuffix(".0")
                sendPause.option("${seconds}秒", padding = 16) { chatSettings.sendPause(ms) }
            }
            val shortVoice = chatRow("短い日本語の聞き取りを補助")
            shortVoiceButtons = listOf(false, true).associateWith { on ->
                shortVoice.option(if (on) "オン" else "オフ") { chatSettings.shortVoiceHint(on) }
            }

            callPages.invitations.addView(label("メインチャットとサイドチャットで共通です", 17).apply {
                setTextColor(SettingsColors.muted)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }, MATCH_PARENT, 36)
            val greeting = invitationRow("開始時に話しかける")
            greetingPending = label(getString(R.string.opening_greet_pending), 17).apply {
                setTextColor(SettingsColors.muted)
                greeting.addView(this)
            }
            greetingButtons = listOf(false, true).associateWith { on ->
                greeting.option(if (on) "オン" else "オフ") { chatSettings.greet(on) }
            }
            val selection = invitationRow("開始時の話題")
            val topics = OpeningTopicsPanel(context, topicDrafts)
            openingTopics = topics
            callSettings.place(topics, 0, 0, 960, 480)
            val picker = label("", 19, true).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPaddingRelative(14, 0, 10, 0)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                background = roundedBg(0xFF0C1226.toInt(), 8f, SettingsColors.navigation, 2)
                val arrow = requireNotNull(context.getDrawable(R.drawable.ic_expand_more)).mutate()
                arrow.setTint(SettingsColors.navigation)
                arrow.setBounds(0, 0, 24, 24)
                setCompoundDrawablesRelative(null, null, arrow, null)
                compoundDrawablePadding = 8
                setOnClickListener { chatSettings.editTopics(topics, manage = false) }
            }
            selection.addView(picker, LinearLayout.LayoutParams(300, buttonHeight).apply { marginStart = 12 })
            topicsButton = picker
            val silence = invitationRow("沈黙後に話しかける")
            nudgeButtons = CallPreferences.NUDGE_SECONDS.associateWith { seconds ->
                silence.option(if (seconds == 0) "オフ" else "${seconds}秒", padding = 16) { chatSettings.nudge(seconds) }
            }
            invitationRow("表示名・送信文・抽選の時間帯").option("話題の管理", role = SettingsButton.NAVIGATE) {
                chatSettings.editTopics(topics, manage = true)
            }
        }
        rows = callPages.controls
        rowHeight = 72
        nextY = 0
        val tapArea = row(getString(R.string.settings_tap_area))
        tapAreaButtons = listOf(getString(R.string.settings_button_only), getString(R.string.settings_button_character)).mapIndexed { index, name ->
            tapArea.option(name) {
                talkButtonOnly = index == 0
                getPreferences(MODE_PRIVATE).edit().putBoolean("talkButtonOnly", talkButtonOnly).apply()
                renderState(EchoMuseRuntime.state.value)
            }
        }
        wakeSwitch = android.widget.Switch(context).apply {
            contentDescription = getString(R.string.cd_wake_listening)
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, Color.LTGRAY))
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0xFF338881.toInt(), 0xFF65718B.toInt()))
            switchMinWidth = 70
            setOnClickListener { EchoMuseRuntime.setWakeWordEnabled(isChecked) }
        }
        row("Hey Muse ・ " + getString(R.string.settings_row_wake)).addView(wakeSwitch, 80, rowHeight)
        sensitivityRow = row(getString(R.string.settings_row_sensitivity))
        sensitivityValue = label("", 19, true).apply {
            minWidth = 128
            setPadding(24, 0, 14, 0)
            background = settingsButtonBackground()
            val chevron = getDrawable(R.drawable.ic_next)!!.mutate().apply {
                setTint(mint)
                setBounds(0, 0, 26, 26)
            }
            compoundDrawablePadding = 12
            setCompoundDrawables(null, null, chevron, null)
        }
        sensitivityRow.addView(sensitivityValue, WRAP_CONTENT, 48)
        sensitivityRow.setOnClickListener {
            if (!EchoMuseRuntime.beginWakeTuning()) {
                Toast.makeText(context, R.string.tune_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        callPages.controls.place(label(getString(R.string.settings_mode_hint), 19)
            .apply { setTextColor(0xFFB4C1DF.toInt()) }, 40, 228, 880, 48)
        rows = overlay
        nextY = 290
        rowHeight = 82
        val pairing = row(getString(R.string.settings_row_pairing))
        pairStatus = label("", 18).apply {
            setTextColor(0xFFDFE9FF.toInt())
            maxWidth = 212
            maxLines = 2
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            ellipsize = TextUtils.TruncateAt.END
        }
        pairing.addView(pairStatus)
        pairing.option(getString(R.string.settings_action_repair), role = SettingsButton.ACTION) {
            overlay.visibility = View.GONE
            EchoMuseRuntime.openSetupStep(2)
        }
        val token = row(getString(R.string.settings_row_token))
        tokenStatus = label("", 18).apply { setTextColor(0xFFDFE9FF.toInt()) }
        token.addView(tokenStatus)
        token.option(getString(R.string.settings_action_change), role = SettingsButton.ACTION) {
            overlay.visibility = View.GONE
            showTokenInputDialog()
        }
        place(callSettings, 0, 0, 960, 480)
        place(bluetoothAudio, 0, 0, 960, 480)
        tuning = WakeTuning()
        place(tuning, 0, 0, 960, 480)
    }

    private inner class WakeTuning : FrameLayout(this@MainActivity) {
        private val secondary = 0xFFDFE9FF.toInt()
        private val amber = 0xFFFFCF87.toInt()
        private var draft = WakeTest.DEFAULT
        private val status = label("", 25, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        private val hint = caption()
        private val score = label("", 26, true)
        private val thresholdTitle = caption(Gravity.END)
        private val threshold = label("", 27, true)
        private val chart = WakeScoreChart(context)
        private val raw = caption(Gravity.END)
        private val current = label("", 26, true)
        private val note = caption()
        private val save = button(getString(R.string.tune_save)) { EchoMuseRuntime.endWakeTuning(draft) }
        private val test = button("") { EchoMuseRuntime.startWakeTest(draft) }
        private val choices = presets.mapValues { (cutoff, title) ->
            button(getString(title)) { changeTo(cutoff) }
        }
        private val decrease = button("−", 30) { changeTo(draft - 1) }
        private val increase = button("+", 30) { changeTo(draft + 1) }

        private fun caption(align: Int = Gravity.START) = label("", 17).apply {
            gravity = align or Gravity.CENTER_VERTICAL
            setTextColor(secondary)
        }

        private fun button(title: String, size: Int = 20, action: () -> Unit) = label(title, size, true).apply {
            background = settingsButtonBackground()
            maxLines = 1
            setOnClickListener { action() }
        }

        init {
            visibility = View.GONE
            isClickable = true
            setBackgroundColor(0xFF0B1123.toInt())
            place(roundButton(R.drawable.ic_back, getString(R.string.tune_back)) {
                EchoMuseRuntime.endWakeTuning()
            }.apply { background = roundedBg(0xFF314161.toInt(), 27f) }, 40, 11, 54, 54)
            place(label(getString(R.string.tune_title), 30, true).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }, 112, 8, 650, 60)
            save.selectOption(true)
            place(save, 808, 12, 112, 52)

            val trial = settingsPanel()
            place(trial, 20, 76, 376, 236)
            trial.place(status, 20, 20, 336, 52)
            trial.place(hint, 20, 72, 336, 56)
            // Wrap the icon and translated text together, with equal space on both sides.
            test.icon(R.drawable.ic_mic, 26)
            test.setPadding(32, 0, 32, 0)
            trial.addView(test, FrameLayout.LayoutParams(WRAP_CONTENT, 58, Gravity.CENTER_HORIZONTAL).apply {
                topMargin = 149
            })

            val results = settingsPanel()
            place(results, 408, 76, 532, 236)
            results.place(caption().apply {
                text = getString(R.string.tune_score)
                setTextColor(mint)
            }, 20, 10, 94, 40)
            results.place(score, 114, 10, 100, 40)
            thresholdTitle.setTextColor(amber)
            results.place(thresholdTitle, 222, 10, 210, 40)
            results.place(threshold, 434, 10, 82, 40)
            results.place(chart, 20, 55, 492, 129)
            results.place(caption().apply { text = getString(R.string.tune_mean) }, 20, 189, 280, 36)
            results.place(raw, 300, 189, 212, 36)

            val adjustment = settingsPanel()
            place(adjustment, 20, 324, 920, 136)
            adjustment.place(label(getString(R.string.tune_sensitivity), 22, true).apply {
                setTextColor(mint)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }, 20, 18, 116, 56)
            choices.values.forEachIndexed { i, choice -> adjustment.place(choice, 144 + 108 * i, 20, 96, 52) }
            adjustment.place(label(getString(R.string.tune_threshold), 22, true).apply {
                setTextColor(mint)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }, 480, 18, 184, 56)
            decrease.contentDescription = getString(R.string.tune_decrease)
            increase.contentDescription = getString(R.string.tune_increase)
            adjustment.place(decrease, 684, 18, 56, 56)
            adjustment.place(current, 740, 18, 104, 56)
            adjustment.place(increase, 844, 18, 56, 56)
            adjustment.place(note, 20, 82, 880, 44)
        }

        private fun TextView.enable(enabled: Boolean) {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
        }

        private fun changeTo(cutoff: Int) {
            draft = cutoff
            render(EchoMuseRuntime.state.value)
        }

        fun render(st: EchoMuseUiState) {
            if (visibility != View.VISIBLE) {
                draft = st.wakeThreshold
                visibility = View.VISIBLE
            }
            val trial = st.wakeTest
            val running = trial?.running == true
            val failed = trial?.failed == true
            val result = trial?.takeUnless { running || failed }
            val changed = result != null && result.threshold != draft
            val color = if (failed || result?.detected == false) amber else mint
            status.setTextColor(color)
            status.setText(when {
                running -> R.string.tune_speak
                failed -> R.string.tune_failed
                result == null -> R.string.tune_ready
                result.detected -> R.string.tune_hit
                else -> R.string.tune_miss
            })
            status.icon(when {
                failed || result?.detected == false -> R.drawable.ic_missed
                result?.detected == true -> R.drawable.ic_detected
                else -> R.drawable.ic_mic
            }, 32, color)
            hint.setText(when {
                failed -> R.string.tune_failed_hint
                changed -> R.string.tune_changed
                else -> R.string.tune_hint
            })
            test.setText(when {
                running -> R.string.tune_testing
                trial == null -> R.string.tune_start
                else -> R.string.tune_retry
            })
            val testedThreshold = result?.threshold ?: draft
            score.text = result?.let { String.format(Locale.ROOT, "%.4f", it.peakMean) } ?: "—"
            raw.text = getString(R.string.tune_raw, result?.let { String.format(Locale.ROOT, "%.3f", it.peakScore) } ?: "—")
            thresholdTitle.setText(if (changed) R.string.tune_previous else R.string.tune_threshold)
            threshold.text = formatThreshold(testedThreshold)
            chart.show(result?.means.orEmpty(), testedThreshold)
            current.text = formatThreshold(draft)
            choices.forEach { (level, choice) ->
                choice.selectOption(level == draft)
                choice.enable(!running)
            }
            test.enable(!running)
            save.enable(!running)
            decrease.enable(!running && draft > WakeTest.MIN_THRESHOLD)
            increase.enable(!running && draft < WakeTest.MAX_THRESHOLD)
            val sensitive = draft < WakeTest.HIGH
            note.setTextColor(if (sensitive) amber else secondary)
            note.icon(R.drawable.ic_info, 22, if (sensitive) amber else secondary)
            note.setText(if (sensitive) R.string.tune_warning else R.string.tune_note)
        }
    }

    private fun AlertDialog.Builder.showChatDialog() {
        chatDialog = showWithTouchSounds().apply {
            getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(mint)
            getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(Color.WHITE)
            getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(mint)
            setOnDismissListener { if (chatDialog === it) chatDialog = null }
        }
    }

    private fun showChatPicker() {
        val state = EchoMuseRuntime.state.value
        val chats = state.chats ?: return
        chatDialogOwner = state.pairedOwnerKey
        val keys = listOf(ChatTargets.MAIN) + chats.threads.keys
        val mainLabel = getString(R.string.chat_main)
        val labels = (listOf(mainLabel) + chats.threads.keys.map {
            if (it == mainLabel) "$it (${getString(R.string.chat_side_label)})" else it
        }).toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_chat_picker_title))
            .setSingleChoiceItems(labels, keys.indexOf(chats.selected)) { dialog, index ->
                dialog.dismiss()
                applyChat(state.pairedOwnerKey, keys[index])
            }
            .setNeutralButton(getString(R.string.dialog_chat_new_button)) { _, _ -> showNewChat(state.pairedOwnerKey) }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    private fun showNewChat(owner: String) {
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_new_chat_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_new_chat_title))
            .setMessage(getString(R.string.dialog_new_chat_message, getString(R.string.chat_first_message)))
            .setView(FrameLayout(this).apply {
                setPadding(24, 8, 24, 0)
                addView(input, MATCH_PARENT, WRAP_CONTENT)
            })
            .setPositiveButton(getString(R.string.dialog_new_chat_confirm)) { _, _ -> applyChat(owner, input.text.toString(), ChatAction.CREATE_AND_SELECT) }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    private fun applyChat(owner: String, name: String, action: ChatAction = ChatAction.SELECT) {
        uiScope.launch {
            try {
                EchoMuseRuntime.changeChat(owner, name, action)
            } catch (e: CommandFailure) {
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showTokenInputDialog() {
        val target = EchoMuseRuntime.beginTokenInput()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
        }
        val counterText = TextView(this).apply {
            text = getString(R.string.dialog_token_counter_initial)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFF94A3B8.toInt())
        }
        val input = EditText(this).apply {
            hint = "mgst_..."
            setText("mgst_")
            setSelection(text.length)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString()?.trim() ?: ""
                    val ok = GadgetStateStore.isValidSdkToken(str)
                    counterText.text = getString(
                        if (ok) R.string.dialog_token_counter_valid else R.string.dialog_token_counter_progress,
                        str.length,
                    )
                    counterText.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
                }
            })
        }
        container.addView(counterText)
        container.addView(input)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_token_title))
            .setView(container)
            .setPositiveButton(getString(R.string.dialog_save)) { _, _ ->
                val res = EchoMuseRuntime.setSdkToken(input.text.toString(), target)
                if (res.isFailure) {
                    val errMsg = when (val ex = res.exceptionOrNull()) {
                        is IllegalArgumentException, null -> getString(R.string.dialog_token_error_fallback)
                        else -> ex.message ?: getString(R.string.dialog_token_error_fallback)
                    }
                    AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(getString(R.string.dialog_token_error_title))
                        .setMessage(errMsg)
                        .setPositiveButton(getString(R.string.dialog_retry_input)) { _, _ -> showTokenInputDialog() }
                        .setNegativeButton(getString(R.string.dialog_cancel), null)
                        .showWithTouchSounds()
                }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showWithTouchSounds()
    }

    private fun updateClockText() {
        if (!::clockTextView.isInitialized) return
        val now = LocalDateTime.now()
        val timeText = TIME_FMT.format(now)
        youtube.clock(timeText)
        val dateText = DateTimeFormatter.ofPattern(getString(R.string.standby_date_pattern), Locale.getDefault()).format(now)
        if (clockTextView.text.toString() != timeText) {
            clockTextView.text = timeText
        }
        if (dateTextView.text.toString() != dateText) {
            dateTextView.text = dateText
            dateTextView.contentDescription = "$dateText、カレンダーを開く"
        }
    }

    private fun scheduleAutoScrollResume() {
        lastAutoScrollResetJob?.cancel()
        lastAutoScrollResetJob = uiScope.launch {
            delay(4000L)
            userScrolledUp = false
            jumpLatestBtn.visibility = View.GONE
            captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private var lastAppliedDimBrightness: Boolean? = null
    private var lastRenderedStage: ScreenStage? = null

    private fun renderState(st: EchoMuseUiState) {
        headsetTouchSounds.update(st.micStatus)
        if (bluetoothAudio.isShown) bluetoothAudio.refreshMic()
        household.bind(st)
        val stage = st.effectiveStage
        if ((webPanel?.session ?: duoPanel?.session)?.let { it !== st.webChat } == true) closeWebPanel()
        val showSuspended = stage == ScreenStage.STANDBY && st.suspendedVmId != null && st.wakePauseId == null
        if (duoSetup.isShown && (stage != ScreenStage.STANDBY || showSuspended ||
                !duoSetup.validFor(st.pairedOwnerKey))) duoSetup.close()
        if (stage != ScreenStage.STANDBY || showSuspended) {
            if (weatherPanel.visibility == View.VISIBLE) weatherPanel.close()
            if (calendarPanel.visibility == View.VISIBLE) calendarPanel.close()
        }
        if (accountOverlay.visibility == View.VISIBLE) {
            if (accountsShownFor != st.pairedOwnerKey) accountOverlay.visibility = View.GONE
            else if (accountsShownRevision != st.accountsRevision) showAccounts()
            else showReaches.forEach { it(st) }
        }
        val message = st.accountMessageId to st.accountMessage
        if (shownAccountMessage != message) {
            shownAccountMessage = message
            if (st.accountMessage.isNotBlank()) {
                showCommandResult(st.accountMessage)
                accountBanner = commandBanner
            } else if (accountBanner != null && commandBanner === accountBanner) {
                rootFrame.removeView(accountBanner)
                commandBanner = null
            }
        }
        if (stage != ScreenStage.STANDBY || !st.isPaired || chatDialogOwner != st.pairedOwnerKey) chatDialog?.dismiss()
        endConfirmation?.let { (pauseId, dialog) ->
            if (stage != ScreenStage.STANDBY || st.wakePauseId != pauseId) dialog.dismiss()
        }
        if (st.wakeTuning && (stage != ScreenStage.STANDBY || !st.isPaired || !settingsOverlay.isShown)) {
            EchoMuseRuntime.endWakeTuning()
        }
        if (stage != lastRenderedStage) {
            lastRenderedStage = stage
            applyImmersiveFullscreen()
            if (stage.isConversation) {
                openingTopics?.interrupt()
                updates?.interrupt()
                alarmPanel.onCallStarted()
                accountOverlay.visibility = View.GONE
                // Always dismiss settings overlay when a call starts so the Hang-up button is never covered.
                settingsOverlay.visibility = View.GONE
                userScrolledUp = false
                jumpLatestBtn.visibility = View.GONE
                lastLiveVideoW = 0
                lastLiveVideoH = 0
            }
        }
        val applyLowBrightness = st.nightDimEnabled && !stage.isConversation
        dimScrimView.visibility = if (applyLowBrightness) View.VISIBLE else View.GONE
        if (lastAppliedDimBrightness != applyLowBrightness) {
            lastAppliedDimBrightness = applyLowBrightness
            val lp = window.attributes
            lp.screenBrightness = if (applyLowBrightness) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }

        val sig = when {
            st.callPhase == CallPhase.CONNECTING || st.callPhase == CallPhase.WAKING_VM ->
                PerimeterFrameView.SignalMode.CONNECTING
            st.callPhase == CallPhase.LISTENING -> PerimeterFrameView.SignalMode.LISTENING
            st.callPhase == CallPhase.THINKING -> PerimeterFrameView.SignalMode.THINKING
            st.callPhase == CallPhase.SPEAKING -> PerimeterFrameView.SignalMode.SPEAKING
            st.errorSeverity == ErrorSeverity.AUTH_REQUIRED -> PerimeterFrameView.SignalMode.ERROR
            st.errorSeverity == ErrorSeverity.NETWORK_WARNING -> PerimeterFrameView.SignalMode.WARNING
            else -> PerimeterFrameView.SignalMode.OFF
        }
        perimeterView.setSignal(sig, applyLowBrightness)
        perimeterView.setCountdown(if (sig == PerimeterFrameView.SignalMode.LISTENING) st.hangupSeconds else 0)

        suspendedPanel.visibility = if (showSuspended) View.VISIBLE else View.GONE
        standbyContainer.visibility = if (stage == ScreenStage.STANDBY && !showSuspended && !accountOverlay.isShown) View.VISIBLE else View.GONE
        callContainer.visibility = if (stage == ScreenStage.CALL) View.VISIBLE else View.GONE
        webContainer.visibility = if (stage == ScreenStage.WEB_CHAT) View.VISIBLE else View.GONE
        setupContainer.visibility = if (stage == ScreenStage.SETUP) View.VISIBLE else View.GONE

        if (stage != ScreenStage.STANDBY || showSuspended || youtube.active) walk.stop()
        // Live H.264 and avatar clips share the hardware decoder, so release the clip first.
        if (stage == ScreenStage.SETUP || (stage == ScreenStage.CALL && st.videoCallEnabled)) releaseClip()
        ensureStillBitmapLoaded(st.avatarAssets)
        val player = youtube.bind(st, resumed, ::avatarVideo)

        when (stage) {
            ScreenStage.STANDBY -> when {
                player != null -> renderIdleAvatar(player.avatarImage, player.avatarVideo, st.avatarAssets)
                showSuspended -> releaseClip()
                youtube.active -> releaseClip() // Library
                else -> renderStandby(st)
            }
            ScreenStage.CALL -> renderCall(st)
            ScreenStage.WEB_CHAT -> renderWebChat(st)
            ScreenStage.SETUP -> renderSetup(st)
        }
        if (settingsOverlay.visibility == View.VISIBLE) renderSettings(st)
    }

    private fun showEndConfirmation(pauseId: Long, wakeEnabled: Boolean) {
        if (endConfirmation != null || EchoMuseRuntime.state.value.wakePauseId != pauseId) return
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_end_title))
            .setMessage(getString(R.string.dialog_end_message))
            .setPositiveButton(if (wakeEnabled) getString(R.string.dialog_resume_listening) else getString(R.string.dialog_confirm_end)) { _, _ ->
                EchoMuseRuntime.confirmCallEnded(pauseId)
            }
            .setNeutralButton(getString(R.string.standby_action_reconnect)) { _, _ -> EchoMuseRuntime.reconnectNow() }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .setOnDismissListener { endConfirmation = null }
            .showWithTouchSounds()
        endConfirmation = pauseId to dialog
    }

    private fun renderStandby(st: EchoMuseUiState) {
        accountName.text = st.museName
        renderAccountBadges(st)
        val selected = st.chats?.selected
        chatLabel.visibility = if (!chatSettings.enabled && selected != ChatTargets.MAIN) View.VISIBLE else View.GONE
        chatLabel.text = selected ?: getString(R.string.standby_chat_load_error)
        val muted = st.hardwareMicMuted
        val blocked = muted && st.errorSeverity == ErrorSeverity.NONE
        standbyPrimaryCard.isEnabled = !blocked
        talk.isEnabled = !blocked
        val action = when (st.errorSeverity) {
            ErrorSeverity.AUTH_REQUIRED -> getString(R.string.standby_action_repair)
            ErrorSeverity.NETWORK_WARNING -> if (st.wakePauseId != null) getString(R.string.standby_confirm_end) else getString(R.string.standby_action_reconnect)
            else -> if (blocked) getString(R.string.standby_action_unmute_top) else getString(R.string.standby_action_tap_to_talk)
        }
        val split = chatSettings.available && otherAccounts.isNotEmpty() && st.errorSeverity == ErrorSeverity.NONE
        val caption = if (blocked && split) getString(R.string.standby_mic_off) else action
        if (talk.text != caption || talk.tag != split) {
            talk.tag = split
            duoButton.visibility = if (split) View.VISIBLE else View.GONE
            talk.layoutParams = talk.layoutParams.apply { width = if (split) 240 else standbyLayout.columnWidth }
            talk.requestLayout()
            talk.text = caption
            val inset = if (blocked || st.errorSeverity != ErrorSeverity.NONE) 0 else if (split) 8 else 109
            talk.setPadding(inset, 0, inset, 0)
            talk.background = roundedBg(if (blocked) 0x20FFFFFF else mint, 37f)
            talk.setTextColor(if (blocked) Color.WHITE else ink)
            if (blocked || st.errorSeverity != ErrorSeverity.NONE) talk.setCompoundDrawables(null, null, null, null)
            else talk.icon(R.drawable.ic_mic, 30, ink)
        }
        if (micState.tag != muted) {
            micState.tag = muted
            accountName.maxWidth = if (muted) 112 else 194
            micState.text = if (muted) getString(R.string.standby_mic_off) else ""
            micState.contentDescription = if (muted) getString(R.string.cd_mic_off) else getString(R.string.cd_mic_on)
            micState.setTextColor(0xFFFF949A.toInt())
            micState.icon(if (muted) R.drawable.ic_muted else R.drawable.ic_mic, 25,
                if (muted) 0xFFFF949A.toInt() else mint)
        }
        if (standbyNightBtn.tag != st.nightDimEnabled) {
            standbyNightBtn.tag = st.nightDimEnabled
            standbyNightBtn.icon(if (st.nightDimEnabled) R.drawable.ic_sun else R.drawable.ic_moon, 26)
            standbyNightBtn.contentDescription = if (st.nightDimEnabled) getString(R.string.cd_normal_brightness) else getString(R.string.cd_night_mode)
        }
        val onTap = View.OnClickListener {
            standbyPrimaryCard.cancelSwipe()
            when (st.errorSeverity) {
                ErrorSeverity.AUTH_REQUIRED -> EchoMuseRuntime.openSetupStep(2)
                ErrorSeverity.NETWORK_WARNING -> if (st.wakePauseId != null) {
                    showEndConfirmation(st.wakePauseId, st.wakeWordEnabled)
                } else EchoMuseRuntime.reconnectNow()
                else -> if (!EchoMuseRuntime.startSelectedCall() && chatSettings.enabled)
                    showCommandResult(EchoMuseRuntime.WEB_CHAT_UNAVAILABLE)
            }
        }
        talk.setOnClickListener(onTap)
        // Errors keep the portrait's tap and long press whatever the setting is.
        val portraitTaps = !talkButtonOnly || st.errorSeverity != ErrorSeverity.NONE
        val networkError = st.errorSeverity == ErrorSeverity.NETWORK_WARNING
        standbyPrimaryCard.setOnClickListener(if (portraitTaps) onTap else null)
        standbyPrimaryCard.setOnLongClickListener(if (networkError) View.OnLongClickListener {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            true
        } else null)
        // Setting a listener, even null, makes the view clickable.
        standbyPrimaryCard.isClickable = portraitTaps
        standbyPrimaryCard.isLongClickable = networkError
        standbyPrimaryCard.contentDescription = if (portraitTaps) action else null
        pinnedNoticeView.text = st.pinnedNotice.ifEmpty { if (!st.linkConnected) st.linkStatusText else "" }
        val hasAvatar = st.errorSeverity == ErrorSeverity.NONE && st.avatarAssets.hasAnyMedia
        standbyTitleBlock.visibility = if (hasAvatar) View.GONE else View.VISIBLE
        if (hasAvatar) {
            renderIdleAvatar(standbyAvatarImage, standbyAvatarVideo, st.avatarAssets)
        } else {
            releaseClip()
            standbyAvatarVideo.visibility = View.GONE
            standbyAvatarImage.visibility = View.GONE
            standbyWifiHint.visibility = if (networkError) View.VISIBLE else View.GONE
            standbyPrimaryTitle.text = if (st.wakePauseId != null && st.suspendedVmId != null)
                getString(R.string.suspended_title) + "\n" + st.errorMessage
            else st.errorMessage.ifEmpty { st.museName }
        }
    }

    private fun renderIdleAvatar(image: ImageView, video: TextureView, assets: AvatarAssets) {
        image.setImageBitmap(loadedStillBitmap)
        image.visibility = if (loadedStillBitmap == null) View.GONE else View.VISIBLE
        showClip(video, assets.idleClip, assets)
    }

    private fun closeWebPanel() {
        duoPanel?.let { it.destroy(); webContainer.removeView(it) }
        duoPanel = null
        val panel = webPanel ?: return
        webPanel = null
        if (clipTarget === panel.video) releaseClip()
        panel.destroy()
        webContainer.removeView(panel)
    }

    private fun renderWebChat(st: EchoMuseUiState) {
        val session = st.webChat ?: return
        if (session.household) { releaseClip(); return }
        if (session.duo != null) {
            releaseClip()
            if (session.owner != st.pairedOwnerKey || !session.duo.paired()) {
                EchoMuseRuntime.endWebChat(session)
                return
            }
            val panel = duoPanel ?: DuoChatPanel(this, session).also {
                duoPanel = it
                webContainer.addView(it, MATCH_PARENT, MATCH_PARENT)
                it.start()
            }
            panel.update(st)
            return
        }
        val lostInput = !st.hasMicPermission || st.hardwareMicMuted || st.suspendedVmId != null
        val lostMuse = session.owner != st.pairedOwnerKey || (!session.testOnly && !st.linkConnected)
        if (!session.preview && (lostInput || lostMuse)) {
            session.failure = when {
                st.suspendedVmId != null || st.hardwareMicMuted -> null // Already announced separately.
                !st.hasMicPermission -> getString(R.string.error_mic_permission)
                else -> getString(R.string.chat_error_disconnected)
            }
            EchoMuseRuntime.endWebChat(session)
            return
        }
        val panel = webPanel ?: WebChatPanel(this, session, st.museName, avatarVideo()) {
            renderState(EchoMuseRuntime.state.value)
        }.also {
            webPanel = it
            webContainer.addView(it, MATCH_PARENT, MATCH_PARENT)
            it.start()
        }
        if (session.testOnly) {
            releaseClip()
            return
        }
        val assets = st.avatarAssets
        val clip = when (panel.phase) {
            "loading", "failed" -> null
            "thinking" -> assets.workingClip ?: assets.idleClip
            else -> assets.idleClip
        }
        panel.image.setImageBitmap(loadedStillBitmap)
        panel.showAvatar(loadedStillBitmap != null || clip != null)
        showClip(panel.video, clip, assets)
    }

    private fun renderCall(st: EchoMuseUiState) {
        callName.text = st.museName
        callMode.text = when {
            !st.videoCallEnabled -> getString(R.string.call_mode_voice)
            st.liveVideoActive -> getString(R.string.call_mode_video_live)
            else -> getString(R.string.call_mode_video)
        }
        val countdown = st.callPhase == CallPhase.LISTENING && st.hangupSeconds > 0
        callHeaderText.setTextColor(if (countdown) 0xFFFFD38A.toInt() else mint)
        callHeaderText.text = when (st.callPhase) {
            CallPhase.CONNECTING -> getString(R.string.call_phase_connecting)
            CallPhase.WAKING_VM -> getString(R.string.call_phase_waking)
            CallPhase.LISTENING -> if (countdown) getString(R.string.call_phase_countdown, st.hangupSeconds) else getString(R.string.call_phase_listening)
            CallPhase.THINKING -> getString(R.string.call_phase_thinking)
            CallPhase.SPEAKING -> getString(R.string.call_phase_speaking, st.museName)
            CallPhase.IDLE -> ""
        }
        // TextureView only creates its surface while VISIBLE, so a cover hides it until live video starts.
        val live = st.videoCallEnabled && st.liveVideoActive
        callLiveVideoView.visibility = if (st.videoCallEnabled) View.VISIBLE else View.GONE
        callLiveVideoCover.visibility = if (live) View.GONE else View.VISIBLE
        if (live && st.liveVideoWidth > 0 && st.liveVideoHeight > 0 &&
            (st.liveVideoWidth != lastLiveVideoW || st.liveVideoHeight != lastLiveVideoH)) {
            lastLiveVideoW = st.liveVideoWidth
            lastLiveVideoH = st.liveVideoHeight
            applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
        }
        val assets = st.avatarAssets
        val clip = if (st.videoCallEnabled) null else when (st.callPhase) {
            CallPhase.CONNECTING, CallPhase.WAKING_VM -> assets.wakingClip
            CallPhase.THINKING -> assets.workingClip
            else -> assets.idleClip
        }
        showClip(callAvatarVideo, clip, assets)
        val still = !live && loadedStillBitmap != null
        if (still) callAvatarImage.setImageBitmap(loadedStillBitmap)
        callAvatarImage.visibility = if (still) View.VISIBLE else View.GONE
        val visualize = !live && !still && clip == null
        stageVisualizer.visibility = if (visualize) View.VISIBLE else View.GONE
        if (visualize) stageVisualizer.updateState(st.callPhase, st.micRms)
        val transcript = st.transcriptText.ifBlank {
            if (st.callPhase == CallPhase.LISTENING) getString(R.string.call_prompt_speak) else ""
        }
        if (transcript != lastRenderedTranscript) {
            lastRenderedTranscript = transcript
            captionTextView.text = transcript
            if (!userScrolledUp) captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
        bargeInBtn.visibility = if (st.callPhase == CallPhase.SPEAKING) View.VISIBLE else View.GONE
    }

    private fun renderSetup(st: EchoMuseUiState) {
        val step = st.effectiveSetupStep
        setupAccounts.visibility = if (!st.isPaired && !st.pairingWindowOpen &&
            EchoMuseRuntime.availableAccounts().isNotEmpty()) View.VISIBLE else View.GONE
        setupCloseBtn.visibility = if (st.hasSdkToken && st.isPaired) View.VISIBLE else View.GONE

        setupPrimaryBtn.background = roundedBg(if (step == 2 && st.pairingWindowOpen) 0xFFF59E0B.toInt() else mint, 30f)
        when (step) {
            1 -> {
                setupStepHeader.text = getString(R.string.setup_step1_header)
                setupTitle.text = getString(R.string.setup_step1_title)
                setupStatus.text = if (st.hasSdkToken) {
                    getString(R.string.setup_step1_registered, st.sdkTokenMasked, st.sdkTokenFingerprint)
                } else {
                    getString(R.string.setup_step1_prompt)
                }
                if (st.hasSdkToken) {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_next)
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(2) }
                    setupSecondaryBtn.visibility = View.VISIBLE
                    setupSecondaryBtn.text = getString(R.string.settings_action_change)
                    setupSecondaryBtn.setOnClickListener { showTokenInputDialog() }
                } else {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_enter_on_screen)
                    setupPrimaryBtn.setOnClickListener { showTokenInputDialog() }
                    setupSecondaryBtn.visibility = View.GONE
                }

                setupHelpTitle.text = getString(R.string.setup_step1_help_title)
                setupHelp.text = getString(R.string.setup_step1_help_body)
            }
            2 -> {
                setupStepHeader.text = if (st.addingAccount) getString(R.string.settings_add_account) else getString(R.string.setup_step2_header)
                setupTitle.text = "${st.bleName}"
                if (st.pairingWindowOpen) {
                    val mm = st.pairingRemainingSec / 60
                    val ss = st.pairingRemainingSec % 60
                    setupStatus.text = getString(R.string.setup_step2_open_status, mm, ss, st.pairingStatusText)
                    setupPrimaryBtn.text = getString(R.string.setup_step2_stop)

                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.stopBlePairing() }
                } else {
                    setupStatus.text = st.pairingStatusText.ifEmpty {
                        if (st.repairPairing) getString(R.string.setup_step2_repair_notice)
                        else getString(R.string.setup_step2_idle_notice)
                    }
                    setupPrimaryBtn.text = getString(
                        if (st.forcePairing || st.repairPairing) R.string.setup_step2_start_repair else R.string.setup_step2_start,
                    )
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.startBlePairing(force = st.forcePairing) }
                }
                setupSecondaryBtn.visibility = View.VISIBLE
                setupSecondaryBtn.text = getString(R.string.setup_step2_back_token)
                setupSecondaryBtn.setOnClickListener {
                    EchoMuseRuntime.stopBlePairing()
                    EchoMuseRuntime.openSetupStep(1)
                }

                setupHelpTitle.text = getString(R.string.setup_step2_help_title)
                setupHelp.text = getString(R.string.setup_step2_help_body)
            }
            else -> {
                setupStepHeader.text = getString(R.string.setup_step3_header)
                setupTitle.text = getString(R.string.setup_step3_title, st.museName)
                setupStatus.text = getString(R.string.setup_step3_status, st.nodeId, st.linkStatusText)
                setupPrimaryBtn.text = getString(R.string.setup_step3_start)

                setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(null) }
                setupSecondaryBtn.visibility = View.GONE

                setupHelpTitle.text = getString(R.string.setup_step3_help_title)
                setupHelp.text = getString(R.string.setup_step3_help_body)
            }
        }
    }

    private fun TextView.selectOption(selected: Boolean) {
        if (tag == selected) return
        tag = selected
        isSelected = selected
        setTextColor(if (selected) ink else Color.WHITE)
        background = if (selected) roundedBg(mint, 24f) else settingsButtonBackground()
    }

    private fun formatThreshold(value: Int) = String.format(Locale.ROOT, "%.2f", value / 100f)

    private fun renderSettings(st: EchoMuseUiState) {
        if (st.wakeTuning) {
            tuning.render(st)
            return
        }
        tuning.visibility = View.GONE
        val selectedChat = st.chats?.selected
        chatButton.text = when (selectedChat) {
            null -> getString(R.string.settings_chat_load_error)
            ChatTargets.MAIN -> getString(R.string.chat_main)
            else -> selectedChat
        }
        chatButton.isEnabled = st.isPaired && st.chats != null
        wakeSwitch.isChecked = st.wakeWordEnabled
        sensitivityRow.isEnabled = st.wakeWordEnabled
        sensitivityRow.alpha = if (st.wakeWordEnabled) 1f else 0.45f
        sensitivityValue.text = presets[st.wakeThreshold]?.let { getString(it) }
            ?: getString(R.string.settings_sensitivity_custom, formatThreshold(st.wakeThreshold))
        val active = TalkMode.selected(chatSettings.enabled, st.videoCallEnabled)
        modeButtons.forEach { (mode, button) -> button.selectSetting(mode == active) }
        callPages.showMode(active)
        recordingTest.visibility = if (active == TalkMode.WEB) View.VISIBLE else View.GONE
        val sideChat = chatSettings.usesSideChat(st.pairedOwnerKey)
        destinationButtons.forEach { (side, button) -> button.selectSetting(side == sideChat) }
        sideOptions?.visibility = if (sideChat) View.VISIBLE else View.GONE
        sideButtons.forEach { (fresh, button) -> button.selectSetting(fresh == chatSettings.newSideChat(st.pairedOwnerKey)) }
        val options = chatSettings.optionsFor(st.pairedOwnerKey)
        topicsButton?.apply {
            text = with(options.topics) {
                if (requiresReview) getString(R.string.opening_topic_review) else when (mode) {
                    OpeningMode.FREE -> mode.label
                    OpeningMode.RANDOM -> "カスタム抽選（${pool.size}件）"
                    OpeningMode.FIXED -> "固定　$fixed"
                }
            }
            contentDescription = getString(R.string.opening_topic_button, text)
        }
        greetingPending?.visibility = if (options.greetConfirmationPending) View.VISIBLE else View.GONE
        greetingButtons.forEach { (on, button) -> button.selectSetting(on == options.greet) }
        nudgeButtons.forEach { (seconds, button) -> button.selectSetting(seconds == options.nudgeSeconds) }
        shortVoiceButtons.forEach { (on, button) -> button.selectSetting(on == options.shortVoiceHint) }
        sendPauseButtons.forEach { (ms, button) -> button.selectSetting(ms == options.sendPauseMs) }
        callSummary.text = if (active != TalkMode.WEB) getString(active.title) + " ・ " + chatButton.text else
            getString(R.string.web_call_summary, getString(if (sideChat) R.string.chat_side_label else R.string.chat_main_full))
        tapAreaButtons.forEachIndexed { i, button -> button.selectSetting((i == 0) == talkButtonOnly) }
        tokenStatus.text = if (st.hasSdkToken) getString(R.string.settings_token_registered) else getString(R.string.settings_token_unregistered)
        pairStatus.text = st.bleName + " • " + if (st.isPaired) st.linkStatusText else getString(R.string.settings_pair_disconnected)
    }

    private fun stillCacheKey(assets: AvatarAssets): String? {
        val file = assets.stillFile?.takeIf { it.isFile } ?: return null
        return "${assets.ownerKey}|${file.absolutePath}|${assets.revision}|${assets.stillVersion}|${file.lastModified()}|${file.length()}"
    }

    private fun ensureStillBitmapLoaded(assets: AvatarAssets) {
        val key = stillCacheKey(assets)
        if (key == loadedStillKey) return
        loadedStillKey = key
        val path = assets.stillFile?.takeIf { it.isFile }?.absolutePath
        loadedStillBitmap = if (path != null) {
            try {
                BitmapFactory.decodeFile(path)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }

    private fun avatarVideo() = TextureView(this).apply {
        visibility = View.GONE
        isOpaque = false
        val view = this
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (resumed && view.isShown) renderState(EchoMuseRuntime.state.value)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                if (view === clipTarget) clipPlayer?.let { applyAspectFitMatrix(view, it.videoWidth, it.videoHeight) }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                if (view === clipTarget) releaseClip()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun showClip(view: TextureView, file: File?, assets: AvatarAssets) {
        view.visibility = if (file == null) View.GONE else View.VISIBLE
        // The view keeps the last frame of the previous clip. Hide it when that shows another account.
        if (view.tag != assets.ownerKey) {
            view.tag = assets.ownerKey
            view.alpha = 0f
        }
        if (view === clipTarget && playingClip == file && playingAssets == assets) return
        releaseClip()
        if (!resumed || file == null) return
        val texture = view.surfaceTexture ?: return
        val player = MediaPlayer()
        clipPlayer = player
        clipTarget = view
        playingClip = file
        playingAssets = assets
        try {
            player.setDataSource(file.absolutePath)
            val surface = Surface(texture)
            try {
                player.setSurface(surface)
            } finally {
                surface.release()
            }
            player.setVolume(0f, 0f)
            player.isLooping = true
            player.setOnVideoSizeChangedListener { mp, w, h ->
                if (mp === clipPlayer) applyAspectFitMatrix(view, w, h)
            }
            player.setOnInfoListener { mp, what, _ ->
                if (mp === clipPlayer && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) view.alpha = 1f
                false
            }
            player.setOnPreparedListener { if (it === clipPlayer) it.start() }
            player.setOnErrorListener { mp, _, _ ->
                if (mp === clipPlayer) releaseClip()
                true
            }
            player.prepareAsync()
        } catch (_: Exception) {
            releaseClip()
        }
    }

    private fun releaseClip() {
        val player = clipPlayer
        clipPlayer = null
        clipTarget = null
        playingClip = null
        playingAssets = null
        player?.release()
    }

    private fun applyAspectFitMatrix(view: TextureView, videoW: Int, videoH: Int) {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val viewAspect = vw / vh
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
        val m = Matrix()
        m.setScale(scaleX, scaleY, vw / 2f, vh / 2f)
        view.setTransform(m)
    }

    private fun roundedOutline(radiusPx: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
