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

    @Test fun aClickWithSteadyNoiseDuringVadHangoverDoesNotBecomeSpeech() {
        val note = MuseVoiceNote(webChat = true)
        val noise = ShortArray(640) { 42 }
        repeat(16) { note.push(noise, false) }
        note.push(ShortArray(640) { 1900 }, true)
        repeat(6) { note.push(noise, true) }
        repeat(31) { assertNull(note.push(noise, false)) }
        assertFalse(note.recording)
        repeat(3) { note.push(ShortArray(640) { 66 }, true) }
        assertTrue(note.recording)
        repeat(29) { note.push(noise, false) }
        assertNotNull(note.push(noise, false))
        assertTrue(note.shortUtterance)
    }

    @Test fun shortTurnIncludesInternalPauseButNotPadding() {
        for (padding in listOf(0, 9)) for (length in listOf(37, 38)) {
            val turn = MuseVoiceNote()
            repeat(padding) { turn.push(silent, false) }
            repeat(5) { turn.push(frame, true) }
            repeat(5) { turn.push(silent, false) }
            repeat(length - 10) { turn.push(frame, true) }
            repeat(11) { turn.push(silent, false) }
            assertNotNull(turn.push(silent, false))
            assertEquals(length == 37, turn.shortUtterance)
        }
    }

    @Test fun everyWebChatPauseEndsOnTheSelectedFrameAndTrimsTheSameTail() {
        assertEquals(listOf(600, 800, 1200, 1600, 2000, 3000), WebChatPause.choicesMs)
        for (ms in WebChatPause.choicesMs) {
            val turn = MuseVoiceNote(webChat = true, pauseMs = ms)
            repeat(5) { turn.push(frame, true) }
            repeat(ms / 40 - 1) { assertNull(turn.push(silent, false)) }
            val wav = checkNotNull(turn.push(silent, false))
            assertEquals(44 + (5 + 3) * 1280, wav.size)
            assertTrue(turn.shortUtterance)
        }
    }

    @Test fun longerWebChatPauseKeepsTheContinuationAndDoesNotChangeOtherRecordings() {
        val turn = MuseVoiceNote(webChat = true, pauseMs = 3000)
        repeat(5) { turn.push(frame, true) }
        repeat(74) { assertNull(turn.push(silent, false)) }
        repeat(4) { assertNull(turn.push(frame, true)) }
        repeat(74) { assertNull(turn.push(silent, false)) }
        assertEquals(44 + (5 + 74 + 4 + 3) * 1280, turn.push(silent, false)!!.size)
        assertFalse(turn.shortUtterance)
        val other = MuseVoiceNote(pauseMs = 3000)
        repeat(5) { other.push(frame, true) }
        repeat(11) { assertNull(other.push(silent, false)) }
        assertNotNull(other.push(silent, false))
    }

    @Test fun webChatJoinsTwoPhrasesAndKeepsOnlyOneShortTail() {
        val turn = MuseVoiceNote(webChat = true)
        repeat(10) { turn.push(frame, true) }
        repeat(29) { assertNull(turn.push(silent, false)) }
        val next = ShortArray(640) { -32 }
        repeat(6) { assertNull(turn.push(next, true)) }
        repeat(29) { assertNull(turn.push(silent, false)) }
        val wav = checkNotNull(turn.push(silent, false))
        assertFalse(turn.shortUtterance)
        assertEquals(44 + (10 + 29 + 6 + 3) * 1280, wav.size)
        val pcm = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(256, pcm.getShort(44).toInt())
        assertEquals(0, pcm.getShort(44 + 10 * 1280).toInt())
        assertEquals(-256, pcm.getShort(44 + 39 * 1280).toInt())
    }

    @Test fun endDetectionDoesNotCutIntoTheWebChatDurationLimit() {
        val turn = MuseVoiceNote(webChat = true)
        repeat(445) { turn.push(frame, true) }
        repeat(29) { assertNull(turn.push(silent, false)) }
        assertNotNull(turn.push(silent, false))
        val longer = MuseVoiceNote(webChat = true)
        repeat(444) { longer.push(frame, true) }
        repeat(10) { longer.push(silent, false) }
        assertThrows(MuseVoiceNote.TooLong::class.java) { longer.push(frame, true) }
    }
}
