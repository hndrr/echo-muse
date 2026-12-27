package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal enum class ChatAction { SELECT, CREATE, CREATE_AND_SELECT }

/** The label is local. Only the generated ID is used as a Muse thread ID. */
data class ChatTargets(
    val selected: String = MAIN,
    val threads: Map<String, String> = emptyMap(),
    val vmId: String = "",
    // Saved before posting. Unconfirmed IDs are never selectable or used for calls.
    internal val pending: Map<String, String> = emptyMap(),
) {
    val threadId: String? get() = if (selected == MAIN) null else threads.getValue(selected)

    fun select(name: String, extraMainNames: Set<String> = emptySet()): ChatTargets {
        val key = name.trim()
        // Existing user labels take priority even if the display language changes.
        if (key !in threads && (isMain(key) || key in extraMainNames)) return copy(selected = MAIN)
        if (key !in threads) {
            throw CommandFailure("unknown_chat", "Chat destination is not registered on this device")
        }
        return copy(selected = key)
    }

    internal suspend fun create(
        name: String,
        switch: Boolean,
        vm: String,
        persist: (ChatTargets) -> Unit,
        exists: suspend (String) -> Boolean? = { null },
        firstMessage: String = FIRST_MESSAGE,
        reservedNames: Set<String> = emptySet(),
        send: suspend (String, String) -> Unit,
    ): ChatTargets {
        val key = name.trim()
        // Unconfirmed IDs belong to their original VM and must never be probed on a new one.
        val current = if (vm == vmId) this else ChatTargets(vmId = vm)
        val previous = current.pending[key]
        if (!validName(key) || (previous == null && (isMain(key) || key in reservedNames))) {
            throw CommandFailure("invalid_name", "メイン以外の名前を1〜32文字で入力してください")
        }
        if (key in threads) throw CommandFailure("duplicate_chat", "同じ名前の会話先がすでにあります")
        if (threads.isNotEmpty() && vm != vmId) {
            throw CommandFailure("vm_changed", "接続先の Muse が変わりました")
        }
        val id = previous ?: UUID.randomUUID().toString()
        val reserved = if (previous == null) {
            current.copy(pending = current.pending + (key to id)).also(persist)
        } else {
            // An explicit retry may post again only after a definitive "not found".
            when (exists(id)) {
                true -> return current.confirm(key, switch)
                false -> current
                null -> throw CommandFailure("create_unconfirmed", "会話先を確認できません。接続後に同じ名前でもう一度お試しください")
            }
        }
        // Never forward dictated labels or previous conversations as a prompt.
        send(firstMessage, id)
        return reserved.confirm(key, switch)
    }

    internal fun confirm(key: String, switch: Boolean = false) = copy(
        selected = if (switch) key else selected,
        threads = threads + (key to pending.getValue(key)),
        pending = pending - key,
    )

    internal fun save(dir: File, owner: String) {
        val data = JSONObject().put("owner", owner).put("selected", selected)
            .put("vm", vmId).put("threads", JSONObject(threads)).put("pending", JSONObject(pending))
        val temp = File.createTempFile("chats-", ".tmp", dir)
        try {
            temp.outputStream().use {
                it.write(data.toString().encodeToByteArray())
                it.fd.sync()
            }
            Files.move(temp.toPath(), File(dir, FILE).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    companion object {
        const val MAIN = "Main"
        const val FIRST_MESSAGE = "This chat will be used for Echo Muse conversations."
        private const val FILE = "call-chats.json"

        private fun isMain(name: String) = name.equals(MAIN, ignoreCase = true) ||
            name.equals("Main Chat", ignoreCase = true) || name == "メイン" || name == "メインチャット"

        // Older versions allowed side chats called "Main Chat". Only the canonical
        // key is ambiguous on disk. New chats must also pass isMain and reservedNames.
        private fun validName(name: String) = name.isNotBlank() && name.length <= 32 &&
            !name.equals(MAIN, ignoreCase = true) &&
            name.none { it.isISOControl() }

        /** A damaged selection must never silently route a call to main. */
        internal fun load(dir: File?, owner: String, extraMainNames: Set<String> = emptySet()): ChatTargets? {
            if (owner.isEmpty()) return ChatTargets()
            if (dir == null) return null
            val file = File(dir, FILE)
            if (!file.exists()) return ChatTargets()
            return try {
                val data = JSONObject(file.readText())
                val savedOwner = data.get("owner") as String
                require(savedOwner.isNotBlank())
                if (savedOwner != owner) return ChatTargets()
                fun readIds(saved: JSONObject) = saved.keys().asSequence().associateWith { name ->
                    require(validName(name))
                    (saved.get(name) as String).also { require(UUID.fromString(it).toString() == it) }
                }
                val threads = readIds(data.getJSONObject("threads"))
                val pending = if (data.has("pending")) readIds(data.getJSONObject("pending")) else emptyMap()
                require(pending.keys.none { it in threads })
                val vm = data.get("vm") as String
                require((threads.isEmpty() && pending.isEmpty()) || vm.isNotBlank())
                ChatTargets(threads = threads, vmId = vm, pending = pending).select(data.get("selected") as String, extraMainNames)
            } catch (_: Exception) {
                null
            }
        }
    }
}
