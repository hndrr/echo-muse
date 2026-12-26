package dev.hndr.echomuse.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** Feed one complete MPEG access unit at a time, without a temporary file or EOF seek. */
internal class Mp3Decoder(
    first: Mp3Frame,
    private val write: suspend (ByteArray, Int) -> Unit,
) : AutoCloseable {
    private val rate = first.rate
    private val channels = first.channels
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG)
    private val info = MediaCodec.BufferInfo()
    private var pcm = ByteArray(0)
    private var written = 0L

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_MPEG, rate, channels)
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    private suspend fun pump(wait: Boolean): Boolean {
        do {
            currentCoroutineContext().ensureActive()
            val index = codec.dequeueOutputBuffer(info, if (wait) 5_000L else 0L)
            when (index) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val out = codec.outputFormat
                    if (out.getInteger(MediaFormat.KEY_SAMPLE_RATE) != rate ||
                        out.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != channels ||
                        out.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) !=
                        AudioFormat.ENCODING_PCM_16BIT) throw IOException("Unexpected MP3 decoder format")
                }
                else -> if (index >= 0) {
                    try {
                        if (info.size > 0) {
                            written += info.size
                            if (info.size % (channels * 2) != 0 || written > 60L * rate * channels * 2)
                                throw IOException("Invalid MP3 output")
                            if (pcm.size < info.size) pcm = ByteArray(info.size)
                            checkNotNull(codec.getOutputBuffer(index)).get(pcm, 0, info.size)
                            write(pcm, info.size)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        } while (!wait)
        return false
    }

    suspend fun queue(frame: Mp3Frame?) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val index = codec.dequeueInputBuffer(1_000)
            if (index < 0) {
                pump(wait = true)
                continue
            }
            if (frame != null) {
                checkNotNull(codec.getInputBuffer(index)).put(frame.bytes)
                codec.queueInputBuffer(index, 0, frame.bytes.size, frame.timeUs, 0)
                pump(wait = false)
            } else {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                while (!pump(wait = true)) { /* bounded by the playback timeout */ }
                if (written == 0L) throw IOException("Empty MP3 output")
            }
            return
        }
    }

    override fun close() = codec.release()
}
