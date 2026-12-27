package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.visibleReply
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

// The SDK assigns message IDs on the server. Match an interrupted POST by its unique
// caption marker, never by recency, speaker order, or the existence of a side chat.
internal fun duoMarker(id: String) = "（送信識別子 $id）"
private fun legacyMarker(id: String) = "（読み上げ不要の送信識別子 $id）"
internal data class DuoUserRow(val receipt: ChatReceipt, val transcript: String?)

private val duoPromptPrefixes = listOf("キャラトークです。", "ふたりトークです。", DUO_CONTINUATION)

// Both the live event and history may include the attachment caption or only a
// fragment of it. Never relay a prompt or correlation marker as participant speech.
internal fun duoTranscript(display: String, prompt: String? = null): String? {
    val raw = display.substringBefore("[file:").trim()
    val text = when {
        prompt != null && raw.startsWith(prompt) -> raw.removePrefix(prompt)
        duoPromptPrefixes.any { raw.startsWith(it) } ->
            raw.substringAfterLast("送信識別子 ", "").substringAfter("）", "")
        else -> raw
    }
    return visibleReply(text).takeIf {
        hasSpeech(it) && !it.contains("送信識別子") && duoPromptPrefixes.none { prefix -> it.contains(prefix) }
    }
}

internal fun findDuoUser(
    history: JSONObject, device: String, thread: String, pending: String?, receipt: ChatReceipt?,
): DuoUserRow? {
    if (device.isBlank() || (pending == null) == (receipt == null) ||
        history.opt("ok") == false || !history.isNull("error")) return null
    val rows = (history.optJSONObject("result") ?: history).optJSONArray("chat_events") ?: return null
    var found: DuoUserRow? = null
    for (i in 0 until rows.length()) {
        val event = rows.optJSONObject(i) ?: continue
        val row = event.optJSONObject("payload") ?: event
        if (row.opt("role") != "user" && event.opt("event") != "message.user") continue
        val context = row.optJSONObject("chat_context") ?: event.optJSONObject("chat_context")
        if (context?.opt("device_id") != device ||
            (row.opt("session_id") ?: event.opt("session_id")) != thread ||
            (row.opt("is_thread") ?: event.opt("is_thread")) != true) continue
        val id = (row.opt("message_id") ?: event.opt("message_id")) as? String ?: continue
        if (id.isBlank()) continue
        val display = row.opt("display_text") as? String ?: ""
        if (pending != null) {
            // A pending send can predate the update that removed the speech suppression wording.
            val message = (row.opt("message") as? String).orEmpty()
            if (listOf(duoMarker(pending), legacyMarker(pending)).none {
                    display.contains(it) || message.endsWith(it)
                }) continue
        } else if (id != receipt?.messageId && id != receipt?.replyToMessageId) continue
        if (found != null) return null
        val transcript = if (row.opt("display_text_ready") != false) duoTranscript(display) else null
        found = DuoUserRow(receipt ?: ChatReceipt(id, thread, isThread = true), transcript)
    }
    return found
}

internal suspend fun LinkSession.duoUser(thread: String, pending: String?, receipt: ChatReceipt?): DuoUserRow? =
    try {
        withTimeoutOrNull(5_000) {
            val (status, bytes) = request("GET", "/chat/history?session_id=$thread&limit=100", headers = listOf(
                NoiseHeader("x-request-id", UUID.randomUUID().toString()), NoiseHeader("x-app-id", "musegadget"),
                NoiseHeader("Cache-Control", "no-cache"),
            ))
            if (status != 200) null
            else findDuoUser(JSONObject(bytes.decodeToString()), device.nodeId, thread, pending, receipt)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
