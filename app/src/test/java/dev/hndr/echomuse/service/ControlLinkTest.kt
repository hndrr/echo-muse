package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.MicInput
import dev.hndr.echomuse.youtube.Kind
import dev.hndr.echomuse.youtube.Playback
import dev.hndr.echomuse.youtube.Selection
import dev.hndr.echomuse.audio.MicStatus
import dev.hndr.echomuse.household.HouseholdCheckpoint
import dev.hndr.echomuse.household.householdPreferences
import dev.hndr.echomuse.household.HouseholdMuse
import dev.hndr.echomuse.household.HouseholdNote
import dev.hndr.echomuse.household.PendingHouseholdTurn
import dev.hndr.echomuse.household.householdResumeKey
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.SavedPairing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Connection loss, hang-up and unpairing, over a real encrypted link to a local fake Muse. */
class ControlLinkTest {
    @get:Rule val files = TemporaryFolder()
    private val muse = FakeMuse()
    private val runtime = EchoMuseRuntime
    private val state get() = runtime.state.value
    private lateinit var store: GadgetStateStore

    @Before fun pairFirstOwner() {
        store = GadgetStateStore(files.root)
        store.saveSdkToken("mgst_" + "0".repeat(42) + "A")
        savePairing("A")
        runtime.attachStoreForTest(store, initialState = EchoMuseUiState())
        runtime.refreshStateFromDisk()
        assertEquals(ScreenStage.STANDBY, state.effectiveStage)
    }

    @After fun reset() {
        runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
        muse.close()
    }

    private fun savePairing(user: String) = store.saveNewPairing(
        SavedPairing(
            accessToken = "access", refreshToken = "refresh", tokenType = "device",
            username = user, apiUrl = "", apiUrlV2 = "", noiseHost = "",
            accessTokenSavedAt = 0, sdkTokenHint = "", nodeId = "gadget-112233",
        ),
    )

    private fun pair(user: String): String {
        savePairing(user)
        runtime.handlePairingCompleted()
        return owner
    }

    private val owner get() = store.loadPairing()!!.pairingId
    private val side = "00000000-0000-4000-8000-000000000001"

    private inner class Link(val session: LinkSession, val outcome: Deferred<LinkOutcome>, val stop: CompletableDeferred<Unit>)

    private suspend fun CoroutineScope.open(owner: String = this@ControlLinkTest.owner): Link {
        val session = muse.session { store.pairingMatchesOwner(owner) }
        val stop = CompletableDeferred<Unit>()
        val outcome = async(Dispatchers.IO) { runtime.runControlSession(owner, session, stop) }
        session.waitTransportReady(5_000)
        return Link(session, outcome, stop)
    }

    private fun register(link: Link, name: String = "Muse", owner: String = this.owner) =
        runtime.handleControlRegistered(owner, FakeMuse.VM, "token", "127.0.0.1", "", link.session, name)

    /** A registration that was already on its way when a newer connection attempt began. */
    private fun registerLate(link: Link) =
        runtime.handleControlRegistered(owner, FakeMuse.VM, "token", "127.0.0.1", "", link.session, "late", sessionSeq = 0)

    private suspend fun close(link: Link) {
        link.stop.complete(Unit)
        withTimeout(5_000) { link.outcome.await() }
    }

