package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.ChatReceipt
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Only routing metadata leaves memory. Participant order is local to the current screen. */
internal class DuoThreads(
    val owners: List<String>,
    val ids: List<String> = List(2) { UUID.randomUUID().toString() },
    val vms: MutableList<String> = mutableListOf("", ""),
    val established: MutableList<Boolean> = mutableListOf(false, false),
    var speaker: Int = 0,
    var last: ChatReceipt? = null,
    var pending: String? = null,
    var voice: Boolean = false,
    var presented: Boolean = false,
) {
    init {
        require(owners.size == 2 && owners.all { it.isNotBlank() } && owners[0] != owners[1])
        require(ids.size == 2 && ids[0] != ids[1] && ids.all { UUID.fromString(it).toString() == it })
    }

    fun bind(vmIds: List<String>) {
        if (vmIds[0] == vmIds[1]) throw DuoProblem("別の Muse アカウントを選んでください。")
        if (vms.indices.any { vms[it].isNotEmpty() && vms[it] != vmIds[it] })
            throw DuoProblem("接続先が変わりました。新しく始めてください。")
        vmIds.forEachIndexed { index, vm -> vms[index] = vm }
    }

    // Persist a correlation ID before posting. A missing receipt never authorizes a retry.
    fun sending(directory: File, id: String = UUID.randomUUID().toString(), withVoice: Boolean = false,
                validate: () -> Unit = {}) {
        check(pending == null)
        val previous = last
        val wasVoice = voice
        val wasPresented = presented
        pending = id
        last = null
        voice = withVoice
        presented = false
        try {
            save(directory, validate)
        } catch (e: Exception) {
            pending = null
            last = previous
            voice = wasVoice
            presented = wasPresented
            throw e
        }
    }

    fun accepted(directory: File, receipt: ChatReceipt) {
        require(receipt.isThread && receipt.sessionId == ids[speaker])
        established[speaker] = true
        last = receipt
        pending = null
        presented = false
        speaker = 1 - speaker
        save(directory)
    }

    fun markPresented(directory: File) {
        if (presented || last == null) return
        presented = true
        save(directory)
    }

    private fun save(directory: File, validate: () -> Unit = {}) {
        // Leave the previous conversation intact until the second participant is about to post.
        if (!established.all { it } && !(pending != null && established[1 - speaker])) return validate()
        val members = JSONObject()
        owners.forEachIndexed { i, owner ->
            members.put(owner, JSONObject().put("vm", vms[i]).put("thread", ids[i]).put("established", established[i]))
        }
        val json = JSONObject().put("members", members).put("next", owners[speaker])
            .put("pending", pending).put("voice", voice).put("presented", presented)
            .put("message", last?.messageId).put("alias", last?.replyToMessageId)
        val temp = File.createTempFile("duo-", ".tmp", directory)
        try {
            temp.writeText(json.toString())
            validate()
            Files.move(temp.toPath(), file(directory, owners).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    companion object {
        private fun file(directory: File, owners: List<String>): File {
            val key = owners.sorted().joinToString("\u0000").toByteArray()
            return File(directory, "duo-${UUID.nameUUIDFromBytes(key)}.json")
        }

        fun previous(directory: File, owners: List<String>): DuoThreads? = runCatching {
            val json = JSONObject(file(directory, owners).readText())
            val members = json.getJSONObject("members")
            val ids = owners.map { members.getJSONObject(it).getString("thread") }
            val vms = owners.map { members.getJSONObject(it).getString("vm") }
            require(vms.all { it.isNotBlank() } && vms.distinct().size == 2)
            val next = owners.indexOf(json.getString("next"))
            require(next >= 0)
            val receipt = (json.opt("message") as? String)?.let {
                ChatReceipt(it, ids[1 - next], json.opt("alias") as? String, true)
            }
            val pending = json.opt("pending") as? String
            if (pending != null) require(receipt == null && UUID.fromString(pending).toString() == pending)
            val established = owners.map { members.getJSONObject(it).optBoolean("established", true) }
            require(established[1 - next] && (established[next] || pending != null))
            DuoThreads(owners, ids, vms.toMutableList(), established.toMutableList(), next, receipt,
                pending, json.optBoolean("voice"), json.optBoolean("presented"))
        }.getOrNull()
    }
}
