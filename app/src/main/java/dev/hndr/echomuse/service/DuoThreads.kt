package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.ChatReceipt
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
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
    val startedAt: Long? = System.currentTimeMillis(),
) {
    private var persisted = false
    var earlier: DuoThreads? = null
        private set
    var completedHash: String? = null
        private set
    val choices get() = generateSequence(this) { it.earlier }.toList()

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
        completedHash = null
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

    // All instances (including a reversed pair) share the same file. Serialize
    // the full read/modify/write and any rollback with explicit removal.
    private fun save(directory: File, validate: (() -> Unit)? = null) = synchronized(Companion) {
        if (!established.all { it } && !(pending != null && established[1 - speaker])) {
            validate?.invoke()
            return
        }
        validate?.invoke() // Do not stage a known revoked recording.
        val target = file(directory, owners)
        val old = read(target, owners)
        // Always reload the other slots. A receipt, a saved live hash and a
        // successful history lookup all precede actual presentation to the user.
        val slots = old?.slots.orEmpty().toMutableList()
        val index = slots.indexOfFirst { it.ids == ids }
        if (index >= 0) slots[index] = this else {
            // A late receipt or live caption cannot undo deletion or unpairing.
            check(!persisted)
            check(slots.none { prior -> prior.ids.any { it in ids } })
            slots.add(0, this)
        }
        // Keep every unfinished talk, plus the last one the user actually saw.
        // A new send only replaces the previous turn on its own two threads.
        if (presented) slots.removeAll { it !== this && it.presented }
        writeSlots(target, slots)
        try {
            validate?.invoke() // Recheck after all disk I/O, immediately before handing off the note.
        } catch (e: Exception) {
            if (old == null) Files.delete(target.toPath()) else replace(target, old.contents)
            throw e
        }
        persisted = true
    }

    /** Remove just the entry shown in the confirmation, even if the list has moved. */
    fun delete(directory: File): Boolean = synchronized(Companion) {
        val target = file(directory, owners)
        val slots = read(target, owners)?.slots?.toMutableList() ?: return false
        val removed = slots.removeAll {
            it.ids == ids && it.pending == pending && it.last == last && it.presented == presented
        }
        if (removed) writeSlots(target, slots)
        removed
    }

    private fun writeSlots(target: File, slots: List<DuoThreads>) {
        if (slots.isEmpty()) {
            Files.delete(target.toPath())
            return
        }
        val contents = slots.first().encode()
        if (slots.size > 1) contents.put("others", JSONArray().apply {
            for (i in 1 until slots.size) put(slots[i].encode())
        })
        replace(target, contents.toString())
    }

    private fun encode(): JSONObject {
        val members = JSONObject()
        owners.forEachIndexed { i, owner ->
            members.put(owner, JSONObject().put("vm", vms[i]).put("thread", ids[i]).put("established", established[i]))
        }
        return JSONObject().put("members", members).put("next", owners[speaker])
            .put("startedAt", startedAt)
            .put("pending", pending).put("voice", voice).put("presented", presented)
            .put("message", last?.messageId).put("alias", last?.replyToMessageId)
            .put("completedHash", completedHash.takeIf { last != null })
    }

    private fun replace(target: File, contents: String) {
        val temp = File.createTempFile("duo-", ".tmp", target.parentFile)
        try {
            temp.outputStream().use { output ->
                output.write(contents.toByteArray())
                output.fd.sync()
            }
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

        private data class Saved(val contents: String, val slots: List<DuoThreads>)

        private fun ownerTag(owner: String) = UUID.nameUUIDFromBytes(owner.toByteArray()).toString()

        // Keep one opaque backup per pair. Each tag can be matched independently
        // on unpair, even when neither the file nor the other account is readable.
        private fun backup(target: File, owners: List<String>): File {
            val tags = owners.sorted().joinToString("_", transform = ::ownerTag)
            return File(target.parentFile, "duo-$tags.json.bak")
        }

        // Caller holds the companion lock. Never use a backup as a retry source.
        // If even the move fails, propagate the error before staging a new POST.
        private fun read(target: File, owners: List<String>): Saved? {
            if (!target.isFile) return null
            try {
                val text = target.readBytes().decodeToString(throwOnInvalidSequence = true)
                val input = JSONTokener(text)
                val root = input.nextValue()
                if (root is JSONObject && input.nextClean() == '\u0000') {
                    val slots = records(root, owners)
                    if (slots.isNotEmpty()) return Saved(text, slots)
                }
            } catch (e: Exception) {
                if (e !is IOException && e !is JSONException) throw e
            }
            Files.move(target.toPath(), backup(target, owners).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return null
        }

        // A live file uses the original combined pair ID for compatibility.
        // Known peers let us identify a damaged file even before its first read.
        @Synchronized
        fun removeOwner(directory: File, owner: String, peers: List<String> = emptyList()) {
            if (owner.isBlank()) return
            val known = peers.mapTo(mutableSetOf()) { file(directory, listOf(owner, it)) }
            val tag = ownerTag(owner)
            directory.listFiles().orEmpty().forEach { target ->
                val name = target.name
                if (!target.isFile || !name.startsWith("duo-")) return@forEach
                when {
                    name.endsWith(".json.bak") -> {
                        val tags = name.removePrefix("duo-").removeSuffix(".json.bak").split('_')
                        if (tags.size == 2 && tag in tags) target.delete()
                    }
                    name.endsWith(".json") -> {
                        // Only match member keys, never VM names, message IDs or partial owner IDs.
                        if (target in known || runCatching {
                            JSONObject(target.readText()).getJSONObject("members").has(owner)
                        }.getOrDefault(false)) target.delete()
                    }
                }
            }
        }

        @Synchronized
        fun previous(directory: File, owners: List<String>): DuoThreads? = runCatching {
            val slots = read(file(directory, owners), owners)?.slots ?: return null
            for (i in 1 until slots.size) slots[i - 1].earlier = slots[i]
            slots.firstOrNull()
        }.getOrNull()

        // Flat on disk even after many interrupted starts. A legacy two-slot
        // file is upgraded by the next atomic write. No thread can appear twice.
        private fun records(json: JSONObject, owners: List<String>): List<DuoThreads> = buildList {
            val seen = mutableSetOf<String>()
            fun addRecord(item: JSONObject?) {
                if (item == null) return
                val row = runCatching { decode(item, owners) }.getOrNull() ?: return
                if (row.ids.any { it in seen } || row.last == null && row.pending == null) return
                seen.addAll(row.ids)
                add(row)
            }
            addRecord(json)
            addRecord(json.optJSONObject("earlier"))
            json.optJSONArray("others")?.let { others ->
                for (i in 0 until others.length()) addRecord(others.optJSONObject(i))
            }
        }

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
                pending, json.optBoolean("voice"), receipt != null && json.optBoolean("presented"),
                startedAt = json.optLong("startedAt").takeIf { it > 0 }).also {
                it.persisted = true
                it.completedHash = (json.opt("completedHash") as? String)?.takeIf { receipt != null }
            }
        }
    }
}
