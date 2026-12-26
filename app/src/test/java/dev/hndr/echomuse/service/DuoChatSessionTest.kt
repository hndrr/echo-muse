package dev.hndr.echomuse.service

import dev.hndr.echomuse.household.PendingHouseholdTurn
import dev.hndr.echomuse.household.TestHome
import dev.hndr.echomuse.ui.finishDuoPlayback
import dev.hndr.echomuse.ui.interruptDuoPlayback
import dev.hndr.echomuse.ui.loadDuoThreads
import dev.hndr.echomuse.ui.nextDuoRecording
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.SavedPairing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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

    @Test fun bothSpeakersCanUseMp3WithoutANotification() = links { pair ->
        for (server in servers) {
            val original = server.answer
            server.answer = { body ->
                val (code, data) = checkNotNull(original(body))
                code to data.replace("irodori/a.wav", "irodori/a.mp3")
            }
        }
        for (speaker in 0..1) {
            val reply = duo.turn(pair, null) { true }
            assertEquals(listOf("a.mp3"), reply.files)
            assertEquals("返信${speaker}-1", reply.text)
            val message = posts(speaker).single().getString("message")
            assertTrue(message.contains("MP3"))
            assertFalse(message.contains("sandbox:"))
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
            val prompts = sent.map { it.getString("message") }
            assertTrue(prompts.first().startsWith("キャラトークです。"))
            assertTrue(prompts.drop(1).all { it.startsWith(DUO_CONTINUATION) && !it.contains("話者名") })
            assertTrue(prompts.none { it.contains("読み上げ不要") })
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

    private fun completed(index: Int, receipt: String = "${roots[index]}-1") =
        """{"type":"event","event":"task.status","payload":{"session_id":"${duo.threads.ids[index]}","reply_to_message_id":"$receipt","status":"completed"}}""" + "\n"

    private fun completedCaption(index: Int) =
        """{"type":"event","event":"message.assistant","payload":{"session_id":"${duo.threads.ids[index]}","message_id":"a-1","reply_to_message_id":"${roots[index]}-1","display_text":"返信$index-1"}}""" +
            "\n" + completed(index)

    private fun String.withoutVoice() = replace(" [voice](sandbox://irodori/a.wav)", "")

    @Test fun truncatedPreviousFileLetsAFreshTalkPostExactlyOnceToEachSide() = links { pair ->
        val prior = DuoThreads(duo.threads.owners)
        prior.bind(duo.threads.vms)
        prior.accepted(files.root, ChatReceipt("old", prior.ids[0], isThread = true))
        prior.sending(files.root)
        val target = files.root.listFiles()!!.single { it.name.startsWith("duo-") }
        val broken = target.readText().dropLast(1)
        target.writeText(broken)
        repeat(2) { duo.turn(pair, null) { true } }
        assertEquals(duo.threads.ids, restored().threads.ids)
        assertEquals(1, restored().threads.choices.size)
        assertEquals(broken, files.root.listFiles()!!.single { it.name.endsWith(".bak") }.readText())
        assertEquals(listOf(1, 1), pair.indices.map { posts(it).size })
    }

    @Test fun householdCaptionWithoutFinalTextOffersANewTalkWithoutReposting() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val server = servers[1]
        val original = server.answer
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to if (json.contains("先行字幕")) completed(1) else json.withoutVoice()
        }
        val ack = checkNotNull(duo.threads.last)
        val pending = PendingHouseholdTurn("${java.util.UUID.randomUUID()}/3/1",
            java.util.UUID.randomUUID().toString(), duo.threads.ids[1], pair[1].vmId, false, ack)
        val failure = runCatching {
            pending.recover(pair[1], DuoParticipant(pair[1], duo.threads.owners[1]), 1) { true }
        }.exceptionOrNull() as DuoProblem
        assertEquals("返信を確認できません。時間をおいて再開するか、新しい対談を始めてください。", failure.explanation)
        assertEquals(listOf(1, 1), pair.indices.map { posts(it).size })
    }

    @Test fun statusWithoutBodyNeverCertifiesAnUnchangingProgressCaption() = links { pair ->
        duo.turn(pair, null) { true }
        val server = servers[1]
        val original = server.answer
        var reads = 0
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> completed(1)
                json.contains("chat_events") -> {
                    reads++
                    json.withoutVoice().replace("返信1-1", "確認中です")
                }
                else -> json
            }
        }
        assertTrue(runCatching { duo.turn(pair, null) { true } }.exceptionOrNull() is DuoProblem)
        assertTrue(reads >= 2)
        assertNull(restored().threads.completedHash)
        assertNull(duo.unpresented)
        assertTrue(runCatching { duo.turn(pair, null) { true } }.isFailure)
        val failure = runCatching { restored().prepare(pair) }.exceptionOrNull() as DuoProblem
        assertTrue(failure.explanation.contains("新しく始める"))
        assertNull(restored().threads.completedHash)
        assertEquals(1, posts(0).size)
        assertEquals(1, posts(1).size)
    }

    @Test fun legacyCaptionProofCannotAuthorizeAStaleProgressRow() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val file = files.root.listFiles()!!.single { it.name.startsWith("duo-") }
        val legacy = JSONObject(file.readText())
        val receipt = checkNotNull(duo.threads.last)
        val raw = "${receipt.sessionId}\u0000${receipt.messageId}\u0000途中".toByteArray()
        val hash = java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(raw))
        val server = servers[1]
        val original = server.answer
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to if (json.contains("先行字幕")) completed(1) else json.withoutVoice().replace("返信1-1", "途中")
        }
        for (oldHash in listOf(hash, null)) {
            file.writeText(legacy.put("completedHash", oldHash).put("textConfirmed", true).toString())
            val retry = restored()
            assertTrue(runCatching { retry.prepare(pair) }.exceptionOrNull() is DuoProblem)
            assertNull(retry.unpresented)
        }
        assertEquals(1, posts(0).size)
        assertEquals(1, posts(1).size)
    }

    @Test fun legacyTwoSlotFileMigratesWithoutDroppingAnyUnfinishedTalkOrSavingAnAbortedSend() {
        val older = duo.threads
        older.bind(listOf("vm-0", "vm-1"))
        older.ids.forEach { older.accepted(files.root, ChatReceipt("old", it, isThread = true)) }
        val file = files.root.listFiles()!!.single { it.name.startsWith("duo-") }
        val original = JSONObject(file.readText())
        fun fresh() = DuoThreads(older.owners).apply {
            bind(older.vms)
            accepted(files.root, ChatReceipt("first", ids[0], isThread = true))
        }
        val second = fresh()
        second.sending(files.root)
        val legacy = JSONObject(file.readText()).apply {
            remove("others")
            put("earlier", original)
        }.toString()
        file.writeText(legacy)
        assertEquals(listOf(second.ids, older.ids), restored().threads.choices.map { it.ids })
        val third = fresh()
        var checks = 0
        assertThrows(RecordingDiscarded::class.java) {
            third.sending(files.root, withVoice = true) { if (++checks == 2) throw RecordingDiscarded() }
        }
        assertEquals(legacy, file.readText())
        third.sending(files.root)
        third.accepted(files.root, ChatReceipt("third", third.ids[1], isThread = true))
        third.markPresented(files.root)
        val choices = restored().threads.choices
        assertEquals(listOf(third.ids, second.ids, older.ids), choices.map { it.ids })
        assertEquals(second.pending, choices[1].pending)
        assertEquals(older.last, choices[2].last)
        assertFalse(choices[2].presented)
    }

    @Test fun findingTheLatestReceiptWithoutItsReplyKeepsTheEarlierConversation() = links { pair ->
        val earlier = DuoThreads(duo.threads.owners)
        earlier.bind(duo.threads.vms)
        earlier.ids.forEach { earlier.accepted(files.root, ChatReceipt("old", it, isThread = true)) }
        earlier.markPresented(files.root)
        duo.turn(pair, null) { true }
        val marker = java.util.UUID.randomUUID().toString()
        duo.threads.sending(files.root, marker)
        val server = servers[1]
        val original = server.answer
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to json.replace("\"display_text\":\"\"", "\"display_text\":\"${duoMarker(marker)}\"")
                .withoutVoice().replace("返信1-0", "途中")
        }
        assertTrue(runCatching { restored().prepare(pair) }.exceptionOrNull() is DuoProblem)
        val saved = restored().threads
        assertEquals("u-b-0", saved.last?.messageId)
        assertEquals(earlier.ids, saved.earlier?.ids)
        assertEquals(true, saved.earlier?.presented)
        assertTrue(posts(1).isEmpty())
    }

    @Test fun anotherFreshTalkNeverErasesAPreviousLookup() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        duo.markPresented()
        val original = duo.threads
        val attempts = List(3) {
            DuoThreads(original.owners).also { fresh ->
                fresh.bind(original.vms)
                fresh.accepted(files.root, ChatReceipt("new-$it", fresh.ids[0], isThread = true))
                fresh.sending(files.root)
            }
        }
        val saved = files.root.listFiles()!!.single { it.name.startsWith("duo-") }.readText()
        for (attempt in attempts) assertTrue(saved.contains(checkNotNull(attempt.pending)))
        assertTrue(saved.contains(original.ids.first()))
        val reversed = checkNotNull(DuoThreads.previous(files.root, original.owners.reversed())).choices
        assertEquals((attempts.reversed() + original).map { it.ids.reversed() }, reversed.map { it.ids })
        val middle = reversed[1]
        middle.accepted(files.root, ChatReceipt("recovered", middle.ids[middle.speaker], isThread = true))
        middle.markPresented(files.root)
        val after = restored().threads.choices
        assertEquals(attempts.reversed().map { it.ids }, after.map { it.ids })
        assertEquals(listOf(attempts[2].pending, null, attempts[0].pending), after.map { it.pending })
        assertEquals("recovered", after[1].last?.messageId)
        assertTrue(after[1].presented)
    }

    @Test fun anOverlongParticipantRecordingIsDiscardedBeforeTheNextPost() = links { pair ->
        val session = WebChatSession(duo.threads.owners[0], duo = duo)
        session.participate(true)
        val failure = runCatching {
            val recording = session.nextDuoRecording(MutableStateFlow(false), { true }) {
                val note = dev.hndr.echomuse.audio.MuseVoiceNote()
                val frame = ShortArray(640) { 32 }
                repeat(450) { note.push(frame, true)?.let { return@nextDuoRecording it } }
                null
            }
            duo.turn(pair, recording?.wav) { true }
        }
        assertTrue(failure.exceptionOrNull() is dev.hndr.echomuse.audio.MuseVoiceNote.TooLong)
        assertTrue(posts(0).isEmpty() && posts(1).isEmpty())
        assertNull(duo.threads.pending)
    }

    @Test fun firstStatusWithoutABodyCanRecoverItsExactCaptionFromReplay() = links { pair ->
        val server = servers[0]
        val original = server.answer
        server.holdChatOpen = true
        var opens = 0
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                !json.contains("先行字幕") -> json.withoutVoice()
                ++opens == 1 -> completed(0)
                else -> completedCaption(0)
            }
        }
        val reply = withTimeout(8_000) { duo.turn(pair, null) { true } }
        assertEquals(DuoReply(0, "返信0-1", emptyList()), reply)
        assertEquals(1, posts(0).size)
    }

    @Test fun missedFirstCompletionRechecksTheReceiptWithoutRepostingOrWaitingTwoMinutes() = links { pair ->
        val server = servers[0]
        val original = server.answer
        var opens = 0
        server.holdChatOpen = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                !json.contains("先行字幕") -> json.withoutVoice()
                ++opens == 1 -> "\n"
                else -> completedCaption(0)
            }
        }
        val reply = withTimeout(10_000) { duo.turn(pair, null) { true } }
        assertEquals(DuoReply(0, "返信0-1", emptyList()), reply)
        assertEquals(1, posts(0).size)
        assertTrue(posts(1).isEmpty())
    }

    @Test fun failedFirstHistoryReadDoesNotLoseAFinishedReplyOnAQuietStream() = failedFirstRead(open = true)

    @Test fun eofAfterAFailedFirstReadStillChecksTheReceipt() = failedFirstRead(open = false)

    private fun failedFirstRead(open: Boolean) = links { pair ->
        val server = servers[0]
        val original = server.answer
        var reads = 0
        server.holdChatOpen = open
        server.answer = { body ->
            val reply = checkNotNull(original(body))
            when {
                reply.second.contains("先行字幕") -> 200 to "\n"
                reply.second.contains("chat_events") && ++reads == 1 -> 503 to ""
                else -> reply
            }
        }
        val reply = withTimeout(10_000) { duo.turn(pair, null) { true } }
        assertEquals(DuoReply(0, "返信0-1", listOf("a.wav")), reply)
        assertTrue(reads >= 2)
        assertEquals(1, posts(0).size)
        assertTrue(posts(1).isEmpty())
    }

    @Test fun emptyOpeningHistoryCanStillRecoverAReplayedStatusWithoutPosting() = links { pair ->
        val server = servers[0]
        val original = server.answer
        var subscriptions = 0
        var reads = 0
        server.holdChatOpen = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> if (++subscriptions == 1) "\n" else completedCaption(0)
                json.contains("chat_events") && ++reads == 1 -> """{"chat_events":[]}"""
                else -> json.withoutVoice()
            }
        }
        assertEquals(DuoReply(0, "返信0-1", emptyList()), withTimeout(10_000) { duo.turn(pair, null) { true } })
        assertEquals(1, posts(0).size)
        assertEquals(2, subscriptions)
        assertTrue(reads >= 2)
    }

    @Test fun slowHistoryHasItsOwnDeadlineAfterReplayingAStatusOnResume() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val server = servers[1]
        val original = server.answer
        var reads = 0
        server.holdChatOpen = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> {
                    // The replay and three slow history reads cannot fit one 5s deadline.
                    if (reads == 1) Thread.sleep(2400)
                    completedCaption(1)
                }
                json.contains("chat_events") -> {
                    Thread.sleep(800)
                    if (++reads <= 2) json.withoutVoice().replace("返信1-1", "途中") else json.withoutVoice()
                }
                else -> json
            }
        }
        val retry = restored()
        withTimeout(10_000) { retry.prepare(pair) }
        assertEquals(DuoReply(1, "返信1-1", emptyList()), retry.unpresented)
        assertNotNull(restored().threads.completedHash)
        assertTrue(reads >= 3)
        assertEquals(1, posts(0).size)
        assertEquals(1, posts(1).size)
    }

    @Test fun historyProgressKeepsTheOriginalSubscriptionOpenForASlowFirstAnswer() = links { pair ->
        val server = servers[0]
        val original = server.answer
        val ready = java.util.concurrent.atomic.AtomicBoolean()
        val snapshot = CompletableDeferred<Unit>()
        server.holdChatOpen = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> "\n"
                json.contains("chat_events") && !ready.get() -> {
                    snapshot.complete(Unit)
                    json.withoutVoice().replace("返信0-1", "調べるね。")
                }
                else -> json
            }
        }
        coroutineScope {
            val turn = async { duo.turn(pair, null) { true } }
            withTimeout(5_000) { snapshot.await() }
            // A read-only replay may open a second stream. The original must still be listening.
            val live = checkNotNull(server.finishChat)
            delay(10_000)
            assertTrue(turn.isActive)
            ready.set(true)
            val id = duo.threads.ids[0]
            live("""{"type":"event","event":"message.assistant","payload":{"session_id":"$id","message_id":"a-1","reply_to_message_id":"u-a-1","display_text":"返信0-1 [voice](sandbox://irodori/a.wav)"}}""" +
                "\n" + completed(0))
            assertEquals(DuoReply(0, "返信0-1", listOf("a.wav")), withTimeout(5_000) { turn.await() })
        }
        assertEquals(1, posts(0).size)
        assertTrue(posts(1).isEmpty())
        assertTrue(server.requests.none { it.startsWith("/fs/") })
    }

    @Test fun firstHistoryRecheckFindsTheReplacementLinkEvenWhenBothStreamsStayQuiet() = links { pair ->
        val server = servers[0]
        val original = server.answer
        var first = true
        server.holdChatOpen = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> "\n"
                json.contains("chat_events") && first -> {
                    first = false
                    json.withoutVoice().replace("返信0-1", "調べるね。")
                }
                else -> json
            }
        }
        val reply = withTimeout(10_000) { duo.turn(pair, null) { true } }
        assertEquals(DuoReply(0, "返信0-1", listOf("a.wav")), reply)
        assertEquals(1, posts(0).size)
        assertTrue(server.requests.none { it.startsWith("/fs/") })
    }

    @Test fun statusAloneCannotPersistTheOpeningSnapshotEvenIfHistoryLags() = links { pair ->
        var opens = 0
        duo.turn(pair, null) { true }
        val server = servers[1]
        val original = server.answer
        val snapshot = CompletableDeferred<Unit>()
        var reads = 0
        server.holdChatOpen = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> if (++opens == 1) "\n" else completedCaption(1)
                json.contains("chat_events") && ++reads <= 2 -> {
                    snapshot.complete(Unit)
                    json.withoutVoice().replace("返信1-1", "調べるね。")
                }
                else -> json.withoutVoice()
            }
        }
        coroutineScope {
            val turn = async { duo.turn(pair, null) { true } }
            withTimeout(5_000) { snapshot.await() }
            checkNotNull(server.finishChat)(completed(1))
            assertEquals(DuoReply(1, "返信1-1", emptyList()), withTimeout(8_000) { turn.await() })
        }
        assertNotNull(restored().threads.completedHash)
        server.holdChatOpen = false
        val retry = restored()
        retry.prepare(pair)
        assertEquals("返信1-1", retry.unpresented?.text)
        assertEquals(1, posts(1).size)
        assertEquals(1, posts(0).size)
    }

    @Test fun replayedStatusRechecksHistoryBeforeSavingTheCaption() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val server = servers[1]
        val original = server.answer
        var reads = 0
        var status = completedCaption(1)
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> status
                json.contains("chat_events") && ++reads == 1 -> json.withoutVoice().replace("返信1-1", "調べるね。")
                else -> json.withoutVoice()
            }
        }
        val retry = restored()
        retry.prepare(pair)
        assertEquals("返信1-1", retry.unpresented?.text)
        assertNotNull(restored().threads.completedHash)
        status = "\n"
        val again = restored()
        again.prepare(pair)
        assertEquals(retry.unpresented, again.unpresented)
        assertEquals(1, posts(1).size)
    }

    @Test fun aStaleSavedHashCanBeRepairedOnlyWithMatchingCompletionEvidence() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        duo.threads.confirmText(files.root, checkNotNull(duo.threads.last), "stale")
        val server = servers[1]
        val original = server.answer
        var status = completed(1, "other")
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to if (json.contains("先行字幕")) status else json.withoutVoice()
        }
        assertTrue(runCatching { restored().prepare(pair) }.exceptionOrNull() is DuoProblem)
        assertEquals("stale", restored().threads.completedHash)
        status = completedCaption(1)
        val retry = restored()
        retry.prepare(pair)
        assertEquals("返信1-1", retry.unpresented?.text)
        assertNotNull(restored().threads.completedHash)
        assertNotEquals("stale", restored().threads.completedHash)
        assertEquals(1, posts(1).size)
        assertEquals(1, posts(0).size)
    }

    @Test fun aQuietFirstHistoryCaptionAloneCannotAuthorizeForwarding() = links { pair ->
        val server = servers[0]
        val original = server.answer
        server.holdChatOpen = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to if (json.contains("先行字幕")) "\n" else json.withoutVoice()
        }
        // Exercise the receive deadline without waiting the production two minutes.
        val chat = WebChatSession(duo.threads.owners[0], sideSessionId = duo.threads.ids[0])
        val input = ChatInput.Relay("温泉", null, {}, { _, _ -> fail("Silence is not completion") }) {}
        val error = runCatching {
            pair[0].webChat(input, chat, { true }, {}, timeoutMs = 7_000)
        }.exceptionOrNull()
        assertTrue(error is java.io.IOException)
        assertEquals("Chat reply timed out", error?.message)
        assertNull(duo.unpresented)
        assertEquals(1, posts(0).size)
        assertTrue(posts(1).isEmpty())
    }

    @Test fun relayWaitsThroughProgressAndPicksUpTheReplacementVoiceLink() = links { pair ->
        val server = servers[0]
        val id = duo.threads.ids.first()
        val original = server.answer
        val done = java.util.concurrent.atomic.AtomicBoolean()
        fun row(text: String) = """{"type":"event","event":"message.assistant","payload":{"session_id":"$id","message_id":"a-1","reply_to_message_id":"u-a-1","display_text":"$text"}}""" + "\n"
        server.holdChatOpen = true
        server.answer = { body ->
            val path = server.requests.last()
            when {
                path.startsWith("/chat/subscribe ") && posts(0).isNotEmpty() -> 200 to row("調べるね。")
                path.startsWith("/chat/history?") && !done.get() ->
                    200 to checkNotNull(original(body)).second.replace("返信0-1", "調べるね。").replace(" [voice](sandbox://irodori/a.wav)", "")
                else -> original(body)
            }
        }
        coroutineScope {
            val turn = async { duo.turn(pair, null) { true } }
            withTimeout(5000) { while (server.finishChat == null) delay(10) }
            delay(16_000) // Longer than the ordinary web-chat idle fallback.
            assertTrue(turn.isActive)
            done.set(true)
            checkNotNull(server.finishChat)(row("返信0-1 [voice](sandbox://irodori/a.wav)"))
            val reply = withTimeout(5000) { turn.await() }
            assertEquals("返信0-1", reply.text)
            assertEquals(listOf("a.wav"), reply.files)
            assertFalse(server.requests.any { it.startsWith("/fs/") })
        }
    }

    @Test fun aLostReceiptDoesNotMakeAnIntermediateHistoryRowTheAnswer() = links { pair ->
        duo.turn(pair, null) { true }
        val marker = java.util.UUID.randomUUID().toString()
        duo.threads.sending(files.root, marker)
        val resumed = restored()
        val server = servers[1]
        val original = server.answer
        server.answer = { body ->
            val (status, response) = checkNotNull(original(body))
            val rows = response.replace("\"display_text\":\"\"", "\"display_text\":\"${duoMarker(marker)}\"")
            status to rows.replace("返信1-0", "調べるね。")
                .replace(" [voice](sandbox://irodori/a.wav)", "")
        }
        assertTrue(runCatching { resumed.prepare(pair) }.exceptionOrNull() is DuoProblem)
        assertNull(resumed.unpresented)
        assertEquals("u-b-0", restored().threads.last?.messageId)
        assertTrue(posts(1).isEmpty())
        val retry = restored()
        server.answer = { body ->
            if (server.requests.last().startsWith("/chat/subscribe ")) 200 to "\n" else original(body)
        }
        retry.prepare(pair)
        assertEquals("返信1-0", retry.unpresented?.text)
        assertEquals(listOf("a.wav"), retry.unpresented?.files)
        assertTrue(posts(1).isEmpty())
    }

    @Test fun shortAndLegacyPromptsKeepTheMarkerOutOfTranscripts() {
        val id = "example"
        val legacy = "（読み上げ不要の送信識別子 $id）"
        for (text in listOf("ふたりトークです。長い説明\n$legacy", "キャラトークです。説明\n${duoMarker(id)}",
                "$DUO_CONTINUATION\n相手の発言「例」\n${duoMarker(id)}")) {
            assertNull(duoTranscript(text))
            assertEquals("賛成です", duoTranscript("$text 賛成です"))
            val row = JSONObject().put("role", "user").put("session_id", "s").put("is_thread", true)
                .put("chat_context", JSONObject().put("device_id", "d")).put("message_id", "m")
                .put("display_text", "$text 賛成です")
            val history = JSONObject().put("chat_events", org.json.JSONArray().put(row))
            assertEquals("賛成です", findDuoUser(history, "d", "s", id, null)?.transcript)
            assertNull(findDuoUser(history, "d", "s", "different", null))
        }
    }

    @Test fun strippedPromptNeverForwardsAnInternalMarkerAsSpeech() = links { pair ->
        val server = servers[0]
        val original = server.answer
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to json.replace("私も行こう", duoMarker("internal"))
        }
        val reply = duo.turn(pair, byteArrayOf(1)) { true }
        assertNull(reply.transcript)
        duo.turn(pair, null) { true }
        assertFalse(posts(1).single().getString("message").contains("internal"))
    }

    @Test fun revocationDuringCheckpointReplacementRestoresTheLastReceipt() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        duo.markPresented()
        val last = restored().threads.last
        val failure = runCatching {
            duo.turn(pair, byteArrayOf(1), mayUpload = { restored().threads.pending == null }) { true }
        }
        assertTrue(failure.exceptionOrNull() is RecordingDiscarded)
        assertEquals(1, posts(0).size)
        for (session in listOf(duo, restored())) {
            assertNull(session.threads.pending)
            assertEquals(last, session.threads.last)
            assertTrue(session.threads.presented)
        }
        duo.turn(pair, null) { true }
        assertTrue(posts(0).last().getString("message").contains("返信1-1"))
    }

    @Test fun terminalCaptionCanBeRestoredWithoutStoringTextOrAuthorizingTheNextReceipt() = links { pair ->
        duo.turn(pair, null) { true }
        val server = servers[1]
        val original = server.answer
        val id = duo.threads.ids[1]
        server.answer = { body ->
            val (status, response) = checkNotNull(original(body))
            val result = when {
                response.contains("先行字幕") -> response.replace("先行字幕", "返信1-1") + "\n" +
                    """{"type":"event","event":"task.status","payload":{"session_id":"$id","reply_to_message_id":"u-b-1","status":"completed"}}"""
                else -> response.replace(" [voice](sandbox://irodori/a.wav)", "")
            }
            status to result
        }
        val reply = duo.turn(pair, null) { true }
        assertEquals("返信1-1", reply.text)
        assertTrue(reply.files.isEmpty())
        val retry = restored()
        retry.prepare(pair)
        assertEquals(reply, retry.unpresented)
        assertFalse(files.root.listFiles()!!.single { it.name.startsWith("duo-") }.readText().contains(reply.text))
        retry.threads.sending(files.root)
        retry.threads.accepted(files.root, ChatReceipt("u-a-1", retry.threads.ids[0], isThread = true))
        assertNull(restored().threads.completedHash)
        assertFalse(restored().threads.presented)
    }

    @Test fun completionSurvivesMissingHistoryAndOnlyMatchesTheSameBodyOnResume() = links { pair ->
        duo.turn(pair, null) { true }
        val server = servers[1]
        val original = server.answer
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> json.replace("先行字幕", "返信1-1") + "\n" + completed(1)
                json.contains("chat_events") -> """{"chat_events":[]}"""
                else -> json
            }
        }
        assertTrue(runCatching { duo.turn(pair, null) { true } }.exceptionOrNull() is DuoProblem)
        val saved = files.root.listFiles()!!.single { it.name.startsWith("duo-") }.readText()
        assertFalse(saved.contains("返信1-1"))
        var wrong = true
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to when {
                json.contains("先行字幕") -> "\n"
                wrong -> json.withoutVoice().replace("返信1-1", "途中です")
                else -> json.withoutVoice()
            }
        }
        assertTrue(runCatching { restored().prepare(pair) }.exceptionOrNull() is DuoProblem)
        wrong = false
        val retry = restored()
        retry.prepare(pair)
        assertEquals("返信1-1", retry.unpresented?.text)
        assertEquals(1, posts(1).size)
        assertEquals(1, posts(0).size)
    }

    @Test fun acceptedTextReplyCanRecoverItsMissingCompletionFromASubscriptionWithoutPosting() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val server = servers[1]
        val original = server.answer
        var status = completed(1, "other")
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to if (json.contains("先行字幕")) status else json.withoutVoice()
        }
        assertTrue(runCatching { restored().prepare(pair) }.exceptionOrNull() is DuoProblem)
        status = completedCaption(1)
        val retry = restored()
        retry.prepare(pair)
        assertEquals("返信1-1", retry.unpresented?.text)
        status = "\n"
        val again = restored()
        again.prepare(pair)
        assertEquals(retry.unpresented, again.unpresented)
        assertEquals(1, posts(1).size)
        assertEquals(1, posts(0).size)
    }

    @Test fun setupWaitsForTheClosingConversationToSaveItsLastReceipt() = runBlocking {
        val closing = CompletableDeferred<Unit>()
        val threads = duo.threads
        threads.bind(listOf("vm-0", "vm-1"))
        val opening = async(start = CoroutineStart.UNDISPATCHED) {
            loadDuoThreads(files.root, threads.owners, closing)
        }
        assertFalse(opening.isCompleted)
        threads.ids.forEach { threads.accepted(files.root, ChatReceipt("saved", it, isThread = true)) }
        closing.complete(Unit)
        assertEquals(threads.last, opening.await()?.last)
    }

    @Test fun uncertainSecondPostKeepsTheEarlierPairUntilPresentation() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val first = duo.threads
        val fresh = DuoThreads(first.owners)
        fresh.bind(first.vms)
        fresh.accepted(files.root, ChatReceipt("new-a", fresh.ids[0], isThread = true))
        assertEquals(first.ids, restored().threads.ids)
        fresh.sending(files.root)
        val pending = restored().threads
        assertEquals(fresh.pending, pending.pending)
        val earlier = checkNotNull(pending.earlier)
        assertEquals(first.ids, earlier.ids)
        assertEquals(first.last, earlier.last)
        val oldSession = DuoChatSession(duo.accounts, earlier, files.root, null)
        oldSession.prepare(pair)
        assertEquals("返信1-1", oldSession.unpresented?.text)
        oldSession.markPresented()
        assertEquals(1, posts(1).size)
        assertEquals(first.ids.reversed(), DuoThreads.previous(files.root, first.owners.reversed())?.earlier?.ids)
        pending.accepted(files.root, ChatReceipt("new-b", fresh.ids[1], isThread = true))
        assertEquals(fresh.ids, restored().threads.ids)
        assertEquals(first.ids, restored().threads.earlier?.ids)
        pending.markPresented(files.root)
        assertNull(restored().threads.earlier)
        pending.sending(files.root)
        assertNull(restored().threads.earlier) // Never fall back to an earlier turn on the same threads.
    }

    @Test fun anEarlierEstablishedPairWithALostReceiptRemainsRecoverable() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val older = duo.threads
        older.sending(files.root)
        val fresh = DuoThreads(older.owners)
        fresh.bind(older.vms)
        fresh.accepted(files.root, ChatReceipt("new", fresh.ids[0], isThread = true))
        fresh.sending(files.root)
        val saved = restored().threads
        assertEquals(fresh.pending, saved.pending)
        val pending = checkNotNull(saved.earlier)
        assertEquals(older.pending, pending.pending)
        assertEquals(older.ids, pending.ids)
        pending.accepted(files.root, ChatReceipt("recovered", pending.ids[0], isThread = true))
        assertEquals(fresh.pending, restored().threads.pending)
        assertEquals("recovered", restored().threads.earlier?.last?.messageId)
    }

    @Test fun presentingAndContinuingAnEarlierPairKeepsTheNewerPendingLookup() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        val first = duo.threads
        val fresh = DuoThreads(first.owners)
        fresh.bind(first.vms)
        fresh.accepted(files.root, ChatReceipt("new", fresh.ids[0], isThread = true))
        fresh.sending(files.root)
        val prior = checkNotNull(restored().threads.earlier)
        val oldSession = DuoChatSession(duo.accounts, prior, files.root, null)
        oldSession.prepare(pair)
        oldSession.markPresented()
        assertEquals(fresh.pending, restored().threads.pending)
        assertTrue(checkNotNull(restored().threads.earlier).presented)
        oldSession.turn(pair, null) { true }
        val saved = checkNotNull(DuoThreads.previous(files.root, first.owners.reversed()))
        assertEquals(fresh.ids.reversed(), saved.ids)
        assertEquals(fresh.pending, saved.pending)
        assertEquals("u-a-2", saved.earlier?.last?.messageId)
        assertFalse(checkNotNull(saved.earlier).presented)
    }

    @Test fun listenOnlyStartsOneTurnAfterAudioStartsAndWaitsForPlaybackToFinish() = links { pair ->
        val chat = WebChatSession(duo.threads.owners[0], duo = duo)
        val paused = MutableStateFlow(false)
        val playback = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Boolean>()
        duo.turn(pair, null) { true }
        duo.markPresented()
        coroutineScope {
            val prepared = async(start = CoroutineStart.UNDISPATCHED) {
                chat.finishDuoPlayback(playback, started, paused, pair, { true }, { assertTrue(it) }, {})
            }
            assertTrue(posts(1).isEmpty())
            started.complete(true)
            started.complete(true) // A second file must not trigger another POST.
            withTimeout(5_000) { while (posts(1).isEmpty()) delay(5) }
            chat.participate(true)
            paused.value = true
            assertFalse(prepared.isCompleted)
            playback.complete(Unit)
            assertTrue(prepared.await())
        }
        assertEquals(1, posts(0).size)
        assertEquals(1, posts(1).size)
        assertEquals("返信1-1", duo.unpresented?.text)
        val retry = restored()
        retry.prepare(pair)
        assertEquals(duo.unpresented, retry.unpresented)
        assertEquals(1, posts(1).size)
    }

    @Test fun joiningBeforeEarlyPostRestoresInterruptDuringPlayback() = links { pair ->
        val chat = WebChatSession(duo.threads.owners[0], duo = duo)
        val paused = MutableStateFlow(false)
        val playback = CompletableDeferred<Unit>()
        val started = CompletableDeferred(true)
        val skipped = CompletableDeferred<Unit>()
        var preparingNext = false
        fun interrupt() = chat.interruptDuoPlayback("speaking", paused.value, preparingNext) { playback.cancel() }
        duo.turn(pair, null) { true }
        duo.markPresented()
        coroutineScope {
            val caller = Thread.currentThread()
            val prepared = async(start = CoroutineStart.UNDISPATCHED) {
                chat.finishDuoPlayback(playback, started, paused, pair, { true }, onPreparing = { preparing ->
                    assertSame(caller, Thread.currentThread())
                    preparingNext = preparing
                    if (preparing) {
                        chat.participate(true)
                        interrupt()
                        assertTrue(playback.isActive)
                    } else skipped.complete(Unit)
                }, onWaiting = { fail() })
            }
            withTimeout(5_000) { skipped.await() }
            assertFalse(preparingNext)
            assertTrue(playback.isActive)
            assertFalse(prepared.isCompleted)
            interrupt()
            assertTrue(playback.isCancelled)
            assertFalse(prepared.await())
        }
        assertTrue(posts(1).isEmpty())
        assertNull(duo.threads.pending)
    }

    @Test fun noEarlyPostWithoutAudioOrWhenPausedOrParticipating() = links { pair ->
        val chat = WebChatSession(duo.threads.owners[0], duo = duo)
        val paused = MutableStateFlow(false)
        suspend fun checkSkipped(audio: Boolean) = coroutineScope {
            val playback = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Boolean>()
            if (audio) started.complete(true)
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                chat.finishDuoPlayback(playback, started, paused, pair, { true }, { fail() }, { fail() })
            }
            playback.complete(Unit)
            assertFalse(result.await())
        }
        checkSkipped(false)
        paused.value = true
        checkSkipped(true)
        paused.value = false
        chat.participate(true)
        checkSkipped(true)
        assertTrue(posts(0).isEmpty())
    }

    @Test fun joiningWhileAnEarlyTurnIsStagedPreservesThePreviousReceipt() = links { pair ->
        repeat(2) { duo.turn(pair, null) { true } }
        duo.markPresented()
        val last = restored().threads.last
        val error = runCatching {
            duo.turn(pair, null, mayStartEarly = { restored().threads.pending == null }) { true }
        }.exceptionOrNull()
        assertTrue(error is SkipEarlyTurn)
        assertEquals(1, posts(0).size)
        assertEquals(last, restored().threads.last)
        assertTrue(duo.threads.presented)
        assertNull(duo.threads.pending)
        duo.turn(pair, null) { true }
        assertTrue(posts(0).last().getString("message").contains("返信1-1"))
    }

    @Test fun anOptedInListenerGetsAFreshRecordingOnlyAfterResume() = runBlocking {
        val session = WebChatSession(duo.threads.owners[0], duo = duo)
        session.participate(true)
        val paused = MutableStateFlow(true)
        var listens = 0
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            session.nextDuoRecording(paused, { true }) { listens++; byteArrayOf(7) }
        }
        assertEquals(0, listens)
        session.discardRecording()
        paused.value = false
        val note = checkNotNull(next.await())
        assertEquals(session.recordingEpoch, note.epoch)
        assertArrayEquals(byteArrayOf(7), note.wav)
        assertNull(session.nextDuoRecording(paused, { false }) { listens++; byteArrayOf(8) })
        session.participate(false)
        assertNull(session.nextDuoRecording(paused, { true }) { listens++; byteArrayOf(9) })
        assertEquals(1, listens)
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

    private fun restored() = DuoChatSession(duo.accounts,
        checkNotNull(DuoThreads.previous(files.root, duo.threads.owners)), files.root, null)

    @Test fun pendingSecondPostIsMatchedByMarkerAndNeverRetried() = links { pair ->
        duo.turn(pair, null) { true }
        val id = java.util.UUID.randomUUID().toString()
        duo.threads.sending(files.root, id)
        val resumed = restored()
        val server = servers[1]
        val original = server.answer
        assertTrue(runCatching { resumed.prepare(pair) }.exceptionOrNull() is DuoProblem)
        assertEquals(id, restored().threads.pending)
        assertTrue(posts(1).isEmpty())
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to json.replace("\"display_text\":\"\"", "\"display_text\":\"${duoMarker(id)}\"")
        }
        resumed.prepare(pair)
        assertEquals(0, resumed.next)
        assertEquals("返信1-0", resumed.unpresented?.text)
        assertNull(restored().threads.pending)
        assertTrue(posts(1).isEmpty())
        resumed.markPresented()
        val again = restored()
        server.answer = { body ->
            if (server.requests.last().startsWith("/chat/subscribe ")) 200 to "\n" else original(body)
        }
        again.prepare(pair)
        assertNull(again.unpresented)
        again.turn(pair, null) { true }
        assertTrue(posts(0).last().getString("message").contains("返信1-0"))
    }

    @Test fun missingHistoryDoesNotSkipTheUnforwardedReplyAndRecoversVoiceText() = links { pair ->
        duo.turn(pair, null) { true }
        duo.turn(pair, byteArrayOf(1, 2)) { true }
        val resumed = restored()
        val server = servers[1]
        val original = server.answer
        server.answer = { body ->
            if (server.requests.last().startsWith("/chat/history?")) 200 to """{"chat_events":[]}""" else original(body)
        }
        assertTrue(runCatching { resumed.prepare(pair) }.exceptionOrNull() is DuoProblem)
        assertEquals("u-b-1", restored().threads.last?.messageId)
        assertEquals(1, posts(0).size)
        server.answer = { body ->
            val (code, json) = checkNotNull(original(body))
            code to json.replace("\"display_text\":\"\"", "\"display_text\":\"私も行こう\"")
        }
        resumed.prepare(pair)
        assertEquals("私も行こう", resumed.unpresented?.transcript)
        assertEquals(listOf("a.wav"), resumed.unpresented?.files)
        resumed.markPresented()
        resumed.turn(pair, null) { true }
        val message = posts(0).last().getString("message")
        assertTrue(message.contains("私も行こう") && message.contains("返信1-1"))
        assertEquals(1, posts(1).size)
    }

    @Test fun oldRecordingStaysRevokedAfterRejoinOrPauseAndTheSameSpeakerCanContinue() = links { pair ->
        val chat = WebChatSession(duo.threads.owners[0], duo = duo)
        chat.participate(true)
        duo.turn(pair, null) { true }
        duo.markPresented()
        for (leave in listOf(true, false)) {
            val epoch = chat.recordingEpoch
            val failure = runCatching {
                duo.turn(pair, byteArrayOf(1), mayUpload = {
                    if (leave) {
                        chat.participate(false)
                        chat.participate(true)
                    } else chat.discardRecording()
                    chat.participating && chat.recordingEpoch == epoch
                }) { true }
            }.exceptionOrNull()
            assertTrue("Unexpected failure: $failure", failure is RecordingDiscarded)
            assertEquals(1, duo.next)
            assertNull(duo.threads.pending)
            assertNull(duo.unpresented)
            assertTrue(posts(1).isEmpty())
        }
        duo.turn(pair, null) { true }
        assertTrue(posts(1).single().getString("message").contains("返信0-1"))
        assertFalse(posts(1).single().has("items"))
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
        assertTrue(rejected.exceptionOrNull() is RecordingDiscarded)
        assertTrue(posts(0).isEmpty() && posts(1).isEmpty())
    }
}
