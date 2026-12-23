package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.SavedPairing
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Switching between two accounts while the check of the second one is still running. */
class AccountSwitchTest {
    @get:Rule val files = TemporaryFolder()
    private val runtime = EchoMuseRuntime
    private val state get() = runtime.state.value
    private val muse = FakeMuse()
    private lateinit var accounts: PairingAccounts
    private lateinit var a: PairingAccount
    private lateinit var b: PairingAccount
    private val checking = CountDownLatch(1)
    private val answer = CountDownLatch(1)
    private val answered = CountDownLatch(1)
    private val refreshing = CountDownLatch(1)
    private val refused = CountDownLatch(1)
    private val vm = MuseVmEntry("wss://vm.invalid", "token", "", FakeMuse.VM, isDefault = true)
    @Volatile private var status = 200

    private val check = AccountCheck(
        fetchVms = {
            checking.countDown()
            answer.await(5, TimeUnit.SECONDS)
            (if (status == 200) listOf(vm) else emptyList()) to status
        },
        refresh = { store, _ ->
            refreshing.countDown()
            refused.await(5, TimeUnit.SECONDS)
            store.unpair()
            false
        },
        session = { store, pairing, _ ->
            answered.countDown()
            muse.session { store.pairingMatchesOwner(pairing.pairingId) }
        },
    )

    private fun pair(account: PairingAccount, name: String) = SavedPairing(
        accessToken = "access", refreshToken = "refresh", tokenType = "device",
        username = name, apiUrl = "", apiUrlV2 = "", noiseHost = "",
        accessTokenSavedAt = 0, sdkTokenHint = "", nodeId = account.identity.setupNodeId,
    ).also {
        account.store.saveSdkToken(token('A'))
        account.store.saveNewPairing(it)
        account.rememberName(name)
    }

    private fun token(end: Char) = "mgst_" + "0".repeat(42) + end

    @Before fun pairTwoAccounts() {
        accounts = PairingAccounts(files.root)
        a = accounts.selected
        pair(a, "A")
        b = accounts.begin()
        assertTrue(accounts.register(b, pair(b, "B").pairingId))
        attach(online = true)
    }

    @After fun reset() {
        answer.countDown()
        refused.countDown()
        runtime.hangupCall("test")
        runtime.attachAccountsForTest(null)
        muse.close()
    }

    private fun attach(online: Boolean, reach: AccountReach? = null) = runtime.attachAccountsForTest(
        accounts, check, online,
        EchoMuseUiState(accountReach = if (reach == null) emptyMap() else mapOf(b.id to reach)),
    )

    private fun waitUntil(condition: () -> Boolean) {
        val limit = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < limit)
            Thread.sleep(5)
        }
    }

    private fun startSwitching() {
        assertFalse(runtime.switchAccount(b))
        assertTrue(checking.await(5, TimeUnit.SECONDS))
        assertSame("the current account stays in use while checking", a, accounts.selected)
    }

    /** Lets the check succeed and gives a wrong switch time to happen. */
    private fun assertStaysAfterTheAnswer() {
        answer.countDown()
        answered.await(500, TimeUnit.MILLISECONDS)
        Thread.sleep(300)
        assertSame(a, accounts.selected)
        assertEquals("A", state.museName)
    }

    @Test fun readyAccountIsUsedAtOnce() {
        attach(online = true, AccountReach.READY)
        assertTrue(runtime.switchAccount(b))
        assertSame(b, accounts.selected)
        assertEquals("B", state.museName)
        assertEquals("", state.linkStatusText)
    }

    @Test fun readyFromBeforeTheNetworkWasLostIsNotTrusted() {
        attach(online = false, AccountReach.READY)
        assertFalse(runtime.switchAccount(b))
        waitUntil { state.accountReach[b.id] == AccountReach.UNREACHABLE }
        assertSame(a, accounts.selected)
    }

    @Test fun uncheckedAccountIsUsedOnceItAnswers() {
        startSwitching()
        answer.countDown()
        waitUntil { state.museName == "B" }
        assertSame(b, accounts.selected)
        assertEquals("the message about the check is over", "", state.accountMessage)
    }

    @Test fun cancelledSwitchIgnoresTheAnswer() {
        startSwitching()
        assertNotEquals("", state.accountMessage)
        runtime.cancelSwitch()
        assertEquals("", state.accountMessage)
        assertStaysAfterTheAnswer()
    }

    @Test fun startingACallCancelsTheSwitchEvenIfItEndsFirst() {
        runtime.attachAccountsForTest(accounts, check, online = true, EchoMuseUiState(hasMicPermission = true))
        startSwitching()
        runtime.startVoiceCall()
        assertNotEquals(CallPhase.IDLE, state.callPhase)
        runtime.hangupCall("test")
        assertStaysAfterTheAnswer()
    }

    @Test fun pairingRefusedAfterTheCheckEndedChangesTheList() {
        status = 401
        val before = state.accountsRevision
        startSwitching()
        answer.countDown()
        assertTrue(refreshing.await(5, TimeUnit.SECONDS))
        runtime.cancelSwitch()
        assertEquals(before, state.accountsRevision)
        refused.countDown()
        waitUntil { state.accountsRevision != before }
        assertTrue(runtime.otherAccounts().isEmpty())
        assertFalse(b.id in state.accountReach)
        assertTrue(state.accountMessage, "登録が無効" in state.accountMessage)
        assertSame(a, accounts.selected)
    }

    @Test fun enteringATokenCancelsTheSwitch() {
        startSwitching()
        val target = runtime.beginTokenInput()
        assertSame(a.store, target)
        assertStaysAfterTheAnswer()
        assertTrue(runtime.setSdkToken(token('E'), target).isSuccess)
        assertEquals(token('E'), a.store.loadSdkToken())
        assertEquals(token('A'), b.store.loadSdkToken())
    }

    @Test fun openingPairingCancelsTheSwitch() {
        startSwitching()
        runtime.openSetupStep(2)
        assertStaysAfterTheAnswer()
    }

    @Test fun tokenIsNotSavedToAnotherAccount() {
        attach(online = true, AccountReach.READY)
        val target = runtime.beginTokenInput()
        assertTrue(runtime.switchAccount(b))
        assertTrue(runtime.setSdkToken(token('E'), target).isFailure)
        assertEquals(token('A'), a.store.loadSdkToken())
        assertEquals(token('A'), b.store.loadSdkToken())
    }

    @Test fun accountThatLostItsPairingChangesTheList() {
        status = 401
        refused.countDown()
        val before = state.accountsRevision
        startSwitching()
        answer.countDown()
        waitUntil { state.accountsRevision != before }
        assertTrue(runtime.otherAccounts().isEmpty())
        assertSame(a, accounts.selected)
    }
}
