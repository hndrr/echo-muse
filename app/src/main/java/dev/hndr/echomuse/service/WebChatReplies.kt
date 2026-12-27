package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.VM_VOICE_BUFFER
import dev.hndr.echomuse.audio.VmVoiceNotFound
import dev.hndr.echomuse.audio.irodoriFiles
import dev.hndr.echomuse.audio.visibleReply
import dev.hndr.echomuse.audio.vmVoiceChunks
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseTurn
import jp.nuits.muse.protocol.chatHistory
import jp.nuits.muse.protocol.openSideChat
import jp.nuits.muse.protocol.sendChat
import jp.nuits.muse.protocol.sendVoice
import jp.nuits.muse.protocol.subscribeChat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

private val widget = Regex("""\[\[hatch_widget:.*?(?:]]|$)""", RegexOption.DOT_MATCHES_ALL)
internal fun String.withoutChatWidgets() = replace(widget, "")

internal const val SHORT_VOICE_HINT = "【短い音声の補足】英語に聞こえても、日本語の相づちの可能性を前後の会話から考えて。Ummm は「うん」かも。Bye や Thank you だけなら誤認識もあるので、それだけで会話を終えないで。"
private val acknowledgement = Regex("um{2,}")
private val uncertainFarewell = Regex("""bye|thank\s*you""")

// Match the complete transcript only. Don't change names, quotations within
// sentences, or a longer English turn. The SDK's stored transcript is untouched.
private fun shortTranscript(text: String): String? {
    val word = text.trim { it.isWhitespace() || it in ".,!?…。！？、" }.lowercase()
    return when {
        acknowledgement.matches(word) -> "うん"
        uncertainFarewell.matches(word) -> null
        else -> text
    }
}

// Keep attachment paths and PCM out of WebView. Audio is consumed once, in reply order.
internal data class WebChatReply(
    val text: String,
    val voices: List<Flow<ByteArray>>,
    val fromNotice: Boolean = false,
    val textOnlyNotice: Boolean = false,
    val userTranscript: String? = null,
)

/** Preload just the first full link. A draft never authorizes playback. */
internal class FirstVoice(
    private val scope: CoroutineScope,
    private val source: (String) -> Flow<ByteArray>,
) {
    private inner class Read(val file: String) {
        val chunks = Channel<ByteArray>(VM_VOICE_BUFFER)
        val readable = CompletableDeferred<Boolean>()
        private val transfer = scope.launch {
            try {
                source(file).collect {
                    chunks.send(it)
                    readable.complete(true)
                }
                chunks.close()
            } catch (e: Exception) {
                chunks.close(e)
            } finally {
                readable.complete(false)
            }
        }

        fun discard() {
            readable.complete(false)
            transfer.cancel()
            chunks.cancel()
        }
    }

    private var pending: Read? = null
    private var claimed = false

    @Synchronized
    fun prepare(name: String) {
        if (!claimed && pending == null) pending = Read(name)
    }

    // Only a completion notice can supersede an unconfirmed draft. A matching
    // in-flight read is shared, even if the final chat link races the notice.
    @Synchronized
    fun whenReadable(name: String, ready: suspend () -> Unit) {
        if (claimed) return
        val draft = pending
        if (draft?.file != name) discardUnused()
        prepare(name)
        val read = checkNotNull(pending)
        scope.launch {
            if (read.readable.await()) {
                ready()
            } else if (read === draft) {
                val retry = synchronized(this@FirstVoice) {
                    if (claimed || pending !== read) return@launch
                    read.discard()
                    Read(name).also { pending = it }
                }
                if (retry.readable.await()) ready()
            }
        }
    }

    @Synchronized
    fun confirm(name: String): Flow<ByteArray> {
        if (claimed) return source(name)
        val prefetched = pending != null
        val read = pending ?: Read(name)
        claimed = true
        pending = null
        if (read.file != name) {
            read.discard()
            return source(name)
        }
        return read.chunks.consumeAsFlow().catch { error ->
            // A 404 is safe to retry once because no samples have been emitted.
            if (prefetched && error is VmVoiceNotFound) emitAll(source(name)) else throw error
        }
    }

    @Synchronized
    fun discardUnused() {
        pending?.discard()
        pending = null
    }
}

