package dev.hndr.echomuse.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Surface
import dev.hndr.echomuse.household.clearHousehold
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import dev.hndr.echomuse.BuildConfig
import dev.hndr.echomuse.alarm.AlarmCommands
import dev.hndr.echomuse.alarm.AlarmVolume
import dev.hndr.echomuse.alarm.DeviceAlarms
import dev.hndr.echomuse.alarm.nextAutoStop
import dev.hndr.echomuse.alarm.ringId
import dev.hndr.echomuse.audio.AndroidMic24kCapture
import dev.hndr.echomuse.audio.AndroidMicrophone
import dev.hndr.echomuse.audio.MicInput
import dev.hndr.echomuse.audio.MicNotice
import dev.hndr.echomuse.audio.MicStatus
import dev.hndr.echomuse.audio.EarconPlayer
import dev.hndr.echomuse.ui.MainActivity
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.AuthRejectionGate
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.CommandSlots
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetIdentity
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.ServerHosts
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.protocol.isEndCallAcknowledged
import jp.nuits.muse.protocol.openSideChat
import jp.nuits.muse.protocol.sendChat
import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.rtc.VideoCallEvent
import jp.nuits.muse.video.AndroidH264SurfaceDecoder
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeSensitivity
import jp.nuits.muse.wakeword.WakeWordBacklogException
import jp.nuits.muse.wakeword.WakeWordDetector
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class ScreenStage {
    SETUP,
    STANDBY,
    CALL,
    WEB_CHAT;

    internal val isConversation: Boolean
        get() = this == CALL || this == WEB_CHAT
}

enum class CallPhase {
    IDLE,
    CONNECTING,
    WAKING_VM,
    LISTENING,
    THINKING,
    SPEAKING,
}

enum class ErrorSeverity {
    NONE,
    NETWORK_WARNING,
    AUTH_REQUIRED,
}

data class EchoMuseUiState(
    val initialized: Boolean = false,
    val hasMicPermission: Boolean = false,
    val bleName: String = "MuseGadget------",
    val nodeId: String = "gadget-------",
    val hasSdkToken: Boolean = false,
    val sdkTokenFingerprint: String = "未設定",
    val sdkTokenMasked: String = "",
    val isPaired: Boolean = false,
    val needsPairingRepair: Boolean = false,
    val pairedOwnerKey: String = "",
    val chats: ChatTargets? = ChatTargets(),
    val activeChatName: String = "",
    val museName: String = "Muse",
    val linkConnected: Boolean = false,
    val suspendedVmId: String? = null,
    val linkStatusText: String = "未ペアリング",
    val pairingWindowOpen: Boolean = false,
    val pairingRemainingSec: Int = 0,
    val pairingStatusText: String = "",
    val addingAccount: Boolean = false,
    /** By [PairingAccount.id], for the accounts that are not in use. */
    val accountReach: Map<String, AccountReach> = emptyMap(),
    /** Changes when an account is added or found to be no longer paired. */
    val accountsRevision: Int = 0,
    val accountMessage: String = "",
    /** Tells a new message from an earlier one with the same text. */
    val accountMessageId: Long = 0L,
    val wakeWordEnabled: Boolean = true,
    val wakeSensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
    val wakeListeningActive: Boolean = false,
    // Opaque generation only. A delayed confirmation must not resume a newer pause.
    internal val wakePauseId: Long? = null,
    val hardwareMicMuted: Boolean = false,
    val automaticMic: Boolean = false,
    internal val checkingHeadset: Boolean = false,
    val micStatus: MicStatus = MicStatus(),
    val micRms: Int = 0,
    val lastWakeScore: Float = 0f,
    val callPhase: CallPhase = CallPhase.IDLE,
    val webChat: WebChatSession? = null,
    val transcriptText: String = "",
    val hangupSeconds: Int = 0,
    val pinnedNotice: String = "",
    val nightDimEnabled: Boolean = false,
    val videoCallEnabled: Boolean = false,
    val avatarAssets: AvatarAssets = AvatarAssets(),
    val liveVideoActive: Boolean = false,
    val liveVideoWidth: Int = 0,
    val liveVideoHeight: Int = 0,
    val videoTransport: String = "",
    val errorSeverity: ErrorSeverity = ErrorSeverity.NONE,
    val errorMessage: String = "",
    val setupOverrideStep: Int? = null, // null = automatic, 1 = Token step, 2 = BLE Pairing step
    val postHangupGuardUntilElapsedMs: Long = 0L,
) {
    internal fun reachOf(account: PairingAccount) = accountReach[account.id] ?: AccountReach.UNKNOWN

    internal fun observeVm(owner: String, vmId: String, suspended: Boolean): EchoMuseUiState {
        if (!isPaired || pairedOwnerKey != owner || linkConnected) return this
        // Keep the notice until the control link registers, even if the VM is already starting.
        if (suspendedVmId == vmId) return this
        if (!suspended) return copy(suspendedVmId = null)
        return copy(suspendedVmId = vmId, errorSeverity = ErrorSeverity.NONE, errorMessage = "")
    }

    internal fun withoutPreview() = copy(
        webChat = null,
        suspendedVmId = null,
        pairingWindowOpen = false,
        pairingRemainingSec = 0,
        pairingStatusText = "",
        callPhase = CallPhase.IDLE,
        transcriptText = "",
        hangupSeconds = 0,
        micRms = 0,
        setupOverrideStep = null,
        errorSeverity = ErrorSeverity.NONE,
        errorMessage = "",
    )

    /** Null when the mode is unknown. */
    internal fun preview(mode: String): EchoMuseUiState? {
        val base = withoutPreview().copy(
            hasSdkToken = true,
            isPaired = true,
            linkConnected = true,
            linkStatusText = "Muse 接続済み",
        )
        return when (mode) {
            "standby", "accounts" -> base
            "webchat" -> if (BuildConfig.DEBUG) base.copy(webChat = WebChatSession("", ChatMode.PREVIEW)) else null
            "connecting" -> base.copy(callPhase = CallPhase.CONNECTING)
            "waking" -> base.copy(callPhase = CallPhase.WAKING_VM)
            "listening" -> base.copy(callPhase = CallPhase.LISTENING, micRms = 1100)
            "countdown" -> base.copy(callPhase = CallPhase.LISTENING, hangupSeconds = 5)
            "thinking" -> base.copy(callPhase = CallPhase.THINKING)
            "speaking" -> base.copy(
                callPhase = CallPhase.SPEAKING,
                transcriptText = "おはようございます。今日の東京は晴れで最高気温は14度です。午前10時から設計レビューの予定が入っています。準備しておきたい資料や確認事項はありますか？",
            )
            "pairing" -> base.copy(
                setupOverrideStep = 2,
                pairingWindowOpen = true,
                pairingRemainingSec = 581,
                pairingStatusText = "BLEアドバタイズ開始中...",
            )
            "paired" -> base.copy(setupOverrideStep = 3)
            "suspended" -> base.copy(linkConnected = false, suspendedVmId = "preview")
            "auth" -> "デバイストークンが拒否されました。再ペアリングしてください。".let {
                base.copy(
                    isPaired = false,
                    linkConnected = false,
                    linkStatusText = "未ペアリング",
                    setupOverrideStep = 2,
                    pairingStatusText = it,
                    errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                    errorMessage = it,
                )
            }
            else -> null
        }
    }

    val effectiveStage: ScreenStage
        get() = when {
            callPhase != CallPhase.IDLE -> ScreenStage.CALL
            webChat != null -> ScreenStage.WEB_CHAT
            setupOverrideStep != null -> ScreenStage.SETUP
            !hasSdkToken || !isPaired -> ScreenStage.SETUP
            else -> ScreenStage.STANDBY
        }

    internal val forcePairing get() = !addingAccount && isPaired
    internal val repairPairing get() = !addingAccount && needsPairingRepair

    val effectiveSetupStep: Int
        get() = setupOverrideStep ?: if (!hasSdkToken) 1 else if (!isPaired) 2 else 3

    // Never return account, token, or device identifiers to deployment tools.
    internal fun deployStatus(): String = when {
        effectiveStage == ScreenStage.SETUP -> "setup"
        effectiveStage.isConversation -> "call"
        suspendedVmId != null -> "suspended"
        !wakeWordEnabled -> "disabled"
        !hasMicPermission -> "permission"
        hardwareMicMuted -> "muted"
        wakeListeningActive -> "listening"
        else -> "starting"
    }
}

internal class CallInput(
    private val buffer: PreRollFrameBuffer,
    private val muted: () -> Boolean = { false },
    private val active: () -> Boolean,
) : VoicePcmSource {
    override val realtime = true
    // Both entry points rely on CallSilenceTimer. The independent wake guard can reject quiet speech.
    override val wakePreRollBytes: Int? get() = null
    override fun backlogBytes() = buffer.backlogBytes()

    override suspend fun nextFrame(): ByteArray? {
        while (active()) {
            buffer.pollTriggeredFrame()?.let { if (!muted()) return it }
            delay(10L)
        }
        return null
    }
}

