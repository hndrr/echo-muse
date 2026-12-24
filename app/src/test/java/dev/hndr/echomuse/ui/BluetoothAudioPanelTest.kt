package dev.hndr.echomuse.ui

import android.bluetooth.BluetoothAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothAudioPanelTest {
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
