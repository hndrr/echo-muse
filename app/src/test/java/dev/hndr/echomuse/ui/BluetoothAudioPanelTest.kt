package dev.hndr.echomuse.ui

import android.bluetooth.BluetoothAdapter
import android.media.AudioDeviceInfo
import dev.hndr.echomuse.audio.MicInput
import dev.hndr.echomuse.audio.MicStatus
import dev.hndr.echomuse.audio.headsetAvailable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothAudioPanelTest {
    @Test fun suppressTouchSoundsOnlyWhileOpeningOrUsingSco() {
        assertTrue(MicStatus(MicInput.BUILT_IN, connecting = true).suppressTouchSounds)
        assertTrue(MicStatus(connecting = true).suppressTouchSounds)
        assertTrue(MicStatus(MicInput.HEADSET).suppressTouchSounds)
        assertFalse(MicStatus(MicInput.BUILT_IN).suppressTouchSounds)
        assertFalse(MicStatus(MicInput.BUILT_IN, unavailable = true).suppressTouchSounds)
        assertFalse(MicStatus(muted = true).suppressTouchSounds)
    }

    @Test fun micStatusReflectsActualCaptureAndMuteOverridesAnyRoute() {
        val connecting = MicStatus(MicInput.BUILT_IN, connecting = true)
        assertTrue(microphoneLabel(true, connecting).contains("接続待ち"))
        val headset = MicStatus(MicInput.HEADSET)
        assertEquals("ヘッドフォンマイクを使用中", microphoneLabel(true, headset))
        assertEquals("ミュート中", microphoneLabel(true, headset.copy(muted = true)))
        assertTrue(microphoneLabel(false, headset).contains("権限"))
        assertTrue(microphoneLabel(true, MicStatus(MicInput.BUILT_IN, unavailable = true)).contains("本体"))
    }

    @Test fun warnsWhenThePhysicalSwitchCannotBeReadInAutomaticMode() {
        val status = MicStatus(switchUnavailable = true)
        assertTrue(microphoneHint(true, status).contains("ミュート"))
        assertFalse(microphoneHint(false, status).contains("ミュート"))
        assertFalse(microphoneHint(true, MicStatus()).contains("ミュート"))
    }

    @Test fun headsetTestCanStartFromHfpBeforeScoAppearsAndHonorsProfilePermission() {
        assertTrue(headsetAvailable(false, true) { BluetoothAdapter.STATE_CONNECTED })
        assertFalse(headsetAvailable(false, true) { BluetoothAdapter.STATE_DISCONNECTED })
        assertFalse(headsetAvailable(false, true) { throw SecurityException() })
        var queried = false
        assertFalse(headsetAvailable(false, false) { queried = true; BluetoothAdapter.STATE_CONNECTED })
        assertTrue(headsetAvailable(true, false) { queried = true; null })
        assertFalse(queried)
    }

    @Test fun outputTestUsesTheActualPlaybackRoute() {
        val bose = "Bose QC Ultra Headphones"
        assertEquals(bose, outputLabel(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, bose))
        assertEquals("本体スピーカー", outputLabel(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, bose))
        assertTrue(outputLabel(null, bose).contains("確認できません"))
    }

    @Test fun aSilentScoDeviceIsDistinguishedFromMissingBluetooth() {
        val silent = MicStatus(MicInput.BUILT_IN, unavailable = true, silentHeadset = true)
        assertTrue(microphoneLabel(true, silent).contains("無音"))
        assertEquals("ミュート中", microphoneLabel(true, silent.copy(muted = true)))
    }

    @Test fun echoShowProfilesFollowTheSelectedDirection() {
        assertEquals(BluetoothAudioMode.SEND, bluetoothAudioMode(6144L))
        assertEquals(BluetoothAudioMode.RECEIVE, bluetoothAudioMode(8196L))
        assertEquals(BluetoothAudioMode.SEND, bluetoothAudioMode(6144L or (1L shl 32)))
        for (mask in listOf(null, -1L, 0L, 6144L or 8196L)) {
            assertEquals(BluetoothAudioMode.UNKNOWN, bluetoothAudioMode(mask))
        }
    }

    @Test fun aStaleAudioDeviceCannotOverrideRadioOrMode() {
        val active = BluetoothAudioState(BluetoothAdapter.STATE_ON, BluetoothAudioMode.SEND, "Headset")
        assertTrue(active.title.contains("Headset"))
        assertTrue(active.copy(output = null).title.contains("未接続"))
        assertTrue(active.copy(radio = BluetoothAdapter.STATE_OFF).title.contains("オフ"))
        assertTrue(active.copy(radio = BluetoothAdapter.STATE_TURNING_ON).title.contains("起動中"))
        assertTrue(active.copy(mode = BluetoothAudioMode.RECEIVE).hint.contains("送信モード"))
        assertTrue(active.copy(radio = null).title.contains("確認できません"))
    }
}
