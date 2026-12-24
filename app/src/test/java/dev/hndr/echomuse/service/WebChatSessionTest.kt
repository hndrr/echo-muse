package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.ChatReceipt
import org.junit.Assert.*
import org.junit.Test

class WebChatSessionTest {
    private val connected = EchoMuseUiState(
        hasSdkToken = true, isPaired = true, pairedOwnerKey = "A", linkConnected = true, hasMicPermission = true,
    )

    @Test fun defaultVoiceNotesCannotSendAutomaticMessagesAndTestsCannotSendAnything() {
        val options = WebChatOptions(greet = true, nudgeSeconds = 30)
        val defaults = WebChatSession("A")
        assertFalse(defaults.canGreet)
        assertFalse(defaults.canNudge)
        for (chat in listOf(WebChatSession("A", ChatMode.RECOGNITION_TEST, options = options),
                WebChatSession("A", ChatMode.PREVIEW, options = options))) {
            assertFalse(chat.canGreet)
            assertFalse(chat.canNudge)
            for (input in listOf(ChatInput.Invitation.START, ChatInput.Invitation.IDLE, ChatInput.Voice(ByteArray(44))))
                assertThrows(IllegalStateException::class.java) { chat.acceptInput(input) }
        }
    }

    @Test fun onlyAcknowledgedUserSpeechCanRearmAnIdlePrompt() {
        val chat = WebChatSession("A", options = WebChatOptions(greet = true, nudgeSeconds = 15))
        val receipt = ChatReceipt("mine", "main")
        assertTrue(chat.canGreet)
        chat.acceptInput(ChatInput.Invitation.START)
        chat.acceptReceipt(receipt, ChatInput.Invitation.START)
        assertFalse(chat.canGreet)
        assertFalse(chat.canNudge)
        repeat(2) {
            val user = ChatInput.Voice(ByteArray(44))
            chat.acceptInput(user)
            assertFalse(chat.canNudge)
            chat.acceptReceipt(receipt, user)
            assertTrue(chat.canNudge)
            chat.acceptInput(ChatInput.Invitation.IDLE)
            chat.acceptReceipt(receipt, ChatInput.Invitation.IDLE)
            assertFalse(chat.canNudge)
            assertThrows(IllegalStateException::class.java) { chat.acceptInput(ChatInput.Invitation.IDLE) }
        }
    }

    @Test fun previousThreadChangesOnlyAfterTheFirstMatchingSideAcknowledgement() {
        val saved = mutableListOf<Pair<String, String>>()
        fun open() = WebChatSession("A", sideSessionId = "new", onSideCreated = { owner, id -> saved += owner to id })
        val stopped = open()
        stopped.stop()
        stopped.acceptReceipt(ChatReceipt("late", "new", isThread = true))
        assertFalse(stopped.sideChatEstablished)
        val chat = open()
        assertThrows(IllegalStateException::class.java) { chat.acceptReceipt(ChatReceipt("u", "main")) }
        assertThrows(IllegalStateException::class.java) { chat.acceptReceipt(ChatReceipt("u", "old", isThread = true)) }
        assertTrue(saved.isEmpty())
        chat.acceptReceipt(ChatReceipt("u1", "new", isThread = true))
        chat.acceptReceipt(ChatReceipt("u2", "new", isThread = true))
        assertEquals(listOf("A" to "new"), saved)
    }

    @Test fun onlyAnAvailableStandbyDeviceCanStart() {
        assertTrue(connected.canStartWebChat)
        for (state in listOf(
            connected.copy(hasMicPermission = false), connected.copy(hardwareMicMuted = true),
            connected.copy(linkConnected = false), connected.copy(pairedOwnerKey = ""),
            connected.copy(suspendedVmId = "vm"), connected.copy(setupOverrideStep = 2),
            connected.copy(addingAccount = true),
            connected.copy(callPhase = CallPhase.LISTENING), connected.copy(webChat = WebChatSession("A")),
        )) assertFalse(state.canStartWebChat)
        assertTrue(connected.copy(wakeWordEnabled = false).canStartWebChat)
    }

    @Test fun frameQueuesAreIsolatedAndStopIsFinal() {
        val chat = WebChatSession("A")
        val first = chat.listen()!!
        chat.offer(shortArrayOf(0x1234, -1))
        assertArrayEquals(byteArrayOf(0x34, 0x12, -1, -1), first.tryReceive().getOrThrow())
        chat.offer(shortArrayOf(1))
        chat.pause()
        chat.offer(shortArrayOf(2))
        val second = chat.listen()!!
        assertTrue(first.tryReceive().isClosed)
        assertTrue(second.tryReceive().isFailure)
        chat.stop()
        assertTrue(second.tryReceive().isClosed)
        assertNull(chat.listen())
    }

    @Test fun overloadClosesInputInsteadOfReplayingStaleAudio() {
        val chat = WebChatSession("A")
        val frames = chat.listen()!!
        repeat(26) { chat.offer(shortArrayOf(1)) }
        repeat(25) { assertTrue(frames.tryReceive().isSuccess) }
        assertTrue(frames.tryReceive().isClosed)
    }

    @Test fun onlyTheCurrentVmTurnCanReceiveOneCompletedBasename() {
        val receipt = ChatReceipt("mine", "main", "alias")
        for (chat in listOf(WebChatSession("A", ChatMode.PREVIEW),
            WebChatSession("A", ChatMode.RECOGNITION_TEST))) {
            chat.awaitVoice(receipt) { fail(); false }
            assertFalse(chat.voiceReady("mine", "a.wav"))
        }
        val chat = WebChatSession("A")
        val received = mutableListOf<String>()
        chat.awaitVoice(receipt, received::add)
        assertFalse(chat.voiceReady("old", "a.wav"))
        for (file in listOf("", "../a.wav", "/a.wav", "a.aac", "b/a.wav", "https://x/a.wav", "a.wav?b"))
            assertFalse(chat.voiceReady("mine", file))
        assertTrue(chat.voiceReady("alias", "a.wav"))
        assertFalse(chat.voiceReady("mine", "b.wav"))
        val next = ChatReceipt("next", "main")
        chat.awaitVoice(next, received::add)
        chat.clearVoice(receipt)
        assertFalse(chat.voiceReady("mine", "a.wav"))
        assertTrue(chat.voiceReady("next", "b.wav"))
        chat.awaitVoice(receipt, received::add)
        chat.stop()
        assertFalse(chat.voiceReady("mine", "c.wav"))
        assertEquals(listOf("a.wav", "b.wav"), received)
    }

    @Test fun previewCannotReadTheMicrophone() {
        val shown = connected.preview("webchat")!!
        assertEquals(ScreenStage.WEB_CHAT, shown.effectiveStage)
        assertNull(shown.webChat!!.listen())
        assertNull(shown.withoutPreview().webChat)
    }
}
