package dev.hndr.echomuse.audio

import org.junit.Assert.*
import org.junit.Test

class MicrophoneRouteTest {
    private val route = MicrophoneRoute()
    private fun step(
        time: Long, automatic: Boolean = true, headset: Boolean = true,
        mute: Boolean = false, connected: Boolean = false, routed: Boolean = false,
        recording: Boolean = true,
    ) = route.update(time, automatic, headset, mute, connected, routed, recording)

    @Test fun bootAndRetriesWaitForAnActiveRecorderBeforeOpeningSco() {
        repeat(10) { assertEquals(RouteAction.KEEP, step(it * 1700L, recording = false)) }
        assertFalse(route.requested)
        assertEquals(RouteAction.REQUEST, step(17000))
        assertEquals(RouteAction.RELEASE, step(23000))
        assertEquals(RouteAction.KEEP, step(26000, recording = false))
        assertEquals(RouteAction.REQUEST, step(30000))
        assertEquals(RouteAction.KEEP, step(31000, connected = true, routed = true))
        assertEquals(RouteAction.RELEASE, step(32000, mute = true, recording = false))
        assertEquals(RouteAction.KEEP, step(33000, recording = false))
    }

    @Test fun noScoForBuiltinPlaybackOnlyOrMute() {
        assertEquals(RouteAction.KEEP, step(0, automatic = false))
        assertEquals(RouteAction.KEEP, step(1, headset = false))
        assertEquals(RouteAction.KEEP, step(2, mute = true))
        assertFalse(route.requested)
    }

    @Test fun bothTheTransportAndTheActualInputMustSwitch() {
        assertEquals(RouteAction.REQUEST, step(0))
        assertEquals(RouteAction.KEEP, step(100, connected = true))
        assertTrue(route.connecting)
        assertEquals(RouteAction.KEEP, step(200, routed = true))
        assertTrue(route.connecting)
        assertEquals(RouteAction.KEEP, step(300, connected = true, routed = true))
        assertFalse(route.connecting)
        assertTrue(route.requested)
        assertEquals(RouteAction.RELEASE, step(400, headset = false))
        assertEquals(RouteAction.KEEP, step(500, headset = false, connected = true, routed = true))
        assertEquals(RouteAction.REQUEST, step(600))
        assertEquals(RouteAction.RELEASE, step(700, automatic = false))
    }

    @Test fun timeoutHasABoundedRetryAndDisconnectRearmsIt() {
        assertEquals(RouteAction.REQUEST, step(0))
        assertEquals(RouteAction.RELEASE, step(6000, connected = true))
        assertTrue(route.failed)
        assertEquals(RouteAction.KEEP, step(6010, connected = true, routed = true))
        assertEquals(RouteAction.REQUEST, step(9000))
        assertEquals(RouteAction.RELEASE, step(15000))
        assertEquals(RouteAction.KEEP, step(60000))
        assertEquals(RouteAction.KEEP, step(61000, headset = false))
        assertEquals(RouteAction.REQUEST, step(62000))
    }

    @Test fun physicalMuteBeatsReconnectAndLateScoCompletion() {
        step(0)
        assertEquals(RouteAction.RELEASE, step(50, mute = true, connected = true, routed = true))
        assertEquals(RouteAction.KEEP, step(100, headset = false, mute = true))
        assertEquals(RouteAction.KEEP, step(200, mute = true, connected = true))
        assertFalse(route.requested)
        assertEquals(RouteAction.REQUEST, step(300))
        step(310, connected = true, routed = true)
        assertEquals(RouteAction.RELEASE, step(320, mute = true))
    }

    @Test fun aConfirmedFallbackIsAnnouncedOnceAndNeverDuringMute() {
        val banner = MicNotice()
        val builtin = MicStatus(MicInput.BUILT_IN)
        val headset = MicStatus(MicInput.HEADSET)
        assertNull(banner.update(true, builtin))
        assertNull(banner.update(true, headset))
        assertNull(banner.update(true, MicStatus()))
        assertNotNull(banner.update(true, builtin))
        assertNull(banner.update(true, builtin))
        assertNull(banner.update(true, headset))
        assertNull(banner.update(true, MicStatus(muted = true)))
        assertNull(banner.update(true, builtin))
        assertNull(banner.update(true, headset))
        assertNull(banner.update(false, builtin))
    }

