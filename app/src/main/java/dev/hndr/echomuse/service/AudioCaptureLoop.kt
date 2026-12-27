package dev.hndr.echomuse.service

import java.util.concurrent.atomic.AtomicLong
import jp.nuits.muse.wakeword.WakeWordDetector

/** Each detector reset also invalidates any detection still waiting to start a call. */
internal class WakeCallGuard {
    private val revision = AtomicLong()
    val generation get() = revision.get()
    fun reset() { revision.incrementAndGet() }

    // Both registration and the decision to hang up run under the service's call lock.
    private var wakeCall: Long? = null

    fun register(call: Long, detection: Long?, enabled: Boolean): Boolean {
        if (detection != null && (!enabled || detection != generation)) return false
        wakeCall = if (detection != null) call else null
        return true
    }

    fun disable(activeCall: Long): Long? {
        reset()
        return wakeCall?.takeIf { it == activeCall }
    }
}


/** The microphone route can change independently of the wake-word settings. */
internal class WakeDetector : AutoCloseable {
    private val detector = WakeWordDetector()
    private var revision = -1L
    private var route = -1L
    private var measurement: WakeMeasurement? = null

    fun prepare(state: EchoMuseUiState, generation: Long, micGeneration: Long) {
        val request = state.wakeTest?.takeIf { it.running }
        if (revision == generation && route == micGeneration && measurement?.request === request) return
        detector.resetWithThreshold((request?.threshold ?: state.wakeThreshold) / 100f)
        revision = generation
        route = micGeneration
        measurement = request?.let { WakeMeasurement(it) }
    }

    fun measure(frame: ShortArray, finish: (WakeTest, WakeTest) -> Unit) {
        val test = measurement ?: return
        val hit = detect(frame)
        if (test.append(detector.takePeakWindowMean(), hit)) {
            finish(test.request, test.result(detector.takePeakScore()))
        }
    }

    fun detect(frame: ShortArray) = detector.feed24k(frame, frame.size)
    fun takePeakScore() = detector.takePeakScore()
    fun reset() = detector.reset()
    override fun close() = detector.close()
}
