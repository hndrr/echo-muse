package dev.hndr.echomuse.service

import dev.hndr.echomuse.household.clearHousehold
import dev.hndr.echomuse.household.householdPreferences
import dev.hndr.echomuse.household.updateHousehold
import jp.nuits.muse.protocol.ChatReceipt
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.SavedPairing
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap

class PairingCleanupTest {
    @get:Rule val files = TemporaryFolder()
    private val runtime = EchoMuseRuntime
    private lateinit var accounts: PairingAccounts
    private lateinit var a: String
    private lateinit var b: String
    private lateinit var c: String
    private val homes = mutableMapOf<String, ConcurrentHashMap<String, Any>>()
    private val keys = mutableSetOf<String>()

    private fun register(name: String): String {
        val account = if (name == "a") accounts.selected else accounts.begin()
        val pairing = SavedPairing(
            accessToken = "access", refreshToken = "refresh", tokenType = "device",
            username = name, apiUrl = "", apiUrlV2 = "", noiseHost = "",
            accessTokenSavedAt = 0, sdkTokenHint = "", nodeId = account.identity.setupNodeId,
        )
        account.store.saveNewPairing(pairing)
        val owner = pairing.pairingId
        if (name != "a") assertTrue(accounts.register(account, owner))
        keys.add("key-$owner")
        homes[owner] = ConcurrentHashMap(mapOf(
            "alias" to "key-$owner", "pin" to "peer", "resume" to "line", "book" to "private",
            "pendingTurn" to "pending", "offeredLine" to "offer", "enabled" to true,
        ))
        return owner
    }

    @Before fun setUp() {
        accounts = PairingAccounts(files.root) { owner ->
            val prefs = householdPreferences(homes.getValue(owner), onClear = { synchronous ->
                assertTrue("The erase must survive immediate process exit", synchronous)
            })
            clearHousehold(prefs) { keys.remove(it) }
        }
        a = register("a")
        b = register("b")
        c = register("c")
        for (pair in listOf(listOf(a, b), listOf(c, a), listOf(b, c))) {
            val talk = DuoThreads(pair)
            talk.bind(listOf("vm", a)) // The third file mentions a outside its member keys.
            talk.accepted(files.root, ChatReceipt("first", talk.ids[0], isThread = true))
            talk.sending(files.root)
        }
        runtime.attachAccountsForTest(accounts)
    }

    @After fun tearDown() = runtime.attachAccountsForTest(null)

    private fun assertRemovedOnly(owner: String) {
        assertTrue(homes.getValue(owner).isEmpty())
        val others = listOf(a, b, c) - owner
        assertEquals(others.map { "key-$it" }.toSet(), keys)
        for (other in others) {
            assertEquals("private", homes.getValue(other)["book"])
            assertNull(DuoThreads.previous(files.root, listOf(owner, other)))
        }
        assertNotNull(DuoThreads.previous(files.root, others)?.pending)
        assertEquals(1, files.root.listFiles()!!.count { it.name.startsWith("duo-") })
    }

    @Test fun museUnpairClearsTheHouseholdKeyAndBothOrdersOfDuoPairing() {
        val late = DuoThreads.previous(files.root, listOf(a, b))!!
        runtime.handleRemoteUnpair(accounts.selected.store, a)
        assertFalse(runtime.state.value.isPaired)
        assertRemovedOnly(a)
        assertThrows(IllegalStateException::class.java) {
            late.accepted(files.root, ChatReceipt("late", late.ids[1], isThread = true))
        }
        assertRemovedOnly(a)
    }

    @Test fun localUnpairClearsOnlyTheRemovedPairing() {
        runtime.unpairDevice()
        assertFalse(runtime.state.value.isPaired)
        assertRemovedOnly(a)
    }

    @Test fun staleRemoteEventAndTemporaryRefreshFailureLeaveEveryAccountIntact() = runBlocking {
        val st = accounts.selected.store
        runtime.handleRemoteUnpair(st, b)
        runtime.refreshingPairing(st, st.loadPairing()!!) { false }
        assertEquals(a, runtime.state.value.pairedOwnerKey)
        assertEquals(3, keys.size)
        assertTrue(homes.values.all { it["book"] == "private" })
        assertEquals(3, files.root.listFiles()!!.count { it.name.startsWith("duo-") })
    }

    @Test fun replacingARegistrationClearsTheOldOwnerOnlyAfterCommit() {
        val st = accounts.selected.store
        runtime.openSetupStep(2)
        accounts.clearIfRemoved(st, a)
        assertEquals(3, keys.size)
        assertNotNull(DuoThreads.previous(files.root, listOf(a, b)))
        val replacement = st.loadPairing()!!.copy(pairingId = "new-owner")
        st.saveNewPairing(replacement)
        accounts.clearIfRemoved(st, a)
        assertEquals(replacement.pairingId, st.loadPairing()?.pairingId)
        assertRemovedOnly(a)
    }

    @Test fun lateHouseholdWritesCannotUndoUnpairOrOverwriteANewLink() {
        val prefs = householdPreferences(homes.getValue(a))
        assertTrue(prefs.updateHousehold("key-$a") { putString("book", "new") })
        runtime.handleRemoteUnpair(accounts.selected.store, a)
        assertFalse(prefs.updateHousehold { putString("book", "stale") })
        assertRemovedOnly(a)
        homes.getValue(a)["alias"] = "new-key"
        assertFalse(prefs.updateHousehold("key-$a") { putString("pin", "stale") })
        assertEquals(mapOf("alias" to "new-key"), prefs.all)
    }

    @Test fun rejectedGuestRefreshRemovesGuestDataEvenWhenSelectedAccountIsUnaffected() = runBlocking {
        val check = AccountCheck(fetchVms = { emptyList<MuseVmEntry>() to 401 },
            refresh = { store, _ -> store.unpair(); false })
        val guest = accounts.others().first { it.store.pairingMatchesOwner(b) }
        assertEquals(AccountReach.UNREACHABLE, check.run(guest.store))
        assertEquals(a, runtime.state.value.pairedOwnerKey)
        assertRemovedOnly(b)
    }
}
