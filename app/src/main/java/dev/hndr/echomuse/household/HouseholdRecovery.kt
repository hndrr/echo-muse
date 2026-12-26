package dev.hndr.echomuse.household

import android.content.SharedPreferences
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

// A single line can be in flight. Before sending it, the host journals the
// *local* checkpoint separately from the last shared key and any pending POST.
// The guest commits its checkpoint before ACK. If the ACK or host is lost,
// only the exact key advertised by the paired guest can complete that write.
internal data class HouseholdCheckpoint(
    val key: String, val thread: String, val vm: String, val participated: Boolean,
) {
    private fun publish(prefs: SharedPreferences) = prefs.edit()
        .remove(OFFER).remove(PendingHouseholdTurn.PREF)
        .putString("resume", key).putString("thread", thread).putString("vm", vm)
        .putBoolean("participated", participated)

    // Both writes run on the IO dispatcher, with the pairing locked against unlink.
    fun write(prefs: SharedPreferences, prepare: Boolean) {
        val saved = prefs.all
        val alias = checkNotNull(saved["alias"] as? String)
        val pin = checkNotNull(saved["pin"] as? String)
        val edit = if (prepare) {
            val offer = JSONObject().put("key", key).put("thread", thread).put("vm", vm)
                .put("private", participated).put("from", householdResumeKey(saved, 0))
                .put("fromThread", saved["thread"]).put("fromVm", saved["vm"])
                .put("alias", alias).put("pin", pin)
            prefs.edit().putString(OFFER, offer.toString())
        } else publish(prefs)
        if (!edit.commit()) {
            // A failed commit still changed the in-memory map. Restore only
            // checkpoint fields under the same lock before profiles can read it.
            val restore = prefs.edit()
            for (field in listOf(OFFER, PendingHouseholdTurn.PREF, "resume", "thread", "vm", "participated")) {
                when (val old = saved[field]) {
                    is String -> restore.putString(field, old)
                    is Boolean -> restore.putBoolean(field, old)
                    else -> restore.remove(field)
                }
            }
            restore.apply()
            error("Could not persist household checkpoint")
        }
    }

    companion object {
        const val OFFER = "offeredLine"

        fun reconcile(prefs: SharedPreferences, peerKey: String, vm: String?): Boolean = synchronized(prefs) {
            val saved = prefs.all
            val encoded = saved[OFFER] as? String ?: return false
            val line = runCatching {
                val offer = JSONObject(encoded)
                val key = offer.getString("key")
                val thread = offer.getString("thread")
                if (key != peerKey || resumeSpeaker(key) == null || vm == null || vm != offer.getString("vm") ||
                    saved["alias"] != offer.getString("alias") || saved["pin"] != offer.getString("pin") ||
                    saved["thread"] != offer.opt("fromThread") || saved["vm"] != offer.opt("fromVm") ||
                    householdResumeKey(saved, 0) != offer.getString("from") ||
                    UUID.fromString(thread).toString() != thread) return false
                HouseholdCheckpoint(key, thread, vm, offer.getBoolean("private"))
            }.getOrNull() ?: return false
            // An interrupted apply leaves the same offer for the next profile.
            // Any subsequent POST must still pass the synchronous stagePost barrier.
            line.publish(prefs).apply()
            true
        }
    }
}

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
