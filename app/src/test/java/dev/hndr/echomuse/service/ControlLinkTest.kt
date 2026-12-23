package dev.hndr.echomuse.service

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
        runtime.enqueuePendingEndCall(owner, id, body(id).toByteArray(), autoFlush = false)

    private fun body(id: String) = JSONObject().put("call_id", id).toString()
    private fun sent(id: String) = "/voice/end-call ${body(id)}"
    private fun waiting() = runtime.pendingEndCallCountForTest()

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

    @Test fun endCallQueuedWhileOfflineIsSentOnceAfterReconnecting() = runBlocking {
        endCall("call-1")
        runtime.flushPendingEndCalls(owner)
        assertEquals("kept while there is no link", 1, waiting())

        val link = open()
        register(link)
        waitUntil { waiting() == 0 }
        runtime.flushPendingEndCalls(owner)
        assertEquals(listOf(sent("call-1")), muse.requests)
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

    @Test fun unacknowledgedEndCallIsTriedThreeTimes() = runBlocking {
        val link = open()
        register(link)
        val failures = listOf<Pair<Int, String>?>(null, 503 to "", 200 to """{"ok":true,"result":{"ok":false}}""")
        for ((index, failure) in failures.withIndex()) {
            muse.requests.clear()
            muse.answer = { failure }
            endCall("call-$index")
            for (left in listOf(1, 1, 0)) {
                runtime.flushPendingEndCalls(owner, requestTimeoutMs = if (failure == null) 200 else 5_000)
                assertEquals("answer $failure", left, waiting())
            }
            assertEquals(List(3) { sent("call-$index") }, muse.requests)
        }
        close(link)
    }

    @Test fun refusedEndCallIsNotRepeated() = runBlocking {
        val link = open()
        register(link)
        muse.answer = { 404 to "" }
        endCall("already-over")
        runtime.flushPendingEndCalls(owner)
        assertEquals(0, waiting())
        assertEquals(1, muse.requests.size)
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

        assertTrue(store.unpairIfOwner(owner))
        runtime.handleAuthUnpaired("remote_unpair", "解除されました")
        assertFalse(state.isPaired)
        assertFalse(state.linkConnected)
        assertEquals(CallPhase.IDLE, state.callPhase)
        assertEquals(ScreenStage.SETUP, state.effectiveStage)
        assertEquals(2, state.effectiveSetupStep)
        assertEquals(ErrorSeverity.AUTH_REQUIRED, state.errorSeverity)
        assertEquals("解除されました", state.errorMessage)
        assertEquals("", state.pinnedNotice)
        assertEquals(0, waiting())
        close(link)
        assertFalse(state.linkConnected)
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
