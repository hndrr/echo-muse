package dev.hndr.echomuse.service

import kotlinx.coroutines.CancellationException
import android.util.Log
import jp.nuits.muse.protocol.openSideChat
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import dev.hndr.echomuse.R
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.sendChat
import java.io.IOException
import java.io.File

internal class ChatController(
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val matchesOwner: (String) -> Boolean,
    private val activeSession: () -> LinkSession?,
    private val ownerLock: Any,
    private val storeDir: () -> File?,
    private val mainChatNames: () -> Set<String>,
    private val s: (Int, String) -> String,
) {
    private val chatEdit = Mutex()

    fun chatsFor(owner: String, session: LinkSession?): ChatTargets {
        val state = _state.value
        if (state.webChat?.household == true) throw CommandFailure("busy", "同居モードの会話中です")
        if (owner.isEmpty() || state.pairedOwnerKey != owner || !matchesOwner(owner)) {
            throw CommandFailure("unpaired", s(R.string.chat_error_unpaired, "Pairing has changed."))
        }
        if (session != null && (activeSession() !== session || !session.isReadyAndOpen)) {
            throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
        }
        return state.chats ?: throw CommandFailure("invalid_chats", s(R.string.chat_error_invalid_chats, "Could not load chat destination settings."))
    }

    private inline fun localizedChatErrors(block: () -> ChatTargets): ChatTargets = try {
        block()
    } catch (e: CommandFailure) {
        throw when (e.code) {
            "create_unconfirmed" -> CommandFailure(e.code, s(R.string.chat_error_create_unconfirmed,
                "Could not confirm creation. Check Muse. If the chat is missing, reconnect and try again with the same name."))
            "unknown_chat" -> CommandFailure(e.code, s(R.string.chat_error_unknown, "That chat destination is not registered on this device."))
            "invalid_name" -> CommandFailure(e.code, s(R.string.chat_error_invalid_name, "Enter a name other than Main (1–32 characters)."))
            "duplicate_chat" -> CommandFailure(e.code, s(R.string.chat_error_duplicate, "A chat destination with that name already exists."))
            "vm_changed" -> CommandFailure(e.code, s(R.string.chat_error_vm_changed, "The connected Muse has changed."))
            else -> e
        }
    }

    // Called under chatEdit. Bind the directory to the checked pairing, including after network I/O.
    private fun saveChats(owner: String, session: LinkSession?, next: ChatTargets) {
        val dir = synchronized(ownerLock) {
            chatsFor(owner, session)
            storeDir() ?: throw CommandFailure("unpaired", s(R.string.chat_error_unpaired, "Pairing has changed."))
        }
        try {
            next.save(dir, owner)
        } catch (_: IOException) {
            throw CommandFailure("storage_error", s(R.string.chat_error_storage, "Could not save the chat destination on this device."))
        }
        _state.update { if (it.pairedOwnerKey == owner) it.copy(chats = next) else it }
    }

    // The SDK returns false only for HTTP 404. Other failures leave creation unconfirmed.
    private suspend fun LinkSession.sideChatExists(id: String): Boolean? = try {
        withTimeoutOrNull(5_000L) { openSideChat(id).exists }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    }

    // Only check existence via the SDK subscription. Never replay the first message or
    // change the selection, even if creation originally requested a switch.
    suspend fun recoverChats(owner: String, session: LinkSession) {
        try {
            val snapshot = chatEdit.withLock { chatsFor(owner, session) }
            if (snapshot.vmId != session.vmId) return
            for ((name, id) in snapshot.pending) {
                chatsFor(owner, session)
                if (session.sideChatExists(id) != true) continue
                chatEdit.withLock {
                    val live = chatsFor(owner, session)
                    if (live.vmId == session.vmId && live.pending[name] == id) {
                        saveChats(owner, session, live.confirm(name))
                    }
                }
            }
        } catch (_: CommandFailure) {
            // The reservation is durable. Try again on the next registration.
            Log.w("EchoMuse", "Side chat recovery deferred")
        }
    }

    internal suspend fun changeChat(
        owner: String,
        name: String,
        action: ChatAction,
        session: LinkSession?,
    ): ChatTargets = withContext(Dispatchers.IO) {
        if (!chatEdit.tryLock()) throw CommandFailure("busy", s(R.string.chat_error_busy, "A chat destination change is already in progress."))
        try {
            val current = chatsFor(owner, session)
            val next = if (action == ChatAction.SELECT) {
                localizedChatErrors { current.select(name, mainChatNames()) }
            } else {
                if (session == null) throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
                localizedChatErrors {
                    current.create(
                        name = name,
                        switch = action == ChatAction.CREATE_AND_SELECT,
                        vm = session.vmId,
                        persist = { saveChats(owner, session, it) },
                        exists = { session.sideChatExists(it) },
                        firstMessage = s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE),
                        reservedNames = mainChatNames(),
                    ) { message, id ->
                        currentCoroutineContext().ensureActive()
                        chatsFor(owner, session)
                        try {
                            session.sendChat(message, sessionId = id)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            throw CommandFailure("create_unconfirmed", "Could not confirm creation")
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            chatsFor(owner, session)
            if (next != current) saveChats(owner, session, next)
            next
        } finally {
            chatEdit.unlock()
        }
    }
}
