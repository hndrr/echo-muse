package dev.hndr.echomuse.audio

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

private const val MAX_WAV_BYTES = 6 * 1024 * 1024
private const val BLOCK = 8192
// A bounded transfer can complete within its network timeout even during a long reply.
internal const val VM_VOICE_BUFFER = MAX_WAV_BYTES / BLOCK
private const val MAX_VOICE_MS = 60_000

/** Only VM-local files directly under irodori. Never resolve a URL supplied by chat. */
private const val FILE = """[A-Za-z0-9_-][A-Za-z0-9_.-]{0,159}\.[wW][aA][vV]"""
private val filename = Regex(FILE)
internal fun isVmVoiceFilename(name: String) = filename.matches(name)
private val voiceAttachment = Regex(
    """!?\[(?i:voice|audio|音声|ボイス)]\s*\(\s*<?sandbox:/{1,2}irodori/($FILE)>?\s*\)""" +
        """|(?m:^[ \t]*<?sandbox:/{1,2}irodori/($FILE)>?[ \t]*$)""",
)

internal fun irodoriFiles(text: String): Sequence<String> =
    voiceAttachment.findAll(text).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.distinct()

internal class VmVoiceNotFound : IOException("VM audio not found")

internal fun LinkSession.vmVoiceChunks(file: String): Flow<ByteArray> = flow {
    require(isVmVoiceFilename(file))
    withTimeoutOrNull(12_000L) {
        val stream = openStreamRequest("GET", "/fs/raw/irodori/$file", listOf(
            NoiseHeader("x-request-id", UUID.randomUUID().toString()),
            NoiseHeader("x-app-id", "musegadget"),
            NoiseHeader("Range", "bytes=0-${MAX_WAV_BYTES - 1}"),
        ), maxBufferBytes = MAX_WAV_BYTES)
        try {
            stream.halfClose()
            val status = stream.awaitStatus()
            if (status == 404) throw VmVoiceNotFound()
            if (status != 200 && status != 206) throw IOException("VM audio unavailable ($status)")
            fun header(name: String) = stream.responseHeaders.singleOrNull { it.key.equals(name, true) }?.value
            val length = header("Content-Length")?.toIntOrNull()
            val total = if (status == 206) {
                val range = header("Content-Range")
                val size = range?.substringAfter('/')?.toIntOrNull() ?: throw IOException("Missing audio range")
                if (range != "bytes 0-${size - 1}/$size" || length != null && length != size)
                    throw IOException("Incomplete VM audio")
                size
            } else length
            if (total != null && total !in 44..MAX_WAV_BYTES) throw IOException("Invalid audio size")
            var received = 0
            val pending = Buffer()
            while (true) {
                val chunk = stream.readChunk() ?: break
                if (chunk.size > (total ?: MAX_WAV_BYTES) - received) throw IOException("VM audio too large")
                received += chunk.size
                if (chunk.size >= BLOCK && pending.size == 0L) emit(chunk)
                else {
                    pending.write(chunk)
                    if (pending.size >= BLOCK) emit(pending.readByteArray())
                }
            }
            if (received < 44 || total != null && total != received) throw IOException("Incomplete VM audio")
            if (pending.size > 0) emit(pending.readByteArray())
        } finally {
            stream.close()
        }
    } ?: throw IOException("VM audio timeout")
}

internal fun vmWavSize(bytes: ByteArray): Int {
    val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (bytes.size < 44 || wav.getInt(0) != 0x46464952 || wav.getInt(8) != 0x45564157)
        throw IOException("Invalid RIFF/WAVE")
    val size = wav.getInt(4) + 8
    if (size !in 44..MAX_WAV_BYTES) throw IOException("Invalid RIFF length")
    return size
}

private class MemoryWav(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize() = bytes.size.toLong()
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position !in 0 until getSize()) return -1
        val start = position.toInt()
        val count = minOf(size, bytes.size - start)
        bytes.copyInto(buffer, offset, start, start + count)
        return count
    }
    override fun close() = Unit
}

/** Let Android decode the WAV at its original rate (typically 48 kHz). No temporary file. */
internal suspend fun playEncodedWav(bytes: ByteArray) = withContext(Dispatchers.Main.immediate) {
    val player = MediaPlayer()
    val done = CompletableDeferred<Unit>()
    try {
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        player.setOnCompletionListener { done.complete(Unit) }
        player.setOnErrorListener { _, _, _ ->
            done.completeExceptionally(IOException("VM audio playback failed"))
            true
        }
        player.setOnPreparedListener {
            if (done.isActive) {
                try {
                    if (it.duration !in 1..MAX_VOICE_MS) throw IOException("Invalid VM audio duration")
                    it.start()
                } catch (e: Exception) {
                    done.completeExceptionally(e)
                }
            }
        }
        player.setDataSource(MemoryWav(bytes))
        player.prepareAsync()
        withTimeoutOrNull(MAX_VOICE_MS + 5000L) { done.await() } ?: throw IOException("VM playback timeout")
    } finally {
        done.cancel()
        player.release()
    }
}
