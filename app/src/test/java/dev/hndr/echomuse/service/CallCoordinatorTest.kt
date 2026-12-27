package dev.hndr.echomuse.service

import dev.hndr.echomuse.youtube.PlaybackHandoff
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.protocol.VoicePcmSink
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.rtc.VideoCallEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CallCoordinatorTest {
    private val state = MutableStateFlow(EchoMuseUiState(callPhase = CallPhase.CONNECTING))
    private var active = true
    private var chimes = 0
    private var now = 0L
    private val events = CallCoordinator(state, { active }, CallSilenceTimer {}, { now }) { chimes++ }

    private fun handoff() = PlaybackHandoff(state.value.videoReplyEndMs)

    private fun PlaybackHandoff.readyAt(time: Long, lastSpeech: Long = 0L): Boolean {
        now = time
        val current = state.value
        return ready(now, current.canCountCallSilence, lastSpeech = maxOf(lastSpeech, current.voiceTurnEndMs),
            videoReplyEndMs = current.videoReplyEndMs)
    }

    private fun videoAudio(time: Long, speaking: Boolean) {
        now = time
        events.onVideo(VideoCallEvent.AudioLevel(0, speaking))
    }

    @Test fun videoPlaybackWaitsForDelayedReplyThenForQuiet() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        for (delay in listOf(2000L, 5000L)) {
            val start = now
            val timer = handoff()
            assertFalse(timer.readyAt(start))
            assertFalse("Still waiting for the first video reply", timer.readyAt(start + 1500))
            assertFalse(timer.readyAt(start + delay - 1))
            videoAudio(start + delay, true)
            assertFalse(timer.readyAt(start + delay))
            assertFalse(timer.readyAt(start + 9500))
            videoAudio(start + 9600, false)
            assertFalse(timer.readyAt(start + 9600))
            assertFalse(timer.readyAt(start + 11099))
            assertTrue(timer.readyAt(start + 11100))
        }
    }

    @Test fun videoWithoutAReplyStopsAfterEightQuietSecondsIncludingFollowUps() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        val timer = handoff()
        assertFalse(timer.readyAt(0))
        assertFalse(timer.readyAt(7999))
        assertTrue(timer.readyAt(8000))
        val next = handoff()
        assertFalse(next.readyAt(9000))
        assertFalse(next.readyAt(17000, lastSpeech = 16990))
        assertFalse(next.readyAt(24989, lastSpeech = 16990))
        assertTrue(next.readyAt(24990, lastSpeech = 16990))
    }

    @Test fun videoCountsRepliesAlreadyInProgressAndRepliesEntirelyInsideTheCommand() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        videoAudio(100, true)
        val speaking = handoff()
        assertFalse(speaking.readyAt(300))
        videoAudio(500, false)
        assertFalse(speaking.readyAt(500))
        assertTrue(speaking.readyAt(2000))

        val lookup = handoff()
        videoAudio(2100, true)
        videoAudio(2200, false)
        assertFalse(lookup.readyAt(3000))
        assertFalse(lookup.readyAt(4499))
        assertTrue(lookup.readyAt(4500))
        val later = handoff()
        assertFalse(later.readyAt(5000))
        assertFalse(later.readyAt(6500)) // Do not count a previous command's reply.
    }

    @Test fun videoRestartsQuietPeriodForSplitRepliesAndWaitsForTheUsersNextTurn() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        val timer = handoff()
        assertFalse(timer.readyAt(0))
        videoAudio(500, true)
        videoAudio(1000, false)
        assertFalse(timer.readyAt(1000))
        assertFalse(timer.readyAt(2400))
        // A short second part between polls still interrupts the quiet period.
        videoAudio(2410, true)
        videoAudio(2490, false)
        assertFalse(timer.readyAt(2500))
        assertFalse(timer.readyAt(3989))
        assertTrue(timer.readyAt(3990))

        val followUp = handoff()
        videoAudio(4000, true)
        videoAudio(5000, false)
        assertFalse(followUp.readyAt(5000))
        assertFalse(followUp.readyAt(6500, lastSpeech = 6400))
        assertFalse(followUp.readyAt(11000, lastSpeech = 6400))
        videoAudio(11400, true)
        assertFalse(followUp.readyAt(15000, lastSpeech = 6400))
        videoAudio(15100, false)
        assertFalse(followUp.readyAt(15100, lastSpeech = 6400))
        assertTrue(followUp.readyAt(16600, lastSpeech = 6400))
    }

    @Test fun voicePrefacesWaitForBothWorkAndPlaybackInEitherOrder() {
        events.onVoice(VoiceCallEvent.Ready)
        for (gap in listOf(3000L, 10000L)) for (workEndsFirst in listOf(false, true)) {
            val start = now
            events.onVoice(VoiceCallEvent.WorkingChanged(true))
            for (i in 1..(if (gap == 3000L) 1 else 2)) {
                events.onVoice(VoiceCallEvent.ResponseStarted("p$i"))
                events.onVoice(VoiceCallEvent.TranscriptDelta("p$i", "調べるね"))
                events.onVoice(VoiceCallEvent.AudioLevel(0, true))
                events.onVoice(VoiceCallEvent.TranscriptDone("p$i", "調べるね"))
                events.onVoice(VoiceCallEvent.ResponseDone("p$i", "completed"))
                events.onVoice(VoiceCallEvent.AudioLevel(0, false))
                assertEquals("after preface $i", CallPhase.THINKING, state.value.callPhase)
            }
            val timer = handoff()
            assertFalse(timer.readyAt(start))
            assertFalse(timer.readyAt(start + 1500))
            assertFalse(timer.readyAt(start + gap, lastSpeech = start + 1700))
            events.onVoice(VoiceCallEvent.AudioLevel(0, true))
            fun workDone() = events.onVoice(VoiceCallEvent.WorkingChanged(false))
            fun audioDone() = events.onVoice(VoiceCallEvent.AudioLevel(0, false))
            if (workEndsFirst) workDone() else audioDone()
            assertEquals(if (workEndsFirst) CallPhase.SPEAKING else CallPhase.THINKING, state.value.callPhase)
            assertFalse(timer.readyAt(start + gap + 2000))
            if (workEndsFirst) audioDone() else workDone()
            val end = start + gap + 2100
            assertEquals(CallPhase.LISTENING, state.value.callPhase)
            assertFalse(timer.readyAt(end))
            assertFalse(timer.readyAt(end + 1499))
            assertTrue(timer.readyAt(end + 1500))
        }
    }

    @Test fun bargeInListensImmediatelyButWaitsForWorkToFinish() {
        events.onVoice(VoiceCallEvent.Ready)
        events.onVoice(VoiceCallEvent.WorkingChanged(true))
        events.onVoice(VoiceCallEvent.AudioLevel(0, true))
        events.onVoice(VoiceCallEvent.PlaybackFlushed(listOf("reply")))
        assertEquals(CallPhase.LISTENING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.AudioLevel(1200, false))
        assertEquals(CallPhase.LISTENING, state.value.callPhase)

        val timer = handoff()
        assertFalse(timer.readyAt(0))
        assertFalse(timer.readyAt(10000))
        events.onVoice(VoiceCallEvent.WorkingChanged(false))
        assertEquals(CallPhase.LISTENING, state.value.callPhase)
        assertFalse(timer.readyAt(10000))
        assertFalse(timer.readyAt(11499))
        assertTrue(timer.readyAt(11500))
    }

    @Test fun anotherReplyAfterBargeInCanFinishNaturallyOrBeInterruptedAgain() {
        events.onVoice(VoiceCallEvent.Ready)
        for (interruptAgain in listOf(false, true)) {
            val timer = handoff()
            val start = now
            // Work can also begin after speech starts.
            events.onVoice(VoiceCallEvent.AudioLevel(0, true))
            events.onVoice(VoiceCallEvent.WorkingChanged(true))
            assertEquals(CallPhase.SPEAKING, state.value.callPhase)
            events.onVoice(VoiceCallEvent.PlaybackFlushed(listOf("first")))
            assertEquals(CallPhase.LISTENING, state.value.callPhase)
            assertFalse(timer.readyAt(start))
            assertFalse(timer.readyAt(start + 3000))
            events.onVoice(VoiceCallEvent.AudioLevel(0, true))
            assertEquals(CallPhase.SPEAKING, state.value.callPhase)
            if (interruptAgain) events.onVoice(VoiceCallEvent.PlaybackFlushed(listOf("second")))
            events.onVoice(VoiceCallEvent.AudioLevel(0, false))
            assertEquals(if (interruptAgain) CallPhase.LISTENING else CallPhase.THINKING, state.value.callPhase)
            assertFalse(timer.readyAt(start + 6000))
            events.onVoice(VoiceCallEvent.WorkingChanged(false))
            assertFalse(timer.readyAt(start + 6000))
            assertFalse(timer.readyAt(start + 7500, lastSpeech = start + 7400))
            assertTrue(timer.readyAt(start + 8900, lastSpeech = start + 7400))
        }
    }

    @Test fun workAndBargeInBetweenPollsRestartQuietTimeInEitherOrder() {
        events.onVoice(VoiceCallEvent.Ready)
        for (workFirst in listOf(true, false)) {
            val timer = handoff()
            val start = now
            assertFalse(timer.readyAt(start))
            events.onVoice(VoiceCallEvent.WorkingChanged(true))
            events.onVoice(VoiceCallEvent.AudioLevel(0, true))
            fun done() = events.onVoice(VoiceCallEvent.WorkingChanged(false))
            fun interrupt() = events.onVoice(VoiceCallEvent.PlaybackFlushed(listOf("reply")))
            now = start + 1300
            if (workFirst) done() else interrupt()
            assertEquals(if (workFirst) CallPhase.SPEAKING else CallPhase.LISTENING, state.value.callPhase)
            now = start + 1450
            if (workFirst) interrupt() else done()
            assertEquals(CallPhase.LISTENING, state.value.callPhase)
            assertFalse(timer.readyAt(start + 1500))
            assertFalse(timer.readyAt(start + 2949))
            assertTrue(timer.readyAt(start + 2950))
        }
    }

    @Test fun voiceStillUsesWorkingAndSpeakingEventsOrTheNormalQuietTimeout() {
        events.onVoice(VoiceCallEvent.Ready)
        val timer = handoff()
        events.onVoice(VoiceCallEvent.WorkingChanged(true))
        assertFalse(timer.readyAt(0))
        assertFalse(timer.readyAt(9000))
        events.onVoice(VoiceCallEvent.AudioLevel(0, true))
        assertFalse(timer.readyAt(12000))
        events.onVoice(VoiceCallEvent.AudioLevel(0, false))
        events.onVoice(VoiceCallEvent.WorkingChanged(false))
        assertFalse(timer.readyAt(13000))
        assertFalse(timer.readyAt(14500, lastSpeech = 14490))
        assertTrue(timer.readyAt(15990, lastSpeech = 14490))
        val noReply = handoff()
        assertFalse(noReply.readyAt(16000))
        assertFalse(noReply.readyAt(17499))
        assertTrue(noReply.readyAt(17500))
    }

    @Test fun voiceWorkAndReplyBetweenPollsRestartTheQuietPeriod() {
        events.onVoice(VoiceCallEvent.Ready)
        val timer = handoff()
        assertFalse(timer.readyAt(0))
        events.onVoice(VoiceCallEvent.WorkingChanged(true))
        now = 1300
        events.onVoice(VoiceCallEvent.WorkingChanged(false))
        now = 1400
        events.onVoice(VoiceCallEvent.AudioLevel(0, true))
        now = 1480
        events.onVoice(VoiceCallEvent.AudioLevel(0, false))
        assertFalse(timer.readyAt(1500))
        assertFalse(timer.readyAt(2979))
        assertTrue(timer.readyAt(2980))
    }

    @Test fun sdkOverallTimeoutEndsVoiceWorkWithoutASettlement() = runBlocking {
        // Exercise the SDK watchdog with a shorter overall limit and an open, busy voice stream.
        FakeMuse().use { muse ->
            muse.voiceEvents = { id ->
                listOf(
                    """{"type":"hatch.voice.session","call_id":"$id","session_id":"demo"}""",
                    """{"type":"hatch.voice.turn_started","submission_message_id":"task","item_id":"user"}""",
                ).joinToString("\n", postfix = "\n")
            }
            val session = muse.session { true }
            val stop = CompletableDeferred<Unit>()
            val transport = async(Dispatchers.IO) { session.run(stop) }
            try {
                session.waitTransportReady(5000)
                val call = RealtimeVoiceCall(session, "demo", CallSilenceTimer {}, overallTimeoutSec = 2.0,
                    onEvent = events::onVoice)
                val input = object : VoicePcmSource {
                    override suspend fun nextFrame(): ByteArray? = awaitCancellation()
                }
                val output = object : VoicePcmSink {
                    override val queueCapacityBytes = 9600
                    override val queuedBytes = 0
                    override fun writePcm(pcm: ByteArray) = 0
                    override fun flushPcm() = 0
                }
                val reason = withTimeout(6000) { call.run(input, output) }
                assertEquals(CallPhase.THINKING, state.value.callPhase)
                assertEquals("overall_timeout", reason)
                assertTrue(muse.requests.any { it.startsWith("/voice/end-call ") })
            } finally {
                stop.complete(Unit)
                transport.await()
            }
        }
    }

    @Test fun levelsDoNotSignalReadinessOrEndThinking() {
        events.onVideo(VideoCallEvent.AudioLevel(10, false))
        assertEquals(CallPhase.CONNECTING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.Ready)
        events.onVoice(VoiceCallEvent.WorkingChanged(true))
        events.onVoice(VoiceCallEvent.AudioLevel(5, false))
        assertEquals(CallPhase.THINKING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.AudioLevel(0, true))
        assertEquals(CallPhase.SPEAKING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.AudioLevel(10, false))
        assertEquals(CallPhase.THINKING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.WorkingChanged(false))
        assertEquals(CallPhase.LISTENING, state.value.callPhase)
    }

    @Test fun closedAndReplacedCallsCannotUpdateTheScreenOrPlayReady() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        assertEquals("udp", state.value.videoTransport)
        events.onVideo(VideoCallEvent.AudioLevel(30, true))
        assertEquals(CallPhase.SPEAKING, state.value.callPhase)
        active = false
        val before = state.value
        events.onVideo(VideoCallEvent.VideoFrame(320, 240))
        events.onVideo(VideoCallEvent.Connected("tcp"))
        assertSame(before, state.value)
        active = true
        state.value = EchoMuseUiState()
        events.onVoice(VoiceCallEvent.Ready)
        assertEquals(CallPhase.IDLE, state.value.callPhase)
        assertEquals(1, chimes)
    }

    @Test fun cachedTargetsRequireMatchingOwnerVmAndAge() {
        val target = LinkCoordinator.CachedVmTarget("a", "one", "", "", 10L)
        assertTrue(target.usableBy("a", null, 10L))
        assertTrue(target.usableBy("a", "one", 10L))
        assertFalse(target.usableBy("a", "two", 10L))
        assertFalse(target.usableBy("b", "one", 10L))
        assertFalse(target.usableBy("a", "one", 10L + 25 * 60_000L))
    }
}
