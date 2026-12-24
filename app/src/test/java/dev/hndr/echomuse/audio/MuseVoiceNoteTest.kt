package dev.hndr.echomuse.audio

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MuseVoiceNoteTest {
    private val silent = ShortArray(640)
    private val frame = ShortArray(640) { 32 }
    private val note = MuseVoiceNote()

    @Test fun resamplingPreservesDurationLevelAndHistory() {
        val converter = MicResampler()
        val bytes = ByteBuffer.allocate(1920).order(ByteOrder.LITTLE_ENDIAN)
        repeat(960) { bytes.putShort(-3000) }
        assertEquals(640, converter.convert(bytes.array()).size)
        assertTrue(converter.convert(bytes.array()).all { it.toInt() == -3000 })
        assertThrows(IllegalArgumentException::class.java) { converter.convert(ByteArray(4)) }
    }

    @Test fun silenceAndIsolatedBurstsAreNotPosted() {
        repeat(100) {
            repeat(25) { assertNull(note.push(silent, false)) }
            repeat(2) { assertNull(note.push(frame, true)) }
        }
        assertFalse(note.recording)
    }

    @Test fun retainsOnlyAPrerollAndTrimsTheTailWithCorrectWavSizes() {
        repeat(300) { note.push(silent, false) }
        repeat(5) { assertNull(note.push(frame, true)) }
        assertTrue(note.recording)
        repeat(11) { assertNull(note.push(silent, false)) }
        val wav = note.push(silent, false)!!
        val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", wav.decodeToString(0, 4))
        assertEquals(wav.size - 8, buffer.getInt(4))
        assertEquals("WAVEfmt ", wav.decodeToString(8, 16))
        assertEquals(1, buffer.getShort(22).toInt())
        assertEquals(16000, buffer.getInt(24))
        assertEquals(16, buffer.getShort(34).toInt())
        assertEquals(wav.size - 44, buffer.getInt(40))
        assertEquals(44 + (8 + 5 + 3) * 1280, wav.size)
        assertEquals(0, buffer.getShort(44 + 8 * 1280 - 2).toInt())
        assertEquals(256, buffer.getShort(44 + 8 * 1280).toInt())
        assertEquals(256, buffer.getShort(wav.size - 3 * 1280 - 2).toInt())
        assertEquals(0, buffer.getShort(wav.size - 3 * 1280).toInt())
    }

    @Test fun pauseInsideSpeechDoesNotSplitOrSilentlyTruncate() {
        repeat(5) { note.push(frame, true) }
        repeat(9) { assertNull(note.push(silent, false)) }
        repeat(435) { assertNull(note.push(frame, true)) }
        assertThrows(MuseVoiceNote.TooLong::class.java) { note.push(frame, true) }
    }
}
