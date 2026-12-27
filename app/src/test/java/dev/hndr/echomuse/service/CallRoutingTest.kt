package dev.hndr.echomuse.service

import android.content.Intent
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CallRoutingTest {
    @Test fun threadIsScopedToOneAdminCallAndAnInvalidExtraCannotDialTheMainChat() {
        fun intent(hasThread: Boolean, value: String?) = object : Intent() {
            override fun hasExtra(name: String?) = name == "thread_id" && hasThread
            override fun getStringExtra(name: String?) = value.takeIf { name == "thread_id" }
        }
        val starts = mutableListOf<String?>()
        fun dial(thread: String?) = starts.add(thread)

        assertTrue(AdminCommandReceiver.startCall(intent(true, "side-A"), ::dial))
        assertFalse(AdminCommandReceiver.startCall(intent(true, null), ::dial))
        assertFalse(AdminCommandReceiver.startCall(intent(true, "  "), ::dial))
        assertTrue(AdminCommandReceiver.startCall(intent(false, null), ::dial))
        assertTrue(AdminCommandReceiver.startCall(intent(true, "side-B"), ::dial))
        assertEquals(listOf("side-A", null, "side-B"), starts)
    }

    @Test fun callsUseOnlyTheSharedSilenceTimerAndKeepTheCaptureBacklog() = runBlocking {
        val buffer = PreRollFrameBuffer()
        buffer.pushFrame(byteArrayOf(4, 5), 0)
        buffer.startCapture(includePreRoll = false)
        val wake = CallInput(buffer) { true }
        assertTrue(wake.realtime)
        assertNull(wake.wakePreRollBytes)
        assertEquals(0, wake.backlogBytes())
        val pcm = byteArrayOf(1, 2)
        buffer.pushFrame(pcm, 1)
        assertEquals(pcm.size, wake.backlogBytes())
        assertArrayEquals(pcm, wake.nextFrame())
        assertEquals(0, wake.backlogBytes())
        assertNull(CallInput(buffer) { false }.nextFrame())
    }

    @Test fun aMutedCallDiscardsQueuedPcmWithoutClosingTheCall() = runBlocking {
        val buffer = PreRollFrameBuffer()
        buffer.startCapture(includePreRoll = false)
        buffer.pushFrame(byteArrayOf(1, 2), 1)
        buffer.pushFrame(byteArrayOf(3, 4), 2)
        var muted = true
        val source = CallInput(buffer, muted = { muted.also { muted = false } }) { true }
        assertArrayEquals(byteArrayOf(3, 4), kotlinx.coroutines.withTimeout(1000) { source.nextFrame() })
        assertEquals(0, source.backlogBytes())
    }

    @Test fun commandDiagnosticsExcludeArbitraryNamesAndValues() {
        assertNull(CallDiagnostics.message("private.name", "received"))
        assertEquals("chat.create other", CallDiagnostics.message("chat.create", "private detail"))
        assertEquals("chat.switch invalid_params", CallDiagnostics.message("chat.switch", "invalid_params"))
        assertEquals("audio.set_volume started", CallDiagnostics.message("audio.set_volume", "started"))
    }

    @Test fun cleanupIsBoundToBothOwnerAndVmAndPreservesTheOriginalThreadBody() {
        val runtime = EchoMuseRuntime
        val body = """{"call_id":"example","thread_id":"side-A"}""".encodeToByteArray()
        runtime.attachStoreForTest(null, initialState = EchoMuseUiState(pairedOwnerKey = "owner"))
        try {
            runtime.enqueuePendingEndCall("owner", "one", "example", body, autoFlush = false)
            assertTrue(runtime.pendingEndCallsFor("owner", "two").isEmpty())
            assertTrue(runtime.pendingEndCallsFor("other", "one").isEmpty())
            assertArrayEquals(body, runtime.pendingEndCallsFor("owner", "one").single().bodyBytes)
            assertFalse(runtime.state.value.wakeListeningActive)
            assertTrue(runtime.state.value.errorMessage.isNotBlank())
            runtime.setWakeWordEnabled(true)
            assertTrue(runtime.state.value.errorMessage.isEmpty())
            runtime.enqueuePendingEndCall("new-owner", "one", "new", byteArrayOf(), autoFlush = false)
            assertTrue(runtime.pendingEndCallsFor("owner", "one").isEmpty())
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }
}
