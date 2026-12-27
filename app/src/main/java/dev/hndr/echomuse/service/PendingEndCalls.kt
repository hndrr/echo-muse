package dev.hndr.echomuse.service

import android.os.SystemClock
import jp.nuits.muse.protocol.EndCallResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Retry on the original pairing and VM only. No connection is retained between registrations. */
internal class PendingEndCalls(
    private val scope: CoroutineScope,
    private val currentOwner: () -> String?,
    private val onPause: (String, Long) -> Unit,
    private val onResume: (Long) -> Unit,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    class Item(
        val ownerKey: String,
        val vmId: String,
        val callId: String,
        val bodyBytes: ByteArray,
        val expiresAt: Long,
    ) {
        var expiry: Job? = null
    }

    private val queue = ArrayDeque<Item>()
    private var pauseId = 0L

    // All entries belong to one pairing. Only the last removal releases its latest pause.
    private fun removeMatching(remove: (Item) -> Boolean) {
        val changed = queue.removeIf { item ->
            if (!remove(item)) return@removeIf false
            item.expiry?.cancel()
            true
        }
        if (changed && queue.isEmpty()) onResume(pauseId)
    }

    private fun prune(owner: String? = currentOwner()) {
        val now = elapsedMs()
        removeMatching { now >= it.expiresAt || (owner != null && it.ownerKey != owner) }
    }

    @Synchronized fun retainOwner(owner: String) = prune(currentOwner() ?: owner)

    @Synchronized fun clear() = removeMatching { true }

    @Synchronized fun enqueue(
        owner: String,
        vmId: String,
        callId: String,
        body: ByteArray,
        waitForExpiry: suspend (Long) -> Unit = { delay(it) },
    ): Boolean {
        if (owner.isEmpty() || vmId.isBlank()) return false
        val live = currentOwner() ?: owner
        if (live != owner) {
            prune(live)
            return false
        }
        val now = elapsedMs()
        val item = Item(owner, vmId, callId, body, now + 10 * 60_000L)
        // Add first so a replacement never briefly resumes detection.
        queue.addLast(item)
        removeMatching {
            it !== item && (it.ownerKey != owner || now >= it.expiresAt || (it.vmId == vmId && it.callId == callId))
        }
        if (queue.size > 4) {
            val oldest = queue.first()
            removeMatching { it === oldest }
        }
        onPause(owner, ++pauseId)
        item.expiry = scope.launch {
            waitForExpiry((item.expiresAt - elapsedMs()).coerceAtLeast(0L))
            synchronized(this@PendingEndCalls) { removeMatching { it === item } }
        }
        return true
    }

    @Synchronized fun snapshot(owner: String, vmId: String): List<Item> {
        prune()
        return queue.filter { it.ownerKey == owner && it.vmId == vmId }
    }

    @Synchronized fun count(owner: String? = null) = queue.count { owner == null || it.ownerKey == owner }

    @Synchronized fun hasPending(owner: String) = queue.any { it.ownerKey == owner }

    @Synchronized fun complete(item: Item, result: EndCallResult) {
        prune()
        // A definitive refusal is terminal. Transient failures can recover until expiry.
        if (result != EndCallResult.UNCONFIRMED) removeMatching { it === item }
    }
}
