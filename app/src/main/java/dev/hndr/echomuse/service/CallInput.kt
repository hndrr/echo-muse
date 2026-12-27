package dev.hndr.echomuse.service

import dev.hndr.echomuse.audio.MicResampler
import dev.hndr.echomuse.audio.SpeechDetector
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.delay

internal class CallInput(
    private val buffer: PreRollFrameBuffer,
    private val muted: () -> Boolean = { false },
    private val detectSpeech: () -> Boolean = { false },
    private val onSpeech: () -> Unit = {},
    private val active: () -> Boolean,
) : VoicePcmSource, AutoCloseable {
    private val detector = lazy { SpeechDetector() }
    private val resampler by lazy { MicResampler() }
    override fun close() {
        if (detector.isInitialized()) detector.value.close()
    }

    override val realtime = true
    // Both entry points rely on CallSilenceTimer. The independent wake guard can reject quiet speech.
    override val wakePreRollBytes: Int? get() = null
    override fun backlogBytes() = buffer.backlogBytes()

    override suspend fun nextFrame(): ByteArray? {
        while (active()) {
            buffer.pollTriggeredFrame()?.let { frame ->
                if (!muted()) {
                    if (detectSpeech() && detector.value.speech(resampler.convert(frame))) onSpeech()
                    return frame
                }
            }
            delay(10L)
        }
        return null
    }
}
