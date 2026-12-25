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

    // Clear the relay BEFORE upload. An interrupted request may already have reached Muse.
    fun sending(directory: File) {
        last = null
        save(directory)
    }

    fun accepted(directory: File, receipt: ChatReceipt) {
        require(receipt.isThread && receipt.sessionId == ids[speaker])
        established[speaker] = true
        last = receipt
        speaker = 1 - speaker
        save(directory)
    }

    private fun save(directory: File) {
        if (!established.all { it }) return
        val members = JSONObject()
        owners.forEachIndexed { i, owner ->
            members.put(owner, JSONObject().put("vm", vms[i]).put("thread", ids[i]))
        }
        val json = JSONObject().put("members", members).put("next", owners[speaker])
            .put("message", last?.messageId).put("alias", last?.replyToMessageId)
        val temp = File.createTempFile("duo-", ".tmp", directory)
        try {
            temp.writeText(json.toString())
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
            DuoThreads(owners, ids, vms.toMutableList(), mutableListOf(true, true), next, receipt)
        }.getOrNull()
    }
}
