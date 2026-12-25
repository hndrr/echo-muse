package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.SavedPairing
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PairingAccountsTest {
    @get:Rule val files = TemporaryFolder()

    private fun pair(account: PairingAccount, user: String): SavedPairing {
        val pairing = SavedPairing(
            accessToken = "access", refreshToken = "refresh", tokenType = "device",
            username = user, apiUrl = "", apiUrlV2 = "", noiseHost = "",
            accessTokenSavedAt = 0, sdkTokenHint = "", nodeId = account.identity.setupNodeId,
        )
        account.store.saveNewPairing(pairing)
        account.rememberName(user)
        return pairing
    }

    @Test fun originalFolderAndSelectionSurviveSwitchesAndRestart() {
        val original = PairingAccount(files.root.resolve("musegadget"))
        val savedA = pair(original, "A")
        val accounts = PairingAccounts(files.root)
        val a = accounts.selected
        assertEquals(savedA, a.store.loadPairing())
        val b = accounts.begin()
        assertNotEquals(a.identity.deviceId, b.identity.deviceId)
        val savedB = pair(b, "B")
        assertFalse(accounts.select(b))
        assertFalse(accounts.register(b, savedA.pairingId))
        assertTrue(accounts.register(b, savedB.pairingId))
        assertEquals(a, accounts.selected)
        assertEquals("A", PairingAccounts(files.root).selected.label())
        assertTrue(accounts.select(b))
        val restarted = PairingAccounts(files.root)
        assertEquals(savedB, restarted.selected.store.loadPairing())
        assertTrue(restarted.select(restarted.available().first { it.label() == "A" }))
        assertEquals(savedA, PairingAccounts(files.root).selected.store.loadPairing())
        b.store.unpair()
        assertEquals(listOf("A"), restarted.available().map { it.label() })
        assertFalse(accounts.select(b))
    }

    @Test fun threeAccountsUseCharacterNamesEvenWhenOwnerNamesDiffer() {
        val accounts = PairingAccounts(files.root)
        pair(accounts.selected, "A")
        for (name in listOf("B", "C")) {
            val candidate = accounts.begin()
            val saved = pair(candidate, "owner-$name")
            candidate.clearName()
            assertEquals(candidate.identity.bleName, candidate.label())
            candidate.rememberName(name)
            assertTrue(accounts.register(candidate, saved.pairingId))
            assertTrue(accounts.select(candidate))
        }
        val restored = PairingAccounts(files.root)
        assertEquals("C", restored.selected.label())
        assertEquals(setOf("A", "B", "C"), restored.available().map { it.label() }.toSet())
        assertTrue(restored.select(restored.available().first { it.label() == "A" }))
        assertEquals("A", restored.selected.label())
    }

    @Test fun cancelledAdditionIgnoresLateCompletion() {
        val accounts = PairingAccounts(files.root)
        val a = pair(accounts.selected, "A")
        accounts.begin()
        accounts.cancel()
        val b = accounts.begin()
        val saved = pair(b, "B")
        accounts.cancel()
        val retry = accounts.begin()
        assertFalse(accounts.register(b, saved.pairingId))
        assertSame(retry, accounts.adding)
        assertEquals(a, accounts.selected.store.loadPairing())
        assertEquals(listOf("A"), PairingAccounts(files.root).available().map { it.label() })
    }

    private fun saveAvatar(account: PairingAccount, owner: String) = account.directory.resolve("avatar").run {
        mkdirs()
        val file = "still-00000000-0000-4000-8000-000000000001.bin"
        resolve("manifest.json").writeText(
            """{"owner_key":"$owner","revision":"1","still":{"file":"$file","version":1,"url":"https://example.invalid/still"}}""",
        )
        resolve(file).apply { writeText("image") }
    }

    @Test fun upgradeKeepsLegacyPortraitAndClipsOfflineUntilTheSdkReplacesThem() {
        val account = PairingAccounts(files.root).selected
        val owner = pair(account, "A").pairingId
        val dir = account.directory.resolve("avatar").apply { mkdirs() }
        val manifest = dir.resolve("manifest.json")
        val legacy = """{"owner_key":"$owner","revision":"old","has_still":true,"has_idle":true,
            "has_waking":true,"has_working":true,"still_version":3,"idle_version":4}"""
        manifest.writeText(legacy)
        for (file in listOf("still.bin", "idle.mp4", "waking.mp4", "working.mp4")) dir.resolve(file).writeText("media")
        val old = account.avatar()
        assertEquals(owner, old.ownerKey)
        assertEquals(dir.resolve("still.bin"), old.stillFile)
        assertEquals(dir.resolve("idle.mp4"), old.idleClip)
        assertEquals(dir.resolve("waking.mp4"), old.wakingClip)
        assertEquals(dir.resolve("working.mp4"), old.workingClip)
        assertEquals(3L, old.stillVersion)
        assertEquals(4L, old.idleVersion)

        val runtime = EchoMuseRuntime
        runtime.attachStoreForTest(account.store, account.directory, EchoMuseUiState())
        try {
            runtime.refreshStateFromDisk()
            assertEquals(old, runtime.state.value.avatarAssets)
            assertEquals(legacy, manifest.readText())
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
        val replacement = saveAvatar(account, owner)
        assertEquals(replacement, account.avatar().stillFile)
        assertNull(account.avatar().idleClip)
    }

    @Test fun legacyAvatarRejectsForeignMissingOrUnlistedMedia() {
        val account = PairingAccounts(files.root).selected
        val owner = pair(account, "A").pairingId
        val dir = account.directory.resolve("avatar").apply { mkdirs() }
        val manifest = dir.resolve("manifest.json")
        dir.resolve("still.bin").writeText("old")
        manifest.writeText("""{"owner_key":"other","has_still":true}""")
        assertFalse(account.avatar().hasAnyMedia)
        manifest.writeText("""{"owner_key":"$owner","has_idle":true}""")
        assertFalse(account.avatar().hasAnyMedia)
        manifest.writeText("""{"owner_key":"$owner","has_still":true,"still":{}}""")
        assertFalse(account.avatar().hasAnyMedia)
        manifest.writeText("""{"owner_key":"$owner","has_still":true}""")
        assertEquals(dir.resolve("still.bin"), account.avatar().stillFile)
    }

    @Test fun eachAccountReadsOnlyItsOwnAvatar() {
        val accounts = PairingAccounts(files.root)
        val a = accounts.selected
        assertFalse(a.avatar().hasAnyMedia)
        val savedA = pair(a, "A")
        assertFalse(a.avatar().hasAnyMedia)
        val b = accounts.begin()
        val savedB = pair(b, "B")
        val stillA = saveAvatar(a, savedA.pairingId)
        val stillB = saveAvatar(b, savedB.pairingId)
        assertEquals(stillA, a.avatar().stillFile)
        assertEquals(stillB, b.avatar().stillFile)

        // A cache left by an earlier pairing is neither shown nor deleted here.
        saveAvatar(b, savedA.pairingId)
        assertFalse(b.avatar().hasAnyMedia)
        assertTrue(stillB.isFile)
    }

    @Test fun otherAccountsStartAfterTheSelectedOne() {
        val accounts = PairingAccounts(files.root)
        pair(accounts.selected, "A")
        assertEquals(emptyList<String>(), accounts.others().map { it.label() })
        for (name in listOf("B", "C")) {
            val candidate = accounts.begin()
            assertTrue(accounts.register(candidate, pair(candidate, name).pairingId))
        }
        fun select(name: String) = assertTrue(accounts.select(accounts.available().first { it.label() == name }))
        assertEquals(listOf("B", "C"), accounts.others().map { it.label() })
        select("B")
        assertEquals(listOf("C", "A"), accounts.others().map { it.label() })
        select("C")
        assertEquals(listOf("A", "B"), accounts.others().map { it.label() })
        accounts.available().first { it.label() == "A" }.store.unpair()
        assertEquals(listOf("B"), accounts.others().map { it.label() })
    }
}