// A matching terminal event may arrive without the assistant row. In that case
// a relay still needs a replayed body or a bound audio link to confirm the caption.
internal data class RelayCompletion(val liveText: String?)

// Only creation of a new thread can put our user row before the subscription.
// On existing chats, wait for our user row before accepting unparented replies.
internal class WebChatReplies(
    private val receipt: ChatReceipt,
    private val audio: FirstVoice? = null,
    private val fresh: Boolean = false,
    private val voiceNote: Boolean = false,
    private val shortUtterance: Boolean = false,
    private val voiceHint: String = "",
) {
    private val ids = setOfNotNull(receipt.messageId, receipt.replyToMessageId)
    private val turn = MuseTurn(receipt)
    private val seen = mutableSetOf<String>()
    private val files = mutableSetOf<String>()
    private var linked = false
    private var previewShown = false
    private var ourWindow = fresh && receipt.isThread
    private var lastRow = 0L
    private var lastLive = 0L
    private fun String.bare() = removePrefix("assistant-msg-")

    fun earlyVoice(file: String): WebChatReply? {
        if (audio == null || files.isNotEmpty()) return null
        files.add(file.substringBeforeLast('.'))
        return WebChatReply("", listOf(audio.confirm(file)), fromNotice = true)
    }

    fun earlyCaption(file: String?, text: String): WebChatReply? {
        if (audio == null || hasCaption || (files.isNotEmpty() && file?.substringBeforeLast('.') !in files)) return null
        previewShown = true
        return WebChatReply(text, emptyList(), fromNotice = true, textOnlyNotice = file == null)
    }

    fun feed(event: JSONObject): WebChatReply? {
        if (event.optString("type") != "event") return null
        val payload = event.optJSONObject("payload") ?: return null
        val session = payload.optString("session_id").ifBlank { event.optString("session_id") }
        if (receipt.sessionId != null && session.isNotEmpty() && session != receipt.sessionId) return null
        if (receipt.isThread && session != receipt.sessionId) return null
        val thread = payload.opt("is_thread") ?: event.opt("is_thread")
        if (thread != null && thread != receipt.isThread) return null
        val name = event.optString("event")
        val seq = event.opt("seq") as? Number
        if (seq != null) {
            val row = name == "message.user" || name == "message.assistant"
            if (seq.toLong() <= (if (row) lastRow else lastLive)) return null
            if (row) lastRow = seq.toLong() else lastLive = seq.toLong()
        }
        val id = payload.optString("message_id").ifBlank { event.optString("message_id") }
            .ifBlank { payload.optString("id") }
        if (name == "message.user") {
            ourWindow = id in ids
            if (ourWindow && voiceNote && payload.opt("display_text_ready") != false) {
                var text = (payload.opt("display_text") as? String)?.substringBefore("[file:")?.trim() ?: return null
                if (voiceHint.isNotEmpty()) {
                    text = text.replace(voiceHint, "").trim()
                    if (text.contains("【短い音声の補足】")) return null
                }
                if (!hasSpeech(text)) return null
                val transcript = if (shortUtterance) shortTranscript(text) ?: return null else text
                return WebChatReply("", emptyList(), userTranscript = transcript)
            }
            return null
        }
        val parent = payload.optString("reply_to_message_id").ifBlank { payload.optString("parent_message_id") }
        val known = turn.replies.any {
            it.bound && (it.messageId.bare() == id.bare() || it.messageId.bare() == parent.bare())
        }
        if (!ourWindow && parent !in ids && !known) return null
        if (ourWindow && parent.isEmpty() && !known && name in messageTypes) {
            // MuseTurn's public feed requires an explicit parent for shared chats.
            val bound = JSONObject(event.toString())
            bound.getJSONObject("payload").put("reply_to_message_id", receipt.messageId)
            turn.feed(bound)
        } else turn.feed(event)
        val status = turn.terminalStatus
        if (status != null && status != "completed") throw IOException("Chat task failed")
        return collectReplies(turn)
    }

    // The SDK binds history to our user receipt, device, session and execution ID.
    // Use the same deduplication sets for the snapshot, live events and VM notices.
    fun catchUp(ack: ChatReceipt, history: MuseTurn): WebChatReply? {
        if (!receipt.isThread || ack != receipt || history.sessionId != receipt.sessionId) return null
        if (history.finalText == null) return null
        return collectReplies(history)
    }

    private fun collectReplies(source: MuseTurn): WebChatReply? {
        // A finalized caption may be followed by the audio link in a replacement row with the same ID.
        val captions = mutableListOf<String>()
        val voices = mutableListOf<Flow<ByteArray>>()
        for (row in source.replies) {
            if (!row.bound) continue
            if (!row.done) {
                if (audio != null && files.isEmpty() && row.text.contains("sandbox:")) {
                    irodoriFiles(row.text.withoutChatWidgets()).firstOrNull()?.let(audio::prepare)
                }
                continue
            }
            val body = row.text.withoutChatWidgets()
            val caption = visibleReply(body)
            if (caption.isNotBlank() && seen.add(row.messageId.bare())) captions += caption
            if (files.size < MAX_CLIPS) {
                for (file in irodoriFiles(body)) {
                    // A relay can settle after a final link even though it defers all
                    // file access until the owning VM confirms the reply in history.
                    linked = true
                    if (audio == null) break
                    if (files.add(file.substringBeforeLast('.'))) voices.add(audio.confirm(file))
                    if (files.size >= MAX_CLIPS) break
                }
            }
        }
        if (captions.isEmpty() && voices.isEmpty()) return null
        return WebChatReply(captions.joinToString("\n"), voices)
    }

    // A history snapshot can contain progress. Never attach its text to a later status.
    val completion: RelayCompletion? get() {
        if (audio != null || linked || turn.terminalStatus != "completed" || !turn.complete()) return null
        if (turn.replies.isEmpty()) return RelayCompletion(null)
        val text = turn.finalText?.let { visibleReply(it.withoutChatWidgets()) } ?: return null
        return text.takeIf { it.isNotBlank() }?.let(::RelayCompletion)
    }
    // Unrelated traffic must not restart the grace period for an out-of-order row.
    val complete get() = if (linked) turn.complete() else
        completion?.let { it.liveText != null || turn.settled() } == true
    val canRecheckFirstReply get() = fresh && audio == null && !linked &&
        turn.replies.isEmpty() && !turn.busy && turn.terminalStatus == null
    val hasAudio get() = files.isNotEmpty()
    val hasCaption get() = previewShown || seen.isNotEmpty()
    // A notification is not a final link, and a progress message can precede
    // the real answer by many seconds. Never settle while MuseTurn is busy.
    val awaitingText get() = (!linked && turn.terminalStatus == null) ||
        turn.replies.any { it.bound && !it.done }
    // Give an out-of-order live row the ordinary quiet interval before checking history.
    val canSettle get() = if (audio == null && !linked) completion != null else turn.complete()
    val hasFinalCaption get() = seen.isNotEmpty()

    private companion object {
        const val MAX_CLIPS = 8
        val messageTypes = setOf("message.assistant", "delta.message_start", "delta.text_append", "delta.message_done")
    }
}

