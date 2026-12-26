package dev.hndr.echomuse.household

import dev.hndr.echomuse.service.RecordingDiscarded
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class TestDevice(val id: Int) : HouseholdDevice {
    val turns = mutableListOf<Int>()
    val notes = mutableListOf<Int>()
    val playback = mutableListOf<Int>()
    val captionTimes = mutableListOf<Long>()
    var clips = 1
    var clipUnavailable = false
    val failures = mutableListOf<String>()
    val saved = ConcurrentHashMap<String, Any>(mapOf("alias" to "alias-$id", "pin" to "pin-$id"))
    val thread = UUID.randomUUID().toString()
    val vm = "vm-$id"
    val resume get() = householdResumeKey(saved, id).ifEmpty { null }
    val participated get() = saved["participated"] == true
    var beforeSave: (suspend (Int, Boolean) -> Unit)? = null
    var mic = false
    var listenCount = 0
    var opened = false
    var settled: Boolean? = null
    var gate: CompletableDeferred<Unit>? = null
    var beforeUpload: (suspend (HouseholdNote) -> Unit)? = null
    var onCapture: (() -> Unit)? = null
    var responder: (suspend (Int, String, ByteArray?) -> String)? = null

    override fun open(spec: JSONObject): Boolean { opened = true; return true }
    override fun close() { opened = false }
    override fun render() {}
    override fun mic(on: Boolean) { mic = on }
    override suspend fun generate(turn: Int, previous: String, transcript: String, note: HouseholdNote?): Packet {
        if (note != null) beforeUpload?.invoke(note)
        turns.add(turn)
        if (note != null) notes.add(turn)
        val text = responder?.invoke(turn, previous, note?.bytes) ?: "turn-$turn"
        return Packet("ack").set("text", text).set("clips", clips)
    }
    override suspend fun play(index: Int, bytes: ByteArray?, captionMillis: Long) {
        if (index < 0) captionTimes += captionMillis
        playback.add(bytes?.first()?.toInt() ?: id)
        val current = gate
        gate = null
        current?.await()
    }
    override suspend fun clip(index: Int): ByteArray {
        if (clipUnavailable) throw IOException("Missing clip")
        return byteArrayOf(id.toByte())
    }
    override suspend fun capture(seconds: Int): ByteArray {
        check(mic)
        listenCount++
        onCapture?.invoke()
        return byteArrayOf(7, 8, 9)
    }
    fun stagePost() {
        val key = saved.remove("resume") as String
        check(resumeSpeaker(key) == id)
        saved[PendingHouseholdTurn.PREF] = PendingHouseholdTurn(key, UUID.randomUUID().toString(),
            thread, vm, false).encode()
    }
    override fun markPrivate(spec: JSONObject) { saved["participated"] = true }
    override suspend fun checkpoint(spec: JSONObject, next: Int, count: Int, participated: Boolean, prepare: Boolean) {
        if (spec.optBoolean("manual") && (count >= 2 || spec.optString("resume").isNotEmpty())) {
            beforeSave?.invoke(count, prepare)
            HouseholdCheckpoint(spec.getString("session") + "/" + count + "/" + next, thread, vm, participated)
                .write(householdPreferences(saved), prepare)
        }
    }
    override fun finished(spec: JSONObject, record: ConversationRecord) { settled = record.privateSession }
    override fun error(text: String) { failures.add(text) }
}

internal class TestHome(scope: CoroutineScope) {
    val devices = listOf(TestDevice(0), TestDevice(1))
    val packets = mutableListOf<Pair<Int, String>>()
    val ends = mutableListOf<HouseholdCoordinator>()
    var beforeDelivery: ((Packet) -> Unit)? = null
    var drop: (Packet) -> Boolean = { false }
    init {
        for (i in 0..1) ends += HouseholdCoordinator(i, scope, devices[i], { packet ->
            val out = ByteArrayOutputStream()
            packet.write(DataOutputStream(out))
            val wire = out.toByteArray()
            if (packet.bytes != null) packets.add(i to packet.type)
            scope.launch {
                val receiver = ends[1-i]
                if (drop(packet)) return@launch
                beforeDelivery?.invoke(packet)
                receiver.receive(Packet.read(DataInputStream(wire.inputStream())))
                if (packet.type == "generate") receiver.receive(Packet.read(DataInputStream(wire.inputStream())))
            }
        }, gapMillis = 0)
    }

    fun start(turns: Int, visitor: Int = -1, via: Int = 0, first: Int = 0, resume: String = "") {
        ends[via].start(JSONObject().put("turns", turns).put("first", first).put("visitor", visitor).put("manual", visitor < 0)
            .put("resume", resume).put("names", JSONArray(listOf("A", "B"))))
    }

