package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.Color
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import dev.hndr.echomuse.service.recordUtterance
import dev.hndr.echomuse.audio.MuseVoiceNote
import dev.hndr.echomuse.audio.playVmVoice
import dev.hndr.echomuse.audio.vmVoiceChunks
import dev.hndr.echomuse.service.DuoProblem
import dev.hndr.echomuse.service.DuoReply
import dev.hndr.echomuse.service.RecordingDiscarded
import dev.hndr.echomuse.service.SkipEarlyTurn
import dev.hndr.echomuse.service.EchoMuseRuntime
import dev.hndr.echomuse.service.EchoMuseUiState
import dev.hndr.echomuse.service.WebChatSession
import jp.nuits.muse.protocol.LinkSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

internal data class DuoRecording(val wav: ByteArray, val epoch: Long)

internal fun WebChatSession.interruptDuoPlayback(
    phase: String, paused: Boolean, preparingNext: Boolean, interrupt: () -> Unit,
) {
    if (phase == "speaking" && !paused && participating && !preparingNext) interrupt()
}

// A discarded upload and a played reply both lead to the same opt-in listening window.
internal suspend fun WebChatSession.nextDuoRecording(
    paused: StateFlow<Boolean>, canJoin: () -> Boolean, listen: suspend () -> ByteArray?,
): DuoRecording? {
    paused.first { !it }
    if (!participating || !canJoin()) return null
    val epoch = recordingEpoch
    return listen()?.let { DuoRecording(it, epoch) }
}

/** A single confirmed reply may be prepared while its predecessor is audible.
 * The playback job remains independently interruptible. A failed request is
 * reported after playback, and never retried by falling through to a new turn. */
internal suspend fun WebChatSession.finishDuoPlayback(
    playback: Job, started: CompletableDeferred<Boolean>, paused: StateFlow<Boolean>,
    links: List<LinkSession>, current: () -> Boolean,
    onPreparing: (Boolean) -> Unit, onWaiting: () -> Unit,
): Boolean = supervisorScope {
    val talk = checkNotNull(duo)
    val epoch = recordingEpoch
    fun allowed() = !paused.value && !participating && recordingEpoch == epoch
    // No signal for a subtitle-only reply, an interrupted download or a decoder failure.
    playback.invokeOnCompletion { started.complete(false) }
    if (!started.await() || !playback.isActive || !allowed()) {
        playback.join()
        return@supervisorScope false
    }
    onPreparing(true)
    // Keep UI callbacks on the caller's dispatcher and within this playback's lifetime.
    val following = async {
        try {
            withContext(Dispatchers.IO) {
                talk.turn(links, null, mayStartEarly = ::allowed, current = current)
            }
            true // The next iteration consumes talk.unpresented, including after a pause.
        } catch (_: SkipEarlyTurn) {
            onPreparing(false)
            false // Revoked before the POST. No request to recover.
        }
    }
    playback.join()
    if (!following.isCompleted) onWaiting()
    following.await()
}

/** All controls run on Main. Only playback and the optional microphone window are interruptible.
 * Pausing an in-flight post waits for its receipt instead of creating a second send on resume. */
