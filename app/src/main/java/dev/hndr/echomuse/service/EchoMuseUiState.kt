package dev.hndr.echomuse.service

import dev.hndr.echomuse.BuildConfig
import dev.hndr.echomuse.audio.MicStatus
import jp.nuits.muse.protocol.AvatarAssets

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

// A fresh event even if two consecutive calls fail with the same message.
class ConversationFailure internal constructor(val message: String, val webChat: Boolean = false)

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
    val wakeThreshold: Int = WakeTest.DEFAULT,
    val wakeTuning: Boolean = false,
    val wakeTest: WakeTest? = null,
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
    // Null outside video calls, zero until the first spoken reply finishes.
    internal val videoReplyEndMs: Long? = null,
    // Barge-in stops audio and invites speech even while VoiceTurns is still working.
    internal val voiceWorking: Boolean = false,
    internal val voiceTurnEndMs: Long = 0L,
    val errorSeverity: ErrorSeverity = ErrorSeverity.NONE,
    val errorMessage: String = "",
    internal val conversationFailure: ConversationFailure? = null,
    val setupOverrideStep: Int? = null, // null = automatic, 1 = Token step, 2 = BLE Pairing step
    val postHangupGuardUntilElapsedMs: Long = 0L,
) {
    internal val canCountCallSilence get() = callPhase == CallPhase.LISTENING && !voiceWorking

    internal fun callFailed(message: String) = copy(
        errorSeverity = ErrorSeverity.NETWORK_WARNING, errorMessage = message,
        conversationFailure = ConversationFailure(message),
    )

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
        voiceWorking = false,
        conversationFailure = null,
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