    @Test fun playbackOnlyDoesNotSpamOnRetry() {
        val banner = MicNotice()
        val active = MicStatus(MicInput.BUILT_IN, unavailable = true)
        assertNotNull(banner.update(true, active))
        assertNull(banner.update(true, active.copy(connecting = true, unavailable = false)))
        assertNull(banner.update(true, active))
    }

    @Test fun aLongRoutingGapKeepsBothHalvesInOneVoiceNote() {
        val note = MuseVoiceNote()
        val gate = MicFrameGate()
        var time = 0L
        val notes = mutableListOf<ByteArray>()
        fun feed(status: MicStatus, count: Int, level: Int) = repeat(count) {
            time += 40
            if (gate.accept(time, status, level == 0)) {
                note.push(ShortArray(640) { level.toShort() }, level != 0)?.let { notes.add(it) }
            }
        }
        val old = MicStatus(MicInput.HEADSET)
        val new = MicStatus(MicInput.BUILT_IN)
        feed(old, 8, 1000)
        feed(MicStatus(), 40, 0)
        feed(new, 14, 0)
        assertFalse(gate.silentBuiltIn)
        assertTrue(note.recording)
        feed(new, 10, -1000)
        feed(new, 12, 0)
        val wav = java.nio.ByteBuffer.wrap(notes.single()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(44 + (8 + 10 + 3) * 1280, wav.capacity())
        assertTrue(wav.getShort(44) > 0)
        assertTrue(wav.getShort(44 + 8 * 1280) < 0)
    }

    @Test fun scoWithZeroSamplesDoesNotClaimTheMicOrReopenUntilReconnect() {
        val signal = HeadsetSignal()
        step(0)
        step(3700, connected = true, routed = true)
        assertEquals(HeadsetSignal.Result.WAITING, signal.check(3700, true))
        assertEquals(HeadsetSignal.Result.WAITING, signal.check(5699, true))
        assertEquals(HeadsetSignal.Result.UNAVAILABLE, signal.check(5700, true))
        assertEquals(RouteAction.RELEASE, route.fail(5700, retry = false))
        assertEquals(RouteAction.KEEP, step(12000))
        step(13000, headset = false)
        assertEquals(RouteAction.REQUEST, step(14000))
    }

    @Test fun explicitTestCanRetrySilentScoAndRespectsPrivacy() {
        step(0)
        route.fail(2000, retry = false)
        assertEquals(RouteAction.KEEP, step(15000))
        route.retry()
        assertEquals(RouteAction.REQUEST, step(15001))
        route.retry()
        assertEquals(RouteAction.KEEP, step(15002))
        assertEquals(RouteAction.RELEASE, step(15003, mute = true))
        route.retry()
        assertEquals(RouteAction.KEEP, step(15004, mute = true))
        assertEquals(RouteAction.KEEP, step(15005, automatic = false))
    }

    @Test fun quietAfterVerifiedInputStaysOnTheHeadsetUntilRouteChange() {
        val signal = HeadsetSignal()
        assertEquals(HeadsetSignal.Result.WAITING, signal.check(0, true))
        assertEquals(HeadsetSignal.Result.LIVE, signal.check(40, false))
        assertEquals(HeadsetSignal.Result.LIVE, signal.check(60000, true))
        signal.reset()
        assertEquals(HeadsetSignal.Result.WAITING, signal.check(61000, true))
    }

    @Test fun idleI2sAndCodecFillDoNotVerifyTheHeadset() {
        val idle = ShortArray(960) { if (it % 2 == 0) 1 else -1 }
        assertTrue(HeadsetSignal.idlePattern(idle))
        idle.fill(0x5555, 0, 500)
        assertTrue(HeadsetSignal.idlePattern(idle))
        assertTrue(HeadsetSignal.idlePattern(ShortArray(960) { 0xaaaa.toShort() }))
        assertFalse(HeadsetSignal.idlePattern(ShortArray(960) { (it % 32 - 16).toShort() }))
    }

    @Test fun muteAndNoInputRejectEvenNonzeroSamples() {
        val gate = MicFrameGate()
        assertFalse(gate.accept(0, MicStatus(MicInput.HEADSET, muted = true), false))
        assertFalse(gate.accept(10, MicStatus(), false))
        val bt = MicStatus(MicInput.HEADSET)
        repeat(40) { gate.accept(40L * it, bt, true) }
        assertFalse(gate.silentBuiltIn)
    }
}