@android.annotation.SuppressLint("ViewConstructor")
internal class DuoChatPanel(context: Context, val session: WebChatSession) : FrameLayout(context) {
    private val duo = checkNotNull(session.duo)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + duo.lifetime)
    private val messages = JSONArray()
    private val paused = MutableStateFlow(false)
    private val portraits = duo.accounts.map { AccountAvatar(context, 124, animated = true) }
    private var browser: ChatBrowser? = null
    private var ready = false
    private var runner: Job? = null
    private var sound: Job? = null
    private var capture: Job? = null
    private var phase = "thinking"
    private var error = ""
    private var speaker = duo.next
    private val joined get() = session.participating
    private var recording = false
    private var canJoin = false
    private var interrupted = false
    private var preparingNext = false

    fun start() {
        setBackgroundColor(0xFF11172E.toInt())
        val page = runCatching { ChatBrowser(context, ::control, ::failed) }.getOrNull() ?: return failed()
        browser = page
        addView(page.view, MATCH_PARENT, MATCH_PARENT)
        duo.accounts.forEachIndexed { i, account ->
            val avatar = portraits[i]
            avatar.makeRound(Color.TRANSPARENT, 0)
            avatar.show(account, scope)
            place(avatar, 222 + 392 * i, 38, 124, 124)
        }
        scope.launch {
            delay(15_000)
            if (!ready) failed()
        }
    }

    private fun failed() {
        if (EchoMuseRuntime.state.value.webChat !== session) return
        EchoMuseRuntime.endWebChat(session)
        android.widget.Toast.makeText(context, "対談画面を開けませんでした。", android.widget.Toast.LENGTH_LONG).show()
    }

    fun destroy() {
        session.stop()
        browser?.let { removeView(it.view); it.destroy() }
        browser = null
    }

    fun update(st: EchoMuseUiState) {
        val allowed = st.hasMicPermission && !st.hardwareMicMuted
        if (allowed != canJoin) {
            canJoin = allowed
            if (!allowed) leave()
            render()
        }
        if (!session.preview && (!st.linkConnected || st.suspendedVmId != null) && runner?.isActive == true) {
            runner?.cancel()
            problem("Muse の接続が切れました。復帰後に再開してください。")
        }
    }

    private fun leave() {
        session.participate(false)
        recording = false
        capture?.cancel()
        if (session.preview && phase == "listening") phase = "speaking"
    }

    private fun problem(message: String) {
        leave()
        error = message
        phase = "error"
        paused.value = true
        render()
    }

    private fun control(event: JSONObject) {
        if (!scope.isActive || EchoMuseRuntime.state.value.webChat !== session) return
        when (event.optString("type")) {
            "uiReady" -> if (!ready) {
                ready = true
                if (session.preview) {
                    append(1, "週末、ちょっと遠くへ行くならどこがいい？")
                    append(0, "海が見える温泉かな。波の音を聞きながら、のんびりしたいな。")
                    phase = "speaking"
                } else startConversation()
            }
            "exit" -> return EchoMuseRuntime.endWebChat(session)
            "join" -> if (canJoin && phase != "error") session.participate(true)
            "leave" -> leave()
            "interrupt" -> session.interruptDuoPlayback(phase, paused.value, preparingNext) {
                interrupted = true
                sound?.cancel()
                if (session.preview) phase = "listening"
            }
            "pause" -> {
                paused.value = true
                sound?.cancel()
                capture?.cancel()
                session.discardRecording()
            }
            "resume" -> if (phase == "error") startConversation() else paused.value = false
        }
        render()
    }

    private fun render() {
        if (!ready || !scope.isActive) return
        portraits.forEach { it.motionPaused = paused.value }
        browser?.state(JSONObject().put("type", "state").put("phase", phase).put("error", error)
            .put("messages", messages).put("recording", recording)
            .put("duo", JSONObject().put("names", JSONArray(duo.names)).put("speaker", speaker)
                .put("preparingNext", preparingNext)
                .put("joined", joined).put("canJoin", canJoin).put("paused", paused.value)))
    }

    private fun append(who: Int, text: String): JSONObject {
        val row = JSONObject().put("speaker", who).put("text", text)
        messages.put(row)
        while (messages.length() > 12) messages.remove(0)
        return row
    }

    private fun startConversation() {
        val previous = runner
        if (previous?.isActive == true) return
        error = ""
        paused.value = false
        phase = "thinking"
        speaker = duo.next
        runner = scope.launch {
            previous?.join()
            try {
                EchoMuseRuntime.runDuo(session) { links, current ->
                    var pendingNote: DuoRecording? = null
                    if (duo.missingTranscript) {
                        android.widget.Toast.makeText(context, "前回の文字起こしを復元できず、相手には返信だけを渡します。", android.widget.Toast.LENGTH_LONG).show()
                    }
                    while (isActive) {
                        paused.first { !it }
                        val recovered = duo.unpresented
                        speaker = recovered?.speaker ?: duo.next
                        val note = pendingNote
                        phase = "thinking"
                        render()
                        val reply = recovered ?: try {
                            withContext(Dispatchers.IO) {
                                duo.turn(links, note?.wav, mayUpload = {
                                    note?.epoch == session.recordingEpoch && joined && !paused.value &&
                                        EchoMuseRuntime.state.value.let { it.hasMicPermission && !it.hardwareMicMuted }
                                }, current = current)
                            }
                        } catch (_: RecordingDiscarded) {
                            null // No POST, so leave the same speaker selected.
                        }
                        check(current())
                        if (reply != null) {
                            paused.first { !it }
                            if (duo.threads.voice) append(-1, reply.transcript ?: "音声メモ")
                            if (present(reply, links, current)) {
                                pendingNote = null
                                continue
                            }
                        }
                        pendingNote = session.nextDuoRecording(paused, { canJoin }) {
                            listen(if (interrupted) 7 else 3)
                        }
                    }
                }
            } catch (e: LinkageError) {
                ensureActive()
                problem("音声機能を利用できません。「聞くだけ」で再開できます。")
            } catch (e: Exception) {
                ensureActive()
                if (!duo.paired()) EchoMuseRuntime.endWebChat(session)
                else problem(when (e) {
                    is DuoProblem -> e.explanation
                    is MuseVoiceNote.TooLong -> "録音が長すぎたため、送りませんでした。"
                    else -> "接続または返信を確認できません。送信済みの可能性があります。"
                })
            }
        }
    }

    private suspend fun present(reply: DuoReply, links: List<LinkSession>, current: () -> Boolean) = coroutineScope {
        val link = links[reply.speaker]
        val started = CompletableDeferred<Boolean>()
        append(reply.speaker, reply.text)
        interrupted = false
        val target = launch {
            var spoken = false
            if (reply.files.isNotEmpty()) {
                phase = "speaking"
                render()
                try {
                    for (file in reply.files) {
                        ensureActive()
                        check(current())
                        val format = file.substringAfterLast('.').lowercase()
                        android.util.Log.i("EchoMuse", "Duo playbackRequest format=$format")
                        playVmVoice(link.vmVoiceChunks(file)) { started.complete(true) }
                    }
                    spoken = true
                } catch (e: Exception) {
                    ensureActive()
                    check(current())
                    android.util.Log.w("EchoMuse", "Duo playback failed: ${e.javaClass.simpleName}")
                }
            } else {
                android.util.Log.i("EchoMuse", "Duo reply without audio link")
            }
            if (!spoken) {
                phase = "reading"
                render()
                delay((reply.text.length * 140L).coerceIn(2500, 12_000))
            }
        }
        sound = target
        // Commit this caption before the next turn is allowed to replace its receipt.
        withContext(Dispatchers.IO) { duo.markPresented() }
        val prepared = try {
            session.finishDuoPlayback(target, started, paused, links, current, onPreparing = { preparing ->
                if (sound !== target) return@finishDuoPlayback
                preparingNext = preparing
                if (preparing) android.util.Log.i("EchoMuse", "Duo preparing next turn during playback")
                else render()
            }, onWaiting = {
                speaker = 1 - reply.speaker
                phase = "thinking"
                render()
            })
        } finally {
            preparingNext = false
            sound = null
        }
        // Let buffered speaker output die away before creating a new capture.
        if (!prepared) delay(300)
        prepared
    }

    private suspend fun listen(seconds: Int): ByteArray? = coroutineScope {
        val source = session.listen() ?: return@coroutineScope null
        phase = "listening"
        render()
        var wav: ByteArray? = null
        try {
            val job = launch(Dispatchers.Default) {
                wav = recordUtterance(source, seconds) {
                    recording = true
                    render()
                }
            }
            capture = job
            if (withTimeoutOrNull((seconds + 20) * 1000L) { job.join() } == null) job.cancelAndJoin()
            wav.takeIf { !job.isCancelled && joined && canJoin && !paused.value }
        } finally {
            recording = false
            capture = null
            session.pause()
        }
    }
}