    suspend fun waitUntil(done: () -> Boolean) = withTimeout(4000) { while (!done()) yield() }
    suspend fun waitForEnd() = waitUntil { ends.none { it.active } }
}

class HouseholdCoordinatorTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun guestPowerLossDuringHostGenerationDoesNotAdvanceTheHost() = runTest {
        val home = TestHome(backgroundScope)
        val reply = CompletableDeferred<String>()
        home.devices[0].responder = { n, _, _ -> if (n == 2) reply.await() else "turn-$n" }
        home.start(0)
        runCurrent()
        val key = home.ends[0].spec.getString("session") + "/2/0"
        assertEquals(listOf(key, key), home.devices.map { it.resume })
        home.ends[1].stop(notify = false, failed = true)
        reply.complete("返信")
        runCurrent() // The host has not noticed the missing peer yet.
        home.ends[0].stop(notify = false, failed = true)
        assertEquals(listOf(key, key), home.devices.map { it.resume })
        assertEquals(listOf(0, 2), home.devices[0].turns)
    }

    @Test fun endingOrDisconnectingDuringPlaybackPreservesBothCheckpoints() = runBlocking {
        for (first in 0..1) for (disconnect in listOf(false, true)) {
            val home = TestHome(this)
            val speaker = home.devices[first]
            speaker.responder = { turn, _, _ ->
                if (turn == 2) {
                    check(speaker.resume != null)
                    speaker.stagePost()
                    speaker.gate = CompletableDeferred()
                }
                "turn-$turn"
            }
            home.start(0, first = first)
            home.waitUntil { speaker.playback.size == 2 }
            val expected = home.ends.first().spec.getString("session") + "/3/" + (1 - first)
            if (disconnect) home.ends.forEach { it.stop(notify = false, failed = true) }
            else home.ends[1 - first].control("end")
            home.waitForEnd()
            assertEquals(listOf(expected, expected), home.devices.map { it.resume })
            assertEquals(3, home.devices.sumOf { it.turns.size })
        }
    }

    @Test fun joiningDuringPlaybackMarksTheSavedConversationPrivateOnBothDevices() = runBlocking {
        val home = TestHome(this)
        home.devices[1].gate = CompletableDeferred()
        home.start(0)
        home.waitUntil { home.devices[1].playback.isNotEmpty() }
        home.ends[1].control("join")
        home.waitUntil { home.ends.all { it.joined == 1 } }
        home.ends[1].control("end")
        home.waitForEnd()
        assertTrue(home.devices.all { it.participated && it.resume != null })
    }

    @Test fun onlyLocalOptInCanOpenAMicrophoneAndTheNoteGoesToTheNextSpeaker() = runBlocking {
        val home = TestHome(this)
        val first = home.devices[0]
        val second = home.devices[1]
        first.gate = CompletableDeferred()
        home.start(4)
        home.waitUntil { first.playback.isNotEmpty() }
        assertFalse(first.mic || second.mic)
        home.ends[1].control("join")
        home.waitUntil { second.mic }
        home.ends[1].control("interrupt")
        home.waitForEnd()
        assertEquals(listOf(2), first.notes)
        assertEquals(listOf(1, 3), second.notes)
        assertEquals(0, first.listenCount)
        assertEquals(3, second.listenCount)
        assertEquals(listOf(1 to "ack"), home.packets)
        assertFalse(first.mic || second.mic)
        assertEquals(true, first.settled)
    }

    @Test fun leavingWithCapturedAudioDoesNotUploadItOrAutoSave() = runBlocking {
        val h = TestHome(this)
        h.devices[0].onCapture = { h.ends[0].control("leave") }
        h.start(4)
        h.ends[0].control("join")
        h.waitForEnd()
        assertTrue(h.devices.all { it.notes.isEmpty() && !it.mic })
        assertEquals(1, h.devices[0].listenCount)
        assertTrue(h.packets.isEmpty())
        assertEquals(true, h.devices[0].settled)
    }

    @Test fun leavingAndRejoiningBeforeUploadDiscardsLocalAndRelayedNotes() = runBlocking {
        for (recorder in 0..1) {
            val h = TestHome(this)
            val first = h.devices[0]
            val next = h.devices[1]
            first.gate = CompletableDeferred()
            val pending = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            next.beforeUpload = { note ->
                assertEquals(recorder == 1, note.local)
                pending.complete(Unit)
                proceed.await()
                note.requireUpload { next.mic }
            }
            h.start(2)
            h.waitUntil { first.playback.isNotEmpty() }
            h.ends[recorder].control("join")
            h.waitUntil { h.devices[recorder].mic }
            h.ends[recorder].control("interrupt")
            withTimeout(4000) { pending.await() }
            h.ends[recorder].control("leave")
            h.waitUntil { h.ends.all { it.joined == -1 } }
            h.ends[recorder].control("join")
            h.waitUntil { h.ends.all { it.joined == recorder } }
            proceed.complete(Unit)
            h.waitForEnd()
            assertEquals(listOf(1), next.turns)
            assertTrue(next.notes.isEmpty())
            assertTrue(h.devices.all { it.failures.isEmpty() })
            assertEquals(true, first.settled)
        }
    }

    @Test fun localMuteOnlyBlocksAudioRecordedHere() {
        val bytes = byteArrayOf(1)
        assertThrows(RecordingDiscarded::class.java) {
            HouseholdNote(bytes, true) { true }.requireUpload { false }
        }
        HouseholdNote(bytes, false) { true }.requireUpload { false }
    }

    @Test fun aPeerCannotArmTheLocalMicrophone() = runBlocking {
        val h = TestHome(this)
        h.devices[0].gate = CompletableDeferred()
        h.start(2)
        h.waitUntil { h.devices[0].playback.isNotEmpty() }
        val guest = h.ends[1]
        val id = guest.spec.getString("session")
        guest.receive(Packet("control").set("session", id).set("action", "join").set("by", 1))
        assertFalse(h.devices[1].mic)
        h.ends[0].stop()
        h.waitForEnd()
    }

    @Test fun bothAnswersAreReadyBeforeRevealAndBothDevicesSeeTheVote() = runBlocking {
        val h = TestHome(this)
        val second = CompletableDeferred<String>()
        h.devices[1].responder = { _, _, _ -> second.await() }
        h.ends[0].start(JSONObject().put("game", true).put("kind", "クイズ")
            .put("names", JSONArray(listOf("A", "B"))))
        h.waitUntil { h.devices.all { it.turns.size == 1 } }
        assertTrue(h.ends.all { it.lines.isEmpty() })
        second.complete("Bの答え")
        h.waitUntil { h.ends.all { it.lines.size == 2 } }
        h.ends[1].control("vote1")
        h.waitUntil { h.ends.all { it.phase == "Bの勝ち" } }
        h.ends[1].stop()
        h.waitForEnd()
        assertTrue(h.packets.isEmpty())
    }

    @Test fun pauseAndResumeFromEitherScreenDoNotDuplicateTheTurn() = runBlocking {
        val h = TestHome(this)
        h.devices[0].gate = CompletableDeferred()
        h.start(2, via = 1)
        h.waitUntil { h.devices[0].playback.isNotEmpty() }
        h.ends[1].control("pause")
        h.waitUntil { h.ends.all { it.paused } }
        assertTrue(h.devices[1].turns.isEmpty())
        h.ends[0].control("resume")
        h.waitForEnd()
        assertEquals(listOf(0), h.devices[0].turns)
        assertEquals(listOf(1), h.devices[1].turns)
        assertTrue(h.packets.isEmpty())
        assertEquals(false, h.devices[0].settled)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun guestPausesWhileGenerateIsInTransitForLocalAndForwardedAudio() = runTest {
        for (recorder in 0..1) {
            val home = TestHome(backgroundScope)
            val playback = CompletableDeferred<Unit>()
            home.devices[0].gate = playback
            home.start(2)
            runCurrent()
            home.ends[recorder].control("join")
            runCurrent()
            val guest = home.ends[1]
            var requests = 0
            home.beforeDelivery = { packet ->
                if (packet.type == "generate" && ++requests == 1) {
                    assertEquals(recorder == 1, packet.json.optBoolean("local"))
                    assertEquals(recorder == 0, packet.bytes != null)
                    guest.control("pause") // The host has sent generate but cannot have echoed pause yet.
                    guest.control("pause")
                }
            }
            playback.complete(Unit)
            runCurrent()
            assertEquals(1, requests)
            assertTrue(home.devices[1].turns.isEmpty())
            advanceTimeBy(150_001)
            runCurrent()
            assertTrue(home.ends.all { it.active && it.paused })
            guest.control("resume")
            runCurrent()
            assertEquals(2, requests)
            assertEquals(listOf(1), home.devices[1].turns)
            assertTrue(home.devices[1].notes.isEmpty())
            assertTrue(home.devices.all { it.failures.isEmpty() })
            assertTrue(home.ends.none { it.active })
        }
    }

    @Test fun guestPauseBeforeTheEchoDoesNotSendATextOnlyTurnUntilResume() = runTest {
        pauseDuringUpload(speaker = 1, beforeEcho = true)
    }

    @Test fun pausedGenerationOutlivesTheRemoteTimeoutOnEitherSpeaker() = runTest {
        for (speaker in 0..1) pauseDuringUpload(speaker, beforeEcho = false)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.pauseDuringUpload(speaker: Int, beforeEcho: Boolean) {
        val home = TestHome(backgroundScope)
        val playback = CompletableDeferred<Unit>()
        home.devices[1 - speaker].gate = playback
        val next = home.devices[speaker]
        val subscribed = CompletableDeferred<Unit>()
        var preparing = false
        next.beforeUpload = { note ->
            preparing = true
            subscribed.await() // Simulate the SDK opening the side chat and subscribing.
            assertEquals(!beforeEcho, home.ends[speaker].paused)
            note.requireUpload { next.mic }
        }
        home.start(2, first = 1 - speaker)
        runCurrent()
        val guest = home.ends[1]
        guest.control("join")
        runCurrent()
        playback.complete(Unit)
        runCurrent()
        assertTrue(preparing)

        guest.control("pause")
        assertFalse(guest.paused)
        // Queue beforeSend ahead of the pause echo, or let both peers pause first.
        if (!beforeEcho) runCurrent()
        subscribed.complete(Unit)
        runCurrent()
        assertTrue(next.turns.isEmpty())
        advanceTimeBy(150_001)
        runCurrent()
        assertTrue(home.ends.all { it.active && it.paused })
        assertTrue(next.turns.isEmpty())

        guest.control("resume")
        runCurrent()
        assertTrue(home.ends.none { it.active })
        assertTrue(home.devices.all { it.failures.isEmpty() })
        assertEquals(listOf(1), next.turns)
        assertTrue(next.notes.isEmpty())
        assertEquals(1, home.devices[1].listenCount)
    }

    @Test fun visitsTimeMissingAndUnavailableAudioFromTheCurrentlyDisplayedLine() = runBlocking {
        for (visitor in 0..1) for (missing in listOf(false, true)) {
            val h = TestHome(this)
            h.devices[visitor].apply {
                clips = if (missing) 0 else 1
                clipUnavailable = !missing
                responder = { turn, _, _ -> "声".repeat(if (turn == 0) 60 else 120) }
            }
            val destination = h.devices[1 - visitor]
            destination.clips = 0
            h.start(3, visitor = visitor, first = visitor)
            h.waitUntil { destination.playback.size == 3 }
            assertEquals(listOf(8400L, 2500L, 12000L), destination.captionTimes)
            assertTrue(h.devices[visitor].playback.isEmpty())
            h.ends[visitor].control("end")
            h.waitForEnd()
        }
    }

    @Test fun visitOnlyPlaysOnDestinationAndReturnsOnTimeout() = runBlocking {
        for (visitor in 0..1) {
            val h = TestHome(this)
            h.start(4, visitor)
            h.waitUntil { h.devices[1-visitor].playback.size == 4 }
            assertTrue(h.devices[visitor].playback.isEmpty())
            assertEquals(listOf(0, 1, 0, 1), h.devices[1-visitor].playback)
            h.ends[0].control("extend")
            repeat(601) { h.ends[0].tick() }
            assertTrue(h.ends[0].active)
            repeat(599) { h.ends[0].tick() }
            h.waitForEnd()
            assertFalse(h.devices.any { it.opened })
        }
    }

    @Test fun disconnectDuringPlaybackCancelsBothAndDoesNotRetry() = runBlocking {
        val h = TestHome(this)
        h.devices[0].gate = CompletableDeferred()
        h.start(0)
        h.waitUntil { h.devices[0].playback.isNotEmpty() }
        h.ends.forEach { it.stop(notify = false, failed = true) }
        yield()
        assertFalse(h.devices.any { it.opened })
        assertEquals(listOf(0), h.devices.flatMap { it.turns })
        assertNull(h.devices.first().settled)
    }

    @Test fun longTalkAndSimultaneousRequestsHaveOneInitiator() = runBlocking {
        val h = TestHome(this)
        h.start(104, via = 1)
        h.start(104)
        h.waitForEnd()
        for (i in 0..1) {
            assertEquals((i until 104 step 2).toList(), h.devices[i].turns)
            assertEquals(52, h.devices[i].playback.size)
            assertTrue(h.devices[i].failures.isEmpty())
        }
    }
}
