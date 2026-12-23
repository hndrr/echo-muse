package dev.hndr.echomuse.audio

import dev.hndr.echomuse.audio.AndroidMic24kCapture.Companion.isPureDigitalSilence
import dev.hndr.echomuse.audio.AndroidMic24kCapture.Companion.shortRms
import dev.hndr.echomuse.audio.AndroidMic24kCapture.Companion.shortsToLittleEndianBytes
import org.junit.Assert.*
import org.junit.Test

class MicSamplesTest {
    @Test fun samplesBecomeLittleEndianPcm() {
        val samples = shortArrayOf(1, -2, 0x1234, Short.MIN_VALUE, Short.MAX_VALUE)
        val expected = intArrayOf(0x01, 0x00, 0xFE, 0xFF, 0x34, 0x12, 0x00, 0x80, 0xFF, 0x7F)
        assertArrayEquals(expected.map { it.toByte() }.toByteArray(), shortsToLittleEndianBytes(samples))
        assertArrayEquals(byteArrayOf(1, 0), shortsToLittleEndianBytes(samples, 1))
    }

    @Test fun onlyExactZerosCountAsAMutedMicrophone() {
        assertTrue(isPureDigitalSilence(ShortArray(960), 960))
        // The quietest possible sound still means that the microphone is on.
        assertFalse(isPureDigitalSilence(ShortArray(960).also { it[959] = 1 }, 960))
        assertFalse(isPureDigitalSilence(ShortArray(960).also { it[0] = -1 }, 960))
    }

    @Test fun samplesBeyondAShortReadAreIgnored() {
        val leftover = shortArrayOf(0, 0, 9_000, 9_000)
        assertTrue(isPureDigitalSilence(leftover, 2))
        assertEquals(0, shortRms(leftover, 2))
        assertTrue(isPureDigitalSilence(leftover, 0))
        assertEquals(0, shortRms(leftover, 0))
    }

    @Test fun levelIsTheSameForBothPolaritiesAndDoesNotOverflow() {
        assertEquals(500, shortRms(shortArrayOf(500, -500, 500, -500), 4))
        assertEquals(32_768, shortRms(ShortArray(960) { Short.MIN_VALUE }, 960))
    }
}
