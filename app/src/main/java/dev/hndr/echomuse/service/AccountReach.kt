package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.ServerHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** Whether an account that is not in use could be switched to right now. */
enum class AccountReach(val text: String) {
    UNKNOWN("確認中…"),
    READY("接続できます"),
    SUSPENDED("休止中"),
    UNREACHABLE("接続できません"),
}

internal class AccountCheck(
    private val fetchVms: (SavedPairing) -> Pair<List<MuseVmEntry>, Int?> = {
        MuseApi.fetchVmsWithStatus(it.accessToken, ServerHosts.apiRoot(it.apiUrlV2))
    },
    private val refresh: suspend (GadgetStateStore, SavedPairing) -> Boolean = { store, pairing ->
        store.refresh(pairing).first
    },
    private val session: (GadgetStateStore, SavedPairing, MuseVmEntry) -> LinkSession = { store, pairing, vm ->
        LinkSession(
            noiseHost = ServerHosts.noiseHost(pairing.noiseHost),
            vmId = MuseApi.vmSessionId(vm),
            vmAuthToken = vm.vmAuthToken,
            device = EchoMuseRuntime.buildDeviceDescription(pairing.nodeId),
            // Unregistered, so Muse cannot send commands on behalf of an account that is not in use.
            registerDevice = false,
            appId = "hatch-web",
            ownerGuard = { store.pairingMatchesOwner(pairing.pairingId) },
        )
    },
) {
    /** Opens a real encrypted link and closes it again. [wake] also asks a stopped VM to start. */
    suspend fun run(store: GadgetStateStore, wake: Boolean = false): AccountReach = try {
        check(store, wake)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AccountReach.UNREACHABLE // For example, unreadable saved data.
    }

    /**
     * Retries until the account answers, but always returns within [limitMs].
     * [onLateEnd] runs if a request left behind ends afterwards, as it may have removed the pairing.
     */
    suspend fun retry(
        store: GadgetStateStore,
        limitMs: Long,
        onLateEnd: () -> Unit = {},
        isOnline: () -> Boolean,
    ): AccountReach {
        // A blocked request cannot be cancelled, so leave it behind and ignore its late answer.
        val attempts = CoroutineScope(Dispatchers.IO).async {
            var reach = AccountReach.UNREACHABLE
            while (isOnline()) {
                reach = run(store, wake = true)
                if (reach != AccountReach.UNREACHABLE || store.loadPairing() == null) break
                // A VM that has just been asked to start needs a while.
                delay(RETRY_MS)
            }
            reach
        }
        var answered = false
        return try {
            val reach = withTimeoutOrNull(limitMs) { attempts.await() }
            answered = reach != null
            reach ?: AccountReach.UNREACHABLE
        } finally {
            attempts.cancel()
            if (!answered) attempts.invokeOnCompletion { onLateEnd() }
        }
    }

    private suspend fun check(store: GadgetStateStore, wake: Boolean): AccountReach {
        val (pairing, vm) = resolve(store) ?: return AccountReach.UNREACHABLE
        val vmId = MuseApi.vmSessionId(vm)
        if (vm.suspended) return AccountReach.SUSPENDED
        val failure = failureToOpen(session(store, pairing, vm)) ?: return AccountReach.READY
        if (wake && failure == LinkOutcome.UNREACHABLE) store.wake(pairing, vmId)
        return AccountReach.UNREACHABLE
    }

    /** The guest can post to its own chat but never registers device commands. */
    suspend fun guest(store: GadgetStateStore, owner: String): LinkSession {
        val (pairing, vm) = checkNotNull(resolve(store))
        check(pairing.pairingId == owner && store.pairingMatchesOwner(owner))
        if (vm.suspended) throw DuoProblem("相手の Muse は休止中です。muse.ai で復帰させてください。")
        return session(store, pairing, vm)
    }

    private suspend fun resolve(store: GadgetStateStore): Pair<SavedPairing, MuseVmEntry>? {
        var pairing = store.loadPairing() ?: return null
        var (vms, status) = fetchVms(pairing)
        if (status == 401) {
            val refreshed = EchoMuseRuntime.refreshingPairing(store, pairing) { refresh(store, pairing) }
            if (!refreshed) return null
            pairing = store.loadPairing() ?: return null
            vms = fetchVms(pairing).first
        }
        val vm = MuseApi.selectVm(vms, pairing.preferredVmId) ?: return null
        return if (MuseApi.vmSessionId(vm).isBlank()) null else pairing to vm
    }

    private suspend fun failureToOpen(link: LinkSession): LinkOutcome? = coroutineScope {
        val stop = CompletableDeferred<Unit>()
        val outcome = async { link.run(stop) }
        val ready = async { runCatching { link.waitTransportReady(HANDSHAKES_MS) }.isSuccess }
        // A failed link reports its outcome; an open one stays until stopped.
        val opened = select<Boolean> {
            ready.onAwait { it }
            outcome.onAwait { false }
        }
        ready.cancel()
        stop.complete(Unit)
        val ended = outcome.await()
        if (opened) null else ended
    }

    private companion object {
        // LinkSession gives up by itself after 20 s to connect and 20 s for the handshake.
        const val RETRY_MS = 3_000L
        const val HANDSHAKES_MS = 45_000L
    }
}
