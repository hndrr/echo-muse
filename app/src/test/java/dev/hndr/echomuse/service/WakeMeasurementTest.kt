package dev.hndr.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class WakeMeasurementTest {
    @Test fun customThresholdOverridesTheOldSensitivityPreset() {
        assertEquals(WakeTest.DEFAULT, WakeTest.savedThreshold(-1, null))
        assertEquals(WakeTest.DEFAULT, WakeTest.savedThreshold(-1, "default"))
        assertEquals(WakeTest.LOW, WakeTest.savedThreshold(-1, "low"))
        assertEquals(WakeTest.HIGH, WakeTest.savedThreshold(-1, "high"))
        assertEquals(17, WakeTest.savedThreshold(17, "high"))
        assertEquals(WakeTest.MAX_THRESHOLD, WakeTest.savedThreshold(80, "high"))
    }

    @Test fun threeSecondsIncludeTheTriggerFrameAndKeepRawAndMeanPeaksSeparate() {
        val test = WakeMeasurement(WakeTest(10))
        repeat(74) { assertFalse(test.append(if (it == 8) 0.11f else 0f, it == 8)) }
        assertTrue(test.append(0.01f, false))
        val result = test.result(0.266f)
        assertFalse(result.running)
        assertTrue(result.detected)
        assertEquals(0.11f, result.peakMean, 0f)
        assertEquals(0.266f, result.peakScore, 0f)
        assertEquals(75, result.means.size)
    }

    @Test fun belowThresholdMeasurementsSurviveAndStaleCompletionsAreIgnored() {
        val request = WakeTest(WakeTest.HIGH)
        val test = WakeMeasurement(request)
        repeat(75) { test.append(0.11f, false) }
        val miss = test.result(0.266f)
        val state = EchoMuseUiState(wakeTuning = true, wakeTest = request)
        val done = state.finishWakeTest(request, miss)
        assertFalse(miss.detected)
        assertEquals(0.11f, done.wakeTest!!.peakMean, 0f)
        assertSame(done, done.finishWakeTest(request, request.copy(failed = true)))
        val retry = state.copy(wakeTest = request.copy())
        assertSame(retry, retry.finishWakeTest(request, miss))
        val closed = state.copy(wakeTuning = false, wakeTest = null)
        assertSame(closed, closed.finishWakeTest(request, miss))
    }

    @Test fun leavingTuningOnlyCommitsAnExplicitSave() {
        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true)
        EchoMuseRuntime.attachStoreForTest(null, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.startWakeTest(10)
            assertTrue(EchoMuseRuntime.state.value.wakeTest!!.running)
            EchoMuseRuntime.endWakeTuning()
            assertEquals(ready, EchoMuseRuntime.state.value)
            assertTrue(EchoMuseRuntime.beginWakeTuning())
            EchoMuseRuntime.endWakeTuning(11)
            assertEquals(ready.copy(wakeThreshold = 11), EchoMuseRuntime.state.value)
            EchoMuseRuntime.setWakeWordEnabled(false)
            assertFalse(EchoMuseRuntime.beginWakeTuning())
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }
}
