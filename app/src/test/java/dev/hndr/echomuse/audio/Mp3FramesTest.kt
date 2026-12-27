package dev.hndr.echomuse.audio

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class Mp3FramesTest {
    // MPEG-2 Layer III, 24 kHz, 64 kbps mono. Only the frame boundaries are under test.
    private val frame = byteArrayOf(0xff.toByte(), 0xf3.toByte(), 0x84.toByte(), 0xc0.toByte()) + ByteArray(188)
    private val tag = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 0, 3) + "abc".toByteArray()

    @Test fun prefersMp3WithoutDroppingOtherParts() {
        val message = "OK\n[voice](sandbox://irodori/a.wav)\n[音声](sandbox:/irodori/b.wav)\n" +
            "sandbox://irodori/a.MP3\n[audio](sandbox://irodori/a.wav)\n[voice](sandbox://irodori/c.mp3)"
        assertEquals(listOf("a.MP3", "b.wav", "c.mp3"), irodoriFiles(message).toList())
        assertEquals("OK", visibleReply(message))
    }

    @Test fun emitsCompleteFramesBeforeEofAcrossSplitMetadataAndVariableBitrates() = runBlocking {
        val received = mutableListOf<Mp3Frame>()
        val next = frame.copyOf(241).apply { this[2] = 0x96.toByte() }
        val source = flow {
            for (b in tag + frame + next.copyOf(3)) emit(byteArrayOf(b))
            assertEquals(1, received.size)
            emit(next.copyOfRange(3, next.size))
            assertEquals(2, received.size)
            emit("TAG".toByteArray() + ByteArray(125))
        }
        streamVmAudio(source, { _, _, _ -> fail() }, { fail() }, received::add)
        assertEquals(listOf(0L, 24000L), received.map { it.timeUs })
        assertEquals(24000, received[0].rate)
        assertEquals(1, received[0].channels)
        assertArrayEquals(next, received[1].bytes)
    }

    @Test fun acceptsMpeg1And25() {
        checkVoiceClip(byteArrayOf(-1, -5, 0x90.toByte(), 0) + ByteArray(413)) // 128 kbps, 44.1 kHz
        checkVoiceClip(byteArrayOf(-1, -29, 0x48, 0) + ByteArray(284)) // 32 kbps, 8 kHz
    }

    @Test fun rejectsDamagedOrOversizedClips() {
        for (bad in listOf(tag, tag.copyOf(8), tag.clone().apply { this[7] = -1 } + frame,
            frame.copyOf(191), frame + 0, frame + frame.copyOf(190),
            frame.clone().apply { this[1] = 0xf1.toByte() },
            frame.clone().apply { this[2] = 0xfc.toByte() },
            frame + frame.clone().apply { this[3] = 0 },
            ByteArray(MAX_VOICE_BYTES + 1))) {
            assertThrows(IOException::class.java) { checkVoiceClip(bad) }
        }
        val parser = Mp3Frames()
        repeat(2500) { parser.push(frame); assertNotNull(parser.next()) }
        parser.finish()
        parser.push(frame)
        assertThrows(IOException::class.java) { parser.next() }
    }
}
