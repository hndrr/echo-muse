package dev.hndr.echomuse.audio

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

class VmVoiceTest {
    @Test fun acceptsVoiceLinksAndStandaloneIrodoriFilesInOrder() {
        val message = "ねえ。\n[voice](sandbox://irodori/reply_voice2.wav)\n" +
            "[音声]\n(<sandbox:/irodori/next-2.WAV>)\n" +
            "sandbox://irodori/third.wav\n[voice](sandbox://irodori/third.wav)"
        assertEquals(listOf("reply_voice2.wav", "next-2.WAV", "third.wav"), irodoriFiles(message).toList())
        assertEquals("ねえ。", visibleReply(message))
    }

    @Test fun neverRequestsOtherDirectoriesOrExternalUrls() {
        for (url in listOf("https://example.org/irodori/test.wav", "file:///irodori/test.wav",
            "sandbox://other/test.wav", "sandbox://irodori/../test.wav", "sandbox://irodori/t%2ff.wav",
            "sandbox://irodori/test.aac", "sandbox://irodori/test.wav?x",
            "sandbox://irodori/../test.mp3", "https://example.org/irodori/test.mp3",
            "sandbox://irodori/test.mp3?x", "sandbox://irodori/test.mp3/extra", "sandbox://irodori/test.wav/extra",
            "https://example.org/?url=sandbox://irodori/test.wav")) {
            assertTrue(irodoriFiles("[voice]($url)\n$url").none())
        }
    }

    private fun wav(ms: Int = 400): ByteArray {
        val size = 96 * ms
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(48000).putInt(96000)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(size).array()
    }

    @Test fun rejectsTruncatedOrNonWaveResponses() {
        val bytes = wav()
        for (bad in listOf(byteArrayOf(), bytes.copyOf(48), ByteArray(80), bytes.clone().apply { this[10] = 1 },
            bytes.clone().apply { this[7] = 0x7f }, bytes + 1, wav(60001))) {
            assertThrows(IOException::class.java) {
                runBlocking { streamVmAudio(flowOf(bad), { _, _, _ -> }, { fail() }, { fail() }) }
            }
        }
    }

    @Test fun startsBeforeEndOfFileEvenWithSplitHeadersAndOddPacketSizes() = runBlocking {
        val bytes = wav().apply { this[46] = 8; this[47] = 4; this[lastIndex] = 99 }
        val out = ByteArrayOutputStream()
        val packets = flow {
            emit(bytes.copyOfRange(0, 3))
            emit(bytes.copyOfRange(3, 44))
            emit(bytes.copyOfRange(44, 8193))
            assertEquals(8192 - 44, out.size())
            emit(bytes.copyOfRange(8193, bytes.size))
        }
        streamVmAudio(packets, { data, at, n ->
            assertEquals(0, n % 2)
            out.write(data, at, n)
        }, { fail() }, { fail() })
        assertArrayEquals(bytes.copyOfRange(44, bytes.size), out.toByteArray())
    }

    @Test fun keepsSoftOnsetsAndDoesNotTrimInternalPauses() = runBlocking {
        val bytes = wav().apply {
            this[46] = 53 // isolated noise below the peak threshold
            for (i in 0 until 240) this[44 + 96 * 200 + i * 2] = 48
            this[lastIndex] = 20
        }
        val out = ByteArrayOutputStream()
        val chunks = flowOf(bytes.copyOfRange(0, 16384), bytes.copyOfRange(16384, bytes.size))
        streamVmAudio(chunks, { data, at, n -> out.write(data, at, n) }, { fail() }, { fail() })
        assertArrayEquals(bytes.copyOfRange(44 + 96 * 140, bytes.size), out.toByteArray())
        assertEquals(44, voiceStart(wav(25), 44 + 96 * 25))
        assertEquals(44 + 240 * 96, voiceStart(wav(), 44 + 96 * 400))
    }

    @Test fun onlyFallsBackBeforePlaybackBegins() = runBlocking {
        val bytes = wav().apply { this[24] = 0 }
        var calls = 0
        streamVmAudio(flowOf(bytes), { _, _, _ -> fail() }, {
            calls++
            assertArrayEquals(bytes, it)
        }, { fail() })
        assertEquals(1, calls)
        val raw = wav().apply { this[45] = 4 }
        val error = runCatching {
            streamVmAudio(flow {
                emit(raw.copyOf(16384))
                throw IOException("interrupted")
            }, { _, _, _ -> calls++ }, { fail() }, { fail() })
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(2, calls)
    }
}