private sealed interface Update {
    data class Open(val receipt: ChatReceipt, val fresh: Boolean) : Update
    data class Chat(val event: JSONObject) : Update
    data class History(val receipt: ChatReceipt, val turn: MuseTurn) : Update
    data class Replay(val completion: RelayCompletion) : Update
    data class Notice(val file: String) : Update
    data class Caption(val file: String?, val text: String) : Update
    data class Readable(val file: String) : Update
}

// Use a separate event sequence and user window. An unavailable replay is not
// evidence either way. A failed task in the stream still propagates from feed().
internal suspend fun LinkSession.replayCompletion(receipt: ChatReceipt): RelayCompletion? {
    val replies = WebChatReplies(receipt)
    withTimeoutOrNull(3_000) {
        flow { subscribeChat(receipt.sessionId) { emit(it) } }
            .catch { if (it !is IOException) throw it }
            .firstOrNull { event ->
                replies.feed(event)
                replies.complete
            }
    }
    return replies.completion
}

private suspend fun LinkSession.historySnapshot(receipt: ChatReceipt) = try {
    withTimeoutOrNull(2_000) { chatHistory(receipt) }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null // Keep the live subscription if history is unavailable.
}

// A fresh thread may have finished before subscribe, or may still be working.
// Probe once without giving up the original stream or its receive deadline.
private suspend fun LinkSession.recheckFirstReply(
    receipt: ChatReceipt, current: () -> Boolean, events: Channel<Update>,
) {
    delay(3_000)
    if (!current()) return
    val completion = replayCompletion(receipt)
    if (completion != null) {
        try {
            events.send(Update.Replay(completion))
        } catch (_: ClosedSendChannelException) {
            // The live stream ended and the caller is already confirming history.
        }
        return
    }
    // A replacement audio link can also arrive only in history.
    while (current()) {
        historySnapshot(receipt)?.let { events.trySend(Update.History(receipt, it)) }
        delay(10_000)
    }
}

