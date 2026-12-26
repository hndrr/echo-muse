package dev.hndr.echomuse.audio

import okio.Buffer
import java.io.IOException

// Layer III frame boundaries for Android's audio/mpeg decoder. No scan for a
// sync word inside arbitrary input: an optional ID3 tag must be followed by audio.
private val MPEG1_KBPS = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
private val MPEG2_KBPS = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
private val RATES = intArrayOf(44100, 48000, 32000)

internal data class Mp3Frame(
    val rate: Int, val channels: Int, val samples: Int, val timeUs: Long, val bytes: ByteArray,
)

internal class Mp3Frames {
    private val buffer = Buffer()
    private var total = 0
    private var audio = false
    private var rate = 0
    private var channels = 0
    private var samples = 0

    private fun byte(index: Int) = buffer[index.toLong()].toInt() and 255
    private fun tag(value: String) = value.indices.all { byte(it) == value[it].code }

    private fun skipMetadata(): Boolean {
        if (buffer.size < 10) return false
        if (tag("ID3")) {
            if (byte(3) !in 2..4) throw IOException("Invalid ID3 version")
            var length = 0
            for (i in 6..9) {
                val n = byte(i)
                if (n >= 128) throw IOException("Invalid ID3 size")
                length = length * 128 + n
            }
            val footer = if (byte(3) == 4 && byte(5) and 16 != 0) 10 else 0
            val size = 10L + length + footer
            if (size > MAX_VOICE_BYTES) throw IOException("Oversized ID3")
            if (buffer.size < size) return false
            buffer.skip(size)
        }
        audio = true
        return true
    }

    // Complete frames only. The input can split a tag or a frame at any byte.
    fun push(chunk: ByteArray) {
        if (chunk.size > MAX_VOICE_BYTES - total) throw IOException("MP3 too large")
        total += chunk.size
        buffer.write(chunk)
    }

    fun next(): Mp3Frame? {
        if (!audio && !skipMetadata()) return null
        if (buffer.size < 4 || (samples > 0 && buffer.size <= 128 && tag("TAG"))) return null
        val flags = byte(1)
        val version = (flags shr 3) and 3
        val params = byte(2)
        val index = (params shr 2) and 3
        val kbps = (if (version == 3) MPEG1_KBPS else MPEG2_KBPS)[params shr 4]
        if (byte(0) != 255 || flags and 0xe6 != 0xe2 || version == 1 || index == 3 || kbps == 0)
            throw IOException("Invalid MPEG Layer III header")
        val hz = RATES[index] shr (if (version == 3) 0 else if (version == 2) 1 else 2)
        val count = if (byte(3) shr 6 == 3) 1 else 2
        val n = if (version == 3) 1152 else 576
        val size = n * 125 * kbps / hz + ((params shr 1) and 1)
        if (buffer.size < size) return null
        if (samples != 0 && (hz != rate || count != channels)) throw IOException("MP3 format changed")
        rate = hz
        channels = count
        if (samples + n > rate * 60) throw IOException("MP3 exceeds 60 seconds")
        val timeUs = samples * 1_000_000L / rate
        samples += n
        return Mp3Frame(rate, channels, n, timeUs, buffer.readByteArray(size.toLong()))
    }

    fun finish() {
        if (samples == 0 || !(buffer.exhausted() || (buffer.size == 128L && tag("TAG"))))
            throw IOException("Incomplete MP3")
    }
}

internal fun checkVoiceClip(bytes: ByteArray) {
    if (bytes.size >= 4 && bytes[0] == 'R'.code.toByte()) {
        if (vmWavSize(bytes) != bytes.size) throw IOException("Invalid WAV length")
    } else {
        val mp3 = Mp3Frames()
        mp3.push(bytes)
        while (mp3.next() != null) { /* validate before sending a complete clip to a peer */ }
        mp3.finish()
    }
}
