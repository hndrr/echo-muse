package dev.hndr.echomuse.household

import dev.hndr.echomuse.service.DuoParticipant
import dev.hndr.echomuse.service.DuoProblem
import dev.hndr.echomuse.service.DuoReply
import dev.hndr.echomuse.service.duoUser
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.LinkSession
import org.json.JSONObject
import java.util.UUID

// Only the key for the preceding shared line goes into the peer profile. On the
// speaker it authorizes a history lookup, never another POST for the same turn.
internal fun householdResumeKey(saved: Map<String, *>, side: Int): String =
    saved["resume"] as? String ?: PendingHouseholdTurn.load(saved, side)?.key.orEmpty()

internal data class PendingHouseholdTurn(
    val key: String,
    val request: String,
    val thread: String,
    val vm: String,
    val voice: Boolean,
    val receipt: ChatReceipt? = null,
    val hash: String? = null,
) {
    fun encode(): String = JSONObject().put("key", key).put("request", request)
        .put("thread", thread).put("vm", vm).put("voice", voice)
        .put("message", receipt?.messageId).put("alias", receipt?.replyToMessageId)
        .put("hash", hash).toString()

    suspend fun recover(
        link: LinkSession, participant: DuoParticipant, side: Int, current: () -> Boolean,
    ): DuoReply {
        check(current() && vm == link.vmId && resumeSpeaker(key) == side)
        val row = if (receipt == null || voice)
            link.duoUser(thread, request.takeIf { receipt == null }, receipt) else null
        val ack = receipt ?: row?.receipt ?: throw DuoProblem("前回の送信を確認できません。時間をおいて再開してください。")
        val answer = participant.confirmed(side, ack, hash, current = current)
            ?: throw DuoProblem("返信を確認できません。時間をおいて再開してください。")
        return answer.copy(transcript = row?.transcript?.takeIf { voice })
    }

    companion object {
        const val PREF = "pendingTurn"

        fun load(saved: Map<String, *>, side: Int): PendingHouseholdTurn? = runCatching {
            if (saved["resume"] != null || saved["pin"] == null || saved["alias"] == null) return null
            val json = JSONObject(saved[PREF] as? String ?: return null)
            val key = json.getString("key")
            val request = json.getString("request")
            val thread = json.getString("thread")
            val vm = json.getString("vm")
            require(resumeSpeaker(key) == side && UUID.fromString(request).toString() == request)
            require(thread == saved["thread"] && vm == saved["vm"] && UUID.fromString(thread).toString() == thread)
            val ack = (json.opt("message") as? String)?.let {
                require(it.isNotBlank())
                ChatReceipt(it, thread, json.opt("alias") as? String, true)
            }
            PendingHouseholdTurn(key, request, thread, vm, json.getBoolean("voice"), ack,
                (json.opt("hash") as? String)?.takeIf { ack != null })
        }.getOrNull()
    }
}
