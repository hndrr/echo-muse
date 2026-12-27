package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.widget.FrameLayout
import android.widget.ImageView
import android.view.TextureView
import dev.hndr.echomuse.R
import dev.hndr.echomuse.audio.MicResampler
import dev.hndr.echomuse.audio.MuseVoiceNote
import dev.hndr.echomuse.audio.SpeechDetector
import dev.hndr.echomuse.audio.playVmVoice
import dev.hndr.echomuse.service.EchoMuseRuntime
import dev.hndr.echomuse.service.ChatInput
import dev.hndr.echomuse.service.WebChatReply
import dev.hndr.echomuse.service.WebChatSession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import org.json.JSONArray
import org.json.JSONObject

// The SDK's ReplyLimit is internal. An oversized event can arrive after the POST
// has succeeded, so recovering the listener must never replay the input.
internal fun webChatReceiveError(error: Throwable): Int {
    val oversized = generateSequence(error) { it.cause }.take(8).any {
        it is IllegalArgumentException && it.message?.startsWith("Chat event exceeds ") == true
    }
    return if (oversized) R.string.web_chat_event_too_large else R.string.web_chat_reply_error
}

internal data class VmPresentation(
    val caption: WebChatReply?,
    val replace: Boolean,
    val playbackStarted: WebChatReply? = null,
)

/** A notice, its sound and its final chat row can arrive in any order. */
private class VmLine(private val present: (VmPresentation) -> Unit) {
    var voice: WebChatReply? = null
    var text: WebChatReply? = null
        private set
    val ready = CompletableDeferred<Unit>()
    var revealed = false
        private set

    fun accept(reply: WebChatReply) {
        val replace = text != null
        text = reply
        ready.complete(Unit)
        if (revealed) present(VmPresentation(reply, replace))
    }

    fun reveal(started: WebChatReply?) {
        val caption = text.takeUnless { revealed }
        revealed = true
        if (caption != null || started != null) present(VmPresentation(caption, false, started))
    }
}

// Deliver a receive failure after buffered replies, without cancelling the
// presenter along with the producer. Closing the screen still cancels both.
internal fun CoroutineScope.vmReplyChannel(
    receive: suspend (SendChannel<WebChatReply>) -> Unit,
): ReceiveChannel<WebChatReply> {
    val replies = Channel<WebChatReply>(4)
    launch {
        try {
            receive(replies)
            replies.close()
        } catch (e: Exception) {
            replies.close(e)
        }
    }
    return replies
}

internal suspend fun presentVmReplies(
    replies: ReceiveChannel<WebChatReply>,
    present: (VmPresentation) -> Unit,
    play: suspend (WebChatReply, onStarted: () -> Unit) -> Unit,
) = coroutineScope {
    val sounds = Channel<VmLine>(8)
    val pending = linkedMapOf<VmLine, Job>()
    fun reveal(line: VmLine, started: WebChatReply? = null) {
        pending.remove(line)?.cancel()
        line.reveal(started)
    }
    fun waitForVoice(line: VmLine) {
        if (line.revealed || line in pending) return
        pending[line] = launch {
            delay(5_000)
            // Preserve receipt order even if several deadlines fall together.
            while (line in pending) reveal(pending.keys.first())
        }
    }

    launch {
        for (line in sounds) {
            ensureActive()
            val voice = line.voice
            if (voice == null) {
                reveal(line)
                continue
            }
            // The concurrent sidecar read has a 1.2 s deadline. Never wait for
            // the final history row before playing an otherwise ready voice.
            if (voice.fromNotice) withTimeoutOrNull(1200) { line.ready.await() }
            val started = CompletableDeferred<Boolean>()
            val player = launch { play(voice) { started.complete(true) } }
            player.invokeOnCompletion { started.complete(false) }
            val playing = started.await()
            ensureActive()
            reveal(line, if (playing) voice else null)
            player.join()
        }
    }
    var line = VmLine(present)
    var finalShown = false
    try {
        for (reply in replies) {
            ensureActive()
            val hasText = reply.text.isNotBlank() && !(reply.fromNotice && finalShown)
            val hasSound = reply.voices.isNotEmpty()
            if ((hasSound && line.voice != null) || (hasText && line.text?.fromNotice == false)) {
                line.ready.complete(Unit)
                if (line.voice == null) sounds.send(line)
                line = VmLine(present)
            }
            if (hasText) {
                line.accept(reply)
                waitForVoice(line)
                if (!reply.fromNotice) finalShown = true
            }
            if (hasSound) {
                line.voice = reply
                sounds.send(line)
            }
        }
        if (line.voice == null && line.text != null) sounds.send(line)
    } catch (e: Exception) {
        ensureActive()
        pending.keys.forEach { it.reveal(null) }
        throw e
    } finally {
        line.ready.complete(Unit)
        sounds.close()
    }
}

