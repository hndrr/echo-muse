package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.isVmVoiceFilename
import dev.hndr.echomuse.audio.visibleReply
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URLEncoder
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

private const val HISTORY_LIMIT = 10
private const val FIRST_CHECK_MS = 500L
private const val POLL_MS = 150L
private const val FAST_WINDOW_MS = 6_000L
private val wholeSecond = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:Z|[+-][0-9]{2}:[0-9]{2})""")

// A text-only marker never claims the pending audio or ends the subscription.
internal data class VmReplyNotice(val file: String?, val text: String?)

private fun cleanCaption(raw: String): String? {
    if (raw.any { it.isISOControl() && it !in "\n\r\t" } || "[[hatch_widget:" in raw) return null
    return visibleReply(raw.removePrefix("\uFEFF")).takeIf { it.isNotBlank() }
}

// The agent sees a timestamp truncated to seconds. Resolve it from the acknowledged
// user row on the server, never from the device clock, ASR time or the newest audio file.
internal data class VmVoiceTurn(val deviceId: String, val second: Long) {
    fun match(notice: JSONObject): VmReplyNotice? {
        if (notice.opt("version") != 2 || notice.opt("device_id") != deviceId ||
            notice.has("reply_to_message_id")) return null
        val time = notice.opt("utterance_time") as? String ?: return null
        if (!wholeSecond.matches(time)) return null
        val stamp = try {
            OffsetDateTime.parse(time).toEpochSecond()
        } catch (_: DateTimeParseException) {
            return null
        }
        if (stamp != second) return null
        val file = notice.opt("file") as? String
        if (notice.has("file") && (file == null || !isVmVoiceFilename(file))) return null
        val text = (notice.opt("text") as? String)?.let(::cleanCaption)
        if (file == null && text == null) return null
        return VmReplyNotice(file, text)
    }
}

internal fun resolveVmVoiceTurn(history: JSONObject, receipt: ChatReceipt, deviceId: String): VmVoiceTurn? {
    if (deviceId.isBlank() || history.opt("ok") == false || !history.isNull("error")) return null
    if (receipt.isThread && receipt.sessionId.isNullOrBlank()) return null
    val rows = (history.optJSONObject("result") ?: history).optJSONArray("chat_events") ?: return null
    val ids = setOfNotNull(receipt.messageId, receipt.replyToMessageId)
    val seconds = mutableSetOf<Long>()
    val collisions = mutableSetOf<Long>()
    var target: Long? = null
    var oldest = Long.MAX_VALUE
    for (i in 0 until rows.length()) {
        val event = rows.optJSONObject(i) ?: return null
        val p = event.optJSONObject("payload") ?: event
        val ms = event.opt("occurred_at_ms")
        val second = (ms as? Long)?.takeIf { it > 0 }?.div(1000)
        if (second != null) oldest = minOf(oldest, second)
        if (p.opt("role") != "user" && event.opt("event") != "message.user") continue
        val context = p.optJSONObject("chat_context") ?: event.optJSONObject("chat_context")
        if (context?.opt("device_id") != deviceId) continue
        if (second == null) return null
        if (!seconds.add(second)) collisions.add(second)
        val id = p.opt("message_id") as? String ?: event.opt("message_id") as? String
        if (id !in ids) continue
        val session = p.opt("session_id") as? String ?: event.opt("session_id") as? String
        val thread = p.opt("is_thread") ?: event.opt("is_thread") ?: false
        if (target != null || thread != receipt.isThread ||
            (receipt.sessionId != null && session != receipt.sessionId)) return null
        target = second
    }
    val stamp = target ?: return null
    // A full page ending inside this second may hide another message in the same second.
    if (stamp in collisions || seconds.any { it > stamp } || (rows.length() >= HISTORY_LIMIT && oldest >= stamp)) return null
    return VmVoiceTurn(deviceId, stamp)
}

private fun noticeHeaders() = listOf(
    NoiseHeader("x-request-id", UUID.randomUUID().toString()),
    NoiseHeader("x-app-id", "musegadget"),
    NoiseHeader("Cache-Control", "no-cache"),
)

private suspend fun LinkSession.resolveTurn(receipt: ChatReceipt): VmVoiceTurn? = withTimeoutOrNull(2_000) {
    val scope = if (receipt.isThread) "session_id=${URLEncoder.encode(requireNotNull(receipt.sessionId), "UTF-8")}&" else ""
    val (status, bytes) = request("GET", "/chat/history?${scope}limit=$HISTORY_LIMIT", headers = noticeHeaders())
    if (status != 200) return@withTimeoutOrNull null
    resolveVmVoiceTurn(JSONObject(bytes.decodeToString()), receipt, device.nodeId)
}

private suspend fun LinkSession.readIrodoriText(name: String, timeout: Long): String? = withTimeoutOrNull(timeout) {
    val stream = openStreamRequest("GET", "/fs/raw/irodori/$name",
        noticeHeaders(), maxBufferBytes = 4096)
    try {
        stream.halfClose()
        if (stream.awaitStatus() != 200) return@withTimeoutOrNull null
        val bytes = okio.Buffer()
        while (true) {
            val chunk = stream.readChunk() ?: break
            if (bytes.size + chunk.size > 4096) return@withTimeoutOrNull null
            bytes.write(chunk)
        }
        bytes.readByteArray().decodeToString(throwOnInvalidSequence = true)
    } finally {
        stream.close()
    }
}

// Only the numbered text paired with an authenticated say.py voice notice.
// Never use a text path from the VM or the body of a chat message.
private val numberedVoice = Regex("""reply_voice[0-9]{1,20}\.(?i:wav|mp3)""")

internal suspend fun LinkSession.vmReplyCaption(file: String): String? {
    if (!numberedVoice.matches(file)) return null
    return try {
        val raw = readIrodoriText(file.substringBeforeLast('.') + ".txt", 1_200) ?: return null
        cleanCaption(raw)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null // The final chat caption still arrives independently.
    }
}

// Measure intervals from request start. Keep at most one read in flight, and
// ease off during a cold start without slowing down the first seconds of synthesis.
internal fun nextNoticeDelay(elapsedMs: Long, readMs: Long): Long {
    val interval = if (elapsedMs < FAST_WINDOW_MS) POLL_MS else 400L
    return (interval - readMs).coerceAtLeast(25L)
}

// One missing marker disables polling for this turn. Never enumerate files or infer a sequence.
internal suspend fun LinkSession.watchVmVoice(
    chat: WebChatSession,
    receipt: ChatReceipt,
    current: () -> Boolean,
    caption: (file: String?, text: String) -> Boolean,
) {
    try {
        delay(FIRST_CHECK_MS)
        withTimeoutOrNull(30_000) {
            var turn: VmVoiceTurn? = null
            var sentCaption = false
            var fastStart = System.nanoTime()
            while (current()) {
                val start = System.nanoTime()
                val notice = JSONObject(readIrodoriText("echo-voice-ready.json", 2_000) ?: break)
                if (!current()) break
                when (notice.opt("version")) {
                    1 -> {
                        val parent = notice.opt("reply_to_message_id") as? String
                        val file = notice.opt("file") as? String
                        if (parent != null && file != null && chat.voiceReady(parent, file)) break
                    }
                    2 -> {
                        // Only one history read per turn, concurrently with the normal reply.
                        val bound = turn ?: resolveTurn(receipt) ?: break
                        turn = bound
                        val match = bound.match(notice)
                        if (match != null && current()) {
                            if (!sentCaption && match.text != null && caption(match.file, match.text)) {
                                sentCaption = true
                                fastStart = System.nanoTime()
                            }
                            if (match.file != null && chat.voiceReady(receipt.messageId, match.file)) break
                        }
                    }
                    else -> break
                }
                val now = System.nanoTime()
                delay(nextNoticeDelay((now - fastStart) / 1_000_000, (now - start) / 1_000_000))
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A broken or unavailable optional marker must not interrupt normal chat.
    }
}
