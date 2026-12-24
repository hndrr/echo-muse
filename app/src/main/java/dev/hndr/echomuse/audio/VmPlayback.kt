package dev.hndr.echomuse.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

private const val HEADER = 44
private const val RATE = 48_000
private const val BYTES_PER_MS = RATE * 2 / 1000

// Stream only the exact PCM layout produced by irodori. Keep Android's decoder
// for WAVs that include metadata, different codecs, or other sample rates.
private fun rawPcm(header: ByteArray, size: Int): Boolean {
    val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    return b.getInt(12) == 0x20746d66 && b.getInt(16) == 16 && b.getInt(20) == 0x00010001 &&
        b.getInt(24) == RATE && b.getInt(28) == RATE * 2 && b.getInt(32) == 0x00100002 &&
        b.getInt(36) == 0x61746164 && b.getInt(40) == size - HEADER && size % 2 == 0
}

/** Return a PCM offset only after the initial quiet stretch or a bounded lookahead.
 * Leave 60 ms before the first signal so soft consonants aren't clipped. */
internal fun voiceStart(wav: ByteArray, received: Int): Int? {
    val limit = minOf(wav.size, HEADER + 300 * BYTES_PER_MS)
    val end = minOf(received, limit)
    val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    var i = HEADER
    while (i < end) {
        // Test 5 ms windows, preserving both brief peaks and sustained low-level speech.
        val next = minOf(limit, i + 5 * BYTES_PER_MS)
        if (next > end) return null
        var energy = 0L
        var p = i
        while (p < next) {
            val sample = b.getShort(p).toInt()
            if (abs(sample) > 128) return maxOf(HEADER, i - 60 * BYTES_PER_MS)
            energy += sample * sample
            p += 2
        }
        if (energy >= 40L * 40 * ((next - i) / 2)) break
        i = next
    }
    if (i >= end && end < limit) return null
    if (i == wav.size) return HEADER
    return maxOf(HEADER, i - 60 * BYTES_PER_MS)
}

/** Never play a second copy of an utterance on an error after playback has begun. */
internal suspend fun streamVmWav(
    source: Flow<ByteArray>,
    pcm: suspend (ByteArray, Int, Int) -> Unit,
    encoded: suspend (ByteArray) -> Unit,
) {
    var bytes = ByteArray(HEADER)
    var received = 0
    var direct = false
    var offset: Int? = null
    source.collect { chunk ->
        var pos = 0
        if (received < HEADER) {
            pos = minOf(chunk.size, HEADER - received)
            chunk.copyInto(bytes, received, 0, pos)
            received += pos
            if (received < HEADER) return@collect
            val size = vmWavSize(bytes)
            direct = rawPcm(bytes, size)
            if (direct && (size - HEADER) !in 2..60_000 * BYTES_PER_MS) throw IOException("Invalid PCM duration")
            bytes = bytes.copyOf(size)
        }
        val count = chunk.size - pos
        if (count > bytes.size - received) throw IOException("Invalid WAV length")
        chunk.copyInto(bytes, received, pos)
        received += count
        if (direct) {
            val start = offset ?: voiceStart(bytes, received) ?: return@collect
            val aligned = received and -2
            if (aligned > start) pcm(bytes, start, aligned - start)
            offset = aligned
        }
    }
    if (received != bytes.size) throw IOException("Truncated WAV")
    if (!direct) encoded(bytes)
}

private class VmTrack : AutoCloseable {
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(maxOf(80 * BYTES_PER_MS, AudioTrack.getMinBufferSize(RATE,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
        .build()
    private var frames = 0

    suspend fun write(bytes: ByteArray, start: Int, count: Int) {
        var pos = start
        while (pos < start + count) {
            currentCoroutineContext().ensureActive()
            val n = track.write(bytes, pos, start + count - pos, AudioTrack.WRITE_NON_BLOCKING)
            if (n < 0) throw IOException("VM playback failed")
            if (n == 0) delay(8) else {
                if (frames == 0) track.play()
                pos += n
                frames += n / 2
            }
        }
    }

    suspend fun drain() {
        // Android 11 can wait for a full buffer at start and after an underrun.
        val last = frames
        val padding = ByteArray(track.bufferSizeInFrames * 2)
        write(padding, 0, padding.size)
        while (track.playbackHeadPosition < last) delay(8)
    }

    override fun close() {
        try {
            track.pause()
            track.flush()
        } finally {
            track.release()
        }
    }
}

internal suspend fun playVmVoice(source: Flow<ByteArray>) = withContext(Dispatchers.IO) {
    var track: VmTrack? = null
    try {
        withTimeoutOrNull(75_000L) {
            streamVmWav(source.buffer(VM_VOICE_BUFFER), { bytes, start, count ->
                val sink = track ?: VmTrack().also { track = it }
                sink.write(bytes, start, count)
            }, ::playEncodedWav)
            track?.drain()
            Unit
        } ?: throw IOException("VM playback timeout")
    } finally {
        track?.close()
    }
}
