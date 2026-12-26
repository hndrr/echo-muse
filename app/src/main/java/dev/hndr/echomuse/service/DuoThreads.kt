package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.ChatReceipt
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Only routing and confirmation metadata leave memory. Participant order is local to the screen. */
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
    var earlier: DuoThreads? = null
        private set
    var completedHash: String? = null
        private set
    // Older versions only recorded a flag after both sources matched.
    var textConfirmed = false
        private set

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
        earlier = null
        completedHash = null
        textConfirmed = false
        presented = false
        speaker = 1 - speaker
        save(directory)
    }

    // Record the live evidence before waiting for history, without storing the caption.
    fun confirmText(directory: File, receipt: ChatReceipt, hash: String) {
        check(last == receipt)
        completedHash = hash
        save(directory)
    }

    fun markPresented(directory: File) {
        if (presented || last == null) return
        presented = true
        save(directory)
    }

    private fun save(directory: File, validate: (() -> Unit)? = null) {
        if (!established.all { it } && !(pending != null && established[1 - speaker])) {
            validate?.invoke()
            return
        }
        validate?.invoke() // Do not stage a known revoked recording.
        val members = JSONObject()
        owners.forEachIndexed { i, owner ->
            members.put(owner, JSONObject().put("vm", vms[i]).put("thread", ids[i]).put("established", established[i]))
        }
        val json = JSONObject().put("members", members).put("next", owners[speaker])
            .put("pending", pending).put("voice", voice).put("presented", presented)
            .put("message", last?.messageId).put("alias", last?.replyToMessageId)
            .put("textConfirmed", last != null && textConfirmed)
            .put("completedHash", completedHash.takeIf { last != null })
        val target = file(directory, owners)
        val old = if (target.exists()) target.readText() else null
        val saved = old?.let { runCatching { JSONObject(it) }.getOrNull() }
        val prior = saved?.optJSONObject("earlier")
        val contents = when {
            // Keep the last established pair even if its latest receipt was lost.
            !established[speaker] -> json.put("earlier", prior ?: saved)
            // Replaying, reconciling or continuing that pair only updates its own slot.
            prior != null && runCatching { decode(prior, owners).ids }.getOrNull() == ids ->
                saved.put("earlier", json)
            else -> json
        }
        replace(target, contents.toString())
        try {
            validate?.invoke() // Recheck after all disk I/O, immediately before handing off the note.
        } catch (e: Exception) {
            if (old == null) Files.delete(target.toPath()) else replace(target, old)
            throw e
        }
    }

    private fun replace(target: File, contents: String) {
        val temp = File.createTempFile("duo-", ".tmp", target.parentFile)
        try {
            temp.writeText(contents)
            Files.move(temp.toPath(), target.toPath(),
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
            val current = decode(json, owners)
            if (current.pending != null && !current.established[current.speaker]) {
                current.earlier = json.optJSONObject("earlier")?.let { saved ->
                    runCatching { decode(saved, owners) }.getOrNull()?.takeIf { prior ->
                        prior.established.all { it } && (prior.last != null || prior.pending != null) &&
                            prior.ids.none { it in current.ids }
                    }
                }
            }
            current
        }.getOrNull()

        private fun decode(json: JSONObject, owners: List<String>): DuoThreads {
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
            return DuoThreads(owners, ids, vms.toMutableList(), established.toMutableList(), next, receipt,
                pending, json.optBoolean("voice"), json.optBoolean("presented")).also {
                it.completedHash = (json.opt("completedHash") as? String)?.takeIf { receipt != null }
                it.textConfirmed = receipt != null && it.completedHash == null && json.optBoolean("textConfirmed")
            }
        }
    }
}