@SuppressLint("StaticFieldLeak")
object EchoMuseRuntime {
    private const val TAG = "EchoMuse"
    private val runtimeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled background coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + runtimeExceptionHandler)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()
    internal val commandPermissions = CommandPermissions()
    internal val alarmPreview = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private var appContext: Context? = null
    @Volatile
    private var loadedAccounts: PairingAccounts? = null
    private val accounts get() = checkNotNull(loadedAccounts)
    private var accountCheck = AccountCheck()
    private var onlineForTest: Boolean? = null
    private val accountCheckRequests = Channel<Unit>(Channel.CONFLATED)
    private var accountCheckLoopJob: Job? = null
    private var pendingSwitch: PairingAccount? = null
    @Volatile
    internal var pendingSwitchJob: Job? = null
        private set
    @Volatile
    private var selectionChanges = 0
    private var pendingSwitchMessage = ""
    private val pairingAttempt = AtomicLong()
    @Volatile
    private var store: GadgetStateStore? = null
    private var storeDir: File? = null
    private val soundPlayerLock = Any()
    private val soundInterruptions = AtomicLong()
    private val commandSlots = CommandSlots()
    private var soundPlayer: SoundPlayer? = null
    internal var soundPlayerFactory: () -> SoundPlayer = ::AndroidSoundPlayer
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private val nextControlSessionSeq = AtomicLong(0L)
    private data class OwnedControlSession(
        val ownerKey: String,
        val session: LinkSession,
        val seq: Long,
    )

    private fun GadgetStateStore.matchesPairing(pairingId: String): Boolean =
        this === store && pairingMatchesOwner(pairingId)

    private fun obtainSoundPlayer(): SoundPlayer = synchronized(soundPlayerLock) {
        val current = soundPlayer
        if (current != null && current.state != SoundPlayer.State.CLOSED) {
            current
        } else {
            soundPlayerFactory().also { soundPlayer = it }
        }
    }

    internal val runtimeSoundPlayer: SoundPlayer = object : SoundPlayer {
        override val interruptions get() = soundInterruptions.get()
        override val state: SoundPlayer.State
            get() {
                if (isCallActive || _state.value.webChat != null) return SoundPlayer.State.BUSY
                if (isMediaMuted()) return SoundPlayer.State.MUTED
                return synchronized(soundPlayerLock) {
                    soundPlayer?.state?.takeIf { it != SoundPlayer.State.CLOSED } ?: SoundPlayer.State.IDLE
                }
            }

        override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int =
            obtainSoundPlayer().play(mp3, limitMs) {
                if (isCallActive || _state.value.webChat != null) throw CommandFailure("interrupted", "Call started")
                if (isMediaMuted()) throw CommandFailure("muted", "Sound is muted")
                beforeStart()
            }
    }

    private fun isMediaMuted(): Boolean {
        val audio = appContext?.getSystemService(AudioManager::class.java) ?: return false
        return audio.isStreamMute(AudioManager.STREAM_MUSIC) || audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    }

    internal fun closeSoundPlayer() {
        val current = synchronized(soundPlayerLock) {
            soundInterruptions.incrementAndGet()
            soundPlayer.also { soundPlayer = null }
        }
        try {
            (current as? Closeable)?.close()
        } catch (_: Exception) {
        }
    }

    private var linkLoopJob: Job? = null

    /** Keeps [initialize] from restarting the link until a preview ends. */
    @Volatile
    private var previewing = false
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private val activeControlLink = AtomicReference<OwnedControlSession?>(null)
    @Volatile
    private var activeLinkOwnerKey: String = ""
    @Volatile
    private var avatarSyncOwnerKey: String = ""
    private var tokenRotateJob: Job? = null
    internal val boot = BootStartup()
    private var audioLoopJob: Job? = null
    private val audioOwner = Mutex()
    private val micNotice = MicNotice()
    internal val micMessages = MutableSharedFlow<String>(extraBufferCapacity = 1)
    @Volatile internal var inputLevel: Int = 0
        private set

    private val callLock = Any()
    private var nextCallGen: Long = 0L
    @Volatile
    private var activeCallGen: Long = 0L
    @Volatile
    private var activeCallOwnerKey: String = ""
    private var activeCallJob: Job? = null
    @Volatile
    private var closingCallJob: Job? = null

    internal class PendingEndCall(
        val ownerKey: String,
        val vmId: String,
        val callId: String,
        val bodyBytes: ByteArray,
        val expiresAtElapsedMs: Long,
    ) {
        var expiry: Job? = null
    }
    private val pendingEndCallsLock = Any()
    private const val END_PENDING = "通話の終了を確認できず、起動語の待機を一時停止しています"
    private val nextWakePauseId = AtomicLong()
    private val pendingEndCalls = ArrayDeque<PendingEndCall>()
    private val endCallFlushMutex = Mutex()

    private data class CachedVmTarget(
        val ownerKey: String,
        val vmId: String,
        val vmAuthToken: String,
        val noiseHost: String,
        val apiRoot: String,
        val cachedAtElapsedMs: Long,
    )

    private class PrewarmedVoiceLink(
        val target: CachedVmTarget,
        val session: LinkSession,
        val stopSignal: CompletableDeferred<Unit>,
        val job: Job,
        val createdAtElapsedMs: Long,
    )

    private const val VM_CACHE_MAX_AGE_MS = 25 * 60_000L
    private const val PREWARM_MAX_AGE_MS = 25 * 60_000L
    private const val POST_HANGUP_GUARD_MS = 1_000L
    private const val WAKE_CHIME_MUTE_MS = 340L
    private const val READY_CHIME_MUTE_MS = 190L
    private const val PENDING_END_CALL_TTL_MS = 10 * 60_000L
    private const val ACCOUNT_CHECK_INTERVAL_MS = 2 * 60_000L
    private const val SWITCH_CHECK_MS = 30_000L
    private const val AVATAR_SYNC_INTERVAL_MS = 10_000L
    private const val CALL_AVATAR_SYNC_INTERVAL_MS = 2_000L

    private val prewarmLock = Any()
    @Volatile
    private var cachedVmTarget: CachedVmTarget? = null
    private var prewarmedVoiceLink: PrewarmedVoiceLink? = null
    private var prewarmLauncherJob: Job? = null

    @Volatile
    private var currentVoiceCall: RealtimeVoiceCall? = null
    @Volatile
    private var currentVideoCall: RealtimeVideoCall? = null
    private var avatarSyncJob: Job? = null
    private var avatarSyncLoopJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val detectorResetRequested = AtomicBoolean(false)

    private val isCallActive: Boolean
        get() = activeCallGen != 0L

    private val canChangeAccount: Boolean
        get() = !isCallActive && state.value.webChat == null && accounts.adding == null

    private fun isCallGenActive(gen: Long): Boolean =
        gen != 0L && activeCallGen == gen

    private fun deviceGuide(name: String, resolution: String) = """# Amazon $name (2nd Gen)

A bedside and desk smart display running Echo Muse on LineageOS 18.1 with a $resolution touchscreen, microphone array, speaker, and local Hey Muse wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Echo Muse can start realtime voice and video calls in side chats (サイドチャット). The first text message creates the chat. Echo Muse then targets it by thread ID when starting a call. Users do not need to supply IDs. Never speak IDs.
- When asked to use a side chat for calls, check `chat.list` for local names. For an existing name use `chat.switch`. To return to main, switch to メイン. Use `chat.current` to distinguish the active call from the next one.
- For a new side chat, ask for any missing local name and whether to use it for future calls. Explain that creation sends "${ChatTargets.FIRST_MESSAGE}" to the new chat and ask permission. If declined, stop. Only after explicit consent call `chat.create` with confirmed=true and select=true for a requested switch (select=false for creation only).
- Example request "次からリビングというサイドチャットで話したい" means select リビング for future calls. If missing, follow the creation steps above. Report success only from the result. Never retry a failed creation automatically.
- Changing the destination keeps the live call in its original chat. Tell the user to end the call and say "Hey Muse" or tap to start the next one. The selection persists. History is not copied.
- Supports `echomuse.health` to inspect `sdk_version`, uptime, memory, and wake-word status.
- Supports `display.card` to pin or clear a short reminder or status note on the ambient clock screen.
- Supports `sound.play` to play an MP3 file stored on this VM (up to 512 KiB and 30 seconds).
- Use `alarm.set` to set a shared local alarm on this Echo Show, including requests such as 平日の朝7時に起こして. Confirm the time and weekdays only after success.
- For アラームを止めて or あと5分, call `alarm.ringing` first. If ringing, use that ring_id immediately with `alarm.stop` or `alarm.snooze` respectively. Never reuse a ring_id or retry against a different ring. Do not pause music or create a second alarm.
- Use `audio.set_volume` for media volume and `display.set_brightness` for system brightness. Both take an integer percent (0-100).
- Use `media.play`, `media.pause`, `media.next`, `media.previous`, and `media.now_playing` for the active Android media player. Use pause for stop requests. These commands cannot launch a player.
- On permission_required, explain the requested access and ask the user to allow it and return to Echo Muse. On permission_pending, wait for the user. Do not repeat the command or claim success. The device retries once on return and displays the result locally."""

    private var callPreferences: CallPreferences? = null

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                callPreferences = CallPreferences(ctx)
                val prefs = ctx.getSharedPreferences("wake", Context.MODE_PRIVATE)
                val sensitivity = when (prefs.getString("sensitivity", null)) {
                    "low" -> WakeSensitivity.LOW
                    "high" -> WakeSensitivity.HIGH
                    else -> WakeSensitivity.DEFAULT
                }
                _state.update { it.copy(
                    wakeWordEnabled = prefs.getBoolean("enabled", true),
                    wakeSensitivity = sensitivity,
                    automaticMic = prefs.getBoolean("automaticMic", false),
                    videoCallEnabled = prefs.getBoolean("video", false),
                ) }
                loadedAccounts = PairingAccounts(ctx.filesDir) { owner -> clearHousehold(ctx, owner) }
                storeDir = accounts.selected.directory
                store = accounts.selected.store
                observeAlarms(ctx)
            }
        }
        if (previewing) return
        refreshStateFromDisk()
        ensureBackgroundLoops()
    }

    private fun observeAlarms(context: Context) {
        val device = DeviceAlarms.get(context)
        device.refresh()
        // Keep the active player bounded even if Android delays a wakeup or
        // exact-alarm permission is lost. Call transitions must not reset it.
        scope.launch(Dispatchers.Main.immediate) {
            device.alarms.map { it.nextAutoStop() }.distinctUntilChanged().collectLatest { stop ->
                if (stop == null) return@collectLatest
                delay(stop - System.currentTimeMillis())
                device.refresh()
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            var previousRing: String? = null
            val inCall = state.map { it.effectiveStage.isConversation }.distinctUntilChanged()
            device.alarms.map { it.ringId() }.combine(inCall) { ring, talking ->
                ring to talking
            }.distinctUntilChanged().collectLatest { (ring, talking) ->
                if (ring != previousRing) {
                    device.updateNotice(context, ring != null)
                    if (ring != null) wakeDisplayAndBringToFront()
                }
                previousRing = ring
                if (ring == null) {
                    device.play(context, false, quiet = false)
                    device.audioRoute.ringing = false
                    return@collectLatest
                }
                device.audioRoute.ringing = true
                device.audioRoute.awaitSpeaker()
                AlarmVolume.quietLevels(talking).collect { quiet ->
                    device.play(context, true, quiet)
                }
            }
        }
    }

    fun refreshPermissions() {
        val ctx = appContext ?: return
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) state.value.webChat?.participate(false)
        _state.update { it.copy(hasMicPermission = hasMic) }
        if (hasMic) ensureAudioLoop() else stopMicrophone()
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) {
            currentVideoCall?.requestKeyframe()
        }
    }

    fun setVideoCallMode(video: Boolean) {
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("video", video)?.apply()
        _state.update { it.copy(videoCallEnabled = video) }
    }

    internal fun attachStoreForTest(
        testStore: GadgetStateStore?,
        testStoreDir: File? = null,
        initialState: EchoMuseUiState? = null,
    ) {
        closeSoundPlayer()
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        clearPrewarmedVoiceLink(clearVmCache = true)
        clearPendingEndCalls()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        avatarSyncOwnerKey = ""
        activeCallOwnerKey = ""
        store = testStore
        storeDir = testStoreDir
        if (initialState != null) {
            _state.value = initialState
        }
    }

    internal fun attachAccountsForTest(
        testAccounts: PairingAccounts?,
        check: AccountCheck = AccountCheck(),
        online: Boolean? = null,
        initialState: EchoMuseUiState = EchoMuseUiState(),
    ) {
        cancelSwitch()
        accountCheckLoopJob?.cancel()
        accountCheckLoopJob = null
        loadedAccounts = testAccounts
        accountCheck = check
        onlineForTest = online
        attachStoreForTest(testAccounts?.selected?.store, testAccounts?.selected?.directory, initialState)
        refreshStateFromDisk()
    }

    fun refreshStateFromDisk() = refreshStateFromDiskInternal(null)

    internal fun availableAccounts() = accounts.available()

    internal fun selectedAccount() = accounts.selected

    internal fun otherAccounts() = accounts.others()

    @Synchronized
    fun addAccount() {
        if (!canChangeAccount) return
        cancelSwitch()
        try {
            val candidate = accounts.begin()
            _state.update { it.copy(addingAccount = true, setupOverrideStep = 2,
                bleName = candidate.identity.bleName, pairingStatusText = "", accountMessage = "") }
            startBlePairing()
        } catch (_: Exception) {
            accounts.cancel()
            _state.update { it.copy(addingAccount = false, setupOverrideStep = null) }
            showAccountMessage("アカウントの追加を開始できませんでした")
        }
    }

    /**
     * Switches at once when the account is known to be reachable, and returns true.
     * Otherwise keeps the current account connected and switches only if a new check succeeds.
     */
    @Synchronized
    internal fun switchAccount(account: PairingAccount): Boolean {
        if (!canChangeAccount) return false
        if (account === accounts.selected || account !in accounts.available()) return false
        if (pendingSwitch === account) return false
        cancelSwitch()
        _state.update { it.copy(accountMessage = "") }
        // A preview only shows made-up states, so check for real.
        if (_state.value.accountReach[account.id] == AccountReach.READY && isNetworkOnline() && !previewing) {
            return useAccount(account)
        }
        setReach(account, AccountReach.UNKNOWN)
        showPendingMessage("接続を確認中…")
        pendingSwitch = account
        val owners = accounts
        pendingSwitchJob = scope.launch {
            val reach = accountCheck.retry(account.store, SWITCH_CHECK_MS,
                onLateEnd = { scope.launch { recordLostPairing(owners, account) } }, isOnline = ::isNetworkOnline)
            finishPendingSwitch(account, reach, currentCoroutineContext()[Job])
        }
        return false
    }

    @Synchronized
    private fun finishPendingSwitch(account: PairingAccount, reach: AccountReach, job: Job?) {
        if (pendingSwitchJob !== job) return
        endPendingSwitch()
        if (!recordCheck(account, reach) || !canChangeAccount) return
        val message = when {
            reach == AccountReach.READY -> {
                useAccount(account)
                return
            }
            reach == AccountReach.SUSPENDED -> "休止中です。muse.ai にログイン"
            !isNetworkOnline() -> "Wi-Fi に接続してください"
            else -> "接続できません"
        }
        showAccountMessage(message)
    }

    private fun showAccountMessage(message: String) = _state.update { it.withAccountMessage(message) }

    private fun EchoMuseUiState.withAccountMessage(message: String) =
        copy(accountMessage = message, accountMessageId = accountMessageId + 1)

    /** Keeps the current account even if the one being checked answers later. */
    @Synchronized
    fun cancelSwitch() {
        if (pendingSwitch == null) return
        pendingSwitchJob?.cancel()
        endPendingSwitch()
        requestAccountChecks()
    }

    private fun showPendingMessage(message: String) {
        pendingSwitchMessage = message
        showAccountMessage(message)
    }

    /** Also takes back the message about the check, but not any other message. */
    private fun endPendingSwitch() {
        pendingSwitch = null
        pendingSwitchJob = null
        _state.update { if (it.accountMessage == pendingSwitchMessage) it.copy(accountMessage = "") else it }
    }

    private fun useAccount(account: PairingAccount): Boolean {
        val previous = accounts.selected
        val previousReach = when {
            hasLiveControlSession() -> AccountReach.READY
            _state.value.suspendedVmId != null -> AccountReach.SUSPENDED
            else -> AccountReach.UNKNOWN
        }
        if (!accounts.select(account)) {
            showAccountMessage("選択を保存できません")
            return false
        }
        selectionChanges++
        stopBlePairing()
        linkLoopJob?.cancel()
        activeControlLink.set(null)
        commandPermissions.takeOnReturn()
        val owner = account.store.loadPairing()?.pairingId.orEmpty()
        storeDir = account.directory
        store = account.store
        evictStaleOwnerResources(owner)
        updateStatus { it.copy(setupOverrideStep = null, pairingStatusText = "",
            errorSeverity = ErrorSeverity.NONE, errorMessage = "", linkConnected = false) }
        refreshStateFromDisk()
        // The link was just checked, so there is nothing to report unless connecting fails.
        _state.update { it.copy(linkStatusText = "",
            accountReach = it.accountReach - account.id + (previous.id to previousReach)) }
        restartLinkLoop(owner, clearVmCache = true)
        requestAccountChecks()
        return true
    }

    private fun setReach(account: PairingAccount, reach: AccountReach) =
        _state.update { it.copy(accountReach = it.accountReach + (account.id to reach)) }

    fun requestAccountChecks() {
        accountCheckRequests.trySend(Unit)
    }

    /** False when the check found that the account is no longer paired. */
    @Synchronized
    private fun recordCheck(account: PairingAccount, reach: AccountReach): Boolean {
        val paired = account.store.loadPairing() != null
        if (account === accounts.selected) {
            if (!paired && _state.value.isPaired) {
                handleAuthUnpaired("refresh_rejected", "デバイストークンが拒否されました。再ペアリングしてください。")
            }
            return paired
        }
        if (paired) {
            setReach(account, reach)
        } else {
            val message = "登録が無効です。再登録してください"
            _state.update { it.copy(accountReach = it.accountReach - account.id,
                accountsRevision = it.accountsRevision + 1).withAccountMessage(message) }
        }
        return paired
    }

    /** A refresh that is refused after its check was given up still removes the pairing. */
    @Synchronized
    private fun recordLostPairing(owners: PairingAccounts, account: PairingAccount) {
        if (loadedAccounts === owners && account.store.loadPairing() == null) {
            recordCheck(account, AccountReach.UNREACHABLE)
        }
    }

    @Synchronized
    internal fun ensureAccountCheckLoop() {
        if (accountCheckLoopJob?.isActive == true) return
        accountCheckLoopJob = scope.launch {
            while (isActive) {
                val online = isNetworkOnline()
                if (!previewing && !isCallActive) {
                    val owners = accounts
                    val selection = selectionChanges
                    coroutineScope {
                        for (account in owners.others()) launch {
                            if (pendingSwitch === account || state.value.webChat?.duo?.accounts?.contains(account) == true)
                                return@launch
                            val reach = if (online) accountCheck.run(account.store) else AccountReach.UNREACHABLE
                            synchronized(this@EchoMuseRuntime) {
                                // An answer from before a switch may be out of date by now.
                                if (selection != selectionChanges) recordLostPairing(owners, account)
                                else if (!previewing && pendingSwitch !== account) recordCheck(account, reach)
                            }
                        }
                    }
                }
                withTimeoutOrNull(if (online) ACCOUNT_CHECK_INTERVAL_MS else 4_000L) { accountCheckRequests.receive() }
            }
        }
    }

    @Synchronized
    private fun completeAccountAddition(account: PairingAccount, pairingId: String) {
        if (accounts.adding !== account) return
        val registered = try {
            accounts.register(account, pairingId)
        } catch (_: java.io.IOException) {
            false
        }
        if (!registered) {
            _state.update { it.copy(pairingStatusText = "登録を保存できませんでした。もう一度お試しください") }
            return
        }
        _state.update { it.copy(addingAccount = false, setupOverrideStep = null,
            accountsRevision = it.accountsRevision + 1) }
        switchAccount(account)
        showPendingMessage("追加しました。接続を確認できたら切り替えます")
    }

    internal fun refreshStateFromDiskInternal(
        onDuringDiskLoadForTest: (() -> Unit)? = null,
        onBeforeAvatarReconcileForTest: (() -> Unit)? = null,
    ) {
        val (st, baseDir) = synchronized(this) { (store ?: return) to storeDir }
        val setupStore = if (loadedAccounts != null) accounts.adding?.store ?: st else st
        val ident = setupStore.loadOrCreateIdentity()
        val token = try { setupStore.loadSdkToken() } catch (_: Exception) { null }
        val initialPairing = st.loadPairing()
        onBeforeAvatarReconcileForTest?.invoke()
        val (reconciledOwner, cachedAvatar) = if (baseDir != null) {
            AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
        } else {
            (st.loadPairing()?.pairingId ?: "") to AvatarAssets()
        }
        val pairing = if ((initialPairing?.pairingId ?: "") == reconciledOwner) {
            initialPairing
        } else {
            st.loadPairing()
        }
        val ownerKey = pairing?.pairingId ?: ""
        val effectiveCachedAvatar = when {
            reconciledOwner != ownerKey || cachedAvatar.ownerKey != ownerKey -> AvatarAssets()
            baseDir != null -> cachedAvatar.withLegacyMedia(baseDir, ownerKey)
            else -> cachedAvatar
        }
        val hasMic = appContext?.let {
            it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } ?: _state.value.hasMicPermission
        val masked = if (!token.isNullOrBlank() && token.length >= 16) {
            "${token.take(9)}••••${token.takeLast(4)}"
        } else {
            ""
        }
        onDuringDiskLoadForTest?.invoke()

        updateStatus { prev ->
            if (st !== store || (st.loadPairing()?.pairingId ?: "") != ownerKey) {
                return@updateStatus prev
            }
            val sameOwner = ownerKey.isNotEmpty() && prev.pairedOwnerKey == ownerKey
            val clearError = (!sameOwner && prev.wakePauseId != null) ||
                (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED)
            val hasLiveSession = ownerKey.isNotEmpty() && hasLiveControlSession(ownerKey)
            val effectiveConnected = sameOwner && hasLiveSession && prev.linkConnected
            val effectiveName = when {
                sameOwner -> prev.museName
                pairing == null -> "Muse"
                loadedAccounts != null && accounts.selected.store === st -> accounts.selected.label()
                else -> ident.bleName
            }
            prev.copy(
                initialized = true,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = GadgetStateStore.sdkTokenFingerprint(token),
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                needsPairingRepair = pairing == null && st.hasUnreadablePairing(),
                pairedOwnerKey = ownerKey,
                chats = if (sameOwner) prev.chats else ChatTargets.load(baseDir, ownerKey),
                museName = effectiveName,
                linkConnected = effectiveConnected,
                suspendedVmId = if (sameOwner) prev.suspendedVmId else null,
                avatarAssets = if (!sameOwner) {
                    effectiveCachedAvatar
                } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                    prev.avatarAssets
                } else if (effectiveCachedAvatar.hasAnyMedia) {
                    effectiveCachedAvatar
                } else {
                    prev.avatarAssets
                },
                pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                transcriptText = if (sameOwner) prev.transcriptText else "",
                linkStatusText = if (pairing == null) {
                    "未ペアリング"
                } else if (effectiveConnected) {
                    "$effectiveName 接続済み"
                } else {
                    "$effectiveName 接続待機中"
                },
                errorSeverity = if (clearError) ErrorSeverity.NONE else prev.errorSeverity,
                errorMessage = if (clearError) "" else prev.errorMessage,
            )
        }
    }

    private fun setupStore() = loadedAccounts?.adding?.store ?: store

    /** Stops a pending switch and returns the store that the entered token belongs to. */
    @Synchronized
    internal fun beginTokenInput(): GadgetStateStore? {
        cancelSwitch()
        return setupStore()
    }

    @Synchronized
    internal fun setSdkToken(rawToken: String, target: GadgetStateStore? = setupStore()): Result<Unit> {
        val st = target ?: return Result.failure(IllegalStateException("Not initialized"))
        if (st !== setupStore()) {
            return Result.failure(IllegalStateException("入力中にアカウントが変わったため、保存しませんでした"))
        }
        return try {
            st.saveSdkToken(rawToken)
            refreshStateFromDisk()
            updateStatus {
                it.copy(
                    setupOverrideStep = if (!it.isPaired || it.addingAccount) 2 else it.setupOverrideStep,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @Synchronized
    fun openSetupStep(step: Int?) {
        cancelSwitch()
        if (step == null) {
            stopBlePairing()
            if (accounts.adding != null) {
                accounts.cancel()
                refreshStateFromDisk()
            }
        }
        _state.update { it.copy(setupOverrideStep = step, addingAccount = accounts.adding != null) }
    }

    // A temporary diagnostic never changes the saved microphone or initiates a conversation.
    internal fun checkHeadset(enabled: Boolean) {
        detectorResetRequested.set(true)
        _state.update { it.copy(
            checkingHeadset = enabled,
            wakeListeningActive = it.wakeListeningActive && !enabled,
        ) }
    }

    fun setAutomaticMic(enabled: Boolean) {
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("automaticMic", enabled)?.apply()
        _state.update { it.copy(automaticMic = enabled) }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("enabled", enabled)?.apply()
        updateStatus { it.copy(wakeWordEnabled = enabled, wakePauseId = if (enabled) null else it.wakePauseId) }
        detectorResetRequested.set(true)
    }

    fun setWakeSensitivity(next: WakeSensitivity) {
        if (_state.value.wakeSensitivity == next) return
        val value = when (next) {
            WakeSensitivity.LOW -> "low"
            WakeSensitivity.HIGH -> "high"
            else -> "default"
        }
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)?.edit()
            ?.putString("sensitivity", value)?.apply()
        _state.update { it.copy(wakeSensitivity = next) }
        ensureAudioLoop()
    }

    fun toggleNightDim() {
        _state.update { it.copy(nightDimEnabled = !it.nightDimEnabled) }
    }

    @Synchronized
    fun startBlePairing(timeoutSec: Int = 600, force: Boolean = false) {
        val ctx = appContext ?: return
        cancelSwitch()
        val addition = accounts.adding
        val st = addition?.store ?: store ?: return
        stopBlePairing()
        val attempt = pairingAttempt.incrementAndGet()
        val previousOwner = st.loadPairing()?.pairingId

        val server = AndroidBlePairingServer(
            context = ctx,
            store = st,
            onStatusUpdate = { msg ->
                _state.update { if (pairingAttempt.get() == attempt) it.copy(pairingStatusText = msg) else it }
            },
            onProvisionCommitted = {
                // Force-pairing can replace the SDK store directly. Opening
                // or cancelling the setup screen never discards a registration.
                if (previousOwner != null) accounts.clearIfRemoved(st, previousOwner)
                if (addition == null && pairingAttempt.get() == attempt && st === store) {
                    accounts.selected.clearName()
                    handleProvisionCommitted()
                }
            },
            onPairedSuccess = { saved ->
                synchronized(this) {
                    if (pairingAttempt.get() == attempt) {
                        if (addition != null) completeAccountAddition(addition, saved.pairingId)
                        else handlePairingCompleted(expectedOwnerKey = saved.pairingId)
                    }
                }
            },
            onClosed = { reason ->
                if (pairingAttempt.get() == attempt) handleBleServerClosed(reason)
            },
        )
        try {
            val ident: GadgetIdentity = server.start(timeoutSec, force = force && addition == null)
            bleServer = server
            _state.update {
                it.copy(
                    bleName = ident.bleName,
                    pairingWindowOpen = true,
                    pairingRemainingSec = timeoutSec,
                    pairingStatusText = "BLEアドバタイズ開始中...",
                )
            }
            pairingCountdownJob?.cancel()
            pairingCountdownJob = scope.launch {
                var rem = timeoutSec
                while (rem > 0 && isActive && _state.value.pairingWindowOpen) {
                    delay(1000L)
                    rem -= 1
                    _state.update { s -> if (s.pairingWindowOpen) s.copy(pairingRemainingSec = rem) else s }
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    pairingWindowOpen = false,
                    pairingStatusText = "BLE開始エラー: ${e.message}",
                )
            }
        }
    }

    internal fun handleBleServerClosed(reason: String) {
        pairingCountdownJob?.cancel()
        val status = if (reason.contains("error=2)")) {
            "Bluetooth の空きがありません。Quick Share の公開をオフにして再試行してください。"
        } else reason
        _state.update {
            it.copy(
                pairingWindowOpen = false,
                pairingRemainingSec = 0,
                pairingStatusText = status.ifEmpty { it.pairingStatusText },
            )
        }
    }

    fun stopBlePairing() {
        pairingAttempt.incrementAndGet()
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    // A queue entry owns its timeout. Discarding it must also release the last wake
    // pause for this pairing, even if there is no further registration or UI action.
    private fun removePendingEndCallsLocked(remove: (PendingEndCall) -> Boolean) {
        val changed = pendingEndCalls.removeIf { item ->
            if (!remove(item)) return@removeIf false
            item.expiry?.cancel()
            true
        }
        if (!changed) return
        val current = _state.value
        val pauseId = current.wakePauseId ?: return
        if (pendingEndCalls.none { it.ownerKey == current.pairedOwnerKey }) confirmCallEnded(pauseId)
    }

    private fun prunePendingEndCallsLocked(now: Long = SystemClock.elapsedRealtime()): String {
        val st = store
        val liveOwner = st?.loadPairing()?.pairingId.orEmpty()
        removePendingEndCallsLocked {
            now >= it.expiresAtElapsedMs || (st != null && it.ownerKey != liveOwner)
        }
        return liveOwner
    }

    internal fun pendingEndCallCountForTest(ownerKey: String? = null): Int =
        synchronized(pendingEndCallsLock) {
            if (ownerKey == null) pendingEndCalls.size
            else pendingEndCalls.count { it.ownerKey == ownerKey }
        }

    internal fun pendingEndCallsFor(ownerKey: String, vmId: String): List<PendingEndCall> =
        synchronized(pendingEndCallsLock) {
            val liveOwner = prunePendingEndCallsLocked()
            if (store != null && liveOwner != ownerKey) emptyList()
            else pendingEndCalls.filter { it.ownerKey == ownerKey && it.vmId == vmId }
        }

    private fun evictStaleOwnerResources(newOwnerKey: String) {
        state.value.webChat?.takeIf { it.owner != newOwnerKey }?.let { endWebChat(it) }
        if (newOwnerKey.isEmpty() || (activeLinkOwnerKey.isNotEmpty() && activeLinkOwnerKey != newOwnerKey)) {
            closeSoundPlayer()
        }
        if (newOwnerKey.isEmpty() || (avatarSyncOwnerKey.isNotEmpty() && avatarSyncOwnerKey != newOwnerKey)) {
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
        }
        if (isCallActive && activeCallOwnerKey != newOwnerKey) {
            hangupCall("owner_switched")
        }
        synchronized(pendingEndCallsLock) {
            if (store != null) {
                prunePendingEndCallsLocked()
            } else {
                removePendingEndCallsLocked { it.ownerKey != newOwnerKey }
            }
        }
        val liveOwner = store?.loadPairing()?.pairingId ?: newOwnerKey
        val cachedOwner = cachedVmTarget?.ownerKey
        val prewarmOwner = synchronized(prewarmLock) { prewarmedVoiceLink?.target?.ownerKey }
        if (liveOwner.isEmpty() ||
            (cachedOwner != null && cachedOwner != liveOwner) ||
            (prewarmOwner != null && prewarmOwner != liveOwner)
        ) {
            clearPrewarmedVoiceLink(clearVmCache = true)
        }
    }

    private fun hasLiveControlSession(ownerKey: String? = null): Boolean {
        val cur = activeControlLink.get() ?: return false
        if (!cur.session.isReadyAndOpen) {
            activeControlLink.compareAndSet(cur, null)
            return false
        }
        return ownerKey == null || cur.ownerKey == ownerKey
    }

    internal fun handleProvisionCommitted() {
        val ownerKey = store?.loadPairing()?.pairingId ?: return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = store?.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDisk()
        if (store?.matchesPairing(ownerKey) != true) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    internal fun handlePairingCompleted(
        expectedOwnerKey: String? = null,
        onDuringDiskLoadForTest: (() -> Unit)? = null,
    ) {
        val st = store
        val current = st?.loadPairing() ?: return
        val ownerKey = current.pairingId
        if (ownerKey.isEmpty() || (expectedOwnerKey != null && expectedOwnerKey != ownerKey)) return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDiskInternal(onDuringDiskLoadForTest)
        if (!st.matchesPairing(ownerKey)) return
        updateStatus { prev ->
            if (!prev.isPaired || prev.pairedOwnerKey != ownerKey || !st.matchesPairing(ownerKey)) {
                prev
            } else {
                prev.copy(
                    pairingWindowOpen = false,
                    pairingRemainingSec = 0,
                    setupOverrideStep = 3,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (!st.matchesPairing(ownerKey)) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    fun unpairDevice() {
        cancelSwitch()
        state.value.webChat?.let { endWebChat(it) }
        hangupCall("unpair")
        stopBlePairing()
        closeSoundPlayer()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        avatarSyncOwnerKey = ""
        val st = store
        val owner = st?.loadPairing()?.pairingId
        if (owner == null) st?.unpair()
        else if (st.unpairIfOwner(owner)) loadedAccounts?.clearIfRemoved(st, owner)
        val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
        if (st != null) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            if (baseDir != null) {
                AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
            }
        } else {
            clearPendingEndCalls()
            if (baseDir != null) AvatarSync.clearCache(baseDir)
        }
        clearPrewarmedVoiceLink(clearVmCache = true)
        refreshStateFromDisk()
        _state.update { prev ->
            if (st != null && st.loadPairing() != null) prev
            else prev.copy(
                isPaired = false,
                pairedOwnerKey = "",
                chats = ChatTargets(),
                activeChatName = "",
                linkConnected = false,
                suspendedVmId = null,
                linkStatusText = "未ペアリング",
                museName = "Muse",
                avatarAssets = AvatarAssets(),
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = 2,
            )
        }
    }

    fun reconnectNow() {
        updateStatus { it.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        restartLinkLoop()
    }

    /** Shows a screen without its real cause. "reset" returns to the actual state. */
    @Synchronized
    fun applyUiPreview(mode: String): Boolean {
        if (mode == "alarm") return BuildConfig.DEBUG && alarmPreview.tryEmit(Unit)
        if (mode != "reset" && _state.value.preview(mode) == null) return false
        // Leave a real account change alone; its screens are already showing.
        if (loadedAccounts != null && accounts.adding != null) return false
        cancelSwitch()
        state.value.webChat?.let { endWebChat(it) }
        if (isCallActive) hangupCall("ui_preview")
        stopBlePairing()
        if (mode == "reset") {
            _state.update { it.withoutPreview().copy(accountReach = emptyMap()) }
            refreshStateFromDisk()
            restartLinkLoop()
            requestAccountChecks()
        } else {
            // The link loop would overwrite the preview with the real connection state.
            stopLinkLoop()
            previewing = true
            _state.update { it.preview(mode) ?: it }
            if (mode == "accounts" && loadedAccounts != null) {
                val shown = listOf(AccountReach.READY, AccountReach.SUSPENDED, AccountReach.UNREACHABLE, AccountReach.UNKNOWN)
                accounts.others().forEachIndexed { index, account -> setReach(account, shown[index % shown.size]) }
            }
        }
        return true
    }

    internal const val WEB_CHAT_UNAVAILABLE = "Muse の接続とマイクの許可を確認してください"
    private var webWakeRetry: Job? = null
    private val audioMaintenance = AudioMaintenance()

    // Serialize the idle check with every call entry point. Only the DUMP-protected
    // admin receiver can request this short reservation. A lost host must not block calls forever.
    @Synchronized
    internal fun audioMaintenance(action: String, id: String, now: Long = SystemClock.elapsedRealtime()): Boolean {
        val idle = !isCallActive && closingCallJob?.isCompleted != false && closingDuo?.isCompleted != false &&
            state.value.deployStatus() in setOf("listening", "muted", "disabled", "suspended")
        val ok = audioMaintenance.update(action, id, now, idle)
        if (ok && action == "acquire") {
            webWakeRetry?.cancel()
            webWakeRetry = null
        }
        return ok
    }

    @Synchronized
    internal fun leaveWebChatScreen() {
        webWakeRetry?.cancel()
        webWakeRetry = null
        state.value.webChat?.let { endWebChat(it) }
    }

    @Synchronized
    private fun handleWake() {
        if (audioMaintenance.active() || webWakeRetry?.isActive == true || isCallActive || state.value.webChat != null || state.value.wakePauseId != null) return
        if (startSelectedCall(wake = true)) {
            if (state.value.webChat != null) {
                wakeDisplayAndBringToFront()
                EarconPlayer.playWakeChime()
            }
            return
        }
        val settings = callPreferences?.takeIf { it.webSelected } ?: return
        val owner = state.value.pairedOwnerKey
        wakeDisplayAndBringToFront()
        if (!state.value.canTestRecognition || owner.isBlank()) {
            showAccountMessage(WEB_CHAT_UNAVAILABLE)
            return
        }
        // Do not block capture or start a different call after a mode/account switch.
        reconnectNow()
        webWakeRetry = scope.launch {
            if (resumeWebWake(owner, settings)) EarconPlayer.playWakeChime()
        }
    }

    internal suspend fun resumeWebWake(owner: String, settings: CallPreferences, timeoutMs: Long = 8_000L): Boolean {
        fun eligible(s: EchoMuseUiState) = s.pairedOwnerKey == owner && s.wakeWordEnabled && s.wakePauseId == null &&
            s.canTestRecognition && settings.webSelected
        val connected = withTimeoutOrNull(timeoutMs) {
            state.first { !eligible(it) || (it.linkConnected && hasLiveControlSession(owner)) }
        }
        val job = currentCoroutineContext()
        return synchronized(this) {
            job.ensureActive()
            if (!eligible(state.value) || isCallActive || (connected != null && !eligible(connected))) return false
            if (connected != null && startSelectedCall(wake = true, settings = settings)) true else {
                showAccountMessage(WEB_CHAT_UNAVAILABLE)
                false
            }
        }
    }

    /** Same route for taps and Hey Muse. A failed Web chat never dials another mode. */
    @Synchronized
    internal fun startSelectedCall(wake: Boolean = false, settings: CallPreferences? = callPreferences): Boolean {
        if (settings == null || !settings.webSelected) {
            return startVoiceCall(fromWakeWord = wake)
        }
        val owner = state.value.pairedOwnerKey
        val side = settings.usesSideChat(owner)
        return startWebChat(
            sideSessionFor = { if (side) settings.sideSessionFor(it) else null },
            optionsFor = settings::optionsFor,
            muteUntilMs = if (wake) SystemClock.elapsedRealtime() + WAKE_CHIME_MUTE_MS else 0,
            expectedOwner = owner,
            onSideCreated = settings::rememberSideChat,
        )
    }

    internal fun householdReady(owner: String): Boolean = canChangeAccount && state.value.pairedOwnerKey == owner &&
        closingCallJob?.isCompleted != false && state.value.wakePauseId == null && hasLiveControlSession(owner)

    internal val householdPreview get() = BuildConfig.DEBUG && previewing

    internal fun householdLink(owner: String): LinkSession? = activeControlLink.get()?.takeIf {
        it.ownerKey == owner && it.session.isReadyAndOpen && store?.matchesPairing(owner) == true
    }?.session

    @Synchronized
    internal fun startHousehold(owner: String): WebChatSession? {
        if (audioMaintenance.active()) return null
        val st = state.value
        if (!canChangeAccount || st.effectiveStage != ScreenStage.STANDBY || st.suspendedVmId != null ||
            st.pairedOwnerKey != owner || st.wakePauseId != null || !st.linkConnected ||
            closingCallJob?.isCompleted == false || (!householdPreview && householdLink(owner) == null)) return null
        cancelSwitch()
        closeSoundPlayer()
        detectorResetRequested.set(true)
        val mode = if (householdPreview) ChatMode.PREVIEW else ChatMode.CHAT
        val chat = WebChatSession(owner, mode, household = true)
        _state.update { it.copy(webChat = chat, wakeListeningActive = false) }
        return chat
    }

    // Keep the previous writer alive as a barrier until its last receipt has settled.
    @Volatile internal var closingDuo: Job? = null
        private set

    @Synchronized
    internal fun startDuo(duo: DuoChatSession): Boolean {
        if (audioMaintenance.active()) return false
        if (closingDuo?.isCompleted == false) return false
        val st = state.value
        val preview = BuildConfig.DEBUG && previewing
        if (!canChangeAccount || st.effectiveStage != ScreenStage.STANDBY || st.suspendedVmId != null ||
            closingCallJob?.isCompleted == false || st.wakePauseId != null || !st.linkConnected ||
            st.pairedOwnerKey != duo.threads.owners[0] || accounts.selected !== duo.accounts[0] ||
            duo.accounts[1] !in accounts.others() || !duo.paired() ||
            (!preview && !hasLiveControlSession(st.pairedOwnerKey))) return false
        cancelSwitch()
        closeSoundPlayer()
        detectorResetRequested.set(true)
        val chat = WebChatSession(st.pairedOwnerKey, if (preview) ChatMode.PREVIEW else ChatMode.CHAT, duo = duo)
        _state.update { it.copy(webChat = chat, wakeListeningActive = false) }
        return true
    }

    internal suspend fun runDuo(
        chat: WebChatSession,
        run: suspend (List<LinkSession>, () -> Boolean) -> Unit,
    ) {
        val duo = checkNotNull(chat.duo)
        check(!chat.preview && state.value.webChat === chat)
        val primary = checkNotNull(activeControlLink.get()).also { check(it.ownerKey == chat.owner) }
        val guest = withContext(Dispatchers.IO) {
            accountCheck.guest(duo.accounts[1].store, duo.threads.owners[1])
        }
        val links = listOf(primary.session, guest)
        fun current() = duo.lifetime.isActive && state.value.webChat === chat &&
            activeControlLink.get() === primary && links.all { it.isReadyAndOpen } && duo.paired()
        withDuoGuest(guest) {
            withContext(Dispatchers.IO) {
                check(current())
                duo.prepare(links)
                check(current())
            }
            run(links, ::current)
        }
    }

    @Synchronized
    internal fun startWebChat(
        testOnly: Boolean = false,
        sideSessionFor: (String) -> String? = { null },
        optionsFor: (String) -> WebChatOptions = { WebChatOptions() },
        muteUntilMs: Long = 0,
        expectedOwner: String? = null,
        onSideCreated: (String, String) -> Unit = { _, _ -> },
    ): Boolean {
        if (audioMaintenance.active()) return false
        val current = state.value
        if (expectedOwner != null && expectedOwner != current.pairedOwnerKey) return false
        fun available(st: EchoMuseUiState) = if (testOnly) st.canTestRecognition else st.canStartWebChat
        if (closingCallJob?.isCompleted == false) return false
        if (!available(current) || isCallActive || (!testOnly && !hasLiveControlSession(current.pairedOwnerKey))) return false
        cancelSwitch()
        val owner = current.pairedOwnerKey
        val chat = if (testOnly) WebChatSession(owner, ChatMode.RECOGNITION_TEST, options = optionsFor(owner))
            else WebChatSession(owner, sideSessionId = sideSessionFor(owner),
                options = optionsFor(owner), muteUntilMs = muteUntilMs, onSideCreated = onSideCreated)
        closeSoundPlayer()
        detectorResetRequested.set(true)
        _state.update {
            if (available(it) && it.pairedOwnerKey == chat.owner)
                it.copy(webChat = chat, wakeListeningActive = false)
            else it
        }
        return state.value.webChat === chat
    }

    @Synchronized
    internal fun endWebChat(chat: WebChatSession, switchToCall: Boolean = false) {
        if (state.value.webChat === chat && chat.duo != null) closingDuo = chat.duo.lifetime
        chat.stop()
        if (state.value.webChat !== chat) return
        detectorResetRequested.set(true)
        val fallback = switchToCall && !chat.household && chat.duo == null && chat.mode == ChatMode.CHAT && state.value.pairedOwnerKey == chat.owner
        val guard = if (fallback) 0L else SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS
        _state.update { it.copy(webChat = null, postHangupGuardUntilElapsedMs = guard) }
        if (fallback) startVoiceCall()
    }

    internal suspend fun chatWithMuse(chat: WebChatSession, input: ChatInput, onReply: suspend (WebChatReply) -> Unit = {}) = withContext(Dispatchers.IO) {
        check(chat.mode == ChatMode.CHAT)
        val link = checkNotNull(activeControlLink.get())
        fun current() = state.value.webChat === chat && activeControlLink.get() === link &&
            chat.owner == link.ownerKey && store?.matchesPairing(chat.owner) == true && link.session.isReadyAndOpen
        check(current())
        chat.acceptInput(input)
        // Keep the destination fixed for this call. Never replay an unacknowledged turn.
        link.session.webChat(input, chat, ::current, onReply)
    }

    @Synchronized
    fun startVoiceCall(threadId: String? = null, fromWakeWord: Boolean = false): Boolean {
        if (audioMaintenance.active()) return false
        if (threadId != null && threadId.isBlank()) return false
        val current = _state.value
        if (current.webChat != null || current.addingAccount || current.suspendedVmId != null) return false
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
            return false
        }
        val st = store ?: return false
        val pairing = st.loadPairing()
        if (pairing == null) {
            _state.update { it.copy(setupOverrideStep = if (it.hasSdkToken) 2 else 1) }
            return false
        }
        if (!_state.value.hasMicPermission) {
            updateStatus {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = "マイク権限が許可されていません",
                )
            }
            return false
        }

        // Capture once, before any connection work. Changes while dialing apply to the next call.
        val state = _state.value
        if (state.pairedOwnerKey != pairing.pairingId) return false
        val chats = state.chats
        if (threadId == null && chats == null) {
            updateStatus { it.copy(errorMessage = "会話先を読み込めないため発信できません") }
            return false
        }
        val destination = threadId ?: chats?.threadId
        val callGen: Long
        synchronized(callLock) {
            if (activeCallGen != 0L || closingCallJob?.isCompleted == false) {
                return false
            }
            if (SystemClock.elapsedRealtime() < _state.value.postHangupGuardUntilElapsedMs) {
                return false
            }
            callGen = ++nextCallGen
            activeCallGen = callGen
            activeCallOwnerKey = pairing.pairingId
        }

        cancelSwitch()
        closeSoundPlayer()

        CallDiagnostics.record("call", if (fromWakeWord) "wake" else "manual")
        // Discard pre-wake audio so the spoken "Hey Muse" wake phrase (and local wake chime)
        // is never transmitted to Muse as a user chat utterance.
        preRollBuffer.startCapture(
            includePreRoll = false,
            muteUntilElapsedMs = SystemClock.elapsedRealtime() + WAKE_CHIME_MUTE_MS,
        )
        detectorResetRequested.set(true)
        wakeDisplayAndBringToFront()
        EarconPlayer.playWakeChime()

        updateStatus { s ->
            if (isCallGenActive(callGen)) {
                s.copy(
                    callPhase = CallPhase.CONNECTING,
                    activeChatName = if (threadId != null) "一時指定" else requireNotNull(chats).selected,
                    hangupSeconds = 0,
                    transcriptText = "",
                    liveVideoActive = false,
                    videoTransport = "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            } else s
        }

        val launchedJob = scope.launch {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:voicecall")?.apply {
                acquire(310_000L)
            }
            @Suppress("DEPRECATION")
            val screenWl = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:callscreen",
            )?.apply {
                acquire(310_000L)
            }
            var track: AndroidPcm24kTrack? = null
            var voiceLinkStop: CompletableDeferred<Unit>? = null
            val callStartMs = SystemClock.elapsedRealtime()
            try {
                val ownerKey = pairing.pairingId
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                flushPendingEndCalls(ownerKey)

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    if (!isCallGenActive(callGen)) return null
                    var targetVmId = ""
                    var targetToken = ""
                    var targetNoiseHost = ServerHosts.noiseHost(pairing.noiseHost)

                    val connectedVm = activeControlLink.get()?.takeIf { it.ownerKey == ownerKey }?.session?.vmId
                    val cached = cachedVmTarget
                    if (allowCache &&
                        cached != null &&
                        cached.ownerKey == ownerKey &&
                        (connectedVm == null || cached.vmId == connectedVm) &&
                        (SystemClock.elapsedRealtime() - cached.cachedAtElapsedMs) < VM_CACHE_MAX_AGE_MS
                    ) {
                        targetVmId = cached.vmId
                        targetToken = cached.vmAuthToken
                        targetNoiseHost = cached.noiseHost
                        Log.i(TAG, "startVoiceCall: using cached VM target $targetVmId (skip GET /vms)")
                    } else {
                        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                        if (!isCallGenActive(callGen)) return null
                        if (status == 401) {
                            val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                            if (!isCallGenActive(callGen) || !st.matchesPairing(ownerKey)) return null
                            if (!updated) {
                                updateStatus { s ->
                                    if (isCallGenActive(callGen)) s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "トークンを更新できませんでした。しばらくして再試行してください。",
                                    ) else s
                                }
                                return null
                            }
                            val refreshed = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
                            val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                            vms = retry.first
                            status = retry.second
                        }
                        if (!isCallGenActive(callGen)) return null
                        if (vms.isEmpty()) {
                            updateStatus { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = if (isNetworkOnline()) "Muse VM一覧を取得できませんでした (HTTP ${status ?: "接続失敗"})" else "Wi-Fiが切断されています",
                                    )
                                } else s
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = if (connectedVm != null) MuseApi.requireVm(vms, connectedVm)
                            else requireNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
                        targetVmId = MuseApi.vmSessionId(targetVm)
                        targetToken = targetVm.vmAuthToken
                        if (targetVmId.isEmpty()) {
                            updateStatus { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "接続先Muse VM IDが解決できませんでした",
                                    )
                                } else s
                            }
                            return null
                        }
                        cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                    }

                    val dummyDesc = buildDeviceDescription(pairing.nodeId)
                    for (attempt in 1..2) {
                        if (!isCallGenActive(callGen)) return null
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = LinkSession(
                            noiseHost = targetNoiseHost,
                            vmId = targetVmId,
                            vmAuthToken = targetToken,
                            device = dummyDesc,
                            registerDevice = false,
                            appId = "hatch-web",
                            ownerGuard = { st.matchesPairing(ownerKey) },
                        )
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt == 1 && isCallGenActive(callGen)) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                st.wake(pairing, targetVmId)
                            }
                        }
                        try {
                            candidate.waitTransportReady(20_000L)
                            if (!isCallGenActive(callGen)) {
                                stopDef.complete(Unit)
                                sessJob.cancel()
                                return null
                            }
                            return candidate to stopDef
                        } catch (e: CancellationException) {
                            stopDef.complete(Unit)
                            sessJob.cancel()
                            throw e
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (!isCallGenActive(callGen)) return null
                            if (attempt == 1) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                delay(4000L)
                                if (!isCallGenActive(callGen)) return null
                                val latestAccess = st.loadPairing()?.takeIf { it.pairingId == ownerKey }?.accessToken ?: return null
                                val refreshedVms = MuseApi.fetchVmsWithStatus(latestAccess, apiRoot).first
                                val updated = MuseApi.requireVm(refreshedVms, targetVmId)
                                targetToken = updated.vmAuthToken
                                cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                            }
                        }
                    }
                    updateStatus { s ->
                        if (isCallGenActive(callGen)) {
                            s.copy(
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Muse VMへの接続がタイムアウトしました。しばらくして再試行してください。",
                            )
                        } else s
                    }
                    return null
                }

                if (!isCallGenActive(callGen)) return@launch
                val createdTrack = AndroidPcm24kTrack()
                synchronized(callLock) {
                    if (!isCallGenActive(callGen)) {
                        createdTrack.close()
                        return@launch
                    }
                    track = createdTrack
                }

                val pcmSource = CallInput(
                    preRollBuffer,
                    muted = { _state.value.let { it.hardwareMicMuted || !it.hasMicPermission } },
                ) { isCallGenActive(callGen) }

                val silenceTimer = CallSilenceTimer { seconds ->
                    if (isCallGenActive(callGen)) {
                        _state.update { if (isCallGenActive(callGen)) it.copy(hangupSeconds = seconds) else it }
                        Log.i(TAG, "Silence countdown: $seconds")
                    }
                }
                var activeRespId: String? = null
                val transcriptBuilder = StringBuilder()
                var admissionSent = false

                fun buildCall(session: LinkSession, usedPrewarmed: Boolean): RealtimeVoiceCall =
                    RealtimeVoiceCall(
                        session = session,
                        deviceId = pairing.nodeId,
                        threadId = destination,
                        screen = true,
                        halfDuplex = true,
                        silenceTimer = silenceTimer,
                        overallTimeoutSec = 300.0,
                        onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                            enqueuePendingEndCall(ownerKey, session.vmId, failedCallId, bodyBytes)
                        },
                        onEvent = { ev ->
                            if (!isCallGenActive(callGen)) return@RealtimeVoiceCall
                            when (ev) {
                                is VoiceCallEvent.Ready -> {
                                    val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                    CallDiagnostics.record("call", "voice_ready")
                                    Log.i(TAG, "VoiceCall READY in ${elapsed}ms (prewarmed=$usedPrewarmed)")
                                    preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                    EarconPlayer.playReadyChime()
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.WorkingChanged -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else if (ev.working && s.callPhase != CallPhase.SPEAKING) s.copy(callPhase = CallPhase.THINKING)
                                        else if (!ev.working && s.callPhase == CallPhase.THINKING) s.copy(callPhase = CallPhase.LISTENING)
                                        else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDelta -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (ev.responseId != activeRespId) {
                                        activeRespId = ev.responseId
                                        if (transcriptBuilder.isNotEmpty()) transcriptBuilder.append("\n\n")
                                    }
                                    transcriptBuilder.append(cleaned)
                                    silenceTimer.reply(transcriptBuilder.takeLast(32).toString())
                                    val textNow = transcriptBuilder.toString().takeLast(2400)
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.SPEAKING, transcriptText = textNow)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDone -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (cleaned.isNotEmpty()) {
                                        silenceTimer.reply(cleaned)
                                        if (transcriptBuilder.isEmpty()) {
                                            transcriptBuilder.append(cleaned)
                                        }
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(transcriptText = transcriptBuilder.toString().takeLast(2400))
                                            } else s
                                        }
                                    }
                                }
                                is VoiceCallEvent.AudioLevel -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else {
                                            val nextPhase = when {
                                                ev.speaking -> CallPhase.SPEAKING
                                                s.callPhase == CallPhase.SPEAKING -> CallPhase.LISTENING
                                                else -> s.callPhase
                                            }
                                            s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                        }
                                    }
                                }
                                is VoiceCallEvent.PlaybackFlushed -> {
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.ResponseStarted,
                                is VoiceCallEvent.ResponseDone,
                                is VoiceCallEvent.AudioChunk,
                                VoiceCallEvent.InputSuppressed -> Unit
                            }
                        },
                    )

                val useVideoCall = _state.value.videoCallEnabled
                h264Decoder.resetSession()

                suspend fun runOnSession(session: LinkSession, usedPrewarmed: Boolean) {
                    if (!isCallGenActive(callGen)) return
                    val control = activeControlLink.get()
                    check(control == null || control.ownerKey == ownerKey && control.session.vmId == session.vmId) {
                        "接続先が変更されたため、通話を中止しました"
                    }
                    if (threadId == null && destination != null) {
                        check(chats?.vmId == session.vmId) { "会話先の Muse が変わったため通話を中止しました" }
                    }
                    if (useVideoCall) {
                        val vcall = RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            videoSink = h264Decoder,
                            threadId = destination,
                            halfDuplex = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = 300.0,
                            onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                                enqueuePendingEndCall(ownerKey, session.vmId, failedCallId, bodyBytes)
                            },
                            onEvent = { ev ->
                                if (!isCallGenActive(callGen)) return@RealtimeVideoCall
                                when (ev) {
                                    is VideoCallEvent.Connected -> {
                                        val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                        CallDiagnostics.record("call", "video_ready")
                                        Log.i(TAG, "VideoCall READY in ${elapsed}ms via ${ev.transport} (prewarmed=$usedPrewarmed)")
                                        preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                        EarconPlayer.playReadyChime()
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(callPhase = CallPhase.LISTENING, videoTransport = ev.transport)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.VideoFrame -> {
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) &&
                                                s.callPhase != CallPhase.IDLE &&
                                                (s.liveVideoWidth != ev.width || s.liveVideoHeight != ev.height)
                                            ) {
                                                s.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.AudioLevel -> {
                                        _state.update { s ->
                                            if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                            else {
                                                val nextPhase = if (ev.speaking) CallPhase.SPEAKING else CallPhase.LISTENING
                                                s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVideoCall = vcall
                        }
                        val reason = try {
                            vcall.run(pcmSource, track!!)
                        } finally {
                            admissionSent = vcall.admissionSent
                        }
                        CallDiagnostics.record("call", reason)
                    } else {
                        val vcall = buildCall(session, usedPrewarmed)
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVoiceCall = vcall
                        }
                        val reason = try {
                            vcall.run(pcmSource, track!!)
                        } finally {
                            admissionSent = vcall.admissionSent
                        }
                        CallDiagnostics.record("call", reason)
                    }
                }

                val prewarmed = takePrewarmedVoiceLink(ownerKey)
                if (prewarmed != null) {
                    voiceLinkStop = prewarmed.stopSignal
                    Log.i(TAG, "startVoiceCall: fast-path prewarmed Noise session (${SystemClock.elapsedRealtime() - callStartMs}ms, video=$useVideoCall)")
                    try {
                        runOnSession(prewarmed.session, usedPrewarmed = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (admissionSent || !isCallGenActive(callGen)) throw e
                        Log.w(TAG, "Prewarmed transport failed before admission, reopening")
                        synchronized(callLock) {
                            if (isCallGenActive(callGen)) {
                                currentVoiceCall = null
                                currentVideoCall = null
                            }
                        }
                        voiceLinkStop?.complete(Unit)
                        voiceLinkStop = null
                        cachedVmTarget = null
                        val fresh = openFreshVoiceSession(allowCache = false) ?: return@launch
                        voiceLinkStop = fresh.second
                        runOnSession(fresh.first, usedPrewarmed = false)
                    }
                } else {
                    val fresh = openFreshVoiceSession(allowCache = true) ?: return@launch
                    voiceLinkStop = fresh.second
                    Log.i(TAG, "startVoiceCall: fresh Noise transport ready in ${SystemClock.elapsedRealtime() - callStartMs}ms (video=$useVideoCall)")
                    runOnSession(fresh.first, usedPrewarmed = false)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                CallDiagnostics.record("call", "timeout")
                if (isCallGenActive(callGen)) updateStatus {
                    it.copy(errorSeverity = ErrorSeverity.NETWORK_WARNING, errorMessage = "通話処理がタイムアウトしました")
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                CallDiagnostics.record("call", "failed")
                if (isCallGenActive(callGen)) {
                    updateStatus {
                        it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = "通話エラー: ${e.message ?: "切断されました"}",
                        )
                    }
                }
            } finally {
                var endedAsActiveCall = false
                synchronized(callLock) {
                    if (activeCallGen == callGen) {
                        endedAsActiveCall = true
                        activeCallGen = 0L
                        activeCallOwnerKey = ""
                        closingCallJob = activeCallJob
                        activeCallJob = null
                        currentVoiceCall = null
                        currentVideoCall = null
                    }
                }
                voiceLinkStop?.complete(Unit)
                try {
                    track?.close()
                } catch (_: Exception) {
                }
                if (endedAsActiveCall) {
                    h264Decoder.resetSession()
                    preRollBuffer.reset()
                    detectorResetRequested.set(true)
                    EarconPlayer.playEndChime()
                    _state.update {
                        it.copy(
                            callPhase = CallPhase.IDLE,
                            hangupSeconds = 0,
                            micRms = 0,
                            liveVideoActive = false,
                            videoTransport = "",
                            postHangupGuardUntilElapsedMs = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS,
                        )
                    }
                    if (_state.value.isPaired && _state.value.linkConnected) {
                        ensurePrewarmedVoiceLink(delayMs = 500L)
                        triggerAvatarSync(delayMs = 1_500L)
                    }
                }
                try {
                    if (screenWl?.isHeld == true) screenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (wl?.isHeld == true) wl.release()
                } catch (_: Exception) {
                }
            }
        }
        synchronized(callLock) {
            if (activeCallGen == callGen) {
                activeCallJob = launchedJob
            } else {
                launchedJob.cancel()
            }
        }
        return true
    }

    private fun wakeDisplayAndBringToFront() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val pulse = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:wakeword_wakeup",
            )
            pulse?.acquire(10_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    fun bargeInCall() {
        val voice = currentVoiceCall
        val video = currentVideoCall
        if (voice == null && video == null) return
        scope.launch {
            try {
                voice?.bargeIn()
                video?.bargeIn()
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall(reason: String = "user_hangup") {
        var jobToCancel: Job? = null
        var voiceToStop: RealtimeVoiceCall? = null
        var videoToStop: RealtimeVideoCall? = null
        var wasActive = false
        val guardUntil = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS

        synchronized(callLock) {
            if (activeCallGen != 0L || _state.value.callPhase != CallPhase.IDLE) {
                wasActive = true
                activeCallGen = 0L
                activeCallOwnerKey = ""
                jobToCancel = activeCallJob
                activeCallJob = null
                voiceToStop = currentVoiceCall
                currentVoiceCall = null
                videoToStop = currentVideoCall
                currentVideoCall = null
                closingCallJob = jobToCancel
            }
        }

        preRollBuffer.reset()
        detectorResetRequested.set(true)
        h264Decoder.resetSession()

        _state.update {
            it.copy(
                callPhase = CallPhase.IDLE,
                hangupSeconds = 0,
                micRms = 0,
                liveVideoActive = false,
                videoTransport = "",
                postHangupGuardUntilElapsedMs = guardUntil,
            )
        }

        if (wasActive) {
            EarconPlayer.playEndChime()
        }

        // Leave the transport and playback owner alive until end-call completes.
        voiceToStop?.requestHangup(reason)
        videoToStop?.requestHangup(reason)
        if (voiceToStop == null && videoToStop == null) jobToCancel?.cancel()

        if (wasActive && _state.value.isPaired && _state.value.linkConnected) {
            ensurePrewarmedVoiceLink(delayMs = 700L)
            triggerAvatarSync(delayMs = 1_500L)
        }
    }

    // Detection and the warning use the same pause, independent of link status.
    private inline fun updateStatus(change: (EchoMuseUiState) -> EchoMuseUiState) {
        _state.update { previous ->
            val next = change(previous)
            when {
                next.pairedOwnerKey != previous.pairedOwnerKey || next.errorSeverity == ErrorSeverity.AUTH_REQUIRED ->
                    next.copy(wakePauseId = null)
                next.wakePauseId != null -> next.copy(
                    wakeListeningActive = false, errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = END_PENDING,
                )
                previous.wakePauseId != null -> next.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "")
                else -> next
            }
        }
    }

    internal fun confirmCallEnded(pauseId: Long) {
        updateStatus { if (it.wakePauseId == pauseId) it.copy(wakePauseId = null) else it }
        detectorResetRequested.set(true)
    }

    private fun clearPendingEndCalls() {
        synchronized(pendingEndCallsLock) {
            removePendingEndCallsLocked { true }
        }
    }

    internal fun enqueuePendingEndCall(
        ownerKey: String,
        vmId: String,
        callId: String,
        bodyBytes: ByteArray,
        autoFlush: Boolean = true,
        waitForExpiry: suspend (Long) -> Unit = { delay(it) },
    ) {
        if (ownerKey.isEmpty() || vmId.isBlank()) return
        val st = store
        synchronized(pendingEndCallsLock) {
            if (st !== store || (st != null && !st.matchesPairing(ownerKey))) {
                prunePendingEndCallsLocked()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val item = PendingEndCall(ownerKey, vmId, callId, bodyBytes, now + PENDING_END_CALL_TTL_MS)
            // Add first so replacing a duplicate never briefly re-enables detection.
            pendingEndCalls.addLast(item)
            removePendingEndCallsLocked {
                it !== item && (now >= it.expiresAtElapsedMs || it.ownerKey != ownerKey ||
                    (it.vmId == vmId && it.callId == callId))
            }
            if (pendingEndCalls.size > 4) {
                val oldest = pendingEndCalls.first()
                removePendingEndCallsLocked { it === oldest }
            }
            val pauseId = nextWakePauseId.incrementAndGet()
            updateStatus { if (it.pairedOwnerKey == ownerKey) it.copy(wakePauseId = pauseId) else it }
            item.expiry = scope.launch {
                waitForExpiry((item.expiresAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                synchronized(pendingEndCallsLock) {
                    removePendingEndCallsLocked { it === item }
                }
            }
        }
        Log.w(TAG, "Waiting for end-call acknowledgement")
        if (autoFlush) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
    }

    internal suspend fun flushPendingEndCalls(
        ownerKey: String,
        onBeforeSnapshotLockForTest: (() -> Unit)? = null,
        requestTimeoutMs: Long = 5_000L,
    ) = endCallFlushMutex.withLock {
        if (ownerKey.isEmpty()) return@withLock
        val st = store
        if (st != null && !st.matchesPairing(ownerKey)) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            return@withLock
        }
        val link = activeControlLink.get() ?: return@withLock
        if (link.ownerKey != ownerKey) return@withLock
        val ctrlSession = link.session
        if (!ctrlSession.isReadyAndOpen) return@withLock
        onBeforeSnapshotLockForTest?.invoke()
        for (item in pendingEndCallsFor(ownerKey, ctrlSession.vmId)) {
            if (item.ownerKey != link.ownerKey) continue
            if (st != null && !st.matchesPairing(ownerKey)) break
            if (activeControlLink.get() !== link || !ctrlSession.isReadyAndOpen) break
            // A previous request may have taken long enough for this entry to expire or be replaced.
            val stillPending = synchronized(pendingEndCallsLock) {
                prunePendingEndCallsLocked()
                item in pendingEndCalls
            }
            if (!stillPending) continue
            var done = false
            try {
                val (status, resp) = ctrlSession.request(
                    method = "POST",
                    path = "/voice/end-call",
                    body = item.bodyBytes,
                    headers = listOf(NoiseHeader("Content-Type", "application/json")),
                    timeoutMs = requestTimeoutMs,
                )
                if (isEndCallAcknowledged(status, resp)) {
                    done = true
                    Log.i(TAG, "End-call acknowledged")
                } else if (status in 400..499) {
                    done = true
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Fallback /voice/end-call timed out for call_id=${item.callId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Fallback /voice/end-call retry failed for call_id=${item.callId}: ${e.message}")
            }
            synchronized(pendingEndCallsLock) {
                prunePendingEndCallsLocked()
                // Retry transient failures on the next registration, bounded by the TTL.
                if (done) removePendingEndCallsLocked { it === item }
            }
        }
    }

    private fun sanitizeDisplayText(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
            }
        }

    private fun ensureBackgroundLoops() {
        ensureLinkLoop()
        ensureTokenRotationLoop()
        ensureAvatarSyncLoop()
        ensureAccountCheckLoop()
        if (_state.value.hasMicPermission) {
            ensureAudioLoop()
        }
    }

    private fun ensureAvatarSyncLoop() {
        if (avatarSyncLoopJob?.isActive == true) return
        avatarSyncLoopJob = scope.launch {
            // Interrupt the standby delay on call entry, not on every mic level or phase change.
            state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().collectLatest { inCall ->
                val interval = if (inCall) CALL_AVATAR_SYNC_INTERVAL_MS else AVATAR_SYNC_INTERVAL_MS
                while (isActive) {
                    delay(interval)
                    val current = state.value
                    if (current.isPaired && current.linkConnected) triggerAvatarSync()
                }
            }
        }
    }

    @Synchronized
    private fun triggerAvatarSync(delayMs: Long = 0L) {
        val st = store ?: return
        val baseDir = storeDir ?: return
        if (appContext == null) return
        if (avatarSyncJob?.isActive == true) return
        avatarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val pairing = st.loadPairing() ?: return@launch
            val link = activeControlLink.get() ?: return@launch
            val ownerKey = pairing.pairingId
            val session = link.session
            if (link.ownerKey != ownerKey || !session.isReadyAndOpen) return@launch
            avatarSyncOwnerKey = ownerKey
            // Both the standby portrait and the call avatar have a white background.
            val synced = AvatarSync.sync(session, baseDir, ownerKey, preferLight = true) { updated ->
                if (st.matchesPairing(ownerKey)) {
                    _state.update { s ->
                        if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = updated) else s
                    }
                }
            }.withLegacyMedia(baseDir, ownerKey)
            if (st.matchesPairing(ownerKey) && _state.value.avatarAssets != synced) {
                _state.update { s ->
                    if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = synced) else s
                }
            }
        }
    }

    @Synchronized
    private fun stopLinkLoop(clearVmCache: Boolean = false) {
        nextControlSessionSeq.incrementAndGet()
        clearPrewarmedVoiceLink(clearVmCache = clearVmCache)
        val oldStop = linkStopDeferred
        linkStopDeferred = null
        oldStop?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        closeSoundPlayer()
        activeControlLink.set(null)
    }

    @Synchronized
    private fun restartLinkLoop(forOwnerKey: String = store?.loadPairing()?.pairingId ?: "", clearVmCache: Boolean = false) {
        if (previewing) {
            previewing = false
            // Made-up states must not outlive the preview.
            _state.update { it.copy(accountReach = emptyMap()) }
            requestAccountChecks()
        }
        stopLinkLoop(clearVmCache)
        _state.update { s ->
            if (s.isPaired && s.linkConnected) {
                s.copy(
                    linkConnected = false,
                    linkStatusText = "${s.museName} 再接続中...",
                )
            } else {
                s
            }
        }
        activeLinkOwnerKey = forOwnerKey
        ensureLinkLoop()
    }

    private fun cacheVmTarget(
        ownerKey: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
    ) {
        cachedVmTarget = CachedVmTarget(
            ownerKey = ownerKey,
            vmId = vmId,
            vmAuthToken = vmAuthToken,
            noiseHost = noiseHost,
            apiRoot = apiRoot,
            cachedAtElapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun clearPrewarmedVoiceLink(clearVmCache: Boolean) {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            prewarmedVoiceLink?.let { link ->
                link.stopSignal.complete(Unit)
                link.job.cancel()
            }
            prewarmedVoiceLink = null
            if (clearVmCache) {
                cachedVmTarget = null
            }
        }
    }

    private fun takePrewarmedVoiceLink(ownerKey: String): PrewarmedVoiceLink? {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            val existing = prewarmedVoiceLink ?: return null
            prewarmedVoiceLink = null
            val ageMs = SystemClock.elapsedRealtime() - existing.createdAtElapsedMs
            if (existing.target.ownerKey == ownerKey &&
                ageMs < PREWARM_MAX_AGE_MS &&
                existing.session.isReadyAndOpen
            ) {
                return existing
            }
            existing.stopSignal.complete(Unit)
            existing.job.cancel()
            return null
        }
    }

    private fun ensurePrewarmedVoiceLink(delayMs: Long = 0L) {
        val st = store ?: return
        val pairing = st.loadPairing() ?: return
        val target = cachedVmTarget ?: return
        if (isCallActive || !isNetworkOnline()) return
        if (target.ownerKey != pairing.pairingId) return

        synchronized(prewarmLock) {
            val existing = prewarmedVoiceLink
            if (existing != null &&
                existing.target.ownerKey == target.ownerKey &&
                existing.target.vmId == target.vmId &&
                existing.job.isActive &&
                (SystemClock.elapsedRealtime() - existing.createdAtElapsedMs) < PREWARM_MAX_AGE_MS
            ) {
                return
            }
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                if (isCallActive || !isNetworkOnline()) return@launch
                val curTarget = cachedVmTarget ?: return@launch
                val curPairing = st.loadPairing() ?: return@launch
                val ownerKey = curPairing.pairingId
                if (curTarget.ownerKey != ownerKey) return@launch

                val stopDef = CompletableDeferred<Unit>()
                val candidate = LinkSession(
                    noiseHost = curTarget.noiseHost,
                    vmId = curTarget.vmId,
                    vmAuthToken = curTarget.vmAuthToken,
                    device = buildDeviceDescription(curPairing.nodeId),
                    registerDevice = false,
                    appId = "hatch-web",
                    ownerGuard = { st.matchesPairing(ownerKey) },
                )
                val startedAt = SystemClock.elapsedRealtime()
                lateinit var holder: PrewarmedVoiceLink
                val runJob = scope.launch(start = CoroutineStart.LAZY) {
                    val outcome = candidate.run(stopDef)
                    var shouldRewarm = false
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                            shouldRewarm = outcome == LinkOutcome.CLOSED &&
                                _state.value.linkConnected &&
                                !isCallActive &&
                                (SystemClock.elapsedRealtime() - startedAt) >= 15_000L
                        }
                    }
                    if (shouldRewarm) {
                        ensurePrewarmedVoiceLink(delayMs = 5_000L)
                    }
                }
                holder = PrewarmedVoiceLink(
                    target = curTarget,
                    session = candidate,
                    stopSignal = stopDef,
                    job = runJob,
                    createdAtElapsedMs = startedAt,
                )
                synchronized(prewarmLock) {
                    prewarmedVoiceLink?.let { prev ->
                        prev.stopSignal.complete(Unit)
                        prev.job.cancel()
                    }
                    prewarmedVoiceLink = holder
                }
                runJob.start()
                try {
                    candidate.waitTransportReady(20_000L)
                    Log.i(TAG, "Voice Noise session prewarmed in ${SystemClock.elapsedRealtime() - startedAt}ms (vm=${curTarget.vmId})")
                } catch (e: CancellationException) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                    throw e
                } catch (_: Exception) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                }
            }
        }
    }

    @Synchronized
    internal fun handleControlRegistered(
        ownerKey: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
        session: LinkSession,
        resolvedMuseName: String?,
        sessionSeq: Long = nextControlSessionSeq.incrementAndGet(),
    ) {
        val st = store
        if (ownerKey.isEmpty() || !session.isReadyAndOpen) return
        if (sessionSeq != nextControlSessionSeq.get()) return
        if (st != null && !st.matchesPairing(ownerKey)) return
        val link = activeControlLink.updateAndGet { cur ->
            when {
                cur == null -> OwnedControlSession(ownerKey, session, sessionSeq)
                cur.ownerKey == ownerKey && cur.session === session -> cur
                cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.seq > sessionSeq -> cur
                else -> OwnedControlSession(ownerKey, session, sessionSeq)
            }
        }
        if (link == null || link.session !== session || !session.isReadyAndOpen) {
            if (link?.session === session && !session.isReadyAndOpen) {
                activeControlLink.compareAndSet(link, null)
            }
            return
        }
        if (st != null && !st.matchesPairing(ownerKey)) {
            activeControlLink.compareAndSet(link, null)
            return
        }
        cacheVmTarget(ownerKey, vmId, vmAuthToken, noiseHost, apiRoot)
        val baseDir = storeDir
        val diskAvatar = if (st != null && baseDir != null) {
            val (liveOwner, loaded) = AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
            if (liveOwner == ownerKey) loaded.withLegacyMedia(baseDir, ownerKey) else return
        } else {
            AvatarAssets()
        }
        val name = resolvedMuseName?.takeIf { it.isNotBlank() }
            ?: if (loadedAccounts != null) accounts.selected.label() else "Muse"
        if (loadedAccounts != null && !resolvedMuseName.isNullOrBlank()) {
            accounts.selected.rememberName(resolvedMuseName)
        }
        updateStatus { prev ->
            if (activeControlLink.get() !== link || !session.isReadyAndOpen || (st != null && !st.matchesPairing(ownerKey))) {
                prev
            } else {
                val sameOwner = prev.pairedOwnerKey == ownerKey
                prev.copy(
                    isPaired = true,
                    pairedOwnerKey = ownerKey,
                    chats = if (sameOwner) prev.chats else ChatTargets.load(baseDir, ownerKey),
                    museName = name,
                    linkConnected = true,
                    linkStatusText = "$name 接続済み",
                    suspendedVmId = null,
                    avatarAssets = if (!sameOwner) {
                        diskAvatar
                    } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                        prev.avatarAssets
                    } else {
                        diskAvatar
                    },
                    pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                    transcriptText = if (sameOwner) prev.transcriptText else "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        val chats = _state.value.chats
        if (chats != null && chats.vmId == session.vmId && chats.pending.isNotEmpty()) {
            scope.launch { recoverChats(ownerKey, session) }
        }
        val hasPendingEndCalls = synchronized(pendingEndCallsLock) {
            pendingEndCalls.any { it.ownerKey == ownerKey }
        }
        if (hasPendingEndCalls) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
        if (!isCallActive) ensurePrewarmedVoiceLink()
        triggerAvatarSync()
    }

    @Synchronized
    private fun ensureLinkLoop() {
        if (appContext == null) return
        if (linkLoopJob?.isActive == true) return
        linkLoopJob = scope.launch {
            var backoffMs = 2000L
            val authGate = AuthRejectionGate()
            while (isActive) {
                val st = store
                val pairing = st?.loadPairing()
                if (st == null || pairing == null) {
                    activeLinkOwnerKey = ""
                    _state.update { it.copy(linkConnected = false, linkStatusText = "未ペアリング") }
                    delay(3000L)
                    continue
                }
                val ownerKey = pairing.pairingId
                activeLinkOwnerKey = ownerKey
                if (!isNetworkOnline()) {
                    if (st.matchesPairing(ownerKey)) {
                        updateStatus {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "Wi-Fi未接続",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Wi-Fiが切断されています",
                            )
                        }
                    }
                    delay(4000L)
                    continue
                }

                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                if (!isActive || !st.matchesPairing(ownerKey)) continue
                if (authGate.onFetchStatus(ownerKey, status)) {
                    val rotResult = rotateDeviceTokenWithStatus(pairing)
                    val waitMs = authGate.delayAfterRefreshMs(ownerKey, rotResult.first, rotResult.second)
                    if (isActive && waitMs > 0L && st.matchesPairing(ownerKey)) {
                        updateStatus {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "認証更新待機中",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = if (rotResult.first) {
                                    "サーバーでトークンが拒否されました。しばらくして再試行します。"
                                } else {
                                    "トークン更新に一時失敗しました。再試行します。"
                                },
                            )
                        }
                        delay(waitMs)
                    }
                    continue
                }
                val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                if (chosen == null || vmId.isEmpty()) {
                    if (st.matchesPairing(ownerKey)) {
                        _state.update { it.copy(linkConnected = false, linkStatusText = "VM取得待機中") }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                    continue
                }

                updateStatus { it.observeVm(ownerKey, vmId, chosen.suspended) }
                val stopDef = CompletableDeferred<Unit>()
                linkStopDeferred = stopDef
                val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                val sessionStartMs = SystemClock.elapsedRealtime()
                val sessionSeq = synchronized(this@EchoMuseRuntime) {
                    if (!isActive || st !== store) return@launch
                    nextControlSessionSeq.incrementAndGet()
                }
                lateinit var session: LinkSession
                session = LinkSession(
                    noiseHost = noiseHost,
                    vmId = vmId,
                    vmAuthToken = chosen.vmAuthToken,
                    device = buildDeviceDescription(pairing.nodeId),
                    registerDevice = true,
                    commandSlots = commandSlots,
                    onCommandEvent = CallDiagnostics::record,
                    ownerGuard = { sessionSeq == nextControlSessionSeq.get() && st.matchesPairing(ownerKey) },
                    onRegistered = { resolvedMuseName ->
                        CallDiagnostics.record("control", "registered")
                        handleControlRegistered(
                            ownerKey = ownerKey,
                            vmId = vmId,
                            vmAuthToken = chosen.vmAuthToken,
                            noiseHost = noiseHost,
                            apiRoot = apiRoot,
                            session = session,
                            resolvedMuseName = resolvedMuseName,
                            sessionSeq = sessionSeq,
                        )
                    },
                    commands = { buildDeviceCommands(this, ownerKey, runtimeSoundPlayer) },
                    crashReports = st.crashReports,
                )

                val outcome = runControlSession(ownerKey, session, stopDef)
                if (!isActive) break
                if (!st.matchesPairing(ownerKey)) continue

                when (outcome) {
                    LinkOutcome.UNPAIRED -> handleRemoteUnpair(st, ownerKey)
                    LinkOutcome.UNREACHABLE -> {
                        st.wake(pairing, vmId)
                        delay(5000L)
                    }
                    LinkOutcome.STOPPED -> delay(500L)
                    else -> {
                        val livedMs = SystemClock.elapsedRealtime() - sessionStartMs
                        backoffMs = if (livedMs >= 30_000L) 1500L else (backoffMs * 2).coerceAtMost(60_000L)
                        delay(backoffMs)
                    }
                }
            }
        }
    }

    private fun ensureTokenRotationLoop() {
        if (tokenRotateJob?.isActive == true) return
        tokenRotateJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                val pairing = store?.loadPairing() ?: continue
                val ageSec = (System.currentTimeMillis() / 1000L) - pairing.accessTokenSavedAt
                if (ageSec >= 3 * 3600L && isNetworkOnline()) {
                    rotateDeviceTokenWithStatus(pairing)
                }
            }
        }
    }

    internal suspend fun runControlSession(
        ownerKey: String,
        session: LinkSession,
        stopDef: CompletableDeferred<Unit>,
    ): LinkOutcome {
        val st = store
        val outcome = try {
            session.run(stopDef)
        } finally {
            if (activeControlLink.get()?.session === session) closeSoundPlayer()
            activeControlLink.updateAndGet { cur ->
                if (cur != null && (cur.session === session || !cur.session.isReadyAndOpen)) null else cur
            }
        }
        if (!currentCoroutineContext().isActive) return outcome
        if (st != null && !st.matchesPairing(ownerKey)) return outcome
        // Whatever cut this link may have cut off the other accounts too.
        if (_state.value.linkConnected) requestAccountChecks()
        _state.update { s ->
            if (hasLiveControlSession(ownerKey)) s
            else s.copy(
                linkConnected = false,
                linkStatusText = if (s.isPaired) "${s.museName} 再接続中..." else "未ペアリング",
            )
        }
        return outcome
    }

    @Synchronized
    internal fun handleRemoteUnpair(st: GadgetStateStore, owner: String) {
        if (store !== st || !st.unpairIfOwner(owner)) return
        loadedAccounts?.clearIfRemoved(st, owner)
        handleAuthUnpaired("remote_unpair", "Muse側からペアリングが解除されました")
    }

    @Synchronized
    internal fun handleAuthUnpaired(hangupReason: String, message: String) {
        val st = store
        val stillPaired = st?.loadPairing() != null
        if (!stillPaired) {
            state.value.webChat?.let { endWebChat(it) }
            stopBlePairing()
            closeSoundPlayer()
            linkStopDeferred?.complete(Unit)
            activeControlLink.set(null)
            val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
            if (st != null) {
                synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
                if (baseDir != null) {
                    AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
                }
            } else {
                clearPendingEndCalls()
                if (baseDir != null) AvatarSync.clearCache(baseDir)
            }
            clearPrewarmedVoiceLink(clearVmCache = true)
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
            hangupCall(hangupReason)
        }
        refreshStateFromDisk()
        updateStatus { s ->
            if (s.isPaired || st?.loadPairing() != null) s else s.copy(
                pairedOwnerKey = "",
                chats = ChatTargets(),
                activeChatName = "",
                linkConnected = false,
                linkStatusText = "未ペアリング",
                avatarAssets = AvatarAssets(),
                museName = "Muse",
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = if (s.hasSdkToken) 2 else 1,
                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                pairingStatusText = message,
                errorMessage = message,
            )
        }
    }

    // The SDK can remove a pairing itself on a rejected refresh. This also
    // happens on guest links and late account checks after a switch is cancelled.
    internal suspend fun <T> refreshingPairing(
        st: GadgetStateStore, pairing: SavedPairing, refresh: suspend () -> T,
    ): T {
        val owners = loadedAccounts
        val owner = pairing.pairingId
        val wasPaired = st.pairingMatchesOwner(owner)
        try {
            return refresh()
        } finally {
            if (wasPaired) owners?.clearIfRemoved(st, owner)
        }
    }

    private suspend fun rotateDeviceTokenWithStatus(pairing: SavedPairing): Pair<Boolean, Int?> {
        val st = store ?: return false to null
        val result = refreshingPairing(st, pairing) { st.refresh(pairing) }
        if (store !== st) return result
        if (result.first || result.second == 401) clearPrewarmedVoiceLink(clearVmCache = true)
        if (result.second == 401 && st.loadPairing() == null) {
            handleAuthUnpaired("refresh_rejected", "デバイストークンが拒否されました。再ペアリングしてください。")
        }
        return result
    }

    internal fun levelForPercent(percent: Int, max: Int): Int = (percent * max / 100.0).roundToInt()

    internal fun buildDeviceDescription(nodeId: String, device: String? = Build.DEVICE): DeviceDescription {
        val show8 = device == "athena"
        val name = if (show8) "Echo Show 8" else "Echo Show 5"
        return DeviceDescription(
            nodeId = nodeId,
            displayName = name,
            version = MuseApi.APP_VERSION,
            modelId = if (show8) "echo-show-8-athena" else "echo-show-5-cronos",
            modelName = "Amazon $name 2nd Gen",
            guide = deviceGuide(name, if (show8) "1280x800" else "960x480"),
        )
    }

    internal fun acceptVoiceNotice(session: LinkSession, ownerKey: String, params: JSONObject): JSONObject {
        val link = activeControlLink.get()
        val chat = state.value.webChat
        if (link?.session !== session || link.ownerKey != ownerKey || !session.isReadyAndOpen ||
            store?.matchesPairing(ownerKey) != true) throw CommandFailure("unpaired", "Session changed")
        val accepted = chat != null && chat.owner == ownerKey &&
            chat.voiceReady(params.getString("reply_to_message_id"), params.getString("file"))
        return JSONObject().put("accepted", accepted)
    }

    private val chatEdit = Mutex()

    private fun chatsFor(owner: String, session: LinkSession?): ChatTargets {
        val state = _state.value
        if (state.webChat?.household == true) throw CommandFailure("busy", "同居モードの会話中です")
        if (owner.isEmpty() || state.pairedOwnerKey != owner || store?.matchesPairing(owner) != true) {
            throw CommandFailure("unpaired", "登録が変わりました")
        }
        if (session != null && (activeControlLink.get()?.session !== session || !session.isReadyAndOpen)) {
            throw CommandFailure("disconnected", "Muse に接続してからお試しください")
        }
        return state.chats ?: throw CommandFailure("invalid_chats", "会話先の設定を読み込めません")
    }

    // Called under chatEdit. Bind the directory to the checked pairing, including after network I/O.
    private fun saveChats(owner: String, session: LinkSession?, next: ChatTargets) {
        val dir = synchronized(this) {
            chatsFor(owner, session)
            storeDir ?: throw CommandFailure("unpaired", "未登録です")
        }
        try {
            next.save(dir, owner)
        } catch (_: IOException) {
            throw CommandFailure("storage_error", "端末に会話先を保存できませんでした")
        }
        _state.update { if (it.pairedOwnerKey == owner) it.copy(chats = next) else it }
    }

    // The SDK returns false only for HTTP 404. Other failures leave creation unconfirmed.
    private suspend fun LinkSession.sideChatExists(id: String): Boolean? = try {
        withTimeoutOrNull(5_000L) { openSideChat(id).exists }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    }

    // Only check existence via the SDK subscription. Never replay the first message or
    // change the selection, even if creation originally requested a switch.
    private suspend fun recoverChats(owner: String, session: LinkSession) {
        try {
            val snapshot = chatEdit.withLock { chatsFor(owner, session) }
            if (snapshot.vmId != session.vmId) return
            for ((name, id) in snapshot.pending) {
                chatsFor(owner, session)
                if (session.sideChatExists(id) != true) continue
                chatEdit.withLock {
                    val live = chatsFor(owner, session)
                    if (live.vmId == session.vmId && live.pending[name] == id) {
                        saveChats(owner, session, live.confirm(name))
                    }
                }
            }
        } catch (_: CommandFailure) {
            // The reservation is durable. Try again on the next registration.
            Log.w(TAG, "Side chat recovery deferred")
        }
    }

    internal suspend fun changeChat(
        owner: String,
        name: String,
        action: ChatAction,
        session: LinkSession? = activeControlLink.get()?.session,
    ): ChatTargets = withContext(Dispatchers.IO) {
        if (!chatEdit.tryLock()) throw CommandFailure("busy", "会話先を変更中です")
        try {
            val current = chatsFor(owner, session)
            val next = if (action == ChatAction.SELECT) {
                current.select(name)
            } else {
                if (session == null) throw CommandFailure("disconnected", "Muse に接続してからお試しください")
                current.create(
                    name, action == ChatAction.CREATE_AND_SELECT, session.vmId,
                    persist = { saveChats(owner, session, it) },
                    exists = { session.sideChatExists(it) },
                ) { message, id ->
                    currentCoroutineContext().ensureActive()
                    chatsFor(owner, session)
                    try {
                        session.sendChat(message, sessionId = id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        throw CommandFailure("create_unconfirmed", "作成を確認できません。一覧にない場合は同じ名前でやり直せます")
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (next != current) saveChats(owner, session, next)
            next
        } finally {
            chatEdit.unlock()
        }
    }

    private fun chatCommands(session: LinkSession, owner: String): List<Command> {
        val name = Parameter(JsonType.STRING, "Exact local chat name, up to 32 characters.")
        fun status(chats: ChatTargets): JSONObject {
            val state = _state.value
            return JSONObject().put("next", chats.selected)
                .put("active", if (state.callPhase == CallPhase.IDLE) JSONObject.NULL else state.activeChatName)
        }
        return listOf(
            Command(
                "chat.current",
                "Get the active and next voice and video call destinations on Echo Muse, including side chats.",
            ) {
                status(chatsFor(owner, session))
            },
            Command(
                "chat.list",
                "List main and side chats available for voice and video calls on this Echo Muse. Check before creating or switching.",
            ) {
                val chats = chatsFor(owner, session)
                status(chats).put("names", JSONArray(listOf(ChatTargets.MAIN) + chats.threads.keys))
            },
            Command(
                "chat.switch",
                "Select a listed side chat or メイン for future voice and video calls on Echo Muse. The current call stays in place.",
                required = mapOf("name" to name),
            ) {
                status(changeChat(owner, it.getString("name"), ChatAction.SELECT, session))
            },
            Command(
                "chat.create",
                "Create a side chat for voice and video calls on Echo Muse. " +
                    "Set select=true to use it from the next call. " +
                    "Ask permission before sending “${ChatTargets.FIRST_MESSAGE}” to a new chat. Never retry automatically.",
                required = mapOf(
                    "name" to name,
                    "select" to Parameter(JsonType.BOOLEAN, "Use for future calls if true."),
                    "confirmed" to Parameter(JsonType.BOOLEAN, "User confirmed sending the initial message."),
                ),
            ) {
                if (!it.getBoolean("confirmed")) throw CommandFailure("confirmation_required", "作成の確認が必要です")
                val action = if (it.getBoolean("select")) ChatAction.CREATE_AND_SELECT else ChatAction.CREATE
                status(changeChat(owner, it.getString("name"), action, session))
            },
        )
    }

    internal fun buildDeviceCommands(
        session: LinkSession,
        ownerKey: String,
        player: SoundPlayer,
    ): List<Command> {
        suspend fun invokeGuarded(cmdName: String, params: JSONObject): JSONObject {
            if (activeControlLink.get()?.session !== session || store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            if (state.value.webChat?.household == true) {
                throw CommandFailure("busy", "Device commands are unavailable during a household conversation")
            }
            if (cmdName.startsWith("alarm.")) {
                synchronized(this@EchoMuseRuntime) {
                    if (activeControlLink.get()?.session !== session || !session.isReadyAndOpen) {
                        throw CommandFailure("unpaired", "Session changed")
                    }
                    val context = appContext ?: throw CommandFailure("unavailable", "Device unavailable")
                    return AlarmCommands.execute(DeviceAlarms.get(context), cmdName, params)
                }
            }
            return dispatchDeviceCommand(cmdName, params, ownerKey)
        }
        val percentParam = mapOf(
            "percent" to Parameter(JsonType.INTEGER, "Absolute percentage from 0 to 100 inclusive."),
        )
        return listOf(
            session.soundPlayCommand(player),
            Command(
                name = "echomuse.voice_ready",
                description = "Signal a completed first irodori MP3 or WAV for the active Web chat turn.",
                required = mapOf(
                    "reply_to_message_id" to Parameter(JsonType.STRING, "Originating user message ID."),
                    "file" to Parameter(JsonType.STRING, "MP3 or WAV basename directly under irodori."),
                ),
            ) { params -> acceptVoiceNotice(session, ownerKey, params) },
            Command(
                name = "echomuse.health",
                description = "Report muse-gadget-android sdk_version, uptime, JVM memory usage, and Hey Muse wake-word status on Echo Show.",
            ) { params -> invokeGuarded("echomuse.health", params) },
            Command(
                name = "display.card",
                description = "Show or clear a short text note on the Echo Show ambient standby display.",
                required = mapOf(
                    "text" to Parameter(JsonType.STRING, "Note text to pin on screen, or empty string to clear."),
                ),
            ) { params -> invokeGuarded("display.card", params) },
            Command(
                name = "audio.set_volume",
                description = "Set media volume to the nearest supported step. Zero mutes playback.",
                required = percentParam,
            ) { params -> invokeGuarded("audio.set_volume", params) },
            Command(
                name = "display.set_brightness",
                description = "Set manual system brightness. Zero means minimum, not screen off. Night dim still overrides brightness outside calls.",
                required = percentParam,
            ) { params -> invokeGuarded("display.set_brightness", params) },
        ) + chatCommands(session, ownerKey) + AlarmCommands.commands(::invokeGuarded) + MediaControls.descriptions.map { (name, description) ->
            Command(name = name, description = description) { params -> invokeGuarded(name, params) }
        }
    }

    internal suspend fun dispatchDeviceCommand(name: String, params: JSONObject, ownerKey: String): JSONObject {
        if (commandPermissions.isPending(name, ownerKey, SystemClock.elapsedRealtime())) {
            throw CommandPermissions.pendingError()
        }
        return try {
            executeDeviceCommand(name, params, ownerKey)
        } catch (e: CommandFailure) {
            if (e.code != CommandPermissions.REQUIRED) throw e
            val requested = withContext(Dispatchers.Main.immediate) {
                if (store?.matchesPairing(ownerKey) != true) {
                    CommandFailure("unpaired", "unpaired")
                } else {
                    commandPermissions.request(name, params, ownerKey, SystemClock.elapsedRealtime())
                }
            }
            throw requested
        }
    }

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject {
        return when (name) {
            in MediaControls.descriptions -> {
                if (ownerKey == null || store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                if (!MediaControls.hasAccess(ctx)) throw CommandPermissions.missingAccess()
                MediaControls.execute(ctx, name)
            }
            "audio.set_volume", "display.set_brightness" -> {
                val value = (params.opt("percent") as? Number)?.toDouble()
                if (value == null || value !in 0.0..100.0 || value % 1.0 != 0.0) {
                    throw CommandFailure("invalid_params", "percent must be an integer from 0 to 100")
                }
                if (ownerKey == null || store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                val payload = JSONObject()
                if (name == "audio.set_volume") {
                    val audio = ctx.getSystemService(AudioManager::class.java)
                        ?: throw CommandFailure("unavailable", "audio unavailable")
                    if (audio.isVolumeFixed) throw CommandFailure("unsupported", "volume is fixed")
                    val stream = AudioManager.STREAM_MUSIC
                    val max = audio.getStreamMaxVolume(stream)
                    audio.setStreamVolume(stream, levelForPercent(value.toInt(), max), 0)
                    val actual = audio.getStreamVolume(stream)
                    if (actual == 0) closeSoundPlayer()
                    payload.put("percent", (actual * 100.0 / max).roundToInt())
                        .put("level", actual).put("max_level", max)
                } else {
                    if (!Settings.System.canWrite(ctx)) {
                        throw CommandPermissions.missingAccess()
                    }
                    val resolver = ctx.contentResolver
                    val level = levelForPercent(value.toInt(), 255).coerceAtLeast(1)
                    if (!Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, level) ||
                        !Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    ) throw CommandFailure("failed", "could not set manual brightness")
                    payload.put("percent", value.toInt()).put("level", level)
                        .put("night_dim_enabled", _state.value.nightDimEnabled)
                }
                payload
            }
            "echomuse.health" -> {
                val rt = Runtime.getRuntime()
                val s = _state.value
                JSONObject()
                    .put("sdk_version", BuildConfig.MUSE_GADGET_SDK_VERSION)
                    .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000L)
                    .put("jvm_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .put("wake_word_enabled", s.wakeWordEnabled)
                    .put("wake_listening_active", s.wakeListeningActive)
                    .put("hardware_mic_muted", s.hardwareMicMuted)
            }
            "display.card" -> {
                val st = store
                if (ownerKey != null && st != null && !st.matchesPairing(ownerKey)) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val text = sanitizeDisplayText(params.optString("text", "")).trim().take(200)
                onBeforeStateUpdateForTest?.invoke()
                var accepted = true
                _state.update { prev ->
                    val ownerValid = ownerKey == null ||
                        ((st == null || st.matchesPairing(ownerKey)) &&
                            (prev.pairedOwnerKey == ownerKey || (st == null && prev.pairedOwnerKey.isEmpty())))
                    if (!ownerValid) {
                        accepted = false
                        prev
                    } else {
                        prev.copy(pinnedNotice = text)
                    }
                }
                if (!accepted) {
                    throw CommandFailure("unpaired", "unpaired")
                } else {
                    JSONObject().put("pinned", text)
                }
            }
            else -> throw CommandFailure("unsupported", "unknown command: $name")
        }
    }

    internal fun setMicStatus(status: MicStatus) {
        if (status.muted || status.input == MicInput.NONE) inputLevel = 0
        val previous = _state.getAndUpdate {
            it.copy(
                micStatus = status,
                hardwareMicMuted = status.muted,
                wakeListeningActive = it.wakeListeningActive && !status.muted && status.input != MicInput.NONE,
            )
        }
        if (status.muted && !previous.hardwareMicMuted) {
            detectorResetRequested.set(true)
            previous.webChat?.let {
                if (it.duo != null || it.household) {
                    it.participate(false)
                } else if (!it.preview) {
                    // StateFlow may conflate a quick mute/unmute before the UI
                    // sees it. Invalidate the turn and close the session here.
                    it.discardRecording()
                    endWebChat(it)
                    showAccountMessage(if (it.testOnly) "ミュートしたため録音テストを終了しました"
                        else "ミュートしたためWebチャットを終了しました")
                }
            }
            // Keep an established call alive, but drop audio queued before the mute.
            synchronized(preRollBuffer) {
                while (preRollBuffer.pollTriggeredFrame() != null) Unit
            }
        }
        micNotice.update(previous.automaticMic && !previous.checkingHeadset, status)?.let { micMessages.tryEmit(it) }
    }

    @Synchronized
    internal fun stopMicrophone() {
        audioLoopJob?.cancel()
        audioLoopJob = null
    }

    @Synchronized
    private fun ensureAudioLoop() {
        if (boot.waitingForScreen || audioLoopJob?.isActive == true) return
        val context = appContext ?: return
        val alarms = DeviceAlarms.get(context)
        audioLoopJob = scope.launch {
            // A replacement cannot acquire a recorder until the old one releases its SCO request.
            audioOwner.withLock {
                try {
                    while (isActive && state.value.hasMicPermission) {
                        try {
                            AndroidMicrophone(context, alarms.audioRoute, ::setMicStatus).use { mic ->
                                captureAudio(alarms, mic)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Audio capture loop restarting after error: ${e.message}")
                            setMicStatus(MicStatus(muted = state.value.hardwareMicMuted))
                            delay(1500L)
                        }
                    }
                } finally {
                    setMicStatus(MicStatus(muted = state.value.hardwareMicMuted))
                }
            }
        }
    }

    private suspend fun captureAudio(alarms: DeviceAlarms, mic: AndroidMicrophone) {
        val frame = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES)
        while (currentCoroutineContext().isActive && state.value.hasMicPermission) {
            val sensitivity = state.value.wakeSensitivity
            val detector = WakeWordDetector(sensitivity)
            try {
                var generation = mic.generation
                while (state.value.wakeSensitivity == sensitivity && state.value.hasMicPermission) {
                    currentCoroutineContext().ensureActive()
                    val before = state.value
                    val checking = before.checkingHeadset && !before.effectiveStage.isConversation
                    if (!mic.read(before.automaticMic || checking, frame, checking)) continue
                    val current = state.value
                    if (!current.hasMicPermission || current.hardwareMicMuted) continue
                    if (detectorResetRequested.compareAndSet(true, false) || generation != mic.generation) {
                        detector.reset()
                        generation = mic.generation
                    }
                    val now = SystemClock.elapsedRealtime()
                    inputLevel = AndroidMic24kCapture.shortRms(frame, frame.size)
                    if (checking || current.checkingHeadset) continue
                    val callActive = isCallActive
                    if (callActive) {
                        try {
                            preRollBuffer.pushFrame(AndroidMic24kCapture.shortsToLittleEndianBytes(frame, frame.size), now)
                        } catch (_: WakeWordBacklogException) {
                            hangupCall("input_overflow")
                            updateStatus { it.copy(errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "通話の接続を待つ間に録音の上限を超えました") }
                            continue
                        }
                    }

                    // A switch does not end the listening turn. Feed the same note on both sides.
                    current.webChat?.takeIf { now >= it.muteUntilMs }?.offer(frame)
                    val shouldDetect = !callActive && current.webChat == null && closingCallJob?.isCompleted != false &&
                        current.wakePauseId == null && now >= current.postHangupGuardUntilElapsedMs &&
                        current.wakeWordEnabled && current.suspendedVmId == null && current.isPaired &&
                        (current.effectiveStage == ScreenStage.STANDBY || alarms.alarms.value.any { it.ringingSince != null })
                    val woke = shouldDetect && detector.feed24k(frame, frame.size)
                    if (woke || current.wakeListeningActive != shouldDetect) {
                        val score = if (woke) detector.takePeakScore() else 0f
                        _state.update { it.copy(
                            wakeListeningActive = shouldDetect && it.wakePauseId == null && !it.hardwareMicMuted,
                            lastWakeScore = if (score > 0f) score else it.lastWakeScore,
                        ) }
                    }
                    if (woke && !isCallActive && !state.value.checkingHeadset) {
                        detector.reset()
                        handleWake()
                    }
                }
            } finally {
                detector.close()
            }
        }
    }

    private fun isNetworkOnline(): Boolean {
        onlineForTest?.let { return it }
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class EchoMuseService : Service() {
    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        CallDiagnostics.snapshot().forEach { writer.println(it) }
    }

    companion object {
        const val CHANNEL_ID = "echomuse_resident"
        const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            // Check before requesting a foreground start. Android also enforces this for receivers.
            if (Build.VERSION.SDK_INT >= 34 &&
                context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            val intent = Intent(context, EchoMuseService::class.java)
            context.startForegroundService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        EchoMuseRuntime.initialize(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        EchoMuseRuntime.initialize(this)
        EchoMuseRuntime.refreshPermissions()
        return START_STICKY
    }

    override fun onDestroy() {
        EchoMuseRuntime.stopMicrophone()
        EchoMuseRuntime.closeSoundPlayer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Echo Muse 常駐サービス",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Hey Muse ウェイクワード待受と Muse 接続を維持します"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Echo Muse")
            .setContentText("Muse スマートディスプレイ待受中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

class AdminCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SET_TOKEN = "dev.hndr.echomuse.ACTION_SET_TOKEN"
        const val ACTION_START_PAIRING = "dev.hndr.echomuse.ACTION_START_PAIRING"
        const val ACTION_STOP_PAIRING = "dev.hndr.echomuse.ACTION_STOP_PAIRING"
        const val ACTION_START_CALL = "dev.hndr.echomuse.ACTION_START_CALL"
        const val ACTION_HANGUP = "dev.hndr.echomuse.ACTION_HANGUP"
        const val ACTION_TOGGLE_WAKEWORD = "dev.hndr.echomuse.ACTION_TOGGLE_WAKEWORD"

        internal fun startCall(intent: Intent, start: (String?) -> Boolean): Boolean {
            if (!intent.hasExtra("thread_id")) return start(null)
            val threadId = intent.getStringExtra("thread_id")?.takeIf { it.isNotBlank() } ?: return false
            return start(threadId)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        if (act == "dev.hndr.echomuse.ACTION_AUDIO_MAINTENANCE") {
            val accepted = EchoMuseRuntime.audioMaintenance(
                intent.getStringExtra("operation").orEmpty(), intent.getStringExtra("reservation").orEmpty())
            resultData = if (accepted) "reserved" else "busy"
            return
        }
        if (act == "dev.hndr.echomuse.ACTION_DEPLOY_STATUS") {
            resultData = EchoMuseRuntime.state.value.deployStatus()
            return
        }
        EchoMuseRuntime.initialize(context)
        when (act) {
            ACTION_SET_TOKEN -> {
                val tok = intent.getStringExtra("token") ?: ""
                val res = EchoMuseRuntime.setSdkToken(tok)
                resultCode = if (res.isSuccess) 0 else 1
                resultData = if (res.isSuccess) {
                    "OK: ${EchoMuseRuntime.state.value.sdkTokenFingerprint}"
                } else {
                    "ERROR: ${res.exceptionOrNull()?.message}"
                }
            }
            ACTION_START_PAIRING -> {
                if (!EchoMuseRuntime.state.value.hasSdkToken) {
                    EchoMuseRuntime.openSetupStep(1)
                    resultCode = 1
                    resultData = "SDKトークンを先に登録してください"
                    return
                }
                EchoMuseRuntime.openSetupStep(2)
                EchoMuseRuntime.startBlePairing(force = intent.getBooleanExtra("force", false))
                val state = EchoMuseRuntime.state.value
                resultCode = if (state.pairingWindowOpen) 0 else 1
                resultData = if (state.pairingWindowOpen) "OK: BLE advertising as ${state.bleName}" else state.pairingStatusText
            }
            ACTION_STOP_PAIRING -> {
                EchoMuseRuntime.stopBlePairing()
                resultCode = 0
                resultData = "OK: stopped"
            }
            ACTION_START_CALL -> {
                val started = startCall(intent) { EchoMuseRuntime.startVoiceCall(threadId = it) }
                resultCode = if (started) 0 else 1
                resultData = if (started) "OK: starting call" else "ERROR: invalid thread_id or call unavailable"
            }
            ACTION_HANGUP -> {
                EchoMuseRuntime.hangupCall()
                resultCode = 0
                resultData = "OK: hangup"
            }
            ACTION_TOGGLE_WAKEWORD -> {
                val next = !EchoMuseRuntime.state.value.wakeWordEnabled
                EchoMuseRuntime.setWakeWordEnabled(next)
                resultCode = 0
                resultData = "OK: wakeWordEnabled=$next"
            }
            "dev.hndr.echomuse.ACTION_PREVIEW_UI" -> {
                val mode = intent.getStringExtra("mode") ?: "reset"
                val shown = EchoMuseRuntime.applyUiPreview(mode)
                resultCode = if (shown) 0 else 1
                resultData = if (shown) "OK: preview=$mode" else "ERROR: preview=$mode"
            }
        }
    }
}

// The system may silently suppress a background activity launch. Restore the
// schedule and connection independently, but defer capture until the first resume.
internal class BootStartup {
    private var screenShown = false
    @Volatile var waitingForScreen = false
        private set

    fun screenResumed() {
        screenShown = true
        waitingForScreen = false
    }

    fun restore(sdk: Int, refreshAlarms: () -> Unit, startService: () -> Unit, openScreen: () -> Unit) {
        waitingForScreen = !screenShown
        refreshAlarms()
        // Android 14+ checks microphone access at service creation.
        if (sdk < 34) {
            try {
                startService()
            } catch (e: RuntimeException) {
                Log.w("EchoMuse", "Could not start Echo Muse at boot", e)
            }
        }
        try {
            openScreen()
        } catch (e: RuntimeException) {
            Log.w("EchoMuse", "Could not open Echo Muse at boot", e)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        EchoMuseRuntime.boot.restore(
            Build.VERSION.SDK_INT,
            refreshAlarms = { DeviceAlarms.get(context).refresh() },
            startService = { EchoMuseService.start(context) },
            openScreen = {
                context.startActivity(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            },
        )
    }
}
