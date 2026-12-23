package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.SavedPairing
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Checks accounts over a real encrypted link to a local fake Muse. */
class AccountCheckTest {
    @get:Rule val files = TemporaryFolder()
    private val muse = FakeMuse()
    private lateinit var store: GadgetStateStore
    private var vms = listOf(vm())
    private var validToken = "access"
    private var refreshes = 0
    private var refreshed: SavedPairing? = null

    private fun vm(suspended: Boolean = false) =
        MuseVmEntry("wss://vm.invalid", "token", "", FakeMuse.VM, isDefault = true, suspended = suspended)

    private val check = AccountCheck(
        fetchVms = { if (it.accessToken == validToken) vms to 200 else emptyList<MuseVmEntry>() to 401 },
        refresh = { store, _ ->
            refreshes++
            refreshed?.let(store::saveNewPairing)
            refreshed != null
        },
        session = { store, pairing, _ -> muse.session { store.pairingMatchesOwner(pairing.pairingId) } },
    )

    @Before fun pair() {
        store = GadgetStateStore(files.root)
        store.saveNewPairing(SavedPairing(
            accessToken = "access", refreshToken = "refresh", tokenType = "device",
            username = "A", apiUrl = "", apiUrlV2 = "", noiseHost = "",
            accessTokenSavedAt = 0, sdkTokenHint = "", nodeId = "gadget-112233",
        ))
    }

    @After fun close() = muse.close()

    private fun reach() = runBlocking { check.run(store) }

    @Test fun readyOnlyWhenTheLinkOpens() {
        assertEquals(AccountReach.READY, reach())
        assertTrue("a check must not send anything to Muse", muse.requests.isEmpty())
        // Listed as running, but it does not answer.
        muse.online = false
        assertEquals(AccountReach.UNREACHABLE, reach())
        muse.online = true
        assertEquals(AccountReach.READY, reach())
    }

    @Test fun suspendedVmIsToldApartFromAMissingOne() {
        vms = listOf(vm(suspended = true))
        assertEquals(AccountReach.SUSPENDED, reach())
        vms = emptyList()
        assertEquals(AccountReach.UNREACHABLE, reach())
    }

    @Test fun expiredTokenIsRefreshedFirst() {
        validToken = "new"
        refreshed = store.loadPairing()!!.copy(accessToken = "new")
        assertEquals(AccountReach.READY, reach())
        assertEquals(1, refreshes)
        assertEquals(AccountReach.READY, reach())
        assertEquals(1, refreshes)
    }

    @Test fun retryStopsAtTheLimitAndIgnoresALateAnswer() {
        val slow = AccountCheck(
            fetchVms = { Thread.sleep(1_500); vms to 200 },
            session = { store, pairing, _ -> muse.session { store.pairingMatchesOwner(pairing.pairingId) } },
        )
        val started = System.nanoTime()
        assertEquals(AccountReach.UNREACHABLE, runBlocking { slow.retry(store, 200) { true } })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_200)
        val ended = CountDownLatch(1)
        runBlocking { slow.retry(store, 200, ended::countDown) { true } }
        assertEquals("still waiting for the request", 1, ended.count)
        assertTrue(ended.await(5, TimeUnit.SECONDS))
        assertEquals(AccountReach.READY, runBlocking { check.retry(store, 5_000) { true } })
        assertEquals(AccountReach.UNREACHABLE, runBlocking { check.retry(store, 5_000) { false } })
    }

    @Test fun rejectedOrMissingPairingIsUnreachable() {
        validToken = "new"
        assertEquals(AccountReach.UNREACHABLE, reach())
        store.unpair()
        assertEquals(AccountReach.UNREACHABLE, reach())
    }
}
