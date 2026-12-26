package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.SavedPairing
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
    @Volatile private var bAnswers = CountDownLatch(0)

    private val check = AccountCheck(
        fetchVms = {
            checking.countDown()
            answer.await(5, TimeUnit.SECONDS)
            if (it.username == "B") bAnswers.await(5, TimeUnit.SECONDS)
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
        bAnswers.countDown()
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

    /** Lets the check succeed after [cancel], and waits until the switch has ended either way. */
    private fun assertStaysAfterTheAnswer(cancel: () -> Unit) {
        startSwitching()
        val switch = runtime.pendingSwitchJob!!
        cancel()
        answer.countDown()
        assertTrue(answered.await(5, TimeUnit.SECONDS))
        runBlocking { withTimeout(5_000) { switch.join() } }
        assertSame(a, accounts.selected)
        assertEquals("A", state.museName)
    }

    @Test fun eachAccountKeepsItsOwnCallDestination() = runBlocking {
        val ownerA = a.store.loadPairing()!!.pairingId
        val ownerB = b.store.loadPairing()!!.pairingId
        val first = ChatTargets().create("料理", true, FakeMuse.VM, { it.save(a.directory, ownerA) }) { _, _ -> }
        val second = ChatTargets().create("料理", false, FakeMuse.VM, { it.save(b.directory, ownerB) }) { _, _ -> }
        first.save(a.directory, ownerA)
        second.save(b.directory, ownerB)
        attach(online = true, AccountReach.READY)
        assertEquals(first, state.chats)
        assertTrue(runtime.switchAccount(b))
        assertEquals(second, state.chats)
        runtime.changeChat(ownerB, "料理", ChatAction.SELECT)
        assertEquals(second.threads["料理"], state.chats?.threadId)
        assertNotEquals(first.threadId, state.chats?.threadId)
        assertEquals(first, ChatTargets.load(a.directory, ownerA))
        assertEquals(state.chats, ChatTargets.load(b.directory, ownerB))
    }

    @Test fun stoppedAndExpiredAdditionStillTargetsTheNewAccount() {
        val original = state.pairedOwnerKey
        runtime.addAccount()
        val candidate = requireNotNull(accounts.adding)
        for (end in listOf<() -> Unit>({ runtime.stopBlePairing() }, { runtime.handleBleServerClosed("timeout") })) {
            end()
            assertTrue(state.addingAccount)
            assertFalse(state.pairingWindowOpen)
            assertFalse(state.forcePairing)
            assertFalse(state.repairPairing)
            assertEquals(candidate.identity.bleName, state.bleName)
            assertSame(candidate.store, runtime.beginTokenInput())
            assertEquals(original, state.pairedOwnerKey)
            assertSame(a, accounts.selected)
        }
        runtime.openSetupStep(null)
        assertTrue(state.forcePairing)
        assertSame(a.store, runtime.beginTokenInput())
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
        // Trying again gives the same message, which must count as a new one.
        waitUntil { "Wi-Fi" in state.accountMessage }
        val first = state
        assertFalse(runtime.switchAccount(b))
        waitUntil { state.accountMessage == first.accountMessage }
        assertNotEquals(first.accountMessageId, state.accountMessageId)
    }

    @Test fun periodicAnswerFromBeforeASwitchIsIgnored() {
        val bChecks = AtomicInteger()
        val checkedAgain = CountDownLatch(1)
        runtime.attachAccountsForTest(accounts, AccountCheck(
            fetchVms = {
                if (it.username == "B") {
                    if (bChecks.incrementAndGet() == 1) {
                        checking.countDown()
                        answer.await(5, TimeUnit.SECONDS)
                    } else {
                        checkedAgain.countDown()
                        refused.await(5, TimeUnit.SECONDS)
                    }
                }
                listOf(vm) to 200
            },
            session = { store, pairing, _ -> muse.session { store.pairingMatchesOwner(pairing.pairingId) } },
        ), online = true, EchoMuseUiState(accountReach = mapOf(b.id to AccountReach.READY)))
        runtime.ensureAccountCheckLoop()
        assertTrue(checking.await(5, TimeUnit.SECONDS))
        assertTrue(runtime.switchAccount(b))
        runtime.switchAccount(a)
        waitUntil { state.museName == "A" }
        answer.countDown()
        // The next round starts only after every answer of the first one has been handled.
        assertTrue(checkedAgain.await(5, TimeUnit.SECONDS))
        assertEquals(AccountReach.UNKNOWN, state.accountReach[b.id])
    }

    @Test fun previewedReadyIsCheckedForReal() {
        assertTrue(runtime.applyUiPreview("accounts"))
        assertEquals(AccountReach.READY, state.accountReach[b.id])
        startSwitching()
        answer.countDown()
        waitUntil { state.museName == "B" }
    }

    @Test fun previewedReadyEndsWithThePreview() {
        val c = accounts.begin()
        assertTrue(accounts.register(c, pair(c, "C").pairingId))
        assertTrue(runtime.applyUiPreview("accounts"))
        assertFalse(runtime.switchAccount(c))
        assertTrue(checking.await(5, TimeUnit.SECONDS))
        // C answers, while the check of B is still waiting.
        bAnswers = CountDownLatch(1)
        answer.countDown()
        waitUntil { state.museName == "C" }
        assertFalse(runtime.switchAccount(b))
        assertSame(c, accounts.selected)
        bAnswers.countDown()
        waitUntil { state.museName == "B" }
    }

    @Test fun uncheckedAccountIsUsedOnceItAnswers() {
        startSwitching()
        answer.countDown()
        waitUntil { state.museName == "B" }
        assertSame(b, accounts.selected)
        assertEquals("the message about the check is over", "", state.accountMessage)
    }

    @Test fun cancelledSwitchIgnoresTheAnswer() {
        assertStaysAfterTheAnswer {
            assertNotEquals("", state.accountMessage)
            runtime.cancelSwitch()
            assertEquals("", state.accountMessage)
        }
    }

    @Test fun startingACallCancelsTheSwitchEvenIfItEndsFirst() {
        runtime.attachAccountsForTest(accounts, check, online = true, EchoMuseUiState(hasMicPermission = true))
        assertStaysAfterTheAnswer {
            runtime.startVoiceCall()
            assertNotEquals(CallPhase.IDLE, state.callPhase)
            runtime.hangupCall("test")
        }
    }

    @Test fun webChatKeepsTheCurrentAccountEvenIfTheSwitchAnswersAfterClosing() {
        runtime.attachAccountsForTest(accounts, check, online = true, EchoMuseUiState(hasMicPermission = true))
        assertStaysAfterTheAnswer {
            assertTrue(runtime.startWebChat(testOnly = true))
            val chat = checkNotNull(state.webChat)
            assertEquals(state.pairedOwnerKey, chat.owner)
            assertEquals("call", state.deployStatus())
            assertFalse(runtime.switchAccount(b))
            assertNull(runtime.pendingSwitchJob)
            runtime.addAccount()
            assertNull(accounts.adding)
            runtime.endWebChat(chat)
        }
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
        val target = a.store
        assertStaysAfterTheAnswer { assertSame(target, runtime.beginTokenInput()) }
        assertTrue(runtime.setSdkToken(token('E'), target).isSuccess)
        assertEquals(token('E'), a.store.loadSdkToken())
        assertEquals(token('A'), b.store.loadSdkToken())
    }

    @Test fun openingPairingCancelsTheSwitch() {
        assertStaysAfterTheAnswer { runtime.openSetupStep(2) }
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

    @Test fun guestConversationKeepsTheStandbyAccountAndStopsOnExit() = runBlocking {
        val chosen = accounts.selected
        val target = accounts.others().single()
        val saved = listOf(chosen, target).map { it.store.loadPairing()!!.pairingId }
        val duo = DuoChatSession(listOf(chosen, target), DuoThreads(saved), files.root, null)
        answer.countDown()
        val control = muse.session("primary") { true }
        try {
            withDuoGuest(control) {
                runtime.handleControlRegistered(saved[0], "primary", "token", "127.0.0.1", "", control, "A")
                assertFalse(state.hasMicPermission)
                assertTrue(runtime.startDuo(duo))
                val chat = state.webChat!!
                assertSame(duo, chat.duo)
                assertNull(chat.listen())
                assertFalse(runtime.switchAccount(target))
                assertFalse(runtime.startWebChat())
                assertFalse(runtime.startDuo(duo))
                runtime.runDuo(chat) { links, current ->
                    assertTrue(current())
                    assertSame(control, links.first())
                    assertFalse(links.last().isRegistered)
                    assertEquals(FakeMuse.VM, links.last().vmId)
                    assertSame(chosen, accounts.selected)
                }
                runtime.leaveWebChatScreen()
                assertTrue(duo.lifetime.isCancelled)
                assertNull(state.webChat)
                assertSame(chosen, accounts.selected)
                assertTrue(muse.requests.isEmpty())
            }
        } finally {
            runtime.leaveWebChatScreen()
        }
    }
}
