package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.SavedPairing
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PairingRepairTest {
    @Test fun setupDistinguishesAnOldUnreadableRegistrationFromANewDevice() {
        val dir = Files.createTempDirectory("pairing-ui").toFile()
        val runtime = EchoMuseRuntime
        val store = GadgetStateStore(dir)
        try {
            runtime.attachStoreForTest(store, initialState = EchoMuseUiState())
            runtime.refreshStateFromDisk()
            assertFalse(runtime.state.value.needsPairingRepair)
            val record = SavedPairing("test", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc")
            dir.resolve("pairing.json").writeText(record.toJson().apply { remove("pairing_id") }.toString())
            runtime.refreshStateFromDisk()
            assertFalse(runtime.state.value.isPaired)
            assertTrue(runtime.state.value.needsPairingRepair)
            store.saveNewPairing(record)
            runtime.refreshStateFromDisk()
            assertTrue(runtime.state.value.isPaired)
            assertFalse(runtime.state.value.needsPairingRepair)
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
            dir.deleteRecursively()
        }
    }
}