/** The Activity owns exactly one of these during a foreground chat. All UI transitions run on Main. */
@android.annotation.SuppressLint("ViewConstructor") // Created only by MainActivity for a live session.
internal class WebChatPanel(
    context: Context,
    val session: WebChatSession,
    private val name: String,
    val video: TextureView,
    private val changed: () -> Unit,
) : FrameLayout(context) {
    private val scope = MainScope()
    private var browser: ChatBrowser? = null
    private var timeout: Job? = null
    private var monitor: Job? = null
    var recording = false
        private set
    @Volatile var lastSpeech = 0L
        private set
    private var response: Job? = null
    private var ready = session.testOnly
    private var turn = 0
    private val messages = JSONArray()
    var phase = "loading"
        private set
    val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val portrait = FrameLayout(context).apply {
        background = roundedBg(Color.WHITE, 210f)
        clipToOutline = true
        visibility = INVISIBLE
        place(image, 19, 38, 382, 382)
        place(video, 19, 38, 382, 382)
        pivotX = 0f
        pivotY = 0f
    }
    private val notice = context.label("音声チャットを準備しています…", 25, true)
    private val fallback = context.label("通常通話で話す", 21, true).apply {
        visibility = GONE
        setTextColor(ink)
        background = roundedBg(mint, 32f)
        setOnClickListener {
            EchoMuseRuntime.endWebChat(session, switchToCall = true)
        }
    }
    private val again = context.label("もう一度", 21, true).apply {
        visibility = GONE
        setTextColor(ink)
        background = roundedBg(mint, 32f)
        setOnClickListener { listen() }
    }
    private val exit = context.label("戻る", 21, true).apply {
        background = roundedBg(0xFF34465F.toInt(), 32f)
        setOnClickListener { EchoMuseRuntime.endWebChat(session) }
    }

    init {
        setBackgroundColor(0xFF101E2B.toInt())
        place(portrait, 0, 0, 420, 420)
        place(notice, 50, 116, 860, 135)
        place(fallback, 236, 286, 252, 64)
        place(again, 236, 286, 252, 64)
        place(exit, 508, 286, 210, 64)
    }

    fun start() {
        if (session.testOnly) return beginIfReady()
        timeout = scope.launch {
            delay(15000)
            fail("会話画面を開けません。WebView の更新を確認してください。")
        }
        runCatching {
            val page = ChatBrowser(context, ::control) { fail("会話画面を開けませんでした。") }
            browser = page
            addView(page.view, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }.onFailure { fail("WebView を起動できません") }
    }

    private fun fail(message: String) {
        if (phase == "failed" || !scope.isActive) return
        phase = "failed"
        session.failure = message
        stopWork()
        notice.text = message
        notice.visibility = VISIBLE
        again.visibility = GONE
        if (!session.testOnly) fallback.visibility = VISIBLE
        exit.visibility = VISIBLE
        portrait.visibility = INVISIBLE
        changed()
    }

    private fun stopWork() {
        session.stop()
        scope.cancel()
        browser?.let { removeView(it.view); it.destroy() }
        browser = null
    }

    fun destroy() = stopWork()

    private fun control(event: JSONObject) {
        if (!scope.isActive || EchoMuseRuntime.state.value.webChat !== session) return
        when (event.optString("type")) {
            "uiReady" -> {
                if (ready) return
                ready = true
                beginIfReady()
            }
            "avatar" -> {
                val size = event.optInt("size", 320).coerceIn(80, 420)
                portrait.scaleX = size / 420f
                portrait.scaleY = size / 420f
                portrait.translationX = event.optInt("x").coerceIn(0, 960 - size).toFloat()
                portrait.translationY = event.optInt("y").coerceIn(0, 480 - size).toFloat()
            }
            "exit" -> EchoMuseRuntime.endWebChat(session)
            "interrupt" -> if (phase == "speaking") {
                if (session.preview) setPhase("listening") else response?.cancel()
            }
            "resume" -> if (phase == "error") listen()
        }
    }

    private fun beginIfReady() {
        if (phase != "loading" || !ready) return
        timeout?.cancel()
        if (!session.testOnly) {
            notice.visibility = GONE
            exit.visibility = GONE
        }
        if (session.preview) {
            append("user", "今夜はどんな星が見える？")
            append("muse", "今夜は冬の大三角が見ごろだよ。南の空にひときわ明るく輝く、シリウスを探してみてね。")
            setPhase("speaking")
        } else if (session.canGreet) answer(ChatInput.Invitation.START)
        else if (session.openingTooLong) listen(context.getString(R.string.opening_message_skipped))
        else listen()
    }

    fun showAvatar(available: Boolean) {
        portrait.visibility = if (available && phase != "failed" && phase != "loading") VISIBLE else INVISIBLE
    }

    private fun setPhase(value: String) {
        phase = value
        render()
        changed()
    }

    private fun render() {
        browser?.state(JSONObject().put("type", "state").put("name", name).put("phase", phase)
            .put("recording", recording)
            .put("sideChat", session.sideSessionId != null)
            .put("messages", messages).put("error", session.failure.orEmpty()))
    }

    private fun listen(warning: String = "") {
        if (!scope.isActive || EchoMuseRuntime.state.value.webChat !== session) return
        if (!ready) return setPhase("loading")
        session.failure = warning.takeIf { it.isNotBlank() }
        turn++
        again.visibility = GONE
        if (session.testOnly) notice.setText(R.string.note_test_prompt)
        setPhase("listening")
        inputFrames()
    }

    private fun pauseInput() {
        monitor?.cancel()
        monitor = null
        recording = false
        session.pause()
    }

    // Only count frames that actually reached this listening turn toward the idle prompt.
    private fun inputFrames() {
        val epoch = session.recordingEpoch
        val source = session.listen() ?: return
        val currentTurn = turn
        val idleFrames = if (session.canNudge) session.options.nudgeSeconds * 25 else 0
        fun listening() = ready && turn == currentTurn && phase == "listening" &&
            session.recordingEpoch == epoch && EchoMuseRuntime.state.value.let {
                it.webChat === session && it.hasMicPermission && !it.hardwareMicMuted
            }
        monitor = scope.launch(Dispatchers.Default) {
            val note = MuseVoiceNote(webChat = true, pauseMs = session.options.sendPauseMs)
            val resampler = MicResampler()
            var quiet = 0
            try {
                SpeechDetector().use { detector ->
                    for (raw in source) {
                        ensureActive()
                        val frame = resampler.convert(raw)
                        val speech = detector.speech(frame)
                        if (speech) lastSpeech = SystemClock.elapsedRealtime()
                        val wasRecording = note.recording
                        val wav = note.push(frame, speech)
                        if (!wasRecording && note.recording) withContext(Dispatchers.Main.immediate) {
                            if (listening()) {
                                recording = true
                                render()
                            }
                        }
                        if (wav != null) {
                            withContext(Dispatchers.Main.immediate) {
                                if (!listening()) return@withContext
                                if (!session.testOnly) answer(ChatInput.Voice(wav, note.shortUtterance))
                                else {
                                    pauseInput()
                                    setPhase("result")
                                    notice.text = context.getString(R.string.note_test_result, (wav.size - 44) / 32)
                                    again.visibility = VISIBLE
                                }
                            }
                            return@launch
                        }
                        quiet = if (speech) 0 else quiet + 1
                        if (idleFrames > 0 && quiet >= idleFrames) {
                            quiet = 0
                            withContext(Dispatchers.Main.immediate) {
                                if (listening() && session.canNudge) answer(ChatInput.Invitation.IDLE)
                            }
                        }
                    }
                }
                throw java.io.IOException("Capture stopped")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e !is Exception && e !is LinkageError) throw e
                withContext(Dispatchers.Main.immediate) {
                    if (!listening()) return@withContext
                    pauseInput()
                    val message = if (e is MuseVoiceNote.TooLong) "長すぎるため送信しませんでした。短く区切ってください。"
                        else "音声を検出できませんでした。もう一度お試しください。"
                    if (session.testOnly) {
                        notice.text = message
                        again.visibility = VISIBLE
                    }
                    showError(message)
                }
            }
        }
    }

    private fun append(role: String, text: String): JSONObject {
        val row = JSONObject().put("role", role).put("text", text)
        messages.put(row)
        while (messages.length() > 12) messages.remove(0)
        return row
    }

    private fun answer(input: ChatInput) {
        pauseInput()
        session.failure = null
        val user = when (input) {
            is ChatInput.Relay -> error("Duo chat has its own panel")
            is ChatInput.Voice -> append("user", "音声メモ")
            is ChatInput.Invitation -> null
        }
        setPhase("thinking")
        response = scope.launch {
            var warning = ""
            try {
                coroutineScope {
                    val replies = vmReplyChannel { channel ->
                        EchoMuseRuntime.chatWithMuse(session, input) { reply ->
                            if (reply.userTranscript == null) channel.send(reply)
                            else withContext(Dispatchers.Main.immediate) {
                                user?.put("text", reply.userTranscript)
                                render()
                            }
                        }
                    }
                    val since = SystemClock.elapsedRealtime()
                    fun timing(kind: String, reply: WebChatReply) {
                        val source = when {
                            reply.textOnlyNotice -> "text"
                            reply.fromNotice -> "notice"
                            else -> "chat"
                        }
                        val destination = if (session.sideSessionId == null) "main" else "side"
                        Log.i("EchoMuse", "VM $kind source=$source elapsedMs=${SystemClock.elapsedRealtime() - since} chat=$destination")
                    }
                    presentVmReplies(replies, present = { update ->
                        if (EchoMuseRuntime.state.value.webChat !== session) throw CancellationException()
                        update.caption?.let { reply ->
                            if (update.replace) messages.getJSONObject(messages.length() - 1).put("text", reply.text)
                            else append("muse", reply.text)
                            timing("caption", reply)
                        }
                        update.playbackStarted?.let {
                            timing("playbackStarted", it)
                            setPhase("speaking")
                        } ?: render()
                    }) { reply, onStarted ->
                        for (voice in reply.voices) {
                            if (EchoMuseRuntime.state.value.webChat !== session) throw CancellationException()
                            timing("playbackRequest", reply)
                            try {
                                playVmVoice(voice, onStarted)
                            } catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                Log.w("EchoMuse", "VM voice unavailable: ${e.javaClass.simpleName}")
                                warning = "VM の音声を再生できませんでした。"
                            }
                        }
                    }
                }
                if (phase == "thinking" && warning.isEmpty()) warning = "VM から音声リンクが届きませんでした。"
            } catch (e: Exception) {
                if (isActive && EchoMuseRuntime.state.value.webChat === session) {
                    showError(context.getString(webChatReceiveError(e)))
                }
            } finally {
                // Interruption also waits for the previous sound to die out.
                if (scope.isActive && (phase == "speaking" || phase == "thinking" && warning.isNotEmpty())) scope.launch {
                    delay(300)
                    listen(warning)
                }
            }
        }
    }

    private fun showError(message: String) {
        session.failure = message
        setPhase("error")
    }
}
