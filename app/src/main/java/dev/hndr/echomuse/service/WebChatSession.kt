package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.AndroidMic24kCapture
import dev.hndr.echomuse.audio.WebChatPause
import dev.hndr.echomuse.audio.isVmVoiceFilename
import jp.nuits.muse.protocol.ChatReceipt
import kotlinx.coroutines.channels.Channel
import java.time.LocalTime

private val speechContent = Regex("""[\p{L}\p{N}]""")
private val repeatMarks = Regex("[ーｰ々ゝゞヽヾ]")

internal fun hasSpeech(text: String) = speechContent.containsMatchIn(text.replace(repeatMarks, ""))

internal val EchoMuseUiState.canTestRecognition: Boolean
    get() = effectiveStage == ScreenStage.STANDBY &&
        !wakeTuning && !addingAccount && suspendedVmId == null && hasMicPermission && !hardwareMicMuted

internal val EchoMuseUiState.canStartWebChat: Boolean
    get() = canTestRecognition && linkConnected && pairedOwnerKey.isNotBlank()

internal enum class ChatMode { CHAT, RECOGNITION_TEST, PREVIEW }

internal data class WebChatOptions(
    val greet: Boolean = false,
    val nudgeSeconds: Int = 0,
    val topics: OpeningTopics = OpeningTopics(),
    val shortVoiceHint: Boolean = false,
    val sendPauseMs: Int = WebChatPause.DEFAULT_MS,
    val greetConfirmationPending: Boolean = false,
)

internal sealed interface ChatInput {
    class Voice(val wav: ByteArray, val shortUtterance: Boolean = false) : ChatInput
    class Relay(
        val prompt: String,
        val wav: ByteArray?,
        val beforeSend: () -> Unit,
        val completed: (ChatReceipt, RelayCompletion) -> Unit,
        val acknowledged: (ChatReceipt) -> Unit,
    ) : ChatInput
    enum class Invitation(val message: String) : ChatInput {
        START("会話の始まりに、そっちから一言話しかけて。"),
        IDLE("少し間が空いたので、何か話題を振って。"),
    }
}

/** A distinct capture per listening turn prevents buffered samples crossing a reply or account change. */
class WebChatSession internal constructor(
    internal val owner: String,
    internal val mode: ChatMode = ChatMode.CHAT,
    internal val sideSessionId: String? = null,
    internal val options: WebChatOptions = WebChatOptions(),
    internal val muteUntilMs: Long = 0,
    private val onSideCreated: (String, String) -> Unit = { _, _ -> },
    openedAt: LocalTime = LocalTime.now(),
    internal val duo: DuoChatSession? = null,
    existingSide: Boolean = false,
    internal val household: Boolean = false,
) {
    // Reconnecting is not a new conversation. One nudge per acknowledged user turn.
    @Volatile private var first = true
    @Volatile private var afterSpeech = false
    // Freeze the selection on open, including across a page reload or a time boundary.
    internal val openingMessage: String?
    internal val openingTooLong: Boolean
    init {
        val selected = if (mode == ChatMode.CHAT && options.greet) options.topics.messageAt(openedAt) else null
        openingTooLong = selected != null && !OpeningTopics.fitsMessage(selected)
        openingMessage = selected?.takeUnless { openingTooLong }
    }
    internal val canGreet get() = openingMessage != null && first
    internal val canNudge get() = mode == ChatMode.CHAT && options.nudgeSeconds > 0 && afterSpeech

    @Synchronized
    internal fun acceptInput(input: ChatInput) {
        check(!stopped && mode == ChatMode.CHAT && duo == null && !household)
        when (input) {
            is ChatInput.Relay -> error("Only a dedicated duo thread accepts relays")
            is ChatInput.Voice -> Unit
            ChatInput.Invitation.START -> check(canGreet)
            ChatInput.Invitation.IDLE -> check(canNudge)
        }
        first = false
        afterSpeech = false
    }

    @Volatile internal var sideChatEstablished = existingSide
        private set

    @Synchronized
    internal fun acceptReceipt(receipt: ChatReceipt, input: ChatInput? = null) {
        if (stopped) return
        if (sideSessionId == null) {
            check(!receipt.isThread)
        } else {
            check(receipt.isThread && receipt.sessionId == sideSessionId)
            // Only an acknowledged post can replace "previous". Opening a blank chat
            // or a mismatched receipt must not displace a real conversation.
            if (!sideChatEstablished) onSideCreated(owner, sideSessionId)
            sideChatEstablished = true
        }
        afterSpeech = input is ChatInput.Voice
    }

    // Only the current, unrecovered error should follow this session back to the player.
    @Volatile internal var failure: String? = null
    internal val preview get() = mode == ChatMode.PREVIEW
    internal val testOnly get() = mode == ChatMode.RECOGNITION_TEST
    @Volatile private var capture: Channel<ByteArray>? = null
    @Volatile internal var participating = false
        private set

    // Once revoked, a note cannot become eligible again by rejoining or resuming.
    @Volatile internal var recordingEpoch = 0L
        private set

    @Synchronized
    internal fun discardRecording() {
        recordingEpoch++
        pause()
    }

    @Synchronized
    internal fun participate(enabled: Boolean) {
        if ((duo == null && !household) || stopped) return
        participating = enabled
        if (!enabled) discardRecording()
    }
    private var stopped = false
    private var waiting: ChatReceipt? = null
    private var notifyVoice: ((String) -> Boolean)? = null

    @Synchronized
    internal fun awaitVoice(receipt: ChatReceipt, notify: (String) -> Boolean) {
        if (stopped || mode != ChatMode.CHAT) return
        waiting = receipt
        notifyVoice = notify
    }

    // A file notice and a device command may race. Only the first can start a transfer.
    @Synchronized
    internal fun voiceReady(parent: String, file: String): Boolean {
        val receipt = waiting ?: return false
        if (parent.isBlank() || (parent != receipt.messageId && parent != receipt.replyToMessageId) ||
            !isVmVoiceFilename(file) || notifyVoice?.invoke(file) != true) return false
        clearVoice(receipt)
        return true
    }

    @Synchronized
    internal fun clearVoice(receipt: ChatReceipt) {
        if (waiting !== receipt) return
        waiting = null
        notifyVoice = null
    }

    @Synchronized
    internal fun listen(): Channel<ByteArray>? {
        if (stopped || preview || ((duo != null || household) && !participating)) return null
        pause()
        return Channel<ByteArray>(25).also { capture = it }
    }

    internal fun offer(samples: ShortArray) {
        val sink = capture ?: return
        if (sink.trySend(AndroidMic24kCapture.shortsToLittleEndianBytes(samples, samples.size)).isFailure) {
            sink.close() // A stalled renderer must not block the resident microphone loop.
        }
    }

    @Synchronized
    internal fun pause() {
        capture?.cancel()
        capture = null
    }

    @Synchronized
    internal fun stop() {
        stopped = true
        participating = false
        duo?.lifetime?.cancel()
        waiting?.let(::clearVoice)
        pause()
    }
}
