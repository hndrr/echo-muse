package jp.nuits.echomuse.service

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
) {
    val threadId: String? get() = if (selected == MAIN) null else threads.getValue(selected)

    fun select(name: String): ChatTargets {
        val key = name.trim()
        if (key != MAIN && key !in threads) {
            throw CommandFailure("unknown_chat", "この端末に登録されていない会話先です")
        }
        return copy(selected = key)
    }

    internal suspend fun create(
        name: String,
        switch: Boolean,
        vm: String,
        send: suspend (String, String) -> Unit,
    ): ChatTargets {
        val key = name.trim()
        if (!validName(key)) throw CommandFailure("invalid_name", "メイン以外の名前を1〜32文字で入力してください")
        if (key in threads) throw CommandFailure("duplicate_chat", "同じ名前の会話先がすでにあります")
        if (threads.isNotEmpty() && vm != vmId) throw CommandFailure("vm_changed", "接続先の Muse が変わりました")
        val id = UUID.randomUUID().toString()
        // Never forward dictated labels or previous conversations as a prompt.
        send(FIRST_MESSAGE, id)
        return ChatTargets(if (switch) key else selected, threads + (key to id), vm)
    }

    internal fun save(dir: File, owner: String) {
        val data = JSONObject().put("owner", owner).put("selected", selected)
            .put("vm", vmId).put("threads", JSONObject(threads))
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
        const val MAIN = "メイン"
        const val FIRST_MESSAGE = "このチャットを Echo Muse での会話に使います。"
        private const val FILE = "call-chats.json"

        private fun validName(name: String) = name.isNotBlank() && name.length <= 32 &&
            name != MAIN && name != "メインチャット" && !name.equals("main", ignoreCase = true) &&
            name.none { it.isISOControl() }

        /** A damaged selection must never silently route a call to main. */
        internal fun load(dir: File?, owner: String): ChatTargets? {
            if (owner.isEmpty()) return ChatTargets()
            if (dir == null) return null
            val file = File(dir, FILE)
            if (!file.exists()) return ChatTargets()
            return try {
                val data = JSONObject(file.readText())
                val savedOwner = data.get("owner") as String
                require(savedOwner.isNotBlank())
                if (savedOwner != owner) return ChatTargets()
                val saved = data.getJSONObject("threads")
                val threads = saved.keys().asSequence().associateWith { name ->
                    require(validName(name))
                    (saved.get(name) as String).also { require(UUID.fromString(it).toString() == it) }
                }
                val vm = data.get("vm") as String
                require(threads.isEmpty() || vm.isNotBlank())
                ChatTargets(threads = threads, vmId = vm).select(data.get("selected") as String)
            } catch (_: Exception) {
                null
            }
        }
    }
}