/** Start playback on the first completed reply while the subscription settles. */
internal suspend fun LinkSession.webChat(
    input: ChatInput,
    chat: WebChatSession,
    current: () -> Boolean,
    onReply: suspend (WebChatReply) -> Unit,
    timeoutMs: Long = 120_000L,
): Unit = coroutineScope {
    val shortUtterance = input is ChatInput.Voice && input.shortUtterance
    val voiceHint = if (shortUtterance && chat.options.shortVoiceHint) SHORT_VOICE_HINT else ""
    // A clip handed to the player belongs to the call, not the receive deadline.
    val audio = FirstVoice(this) { file ->
        vmVoiceChunks(file).onStart { check(current()) }
    }
    var delivered = false
    val finished = withTimeoutOrNull(timeoutMs) {
        val events = Channel<Update>(16)
        var receipt: ChatReceipt? = null
        var watcher: Job? = null
        var captionRead: Job? = null
        var recheck: Job? = null
        val subscription = launch {
            val side = chat.sideSessionId
            // Only a 404 on the first check permits posting before subscribing.
            // Once established, subsequent turns need no extra round trip.
            val fresh = side != null && !chat.sideChatEstablished && !openSideChat(side).exists
            suspend fun post(): ChatReceipt {
                check(current())
                val ack = when (input) {
                    is ChatInput.Relay -> {
                        checkNotNull(side)
                        input.beforeSend()
                        if (input.wav == null) sendChat(input.prompt, side, voice = false)
                        else sendVoice(input.wav, side, message = input.prompt, voice = false)
                    }
                    is ChatInput.Voice -> sendVoice(input.wav, sessionId = side, message = voiceHint, voice = false)
                    ChatInput.Invitation.START -> sendChat(checkNotNull(chat.openingMessage), sessionId = side, voice = false)
                    ChatInput.Invitation.IDLE -> sendChat(ChatInput.Invitation.IDLE.message, sessionId = side, voice = false)
                }
                // A valid relay receipt belongs to this pair even if the screen closed during the POST.
                if (input is ChatInput.Relay) {
                    check(ack.isThread && ack.sessionId == side)
                    input.acknowledged(ack)
                }
                check(current())
                chat.acceptReceipt(ack, input)
                events.send(Update.Open(ack, fresh))
                return ack
            }
            val created = if (fresh) post() else null
            subscribeChat(sessionId = side, onOpen = {
                if (created == null) post() else launch {
                    // A very fast first reply may have arrived while subscribing.
                    val history = historySnapshot(created)
                    if (history != null && current()) events.send(Update.History(created, history))
                }
            }) { events.send(Update.Chat(it)) }
        }
        subscription.invokeOnCompletion { events.close() }
        try {
            val opened = events.receive() as Update.Open
            receipt = opened.receipt
            check(current())
            // Relays play only the final files from the bound history, never a preview.
            val relay = input is ChatInput.Relay
            val replies = WebChatReplies(receipt, audio.takeUnless { relay }, opened.fresh,
                shortUtterance = shortUtterance, voiceHint = voiceHint,
                voiceNote = input is ChatInput.Voice || (input as? ChatInput.Relay)?.wav != null)
            if (!relay) {
                chat.awaitVoice(receipt) { file -> current() && events.trySend(Update.Notice(file)).isSuccess }
                watcher = launch {
                    watchVmVoice(chat, receipt, current) { file, text ->
                        events.trySend(Update.Caption(file, text)).isSuccess
                    }
                }
            }
            var replayed: RelayCompletion? = null
            while (true) {
                // Arm recovery before receive: a failed or empty onOpen snapshot may
                // be followed by no events at all. Never probe an established chat.
                if (!replies.canRecheckFirstReply) {
                    recheck?.cancel()
                    recheck = null
                } else if (recheck == null) {
                    recheck = launch { recheckFirstReply(receipt, current, events) }
                }
                val next = when {
                    !replies.awaitingText -> withTimeoutOrNull(3_000L) { events.receiveCatching() }
                    // Some servers never send a task status. Allow a longer idle
                    // fallback only after an actual assistant row, never a notice.
                    replies.hasFinalCaption -> withTimeoutOrNull(15_000L) { events.receiveCatching() }
                    else -> events.receiveCatching()
                }
                if (next == null) {
                    if (replies.canSettle) break
                    continue
                }
                check(current())
                val result = when (val update = next.getOrNull() ?: break) {
                    is Update.Open -> error("Duplicate receipt")
                    is Update.Chat -> replies.feed(update.event)
                    is Update.History -> replies.catchUp(update.receipt, update.turn)
                    is Update.Replay -> {
                        if (!replies.canRecheckFirstReply) continue
                        replayed = update.completion
                        break
                    }
                    is Update.Notice -> {
                        watcher?.cancel()
                        if (!replies.hasAudio) {
                            audio.whenReadable(update.file) {
                                events.trySend(Update.Readable(update.file))
                            }
                            if (!replies.hasCaption) captionRead = launch {
                                if (!current()) return@launch
                                val text = vmReplyCaption(update.file) ?: return@launch
                                if (current()) events.trySend(Update.Caption(update.file, text))
                            }
                        }
                        continue
                    }
                    is Update.Caption -> replies.earlyCaption(update.file, update.text)
                    is Update.Readable -> replies.earlyVoice(update.file)
                }
                if (replies.hasCaption) captionRead?.cancel()
                if (replies.hasAudio) {
                    chat.clearVoice(receipt)
                    watcher?.cancel()
                }
                result?.let { reply ->
                    onReply(reply.copy(voices = reply.voices.map { stream ->
                        stream.onStart { check(current()) }
                    }))
                    if (reply.text.isNotBlank() || reply.voices.isNotEmpty()) delivered = true
                }
                if (replies.complete) break
            }
            val completion = replayed ?: replies.completion
            if (input is ChatInput.Relay && completion != null) input.completed(receipt, completion)
            // EOF can also race a failed opening read. A fresh relay still has a
            // receipt to verify in confirmed(), and cannot forward an empty response.
            if (!replies.hasCaption && !replies.hasAudio && completion == null && !(relay && opened.fresh))
                throw IOException("Empty chat reply")
        } finally {
            receipt?.let(chat::clearVoice)
            recheck?.cancel()
            captionRead?.cancel()
            watcher?.cancel()
            audio.discardUnused()
            subscription.cancel()
        }
    }
    if (finished == null && (!delivered || input is ChatInput.Relay)) throw IOException("Chat reply timed out")
}