    private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(5) }

    private fun endCall(id: String, owner: String = this.owner) =
        runtime.enqueuePendingEndCall(owner, FakeMuse.VM, id, body(id).toByteArray(), autoFlush = false)

    private fun body(id: String) = JSONObject().put("call_id", id).toString()
    private fun sent(id: String) = "/voice/end-call ${body(id)}"
    private fun waiting() = runtime.pendingEndCallCountForTest()

    private fun reloadChats() {
        runtime.attachStoreForTest(store, files.root, EchoMuseUiState())
        runtime.refreshStateFromDisk()
    }

    @Test fun confirmedCreationSelectsTheNewChatAndClearsTheReservation() = runBlocking {
        reloadChats()
        val link = open()
        register(link)
        muse.answer = { body ->
            val id = JSONObject(body).getString("session_id")
            200 to """{"message_id":"mine","session_id":"$id","is_thread":true}"""
        }
        val created = runtime.changeChat(owner, "料理", ChatAction.CREATE_AND_SELECT)
        assertEquals("料理", created.selected)
        assertEquals(JSONObject(muse.requests.single().substringAfter(' ')).getString("session_id"), created.threadId)
        assertTrue(created.pending.isEmpty())
        assertEquals(created, ChatTargets.load(files.root, owner))
        close(link)
    }

    @Test fun explicitRetryAfterRejectionReusesTheIdOnlyAfterNotFound() = runBlocking {
        reloadChats()
        val first = open()
        register(first)
        muse.answer = { 400 to "" }
        val failure = runCatching { runtime.changeChat(owner, "料理", ChatAction.CREATE_AND_SELECT) }.exceptionOrNull()
        assertEquals("create_unconfirmed", (failure as? CommandFailure)?.code)
        val id = state.chats!!.pending.getValue("料理")
        assertNull(state.chats!!.threadId)
        close(first)

        // Reconnecting only probes the saved ID, even if the thread is missing.
        reloadChats()
        muse.answer = { 404 to "" }
        val next = open()
        register(next)
        waitUntil { muse.requests.size == 2 }
        assertEquals(listOf("/chat/stream", "/chat/subscribe"), muse.requests.map { it.substringBefore(' ') })
        muse.answer = { body ->
            if (JSONObject(body).has("message")) 200 to """{"message_id":"mine","session_id":"$id","is_thread":true}"""
            else 404 to ""
        }
        val retry = runtime.changeChat(owner, " 料理 ", ChatAction.CREATE_AND_SELECT)
        assertEquals(id, retry.threadId)
        assertTrue(retry.pending.isEmpty())
        assertEquals(retry, ChatTargets.load(files.root, owner))
        assertEquals(listOf("/chat/stream", "/chat/subscribe", "/chat/subscribe", "/chat/stream"),
            muse.requests.map { it.substringBefore(' ') })
        for (request in muse.requests) {
            assertEquals(id, JSONObject(request.substringAfter(' ')).getString("session_id"))
        }
        close(next)
    }

    @Test fun explicitRetryKeepsTheReservationOnLookupErrorAndNeverRepostsAnExistingThread() = runBlocking {
        reloadChats()
        val link = open()
        register(link)
        muse.answer = { 503 to "" }
        val failed = runCatching { runtime.changeChat(owner, "料理", ChatAction.CREATE_AND_SELECT) }.exceptionOrNull()
        assertEquals("create_unconfirmed", (failed as? CommandFailure)?.code)
        val reserved = state.chats!!
        val retry = runCatching { runtime.changeChat(owner, "料理", ChatAction.CREATE) }.exceptionOrNull()
        assertEquals("create_unconfirmed", (retry as? CommandFailure)?.code)
        assertTrue(failed!!.message.orEmpty().contains("same name"))
        assertEquals(failed.message, retry!!.message)
        assertEquals(reserved, ChatTargets.load(files.root, owner))
        assertEquals(reserved, state.chats)

        muse.answer = { 200 to "\n" }
        val recovered = runtime.changeChat(owner, "料理", ChatAction.CREATE)
        assertEquals(reserved.pending["料理"], recovered.threads["料理"])
        assertTrue(recovered.pending.isEmpty())
        assertNull(recovered.threadId)
        assertEquals(recovered, ChatTargets.load(files.root, owner))
        assertEquals(listOf("/chat/stream", "/chat/subscribe", "/chat/subscribe"),
            muse.requests.map { it.substringBefore(' ') })
        close(link)
    }

    @Test fun oldVmReservationsDoNotBlockNewChatsOrReachTheNewVm() = runBlocking {
        ChatTargets(vmId = "previous-vm", pending = mapOf("料理" to side)).save(files.root, owner)
        reloadChats()
        val link = open()
        register(link)
        muse.answer = { body ->
            val id = JSONObject(body).getString("session_id")
            200 to """{"message_id":"mine","session_id":"$id","is_thread":true}"""
        }
        val created = runtime.changeChat(owner, "旅行", ChatAction.CREATE_AND_SELECT)
        assertEquals(FakeMuse.VM, created.vmId)
        assertTrue(created.pending.isEmpty())
        assertEquals(created, ChatTargets.load(files.root, owner))
        val request = muse.requests.single()
        assertEquals("/chat/stream", request.substringBefore(' '))
        assertNotEquals(side, created.threadId)
        assertEquals(created.threadId, JSONObject(request.substringAfter(' ')).getString("session_id"))
        close(link)
    }

    @Test fun successfulPostSurvivesFailedFinalSaveAndRestartWithoutSwitchingOrResending() = runBlocking {
        ChatTargets("元の会話", mapOf("元の会話" to side), FakeMuse.VM).save(files.root, owner)
        reloadChats()
        val link = open()
        register(link)
        val file = files.root.resolve("call-chats.json")
        val reserved = files.root.resolve("saved.json")
        muse.answer = { body ->
            // Prevent atomic replacement just for the final save, after the VM got the post.
            file.renameTo(reserved)
            file.mkdir()
            val id = JSONObject(body).getString("session_id")
            200 to """{"message_id":"mine","session_id":"$id","is_thread":true}"""
        }
        val error = runCatching { runtime.changeChat(owner, "料理", ChatAction.CREATE_AND_SELECT) }.exceptionOrNull()
        assertEquals("storage_error", (error as? CommandFailure)?.code)
        assertTrue(file.delete())
        assertTrue(reserved.renameTo(file))
        val sent = JSONObject(muse.requests.single().substringAfter(' '))
        val id = sent.getString("session_id")
        assertEquals(ChatTargets.FIRST_MESSAGE, sent.getString("message"))
        assertEquals(id, state.chats!!.pending["料理"])
        close(link)

        reloadChats()
        assertEquals(id, state.chats!!.pending["料理"])
        muse.answer = { 200 to "\n" }
        val next = open()
        register(next)
        waitUntil { state.chats?.threads?.get("料理") == id }
        assertEquals("元の会話", state.chats!!.selected)
        assertEquals(side, state.chats!!.threadId)
        assertTrue(state.chats!!.pending.isEmpty())
        assertEquals(state.chats, ChatTargets.load(files.root, owner))
        assertEquals(listOf("/chat/stream", "/chat/subscribe"), muse.requests.map { it.substringBefore(' ') })
        assertEquals(id, JSONObject(muse.requests.last().substringAfter(' ')).getString("session_id"))
        close(next)
    }

    @Test fun cancelledPostRecoversOnlyAfterTheSameThreadIsConfirmed() = runBlocking {
        reloadChats()
        val first = open()
        register(first)
        muse.answer = { null }
        val creating = async { runtime.changeChat(owner, "料理", ChatAction.CREATE_AND_SELECT) }
        waitUntil { muse.requests.isNotEmpty() }
        creating.cancelAndJoin()
        val id = JSONObject(muse.requests.single().substringAfter(' ')).getString("session_id")
        assertEquals(id, ChatTargets.load(files.root, owner)!!.pending["料理"])
        close(first)

        muse.answer = { 404 to "" }
        val missing = open()
        register(missing)
        waitUntil { muse.requests.size == 2 }
        close(missing)
        assertTrue(state.chats!!.threads.isEmpty())
        assertNull(state.chats!!.threadId)
        muse.answer = { 200 to "\n" }
        val found = open()
        register(found)
        waitUntil { state.chats?.threads?.get("料理") == id }
        assertNull(state.chats!!.threadId)
        assertEquals(1, muse.requests.count { it.startsWith("/chat/stream ") })
        close(found)
    }

    @Test fun pendingChatsFromOtherPairingsOrVmsAreNotProbedOrSelected() = runBlocking {
        val previous = ChatTargets(vmId = "other-vm", pending = mapOf("料理" to side))
        previous.save(files.root, owner)
        reloadChats()
        val first = open()
        register(first)
        assertEquals(previous, state.chats)
        close(first)
        val newOwner = pair("B")
        val next = open(newOwner)
        register(next)
        assertEquals(ChatTargets(), state.chats)
        assertTrue(muse.requests.isEmpty())
        close(next)
    }

    @Test fun webChatRequiresTheCurrentPairingAndDoesNotReplaceTheWakeWordSetting() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        assertFalse(runtime.startWebChat())
        val first = open()
        register(first)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        assertEquals(owner, chat.owner)
        assertEquals(ScreenStage.WEB_CHAT, state.effectiveStage)
        assertFalse(runtime.startWebChat())
        runtime.startVoiceCall()
        assertSame(chat, state.webChat)
        assertEquals(CallPhase.IDLE, state.callPhase)

        pair("B")
        assertNull(state.webChat)
        assertTrue(state.wakeWordEnabled)
        assertTrue(runCatching { runtime.chatWithMuse(chat, note()) }.isFailure)
        assertTrue(muse.requests.isEmpty())
        close(first)
    }

    @Test fun tapAndHeyMuseUseTheSameThreadAndConsents() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val values = mutableMapOf<String, Any>(
            "webChat" to true, "useSideChat.$owner" to true, "sideSession.$owner" to side,
            "chat.$owner.greet" to true, "chat.$owner.nudge" to 15,
        )
        val type = android.content.SharedPreferences::class.java
        val prefs = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            if (method.name == "getAll") return@newProxyInstance values.toMap()
            val key = args[0] as String
            when (method.name) {
                "contains" -> values.containsKey(key)
                "getBoolean", "getString", "getInt" -> values[key] ?: args[1]
                else -> error("Unexpected settings write")
            }
        } as android.content.SharedPreferences
        val settings = CallPreferences(prefs, true)
        assertEquals(1200, settings.optionsFor(owner).sendPauseMs)
        values["sendPauseMs"] = -1
        assertEquals(1200, settings.optionsFor(owner).sendPauseMs)
        values["sendPauseMs"] = 2000
        assertTrue(runtime.startWebChat(testOnly = true, optionsFor = { settings.optionsFor(it) }))
        assertEquals(2000, state.webChat!!.options.sendPauseMs)
        runtime.endWebChat(state.webChat!!)
        for (seconds in listOf(0, 5, 10, 15, 30, 60)) {
            values["chat.$owner.nudge"] = seconds
            assertEquals(seconds, settings.optionsFor(owner).nudgeSeconds)
            assertEquals(0, settings.optionsFor("other").nudgeSeconds)
        }
        values["chat.$owner.nudge"] = 3
        assertEquals(0, settings.optionsFor(owner).nudgeSeconds)
        values["chat.$owner.nudge"] = 15
        assertFalse(settings.optionsFor(owner).shortVoiceHint)
        values["chat.$owner.shortVoiceHint"] = true
        assertFalse(settings.optionsFor("other").shortVoiceHint)
        val topics = OpeningTopics().toggle("映画や音楽").toggle(OpeningTopics.NIGHT_TOPIC)
        values["chat.$owner.topics"] = topics.encode()
        assertFalse(runtime.startSelectedCall(wake = true, settings = settings))
        assertEquals(CallPhase.IDLE, state.callPhase)
        assertFalse(runtime.resumeWebWake(owner, settings, timeoutMs = 10))
        assertEquals(EchoMuseRuntime.WEB_CHAT_UNAVAILABLE, state.accountMessage)
        val player = Playback(Selection(Kind.VIDEO, "J7DzL2_Na80", "Test"))
        runtime.openYouTube(player)
        try {
            val previous = state.accountMessageId
            assertFalse(runtime.resumeWebWake(owner, settings, timeoutMs = 10))
            assertEquals(EchoMuseRuntime.WEB_CHAT_UNAVAILABLE, state.conversationFailure?.message)
            assertEquals(previous, state.accountMessageId)
        } finally {
            runtime.closeYouTube(player)
        }
        assertFalse(runtime.resumeWebWake("old-owner", settings, timeoutMs = 50))
        val retry = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            runtime.resumeWebWake(owner, settings)
        }
        val link = open()
        register(link)
        assertTrue(withTimeout(3000) { retry.await() })
        assertNull(state.conversationFailure)
        assertNotNull(state.webChat!!.sideSessionId)
        runtime.leaveWebChatScreen()
        assertNull(state.webChat)
        val opened = mutableSetOf<String>()
        for (wake in listOf(false, true)) {
            assertTrue(runtime.startSelectedCall(wake, settings))
            val chat = state.webChat!!
            assertNotEquals(side, chat.sideSessionId)
            assertTrue(opened.add(checkNotNull(chat.sideSessionId)))
            assertEquals(WebChatOptions(true, 15, topics, shortVoiceHint = true, sendPauseMs = 2000), chat.options)
            assertEquals(wake, chat.muteUntilMs > 0)
            runtime.setWakeWordEnabled(false)
            if (wake) {
                assertNull(state.webChat)
            } else {
                assertSame(chat, state.webChat)
                runtime.endWebChat(chat)
            }
            runtime.setWakeWordEnabled(true)
        }
        values["newSideChat.$owner"] = false
        assertTrue(runtime.startSelectedCall(true, settings))
        assertEquals(side, state.webChat!!.sideSessionId)
        runtime.endWebChat(state.webChat!!)
        values["useSideChat.$owner"] = false
        assertTrue(runtime.startSelectedCall(true, settings))
        val main = state.webChat!!
        assertNull(main.sideSessionId)
        assertEquals(WebChatOptions(true, 15, topics, shortVoiceHint = true, sendPauseMs = 2000), main.options)
        assertTrue(muse.requests.isEmpty())
        runtime.endWebChat(main)
        close(link)
    }

    @Test fun maintenanceBlocksNewCallsUntilReleasedAndNeverInterruptsAnExistingChat() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true, wakeListeningActive = true))
        val link = open()
        register(link)
        val id = "a".repeat(32)
        assertTrue(runtime.audioMaintenance("acquire", id))
        try {
            assertFalse(runtime.startWebChat())
            assertFalse(runtime.startVoiceCall())
            assertFalse(runtime.startSelectedCall(wake = true))
            assertFalse(runtime.beginWakeTuning())
            assertNull(runtime.startHousehold(owner))
            assertTrue(runtime.audioMaintenance("renew", id))
        } finally {
            assertTrue(runtime.audioMaintenance("release", id))
        }
        assertTrue(runtime.startWebChat())
        assertFalse(runtime.audioMaintenance("acquire", id))
        runtime.endWebChat(requireNotNull(state.webChat))
        close(link)
    }

    @Test fun aSearchCannotStartPlaybackIfMaintenanceBeganWhileItWasInFlight() {
        val id = "a".repeat(32)
        runtime.attachStoreForTest(store, initialState = state.copy(wakeWordEnabled = false))
        val item = Playback(Selection(Kind.VIDEO, "aBc_1234-56", "Test"))
        runtime.checkPlaybackAvailable()
        assertTrue(runtime.audioMaintenance("acquire", id))
        try {
            val failure = assertThrows(CommandFailure::class.java) { runtime.openYouTube(item) }
            assertEquals("busy", failure.code)
        } finally {
            runtime.audioMaintenance("release", id)
        }
        runtime.openYouTube(item)
        try {
            assertFalse(runtime.audioMaintenance("acquire", id))
        } finally {
            runtime.closeYouTube(item)
        }
        assertTrue(runtime.audioMaintenance("acquire", id))
        assertTrue(runtime.audioMaintenance("release", id))
    }

    @Test fun maintenanceExpiresAndCannotBeRenewedByTheWrongOwner() {
        val lock = AudioMaintenance()
        val a = "0".repeat(32)
        val b = "1".repeat(32)
        assertFalse(lock.update("acquire", a, 0, false))
        assertTrue(lock.update("acquire", a, 1, true))
        assertFalse(lock.update("acquire", b, 10, true))
        assertFalse(lock.update("renew", b, 10, true))
        assertFalse(lock.update("release", b, 10, true))
        assertFalse(lock.update("renew", a, 10, false))
        assertFalse(lock.update("renew", a, 120001, true))
        assertTrue(lock.update("acquire", b, 120001, true))
        assertFalse(lock.update("release", a, 120002, true))
    }

    @Test fun muteDuringAReadIsStillObservedAfterUnmuting() {
        val signal = dev.hndr.echomuse.audio.MicrophoneMuteSignal()
        assertTrue(signal.discardFrame { true })
        assertTrue(signal.poll { false })
        assertFalse(signal.discardFrame { false })
    }

    @Test fun tuningKeepsTheMicrophoneLocalAndBlocksWebChatUntilClosed() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.beginWakeTuning())
        runtime.startWakeTest(WakeTest.DEFAULT)
        assertFalse(runtime.audioMaintenance("acquire", "a".repeat(32)))
        assertFalse(runtime.startWebChat())
        assertFalse(runtime.startWebChat(testOnly = true))
        runtime.endWakeTuning()
        assertTrue(runtime.startWebChat())
        runtime.endWebChat(checkNotNull(state.webChat))
        close(link)
    }

    @Test fun quickMuteEndsWebChatEvenWithoutAUiCollectorAndDiscardsTheWholeTurn() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = checkNotNull(state.webChat)
        val input = checkNotNull(chat.listen())
        val epoch = chat.recordingEpoch
        chat.offer(shortArrayOf(123))
        val signal = dev.hndr.echomuse.audio.MicrophoneMuteSignal()
        signal.changed() // Both edges arrive before the next capture read.
        signal.changed()
        runtime.setMicStatus(MicStatus(muted = signal.poll { false }))
        assertFalse(signal.poll { false })
        runtime.setMicStatus(MicStatus(MicInput.BUILT_IN))
        assertEquals("Web chat ended because the mic was muted", state.accountMessage)
        chat.offer(shortArrayOf(456))
        assertTrue(chat.recordingEpoch > epoch)
        assertTrue(input.tryReceive().isClosed)
        assertNull(chat.listen())
        assertNull(state.webChat)
        assertEquals(ScreenStage.STANDBY, state.effectiveStage)
        assertTrue(runCatching { runtime.chatWithMuse(chat, note()) }.isFailure)
        assertTrue(muse.requests.isEmpty())
        close(link)
    }

    @Test fun recordingTestCanRunOfflineAndCanNeverPost() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        assertFalse(state.linkConnected)
        assertTrue(runtime.startWebChat(testOnly = true, sideSessionFor = { error("No chat on a test") }))
        val test = state.webChat!!
        assertNotNull(test.listen())
        val link = open()
        register(link)
        assertTrue(runCatching { runtime.chatWithMuse(test, note()) }.isFailure)
        assertTrue(muse.requests.isEmpty())
        runtime.endWebChat(test)
        close(link)
    }

    @Test fun punctuationIsNotShownAsTheVoiceTranscript() {
        for (text in listOf("。", "…", "？！", "ー", "々", "  ")) assertFalse(hasSpeech(text))
        for (text in listOf("うん。", "え？", "あ。", "3", "７", "OK!")) assertTrue(hasSpeech(text))
    }

    private fun note(): ChatInput.Voice {
        val recorder = dev.hndr.echomuse.audio.MuseVoiceNote()
        val frame = ShortArray(640)
        repeat(12) { recorder.push(frame, true) }
        repeat(11) { recorder.push(frame, false) }
        return ChatInput.Voice(checkNotNull(recorder.push(frame, false)))
    }

    @Test fun aVoiceNoteIsOneWavInTheSelectedThreadWithoutAnExtraTextMessage() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat(sideSessionFor = { side }, optionsFor = {
            WebChatOptions(greet = true, nudgeSeconds = 5,
                topics = OpeningTopics().toggle("映画や音楽"))
        }))
        val chat = state.webChat!!
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/subscribe" -> if (muse.requests.size == 1) 404 to "" else 200 to
                    """{"type":"event","event":"message.assistant","payload":{"session_id":"$side","message_id":"a","reply_to_message_id":"mine","display_text":"はい"}}"""
                "/chat/stream" -> 200 to """{"message_id":"mine","session_id":"$side","is_thread":true}"""
                else -> 404 to ""
            }
        }
        val recorder = dev.hndr.echomuse.audio.MuseVoiceNote()
        val frame = ShortArray(640)
        repeat(425) { recorder.push(frame, true) }
        repeat(11) { recorder.push(frame, false) }
        val wav = recorder.push(frame, false)!!
        val heard = mutableListOf<String>()
        withTimeout(10000) {
            for (input in listOf(ChatInput.Invitation.START, ChatInput.Voice(wav), ChatInput.Invitation.IDLE))
                runtime.chatWithMuse(chat, input) { heard += it.text }
        }
        assertEquals(listOf("はい", "はい", "はい"), heard)
        val posts = muse.requests.filter { it.startsWith("/chat/stream ") }.map { JSONObject(it.substringAfter(" ")) }
        assertEquals(listOf("「映画や音楽」を話題に、そっちから短く話しかけて。", "", ChatInput.Invitation.IDLE.message),
            posts.map { it.getString("message") })
        assertTrue(posts.all { it.getString("session_id") == side && it.getString("output_modality") == "text" })
        val file = posts[1].getJSONArray("items").getJSONObject(0)
        assertEquals("audio/wav", file.getString("mime_type"))
        assertArrayEquals(wav, java.util.Base64.getDecoder().decode(file.getString("data_base64")))
        runtime.endWebChat(chat)
        close(link)
    }

    @Test fun shortHintIsOptInAndTravelsWithTheSingleUnchangedRecording() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/subscribe" -> 200 to
                    """{"type":"event","event":"message.assistant","payload":{"message_id":"a","reply_to_message_id":"mine","display_text":"はい"}}"""
                "/chat/stream" -> 200 to """{"message_id":"mine","session_id":"main"}"""
                else -> 404 to ""
            }
        }
        val audio = note().wav
        for (enabled in listOf(false, true)) {
            assertTrue(runtime.startWebChat(optionsFor = { WebChatOptions(shortVoiceHint = enabled) }))
            val chat = state.webChat!!
            for (short in listOf(true, false)) {
                withTimeout(5000) { runtime.chatWithMuse(chat, ChatInput.Voice(audio, short)) {} }
            }
            runtime.endWebChat(chat)
        }
        val posts = muse.requests.filter { it.startsWith("/chat/stream ") }.map { JSONObject(it.substringAfter(" ")) }
        assertEquals(listOf("", "", SHORT_VOICE_HINT, ""), posts.map { it.getString("message") })
        for (post in posts) {
            val items = post.getJSONArray("items")
            val file = (0 until items.length()).map(items::getJSONObject)
                .single { it.optString("mime_type") == "audio/wav" }
            assertArrayEquals(audio, java.util.Base64.getDecoder().decode(file.getString("data_base64")))
        }
        close(link)
    }

    @Test fun discardedHouseholdRecordingKeepsResumeUntilTheNextPost() = householdPost(resuming = true)

    @Test fun thirdTurnFailureInvalidatesTheFreshHouseholdCheckpoint() = householdPost(resuming = false)

    @Test fun aFreshHouseholdPostLeavesAnotherSessionsCheckpointAlone() =
        householdPost(resuming = false, checkpoint = false)

    @Test fun closedChatDuringResumeRemovalRestoresTheUnsentCheckpoint() =
        householdPost(resuming = true, interruption = Interruption.CLOSE)

    @Test fun closedChatDuringFreshCheckpointRemovalRestoresTheUnsentCheckpoint() =
        householdPost(resuming = false, interruption = Interruption.CLOSE)

    @Test fun householdUnlinkDuringRevocationCannotResurrectTheCheckpoint() =
        householdPost(resuming = true, interruption = Interruption.UNLINK)

    @Test fun lostPairingDuringResumeRemovalCannotResurrectTheCheckpoint() =
        householdPost(resuming = false, interruption = Interruption.UNPAIR)

    @Test fun newerHouseholdCheckpointSurvivesAnOlderRevokedUpload() =
        householdPost(resuming = true, interruption = Interruption.NEWER)

    private enum class Interruption { CLOSE, UNLINK, UNPAIR, NEWER }

    @Test fun stoppedHouseholdGenerationCanResumeFromTheReceiptWithoutReposting() =
        recoverHouseholdTurn(speaker = 0, acknowledged = true)

    @Test fun householdRecoveryRequiresTheExactMarkerIfTheReceiptWasLost() =
        recoverHouseholdTurn(speaker = 1, acknowledged = false)

    @Test fun resolvingALostLineAckDoesNotRepostOrRepeatTheRecoveredReply() =
        recoverHouseholdTurn(speaker = 0, acknowledged = true, loseLineAck = true)

    private fun recoverHouseholdTurn(
        speaker: Int, acknowledged: Boolean, loseLineAck: Boolean = false,
    ) = runBlocking {
        val accounts = PairingAccounts(files.root)
        accounts.selected.store.saveSdkToken(checkNotNull(store.loadSdkToken()))
        store = accounts.selected.store
        savePairing("A")
        runtime.attachAccountsForTest(accounts)
        val key = "${java.util.UUID.randomUUID()}/4/$speaker"
        val saved = java.util.concurrent.ConcurrentHashMap<String, Any>(mapOf(
            "resume" to key, "vm" to FakeMuse.VM, "thread" to side, "pin" to "pin-A", "alias" to "alias-A"))
        val prefs = householdPreferences(saved)
        val link = open()
        register(link)
        fun device() = HouseholdMuse(owner, prefs, speaker, {}, {}, { _, _ -> }, { true })
        fun options() = JSONObject().put("resume", key).put("first", speaker).put("manual", true)
            .put("session", java.util.UUID.randomUUID().toString()).put("names", JSONArray(listOf("A", "B")))
        fun posts() = muse.requests.filter { it.startsWith("/chat/stream ") }
        val original = device()
        val retry = device()
        try {
            muse.holdChatOpen = true
            muse.answer = {
                when (muse.requests.last().substringBefore(' ')) {
                    "/chat/subscribe" -> 200 to "\n"
                    "/chat/stream" -> if (!acknowledged) null else
                        200 to """{"session_id":"$side","message_id":"u","is_thread":true}"""
                    else -> 404 to ""
                }
            }
            assertTrue(original.open(options()))
            val inflight = async { original.generate(0, "", "", null) }
            waitUntil {
                posts().isNotEmpty() && (!acknowledged ||
                    PendingHouseholdTurn.load(saved, speaker)?.receipt?.messageId == "u")
            }
            inflight.cancelAndJoin()
            original.close()
            assertNull(saved["resume"])
            assertEquals(key, householdResumeKey(saved, speaker))
            assertEquals("", householdResumeKey(saved, 1 - speaker))
            val marker = JSONObject(posts().single().substringAfter(' ')).getString("message").substringAfterLast('\n')
            assertEquals(duoMarker(checkNotNull(PendingHouseholdTurn.load(saved, speaker)).request), marker)
            assertFalse(saved.toString().contains("キャラトークです。"))
            muse.holdChatOpen = false
            var displayed = "unrelated"
            muse.answer = {
                check(muse.requests.last().startsWith("/chat/history?"))
                fun row(role: String, id: String, text: String) = """
                    {"payload":{"role":"$role","session_id":"$side","is_thread":true,"message_id":"$id",
                    "chat_context":{"device_id":"gadget-112233"},"metadata":{"root_message_execution_id":"root"},
                    "display_text":"$text","display_text_ready":true,"status":"completed"}}
                """.trimIndent()
                200 to """{"chat_events":[${row("user", "u", displayed)},
                    ${row("assistant", "a", "確認できた返信 [voice](sandbox://irodori/a.wav)")}]}"""
            }
            if (!acknowledged) {
                assertTrue(retry.open(options()))
                val failure = runCatching { retry.generate(0, "", "", null) }.exceptionOrNull() as DuoProblem
                assertEquals("前回の送信を確認できません。時間をおいて再開するか、新しい対談を始めてください。", failure.explanation)
                retry.close()
                assertEquals(key, householdResumeKey(saved, speaker))
                displayed = marker
            }
            val spec = options()
            assertTrue(retry.open(spec))
            val answer = retry.generate(0, "", "", null)
            assertEquals("確認できた返信", answer.json.getString("text"))
            assertEquals(1, answer.json.getInt("clips"))
            assertEquals(1, posts().size)
            if (loseLineAck) {
                val delivered = spec.getString("session") + "/1/1"
                retry.checkpoint(spec, 1, 1, false, prepare = true)
                retry.close()
                val restart = householdPreferences(saved)
                assertFalse(HouseholdCheckpoint.reconcile(restart, key, FakeMuse.VM))
                assertEquals("u", PendingHouseholdTurn.load(saved, speaker)?.receipt?.messageId)
                assertTrue(HouseholdCheckpoint.reconcile(restart, delivered, FakeMuse.VM))
                assertFalse(HouseholdCheckpoint.reconcile(restart, delivered, FakeMuse.VM))
                assertTrue(retry.open(options().put("resume", delivered).put("first", 1)))
                assertEquals(1, posts().size)
            } else retry.checkpoint(spec, 1 - speaker, 1, false)
            assertNull(saved[PendingHouseholdTurn.PREF])
            assertEquals(spec.getString("session") + "/1/" + (1 - speaker), saved["resume"])
        } finally {
            original.close()
            retry.close()
            close(link)
            runtime.attachAccountsForTest(null)
        }
    }

    private fun householdPost(
        resuming: Boolean, checkpoint: Boolean = true, interruption: Interruption? = null,
    ) = runBlocking {
        val accounts = PairingAccounts(files.root)
        accounts.selected.store.saveSdkToken(checkNotNull(store.loadSdkToken()))
        store = accounts.selected.store
        savePairing("A")
        runtime.attachAccountsForTest(accounts)
        val saved = java.util.concurrent.ConcurrentHashMap<String, Any>(
            mapOf("resume" to "previous/2/1", "vm" to FakeMuse.VM, "thread" to side,
                "pin" to "pin-A", "alias" to "alias-A"))
        var onRemove: (() -> Unit)? = null
        val prefs = householdPreferences(saved) { onRemove?.invoke() }
        val link = open()
        register(link)
        val device = HouseholdMuse(owner, prefs, 1, {}, {}, { _, _ -> }, { true })
        try {
            val spec = JSONObject().put("resume", if (resuming) "previous/2/1" else "")
                .put("session", "current").put("manual", true).put("names", JSONArray(listOf("A", "B")))
            assertTrue(device.open(spec))
            if (!resuming && checkpoint) device.checkpoint(spec, next = 0, count = 2, participated = true)
            val expected = if (!resuming && checkpoint) "current/2/0" else "previous/2/1"
            assertEquals(expected, saved["resume"])
            val clearedAtPost = CompletableDeferred<Boolean>()
            muse.answer = {
                when (muse.requests.last().substringBefore(' ')) {
                    "/chat/subscribe" -> 200 to "\n"
                    // Even a rejected POST must invalidate the old checkpoint.
                    "/chat/stream" -> {
                        clearedAtPost.complete(!saved.containsKey("resume"))
                        400 to ""
                    }
                    else -> 404 to ""
                }
            }
            if (interruption != null) {
                var valid = true
                onRemove = {
                    when (interruption) {
                        Interruption.CLOSE -> runtime.endWebChat(checkNotNull(device.session))
                        Interruption.UNLINK -> { saved.clear(); valid = false }
                        Interruption.UNPAIR -> store.unpair()
                        Interruption.NEWER -> { saved["resume"] = "new/4/0"; valid = false }
                    }
                }
                val note = HouseholdNote(byteArrayOf(1), false) { valid }
                val failure = runCatching { device.generate(2, "hello", "", note) }.exceptionOrNull()
                assertTrue(if (valid) failure is IllegalStateException else failure is RecordingDiscarded)
                assertTrue(muse.requests.none { it.startsWith("/chat/stream ") })
                when (interruption) {
                    Interruption.CLOSE -> assertEquals(expected, saved["resume"])
                    Interruption.UNLINK -> assertTrue(saved.isEmpty())
                    Interruption.UNPAIR -> assertNull(saved["resume"])
                    Interruption.NEWER -> assertEquals("new/4/0", saved["resume"])
                }
                return@runBlocking
            }
            val revoked = HouseholdNote(byteArrayOf(1), false) { false }
            val discarded = runCatching { device.generate(2, "hello", "", revoked) }
            assertTrue(discarded.exceptionOrNull() is RecordingDiscarded)
            assertEquals(expected, saved["resume"])
            assertTrue(muse.requests.none { it.startsWith("/chat/stream ") })

            if (checkpoint) {
                // Simulate revocation during the synchronous preference write.
                val duringWrite = HouseholdNote(byteArrayOf(2), false) { saved.containsKey("resume") }
                val cancelled = runCatching { device.generate(2, "hello", "", duringWrite) }
                assertTrue(cancelled.exceptionOrNull() is RecordingDiscarded)
                assertEquals(expected, saved["resume"])
                assertTrue(muse.requests.none { it.startsWith("/chat/stream ") })
            }
            val rejected = runCatching { device.generate(2, "hello", "", null) }
            assertTrue(rejected.isFailure)
            assertEquals(1, muse.requests.count { it.startsWith("/chat/stream ") })
            assertEquals(checkpoint, withTimeout(5_000) { clearedAtPost.await() })
            assertEquals(expected.takeUnless { checkpoint }, saved["resume"])
        } finally {
            device.close()
            close(link)
            runtime.attachAccountsForTest(null)
        }
    }

    @Test fun firstSideUtteranceCreatesOneChatAndNextTurnSubscribesBeforeSending() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat(sideSessionFor = { assertEquals(owner, it); side }))
        val chat = state.webChat!!
        assertTrue(muse.requests.isEmpty())
        var posts = 0
        var subscriptions = 0
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/stream" -> {
                    posts++
                    200 to """{"result":{"message_id":"u$posts","session_id":"$side","is_thread":true}}"""
                }
                "/chat/subscribe" -> when (++subscriptions) {
                    1 -> 404 to ""
                    2 -> 200 to """{"type":"event","event":"message.assistant","payload":{"session_id":"$side","message_id":"a1","display_text":"最初"}}"""
                    else -> 200 to """
                        {"type":"event","event":"message.assistant","payload":{"session_id":"$side","message_id":"old","display_text":"前回"}}
                        {"type":"event","event":"message.user","payload":{"session_id":"$side","message_id":"u2"}}
                        {"type":"event","event":"message.assistant","payload":{"session_id":"main","message_id":"x","reply_to_message_id":"u2","display_text":"別の会話"}}
                        {"type":"event","event":"message.assistant","payload":{"session_id":"$side","message_id":"a2","display_text":"続き"}}
                    """.trimIndent()
                }
                else -> 404 to ""
            }
        }
        val heard = mutableListOf<String>()
        withTimeout(5_000) {
            repeat(2) { runtime.chatWithMuse(chat, note()) { heard += it.text } }
        }
        assertEquals(listOf("最初", "続き"), heard)
        val calls = muse.requests.filter { it.startsWith("/chat/stream ") || it.startsWith("/chat/subscribe ") }
        assertEquals(listOf("/chat/subscribe", "/chat/stream", "/chat/subscribe", "/chat/subscribe", "/chat/stream"),
            calls.map { it.substringBefore(' ') })
        val bodies = calls.map { JSONObject(it.substringAfter(' ')) }
        assertTrue(bodies.all { it.getString("session_id") == side })
        assertEquals(listOf("", ""), bodies.mapNotNull { it.opt("message") })
        runtime.endWebChat(chat)
        assertTrue(runtime.startWebChat())
        assertNull(state.webChat!!.sideSessionId)
        runtime.endWebChat(state.webChat!!)
        close(link)
    }

    @Test fun aFastFirstReplyCanBeRecoveredOnlyFromTheMatchingSideExecution() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat(sideSessionFor = { side }))
        val chat = state.webChat!!
        fun row(role: String, id: String, root: String) = """
            {"payload":{"session_id":"$side","is_thread":true,"role":"$role","message_id":"$id",
             "chat_context":{"device_id":"gadget-112233"},"metadata":{"root_message_execution_id":"$root"},
             "display_text":"$id","status":"completed","display_text_ready":true}}
        """.trimIndent()
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/subscribe" -> if (muse.requests.size == 1) 404 to "" else 200 to "\n"
                "/chat/stream" -> 200 to """{"message_id":"mine","session_id":"$side","is_thread":true}"""
                "/chat/history?session_id=$side&limit=100" -> 200 to """{"chat_events":[
                    ${row("user", "mine", "current")}, ${row("assistant", "foreign", "old")}, ${row("assistant", "reply", "current")}
                ]}"""
                else -> 404 to ""
            }
        }
        val seen = mutableListOf<String>()
        withTimeout(5000) { runtime.chatWithMuse(chat, note()) { seen += it.text } }
        assertEquals(listOf("reply"), seen)
        assertEquals(1, muse.requests.count { it.startsWith("/chat/stream ") })
        runtime.endWebChat(chat)
        close(link)
    }

    @Test fun aSideFailureNeverRetriesOrPostsToMain() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat(sideSessionFor = { side }))
        val chat = state.webChat!!
        muse.answer = { 503 to "" }
        suspend fun attempt() = withTimeout(5000) { runCatching { runtime.chatWithMuse(chat, note()) }.isFailure }
        assertTrue(attempt())
        assertTrue(muse.requests.single().startsWith("/chat/subscribe "))
        muse.answer = { body ->
            if (body.contains("\"message\"")) 200 to """{"message_id":"mine","session_id":"main","is_thread":false}"""
            else 200 to "\n"
        }
        assertTrue(attempt())
        assertEquals(1, muse.requests.count { it.startsWith("/chat/stream ") })
        assertTrue(muse.requests.all { JSONObject(it.substringAfter(' ')).getString("session_id") == side })
        runtime.endWebChat(chat)
        close(link)
    }

    @Test fun vmVoiceLoadsOnlyFromTheOriginalChatLink() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        val wav = "RIFF,\u0000\u0000\u0000WAVE" + "0".repeat(40)
        muse.answer = { body ->
            if (body.contains("\"message\"")) 200 to """{"result":{"message_id":"mine","session_id":"main"}}"""
            else if (muse.requests.last().startsWith("/fs/")) 200 to wav
            else 200 to """{"type":"event","event":"message.assistant","payload":{"session_id":"main","message_id":"a","reply_to_message_id":"mine","display_text":"朝だよ。[voice](sandbox://irodori/reply.wav)"}}"""
        }
        val replies = mutableListOf<WebChatReply>()
        withTimeout(5000) { runtime.chatWithMuse(chat, note()) { replies.add(it) } }
        assertEquals("朝だよ。", replies.single().text)
        val request = JSONObject(muse.requests.single { it.startsWith("/chat/stream ") }.substringAfter(" "))
        assertFalse(request.has("session_id"))
        assertEquals("", request.getString("message"))
        assertEquals("audio/wav", request.getJSONArray("items").getJSONObject(0).getString("mime_type"))
        assertEquals("text", request.getString("output_modality"))
        val fetch = replies.single().voices.single()
        assertArrayEquals(wav.toByteArray(), withTimeout(5000) { fetch.single() })
        runtime.endWebChat(chat)
        assertTrue(runCatching { fetch.single() }.isFailure)
        assertEquals(listOf("/fs/raw/irodori/reply.wav "), muse.requests.filter { it.substringBefore(" ").endsWith(".wav") })
        close(link)
    }

    @Test fun commandCanPlayBeforeTheChatLink() = earlyVoiceTest(command = true)
    @Test fun fileCanPlayBeforeTheChatLink() = earlyVoiceTest(command = false)
    @Test fun timestampCanPlayBeforeTheChatLink() = earlyVoiceTest(command = false, timed = true)

    private fun earlyVoiceTest(command: Boolean, timed: Boolean = false) = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        val wav = "RIFF,\u0000\u0000\u0000WAVE" + "0".repeat(40)
        val marker = "/fs/raw/irodori/echo-voice-ready.json "
        val filename = if (timed) "reply_voice1234.wav" else "ready.wav"
        val current = if (timed) JSONObject().put("version", 2).put("device_id", "gadget-112233")
            .put("utterance_time", "2024-01-01T09:00:30+09:00").put("file", filename)
        else JSONObject().put("version", 1).put("reply_to_message_id", "mine").put("file", filename)
        val old = JSONObject(current.toString()).put("file", "old.wav")
        if (timed) old.put("utterance_time", "2024-01-01T09:00:15+09:00") else old.put("reply_to_message_id", "old")
        fun notifyVoice(params: JSONObject) = runtime.acceptVoiceNotice(link.session, owner, params).getBoolean("accepted")
        if (!timed) assertFalse(notifyVoice(current))
        muse.holdChatOpen = true
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/stream" -> 200 to """{"result":{"message_id":"mine","session_id":"main"}}"""
                "/chat/subscribe" -> 200 to "\n"
                "/chat/history?limit=10" -> 200 to """{"result":{"chat_events":[
                    {"occurred_at_ms":1704067230900,"payload":{"role":"user","session_id":"main","message_id":"mine","chat_context":{"device_id":"gadget-112233"}}}
                ]}}"""
                "/fs/raw/irodori/echo-voice-ready.json" ->
                    200 to (if (muse.requests.count { it == marker } == 1) old else current).toString()
                "/fs/raw/irodori/$filename" -> 200 to wav
                "/fs/raw/irodori/reply_voice1234.txt" -> 200 to "おはよう。\n[voice](sandbox://irodori/reply_voice1234.wav)"
                else -> 404 to ""
            }
        }
        val heard = CompletableDeferred<ByteArray>()
        val shown = CompletableDeferred<String>()
        val turn = async {
            runtime.chatWithMuse(chat, note()) {
                assertTrue(it.fromNotice)
                if (it.text.isNotEmpty()) shown.complete(it.text)
                if (it.voices.isNotEmpty()) heard.complete(it.voices.single().single())
            }
        }
        try {
            if (command) {
                waitUntil { notifyVoice(current) }
                assertFalse(notifyVoice(current))
            }
            assertArrayEquals(wav.toByteArray(), withTimeout(5000) { heard.await() })
            assertEquals(listOf("/fs/raw/irodori/$filename "), muse.requests.filter { it.endsWith(".wav ") })
            if (timed) assertEquals("おはよう。", withTimeout(5000) { shown.await() })
            assertEquals(if (timed) 1 else 0, muse.requests.count { it.endsWith(".txt ") })
            if (!command) assertEquals(2, muse.requests.count { it == marker })
            assertEquals(if (timed) 1 else 0, muse.requests.count { it.startsWith("/chat/history?") })
            assertFalse(muse.requests.any { it.startsWith("/fs/upload") })
            assertEquals(1, muse.requests.count { it.startsWith("/chat/stream ") })
        } finally {
            turn.cancelAndJoin()
            if (!timed) assertFalse(notifyVoice(current))
            runtime.endWebChat(chat)
            close(link)
        }
    }

    @Test fun textOnlyMarkerPrecedesWavAndPollingDoesNotDuplicateEither() = textThenVoice(null)
    @Test fun sideChatUsesItsOwnHistoryForEarlyCaptionAndAudio() = textThenVoice(side)

    private fun textThenVoice(session: String?) = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat(sideSessionFor = { session }))
        val chat = state.webChat!!
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val target = session ?: "main"
        val thread = session != null
        val scope = if (thread) "session_id=$session&" else ""
        val finished = CompletableDeferred<Unit>()
        val results = kotlinx.coroutines.channels.Channel<WebChatReply>(4)
        val marker = JSONObject().put("version", 2).put("device_id", "gadget-112233")
            .put("utterance_time", "2024-01-01T09:00:30+09:00").put("text", "おはよう。")
        val wav = "RIFF,\u0000\u0000\u0000WAVE" + "0".repeat(40)
        muse.holdChatOpen = true
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/stream" -> 200 to """{"result":{"message_id":"mine","session_id":"$target","is_thread":$thread}}"""
                "/chat/subscribe" -> 200 to "\n"
                "/chat/history?${scope}limit=10" -> 200 to """{"result":{"chat_events":[
                    {"occurred_at_ms":1704067230900,"payload":{"role":"user","session_id":"$target","is_thread":$thread,"message_id":"mine","chat_context":{"device_id":"gadget-112233"}}}
                ]}}"""
                "/fs/raw/irodori/echo-voice-ready.json" -> {
                    val json = JSONObject(marker.toString())
                    if (reads.incrementAndGet() == 1) json.put("utterance_time", "2024-01-01T09:00:15+09:00").put("text", "古い発話")
                    if (finished.isCompleted) json.put("file", "reply_voice9.wav")
                    200 to json.toString()
                }
                "/fs/raw/irodori/reply_voice9.wav" -> 200 to wav
                else -> 404 to ""
            }
        }
        val turn = async { runtime.chatWithMuse(chat, note()) { results.send(it) } }
        try {
            val first = withTimeout(5000) { results.receive() }
            assertEquals("おはよう。", first.text)
            assertTrue(first.textOnlyNotice && first.voices.isEmpty())
            waitUntil { reads.get() >= 4 }
            assertTrue(results.tryReceive().isFailure)
            assertFalse(muse.requests.any { it.endsWith(".wav ") || it.endsWith(".txt ") })
            finished.complete(Unit)
            val second = withTimeout(5000) { results.receive() }
            assertTrue(second.text.isEmpty())
            assertArrayEquals(wav.toByteArray(), withTimeout(5000) { second.voices.single().single() })
            assertEquals(1, muse.requests.count { it.startsWith("/chat/history?") })
            assertEquals(1, muse.requests.count { it.endsWith(".wav ") })
            assertFalse(muse.requests.any { it.endsWith(".txt ") })
        } finally {
            turn.cancelAndJoin()
            runtime.endWebChat(chat)
            close(link)
        }
    }

    @Test fun rejectedMainChatSubscriptionDoesNotSendOrRetryTheMessage() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        muse.answer = { 503 to """{"ok":false}""" }
        val failed = withTimeout(5000) { runCatching { runtime.chatWithMuse(chat, note()) }.isFailure }
        assertTrue(failed)
        assertTrue(muse.requests.single().startsWith("/chat/subscribe"))
        runtime.endWebChat(chat)
        close(link)
    }

    @Test fun staleExitDoesNotStopANewerTurnOrStartACall() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val previous = state.webChat!!
        runtime.endWebChat(previous)
        assertTrue(runtime.startWebChat())
        val current = state.webChat!!
        runtime.endWebChat(previous, switchToCall = true)
        assertSame(current, state.webChat)
        assertNull(previous.listen())
        runtime.endWebChat(current)
        assertTrue(runCatching { runtime.chatWithMuse(current, note()) }.isFailure)
        assertTrue(muse.requests.isEmpty())
        close(link)
    }

    @Test fun lostLinkIsShownUntilTheNextSessionRegisters() = runBlocking {
        val first = open()
        register(first, "ジャービス")
        assertTrue(state.linkConnected)
        assertEquals("ジャービス 接続済み", state.linkStatusText)

        close(first)
        assertFalse(state.linkConnected)
        assertEquals("ジャービス 再接続中...", state.linkStatusText)

        muse.online = false
        val failed = muse.session { true }
        assertNotEquals(LinkOutcome.UNPAIRED, runtime.runControlSession(owner, failed, CompletableDeferred()))
        assertFalse(state.linkConnected)
        assertTrue("a failed reconnection must keep the pairing", state.isPaired)

        muse.online = true
        val second = open()
        register(second, "ジャービス")
        assertTrue(state.linkConnected)
        close(second)
    }

    @Test fun manualReconnectDropsTheOldLinkImmediately() = runBlocking {
        val link = open()
        register(link)
        runtime.reconnectNow()
        assertFalse(state.linkConnected)
        assertEquals("Muse 再接続中...", state.linkStatusText)
        registerLate(link)
        assertFalse("the dropped link must not come back", state.linkConnected)
        close(link)
    }

    @Test fun lateNewsFromAnOlderSessionDoesNotReplaceTheCurrentOne() = runBlocking {
        val old = open()
        register(old, "old")
        val current = open()
        register(current, "current")
        registerLate(old)
        assertEquals("current 接続済み", state.linkStatusText)

        close(old)
        assertTrue("closing the old session must not disconnect the current one", state.linkConnected)
        register(old, "late")
        assertEquals("current 接続済み", state.linkStatusText)
        close(current)
        assertFalse(state.linkConnected)
    }

    @Test fun hangingUpTwiceStaysOnStandbyWithoutLosingTheLink() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(callPhase = CallPhase.SPEAKING))
        val link = open()
        register(link)
        assertEquals(ScreenStage.CALL, state.effectiveStage)
        for (id in listOf("call-1", "call-2")) {
            runtime.hangupCall()
            assertEquals(CallPhase.IDLE, state.callPhase)
            assertEquals(ScreenStage.STANDBY, state.effectiveStage)
            assertTrue(state.linkConnected)
            endCall(id)
            runtime.flushPendingEndCalls(owner)
            assertEquals("the same session still reaches Muse", sent(id), muse.requests.last())
        }
        close(link)
    }

    @Test fun wakeWarningSurvivesRepeatedFailuresUntilExplicitlyEnabled() = runBlocking {
        endCall("unconfirmed")
        val warning = state.errorMessage
        assertTrue(warning.isNotBlank())
        runtime.reconnectNow()
        assertEquals(warning, state.errorMessage)
        muse.answer = { 503 to "" }
        val link = open()
        register(link)
        waitUntil { muse.requests.isNotEmpty() }
        repeat(2) { runtime.flushPendingEndCalls(owner) }
        assertEquals(1, waiting())
        assertEquals(3, muse.requests.size)
        assertEquals(warning, state.errorMessage)
        close(link)
        val another = open()
        register(another)
        waitUntil { muse.requests.size == 4 }
        assertFalse(state.wakeListeningActive)
        assertEquals(ErrorSeverity.NETWORK_WARNING, state.errorSeverity)
        assertEquals(warning, state.errorMessage)
        runtime.setWakeWordEnabled(false)
        assertEquals(warning, state.errorMessage)
        runtime.setWakeWordEnabled(true)
        assertEquals("", state.errorMessage)
        assertEquals(ErrorSeverity.NONE, state.errorSeverity)
        close(another)
    }

    @Test fun endCallQueuedWhileOfflineIsSentOnceAfterReconnecting() = runBlocking {
        endCall("call-1")
        runtime.flushPendingEndCalls(owner)
        assertEquals("kept while there is no link", 1, waiting())

        val link = open()
        register(link)
        waitUntil { waiting() == 0 }
        runtime.flushPendingEndCalls(owner)
        assertEquals(listOf(sent("call-1")), muse.requests)
        assertEquals("", state.errorMessage)
        assertEquals(ErrorSeverity.NONE, state.errorSeverity)
        close(link)
    }

    @Test fun earlierAcknowledgementDoesNotClearTheLaterPause() = runBlocking {
        val link = open()
        register(link)
        endCall("earlier")
        endCall("later")
        val warning = state.errorMessage
        muse.answer = { if (it == body("earlier")) 200 to FakeMuse.ENDED else 503 to "" }
        runtime.flushPendingEndCalls(owner)
        assertEquals(1, waiting())
        assertEquals(warning, state.errorMessage)
        close(link)
    }

    @Test fun simultaneousFlushesSendEachEndCallOnce() = runBlocking {
        val link = open()
        register(link)
        muse.answer = { Thread.sleep(100); 200 to FakeMuse.ENDED }
        endCall("call-1")
        endCall("call-2")
        List(5) { async(Dispatchers.IO) { runtime.flushPendingEndCalls(owner) } }.awaitAll()
        assertEquals(listOf(sent("call-1"), sent("call-2")), muse.requests)
        close(link)
    }

    @Test fun transientEndFailuresStillRecoverOnALaterRegistration() = runBlocking {
        val link = open()
        register(link)
        val failures = listOf<Pair<Int, String>?>(null, 503 to "", 200 to """{"ok":true,"result":{"ok":false}}""")
        for ((index, failure) in failures.withIndex()) {
            muse.requests.clear()
            muse.answer = { failure }
            endCall("call-$index")
            repeat(3) {
                runtime.flushPendingEndCalls(owner, requestTimeoutMs = if (failure == null) 200 else 5_000)
                assertEquals("answer $failure", 1, waiting())
            }
            assertEquals(List(3) { sent("call-$index") }, muse.requests)
            muse.answer = { 200 to FakeMuse.ENDED }
            register(link)
            waitUntil { waiting() == 0 }
            assertNull(state.wakePauseId)
            assertEquals("", state.errorMessage)
        }
        close(link)
    }

    @Test fun staleConfirmationCannotReleaseANewerPauseOrEnableADisabledWakeWord() {
        endCall("old")
        val old = requireNotNull(state.wakePauseId)
        endCall("new")
        val current = requireNotNull(state.wakePauseId)
        runtime.confirmCallEnded(old)
        assertEquals(current, state.wakePauseId)
        runtime.setWakeWordEnabled(false)
        runtime.confirmCallEnded(current)
        assertNull(state.wakePauseId)
        assertFalse(state.wakeWordEnabled)
        assertEquals(ErrorSeverity.NONE, state.errorSeverity)
    }

    @Test fun expirationReleasesWakeWithoutAConnectionOrAnotherUserAction() = runBlocking {
        val scheduled = CompletableDeferred<Long>()
        val deadline = CompletableDeferred<Unit>()
        runtime.enqueuePendingEndCall(owner, FakeMuse.VM, "offline", body("offline").toByteArray(), autoFlush = false) {
            scheduled.complete(it)
            deadline.await()
        }
        assertEquals(600_000L, withTimeout(5_000) { scheduled.await() })
        assertNotNull(state.wakePauseId)
        assertEquals(ErrorSeverity.NETWORK_WARNING, state.errorSeverity)
        deadline.complete(Unit)
        // Only observe state. No queue lookup or reconnect should be needed to apply the timeout.
        waitUntil { state.wakePauseId == null }
        assertEquals(0, waiting())
        assertEquals(ErrorSeverity.NONE, state.errorSeverity)
        assertEquals("", state.errorMessage)
        assertTrue(state.wakeWordEnabled)
        assertTrue(muse.requests.isEmpty())
    }

    @Test fun expiryOfOneEntryKeepsThePauseUntilAllOtherCallsAreSettled() = runBlocking {
        val deadline = CompletableDeferred<Unit>()
        runtime.enqueuePendingEndCall(owner, FakeMuse.VM, "old", body("old").toByteArray(), autoFlush = false) {
            deadline.await()
        }
        endCall("new")
        val current = requireNotNull(state.wakePauseId)
        deadline.complete(Unit)
        waitUntil { waiting() == 1 }
        assertEquals(current, state.wakePauseId)
        assertEquals(ErrorSeverity.NETWORK_WARNING, state.errorSeverity)
        val link = open()
        register(link)
        waitUntil { waiting() == 0 }
        assertEquals(listOf(sent("new")), muse.requests)
        assertNull(state.wakePauseId)
        close(link)
    }

    @Test fun settlingLatestCallDoesNotUnpauseWhileOlderCleanupIsPending() = runBlocking {
        val link = open()
        register(link)
        endCall("unconfirmed")
        endCall("confirmed")
        muse.answer = { if (it == body("unconfirmed")) 503 to "" else 200 to FakeMuse.ENDED }
        runtime.flushPendingEndCalls(owner)
        assertEquals(1, waiting())
        assertNotNull(state.wakePauseId)
        assertEquals(ErrorSeverity.NETWORK_WARNING, state.errorSeverity)
        muse.answer = { 404 to "" }
        runtime.flushPendingEndCalls(owner)
        assertEquals(0, waiting())
        assertNull(state.wakePauseId)
        assertEquals(ErrorSeverity.NONE, state.errorSeverity)
        close(link)
    }

    @Test fun refusedEndCallResumesWakeAndIsNotRepeated() = runBlocking {
        val link = open()
        register(link)
        muse.answer = { 404 to "" }
        endCall("already-over")
        runtime.flushPendingEndCalls(owner)
        assertEquals(0, waiting())
        runtime.flushPendingEndCalls(owner)
        assertEquals(1, muse.requests.size)
        assertNull(state.wakePauseId)
        assertEquals("", state.errorMessage)
        assertTrue(state.wakeWordEnabled)
        close(link)
    }

    @Test fun endCallQueueReplacesDuplicatesAndKeepsTheNewestFour() = runBlocking {
        for (id in listOf("1", "2", "3", "2")) endCall(id)
        assertEquals(3, waiting())
        for (id in listOf("4", "5")) endCall(id)
        assertEquals(4, waiting())
        val link = open()
        register(link)
        waitUntil { waiting() == 0 }
        assertEquals(listOf("3", "2", "4", "5").map(::sent), muse.requests)
        close(link)
    }

    @Test fun previousOwnersCallsAndCardNeverReachTheNextOwner() = runBlocking {
        val ownerA = owner
        val linkA = open()
        register(linkA)
        runtime.executeDeviceCommand("display.card", JSONObject().put("text", "Aさんのメモ"), ownerA)
        assertEquals("Aさんのメモ", state.pinnedNotice)
        endCall("call-A")

        val ownerB = pair("B")
        assertNotEquals(ownerA, ownerB)
        assertFalse(state.linkConnected)
        assertEquals("", state.pinnedNotice)
        assertEquals("", state.errorMessage)
        assertEquals(0, waiting())
        endCall("late-A", ownerA)
        assertEquals("a late call from the previous owner is not queued", 0, waiting())
        register(linkA, "A", ownerA)
        assertFalse("the previous owner's session cannot register", state.linkConnected)

        val linkB = open()
        register(linkB, "B")
        endCall("call-B")
        runtime.flushPendingEndCalls(ownerA)
        assertEquals(1, waiting())
        runtime.flushPendingEndCalls(ownerB)
        assertEquals(listOf(sent("call-B")), muse.requests)
        close(linkA)
        assertTrue("closing the previous owner's session keeps the new link", state.linkConnected)
        close(linkB)
    }

    @Test fun remoteUnpairAsksForPairingAndEndsTheCall() = runBlocking {
        val link = open()
        register(link)
        runtime.executeDeviceCommand("display.card", JSONObject().put("text", "メモ"), owner)
        runtime.applyUiPreview("speaking")
        endCall("call-1")

        runtime.handleRemoteUnpair(store, owner)
        assertFalse(state.isPaired)
        assertFalse(state.linkConnected)
        assertEquals(CallPhase.IDLE, state.callPhase)
        assertEquals(ScreenStage.SETUP, state.effectiveStage)
        assertEquals(2, state.effectiveSetupStep)
        assertEquals(ErrorSeverity.AUTH_REQUIRED, state.errorSeverity)
        assertEquals("Muse側からペアリングが解除されました", state.errorMessage)
        assertEquals("", state.pinnedNotice)
        assertEquals(0, waiting())
        close(link)
        assertFalse(state.linkConnected)
    }

    @Test fun staleAuthFailureCannotEndTheCurrentOwnersChat() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val current = state.webChat!!
        runtime.handleAuthUnpaired("refresh_rejected", "expired")
        assertSame(current, state.webChat)
        runtime.endWebChat(current)
        close(link)
    }

    @Test fun replyDeadlineIsAnErrorButCallerCancellationIsNot() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        muse.holdChatOpen = true
        muse.answer = {
            if (muse.requests.last().startsWith("/chat/stream ")) 200 to """{"message_id":"mine","session_id":"main"}"""
            else 200 to "\n"
        }
        try {
            suspend fun waitForReply(deadline: Long) = link.session.webChat(
                note(), chat, { true }, {}, timeoutMs = deadline)
            val timeout = runCatching { waitForReply(350) }.exceptionOrNull()
            assertTrue("Expected IOException, got $timeout", timeout is java.io.IOException)
            val cancelled = runCatching { withTimeout(350) { waitForReply(5_000) } }.exceptionOrNull()
            assertTrue(cancelled is kotlinx.coroutines.CancellationException)
        } finally {
            runtime.endWebChat(chat)
            close(link)
        }
    }

    @Test fun deliveredVoiceSurvivesTheSubscriptionDeadline() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        val delivered = CompletableDeferred<WebChatReply>()
        muse.holdChatOpen = true
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/stream" -> 200 to """{"message_id":"mine","session_id":"main"}"""
                "/chat/subscribe" -> 200 to
                    """{"type":"event","event":"message.assistant","payload":{"message_id":"a","reply_to_message_id":"mine","display_text":"答え。[voice](sandbox://irodori/result.wav)"}}""" + "\n"
                "/fs/raw/irodori/result.wav" -> 200 to "sample".repeat(10)
                else -> 404 to ""
            }
        }
        try {
            withTimeout(5000) {
                val receive = async {
                    link.session.webChat(note(), chat, { true }, { delivered.complete(it) }, timeoutMs = 1000)
                }
                val reply = delivered.await()
                assertEquals("答え。", reply.text)
                receive.await()
                // A queued clip can still be consumed after the receive job is done.
                assertEquals("sample".repeat(10), String(reply.voices.single().single()))
            }
        } finally {
            runtime.endWebChat(chat)
            close(link)
        }
    }

    @Test fun laterCaptionAndAudioSurviveAQuietGapAfterProgress() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        val first = CompletableDeferred<Unit>()
        val shown = mutableListOf<String>()
        val heard = mutableListOf<String>()
        fun row(id: String, text: String) =
            """{"type":"event","event":"message.assistant","payload":{"message_id":"$id","reply_to_message_id":"mine","display_text":"$text"}}""" + "\n"
        muse.holdChatOpen = true
        muse.answer = {
            when (muse.requests.last().substringBefore(' ')) {
                "/chat/stream" -> 200 to """{"message_id":"mine","session_id":"main"}"""
                "/chat/subscribe" -> 200 to row("first", "調べてみるね。")
                "/fs/raw/irodori/result.wav" -> 200 to "sample".repeat(10)
                else -> 404 to ""
            }
        }
        val job = async {
            runtime.chatWithMuse(chat, note()) { reply ->
                shown += reply.text
                for (voice in reply.voices) heard += String(voice.single())
                first.complete(Unit)
            }
        }
        try {
            withTimeout(5000) { first.await() }
            delay(5_000)
            assertTrue(job.isActive)
            checkNotNull(muse.finishChat)(row("answer", "答え。[voice](sandbox://irodori/result.wav)"))
            withTimeout(5000) { job.await() }
            assertEquals(listOf("調べてみるね。", "答え。"), shown)
            assertEquals(listOf("sample".repeat(10)), heard)
            assertEquals(1, muse.requests.count { it.startsWith("/chat/stream ") })
        } finally {
            job.cancelAndJoin()
            runtime.endWebChat(chat)
            close(link)
        }
    }

    @Test fun anEmptySubscriptionIsNotATextOnlyReply() = runBlocking {
        runtime.attachStoreForTest(store, initialState = state.copy(hasMicPermission = true))
        val link = open()
        register(link)
        assertTrue(runtime.startWebChat())
        val chat = state.webChat!!
        muse.answer = {
            if (muse.requests.last().startsWith("/chat/stream ")) 200 to """{"message_id":"mine","session_id":"main"}"""
            else 200 to "\n"
        }
        try {
            val failure = runCatching { withTimeout(5000) { runtime.chatWithMuse(chat, note()) } }.exceptionOrNull()
            assertTrue("Expected IOException, got $failure", failure is java.io.IOException)
            assertEquals(1, muse.requests.count { it.startsWith("/chat/stream ") })
        } finally {
            runtime.endWebChat(chat)
            close(link)
        }
    }

    @Test fun rejectedTokenOfThePreviousOwnerKeepsTheNewPairing() {
        val ownerA = owner
        val ownerB = pair("B")
        assertFalse(store.unpairIfOwner(ownerA))
        runtime.handleAuthUnpaired("refresh_rejected", "拒否されました")
        assertTrue(state.isPaired)
        assertEquals(ownerB, state.pairedOwnerKey)
        assertNotEquals(ErrorSeverity.AUTH_REQUIRED, state.errorSeverity)
    }
}
