package dev.hndr.echomuse.service

import dev.hndr.echomuse.household.TestHome
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.SavedPairing
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DuoChatSessionTest {
    @get:Rule val files = TemporaryFolder()
    private val servers = List(2) { FakeMuse() }
    private lateinit var duo: DuoChatSession
    private val roots = listOf("u-a", "u-b")

    @Before fun setup() {
        val accounts = listOf("A", "B").map { name ->
            PairingAccount(files.newFolder(name)).apply {
                store.saveNewPairing(SavedPairing(
                    accessToken = "access", refreshToken = "refresh", tokenType = "device",
                    username = name, apiUrl = "", apiUrlV2 = "", noiseHost = "",
                    accessTokenSavedAt = 0, sdkTokenHint = "", nodeId = identity.setupNodeId,
                ))
                rememberName(name)
            }
        }
        val threads = DuoThreads(accounts.map { it.store.loadPairing()!!.pairingId })
        duo = DuoChatSession(accounts, threads, files.root, "温泉")
        servers.forEachIndexed { i, server -> replies(server, threads.ids[i], i) }
    }

    @After fun close() = servers.forEach { it.close() }

    private fun replies(server: FakeMuse, id: String, index: Int) {
        var posts = 0
        var subscribed = false
        fun receipt(n: Int) = "${roots[index]}-$n"
        fun row(role: String, message: String, text: String, root: String) = """
            {"payload":{"role":"$role","session_id":"$id","is_thread":true,"message_id":"$message",
            "chat_context":{"device_id":"gadget-112233"},"metadata":{"root_message_execution_id":"$root"},
            "display_text":"$text","display_text_ready":true,"status":"completed"}}
        """.trimIndent()
        server.answer = {
            when (server.requests.last().substringBefore(' ')) {
                "/chat/stream" -> {
                    posts++
                    200 to """{"session_id":"$id","is_thread":true,"message_id":"${receipt(posts)}"}"""
                }
                "/chat/subscribe" -> if (posts == 0) 404 to "" else {
                    val n = if (!subscribed) posts else posts + 1
                    subscribed = true
                    200 to """
                        {"type":"event","event":"message.user","payload":{"session_id":"$id","message_id":"${receipt(n)}","display_text":"私も行こう"}}
                        {"type":"event","event":"message.assistant","payload":{"session_id":"$id","message_id":"a-$n","reply_to_message_id":"${receipt(n)}","display_text":"先行字幕"}}
                    """.trimIndent()
                }
                "/chat/history?session_id=$id&limit=100" -> 200 to """{"chat_events":[
                    ${row("user", receipt(posts), "", "bound")},
                    ${row("assistant", "wrong", "関係ない会話", "other")},
                    ${row("assistant", "a-$posts", "返信$index-$posts [[hatch_widget:[voice](sandbox://irodori/hidden.wav)]] [voice](sandbox://irodori/a.wav)", "bound")}
                ]}"""
                else -> 404 to ""
            }
        }
    }

    private fun links(test: suspend (List<LinkSession>) -> Unit) = runBlocking {
        val pair = servers.mapIndexed { i, muse -> muse.session("vm-$i") { true } }
        withTimeout(40_000) {
            withDuoGuest(pair[0]) {
                withDuoGuest(pair[1]) {
                    duo.prepare(pair)
                    test(pair)
                }
            }
        }
        assertFalse(pair.any { it.isReadyAndOpen })
    }

    private fun posts(index: Int) = servers[index].requests.filter { it.startsWith("/chat/stream ") }
        .map { JSONObject(it.substringAfter(' ')) }

    @Test fun twoDevicesDriveSeparateLinksAndNeverExchangeVmFiles() = links { pair ->
        coroutineScope {
            val home = TestHome(this)
            for (i in 0..1) {
                val participant = DuoParticipant(pair[i], duo.threads.owners[i])
                home.devices[i].responder = { turn, previous, wav ->
                    participant.reply(i, duo.threads.ids[i], turn >= 2, previous.ifEmpty { "温泉" }, wav, { true }).text
                }
            }
            home.start(102)
            while (home.ends.any { it.active }) delay(1)
            assertEquals(listOf(51, 51), home.devices.map { it.turns.size })
            assertTrue(home.packets.isEmpty())
            assertTrue(home.devices.all { it.failures.isEmpty() })
            assertEquals("返信0-1", posts(1).first().getString("message"))
            assertEquals("返信1-50", posts(0).last().getString("message"))
        }
    }

    @Test fun alternatesWithoutLeakingAttachmentsOrReplayingRecordings() = links { pair ->
        repeat(102) { n ->
            val reply = duo.turn(pair, if (n == 1) byteArrayOf(1, 2, 3) else null) { true }
            assertEquals(n % 2, reply.speaker)
            assertEquals("返信${n % 2}-${n / 2 + 1}", reply.text)
            assertEquals(listOf("a.wav"), reply.files)
            if (n == 0) assertNull(DuoThreads.previous(files.root, duo.threads.owners))
        }
        for (i in 0..1) {
            val sent = posts(i)
            assertEquals(51, sent.size)
            assertTrue(sent.all { it.getString("session_id") == duo.threads.ids[i] })
            assertTrue(sent.none { it.toString().contains("sandbox") || it.toString().contains("先行字幕") ||
                it.toString().contains("関係ない会話") })
            assertEquals(i, sent.count { it.has("items") })
        }
        assertTrue(posts(0)[0].getString("message").contains("温泉"))
        assertTrue(posts(1)[0].getString("message").contains("返信0-1"))
        assertTrue(posts(0)[1].getString("message").contains("私も行こう"))
        assertTrue(posts(0)[1].getString("message").contains("返信1-1"))
        assertFalse(posts(0)[2].getString("message").contains("私も行こう"))
        val saved = files.root.listFiles()!!.single { it.name.startsWith("duo-") }.readText()
        assertFalse(saved.contains("返信") || saved.contains("私も行こう"))
    }

    @Test fun firstReplyAlreadyInHistoryDoesNotWaitForTheLiveSubscriptionToClose() = links { pair ->
        val server = servers[0]
        val original = server.answer
        server.holdChatOpen = true
        server.answer = { body ->
            if (server.requests.last().startsWith("/chat/subscribe ") && posts(0).isNotEmpty())
                200 to "\n"
            else original(body)
        }
        val reply = withTimeout(8_000) { duo.turn(pair, null) { true } }
        assertEquals("返信0-1", reply.text)
        assertEquals(listOf("a.wav"), reply.files)
        assertEquals(1, posts(0).size)
        assertTrue(server.requests.none { it.startsWith("/fs/") })
    }

    @Test fun resumeFollowsThePairEvenWhenTheSelectedAccountChanges() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val owners = duo.threads.owners.reversed()
        val previous = DuoThreads.previous(files.root, owners)!!
        assertEquals(duo.threads.ids.reversed(), previous.ids)
        assertNull(DuoThreads.previous(files.root, listOf(owners[0], "C")))
        val reversed = DuoChatSession(duo.accounts.reversed(), previous, files.root, null)
        reversed.prepare(pair.reversed())
        assertEquals(1, reversed.next)
        reversed.turn(pair.reversed(), null) { true }
        assertTrue(posts(0).last().getString("message").contains("返信1-1"))
        assertThrows(DuoProblem::class.java) { previous.bind(listOf("new", "vm-0")) }
        servers[1].answer = { 404 to "" }
        assertTrue(runCatching { reversed.prepare(pair.reversed()) }.exceptionOrNull() is DuoProblem)
        assertEquals(1, posts(1).size)
    }

    @Test fun wrongReceiptOrExpiredOwnerNeverForwardsOrRetries() = links { pair ->
        assertTrue(runCatching { duo.turn(pair, null) { false } }.isFailure)
        assertTrue(posts(0).isEmpty())
        servers[0].answer = { body ->
            if (body.contains("message")) 200 to """{"session_id":"main","message_id":"wrong"}"""
            else 404 to ""
        }
        assertTrue(runCatching { duo.turn(pair, null) { true } }.isFailure)
        assertEquals(1, posts(0).size)
        assertTrue(posts(1).isEmpty())
        assertNull(DuoThreads.previous(files.root, duo.threads.owners))
    }

    @Test fun interruptedUploadClearsPendingRelayButKeepsThePair() {
        val threads = duo.threads
        threads.bind(listOf("vm-0", "vm-1"))
        threads.ids.forEach { threads.accepted(files.root, ChatReceipt("id", it, isThread = true)) }
        threads.sending(files.root)
        val restored = DuoThreads.previous(files.root, threads.owners)!!
        assertNull(restored.last)
        assertEquals(threads.ids, restored.ids)
        assertThrows(DuoProblem::class.java) { threads.bind(listOf("vm-0", "vm-0")) }
    }

    @Test fun participationIsOptInAndLeavingDiscardsBufferedMicrophoneFrames() {
        val chat = WebChatSession(duo.threads.owners[0], duo = duo)
        assertNull(chat.listen())
        chat.participate(true)
        val first = chat.listen()!!
        chat.offer(shortArrayOf(1))
        chat.participate(false)
        assertTrue(first.tryReceive().isClosed)
        assertNull(chat.listen())
        chat.participate(true)
        val second = chat.listen()!!
        assertTrue(second.tryReceive().isFailure)
        chat.stop()
        assertTrue(second.tryReceive().isClosed)
        chat.participate(true)
        assertFalse(chat.participating)
        assertNull(chat.listen())
    }

    @Test fun muteBeforeUploadDropsTheNoteWithoutSendingATextOrRecording() = links { pair ->
        val rejected = runCatching {
            duo.turn(pair, byteArrayOf(1, 2), mayUpload = { false }) { true }
        }
        assertTrue(rejected.isFailure)
        assertTrue(posts(0).isEmpty() && posts(1).isEmpty())
    }
}
