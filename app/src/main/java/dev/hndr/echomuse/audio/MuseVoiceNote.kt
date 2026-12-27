package dev.hndr.echomuse.audio

import com.konovalov.vad.webrtc.VadWebRTC
import com.konovalov.vad.webrtc.config.FrameSize
import com.konovalov.vad.webrtc.config.Mode
import com.konovalov.vad.webrtc.config.SampleRate
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val SAMPLES = 640 // 40 ms at 16 kHz
private const val FRAME_MS = 40

internal object WebChatPause {
    const val DEFAULT_MS = 1200
    val choicesMs = listOf(600, 800, DEFAULT_MS, 1600, 2000, 3000)
    fun validMs(ms: Int) = ms.takeIf { it in choicesMs } ?: DEFAULT_MS
}

// Same two-phase low-pass filter as web/asr/resample.mjs. One instance per turn.
internal class MicResampler {
    private val input = ShortArray(960 + 32)
    fun convert(bytes: ByteArray): ShortArray {
        require(bytes.size == 1920)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(input, 32, 960)
        val result = ShortArray(SAMPLES) { i ->
            val filter = filters[i % 2]
            val end = i * 3 / 2 + 32
            var sum = 0.0
            for (j in filter.indices) sum += input[end - j] * filter[j]
            sum.roundToInt().coerceIn(-32768, 32767).toShort()
        }
        input.copyInto(input, 0, 960)
        return result
    }

    private companion object {
        val filters = Array(2) { phase ->
            val taps = DoubleArray(33) { i ->
                val t = i - 16 + phase * 0.5
                val sinc = if (t == 0.0) 0.6 else sin(PI * 0.6 * t) / (PI * t)
                sinc * (0.5 + 0.5 * cos(PI * t / 17))
            }
            val scale = taps.sum()
            DoubleArray(taps.size) { taps[it] / scale }
        }
    }
}

internal class SpeechDetector : Closeable {
    private val vad = VadWebRTC(SampleRate.SAMPLE_RATE_16K, FrameSize.FRAME_SIZE_320, Mode.AGGRESSIVE, 0, 0)
    private val half = ShortArray(320)
    fun speech(frame: ShortArray): Boolean {
        val first = vad.isSpeech(frame.copyInto(half, 0, 0, 320))
        val second = vad.isSpeech(frame.copyInto(half, 0, 320, 640))
        if (!first && !second) return false
        // WebRTC has its own hangover. Don't count its silent tail as evidence of speech.
        var energy = 0L
        for (x in frame) energy += x.toLong() * x
        return energy >= 32L * 32 * SAMPLES
    }
    override fun close() = vad.close()
}

/** Buffer one utterance in RAM. Never upload a truncated note or the silence before a turn. */
internal class MuseVoiceNote(private val webChat: Boolean = false, pauseMs: Int = WebChatPause.DEFAULT_MS) {
    private val endSilenceFrames = if (webChat) WebChatPause.validMs(pauseMs) / FRAME_MS else 12
    private val frames = ArrayDeque<ShortArray>()
    private var consecutive = 0
    private var quiet = 0
    private var preRoll = 0
    var recording = false
        private set
    // Count internal pauses, but neither the pre-roll nor the quiet tail.
    val shortUtterance get() = recording && (frames.size - preRoll - quiet) * FRAME_MS <= 1500

    class TooLong : Exception()

    fun push(frame: ShortArray, speech: Boolean): ByteArray? {
        require(frame.size == SAMPLES)
        frames.addLast(frame)
        quiet = if (speech) 0 else quiet + 1
        if (!recording) {
            if (frames.size > 11) frames.removeFirst()
            consecutive = if (speech) consecutive + 1 else 0
            if (consecutive >= 3 && (!webChat || hasOnset())) {
                recording = true
                preRoll = frames.size - 3
            }
            return null
        }
        if (quiet >= endSilenceFrames) {
            repeat(quiet - 3) { frames.removeLast() }
            quiet = 3
            if (frames.size >= 450) throw TooLong()
            return wav()
        }
        // Extra end detection time isn't part of the uploaded note. Count an
        // internal pause in full as soon as speech resumes.
        if (frames.size - quiet >= 450) throw TooLong() // 18 s, below 600 KiB including WAV header
        return null
    }

    // A click can trigger the VAD for several frames of steady background
    // noise. Look for a rise in at least two frames without raising the
    // absolute threshold for a quiet reply or waiting for a longer utterance.
    private fun hasOnset(): Boolean {
        if (frames.size < 7) return true
        fun power(frame: ShortArray): Long = frame.sumOf { it.toLong() * it }
        val before = frames.dropLast(3).map(::power).sorted()
        val background = before[(before.size - 1) / 2]
        return frames.takeLast(3).count { power(it) > 2 * background } >= 2
    }

    private fun wav(): ByteArray {
        val size = frames.size * SAMPLES * 2
        val data = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(size)
        val peak = frames.maxOf { frame -> frame.maxOf { abs(it.toInt()) } }
        val gain = (24000.0 / peak.coerceAtLeast(1)).coerceIn(1.0, 8.0)
        for (frame in frames) for (sample in frame) data.putShort((sample * gain).roundToInt().toShort())
        return data.array()
    }
}
