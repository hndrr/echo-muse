package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.EndCallResult
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.*
import org.junit.Test

class PendingEndCallsTest {
    private var now = 0L
    private var owner = "a"
    private var pause: Long? = null
    private val queue = PendingEndCalls(
        TestScope().backgroundScope,
        currentOwner = { owner },
        onPause = { _, id -> pause = id },
        onResume = { if (pause == it) pause = null },
        elapsedMs = { now },
    )

    private fun add(id: String, vm: String = "vm"): PendingEndCalls.Item {
        assertTrue(queue.enqueue(owner, vm, id, id.encodeToByteArray()))
        return queue.snapshot(owner, vm).last()
    }

    @Test fun lateAcknowledgementCannotClearANewerPause() {
        val old = add("call")
        val current = add("call")
        queue.complete(old, EndCallResult.ACKNOWLEDGED)
        assertNotNull(pause)
        assertSame(current, queue.snapshot(owner, "vm").single())
        queue.complete(current, EndCallResult.ACKNOWLEDGED)
        assertNull(pause)
        assertFalse(queue.hasPending(owner))
    }

    @Test fun transientFailuresKeepThePauseUntilAllCallsAreSettled() {
        val item = add("call")
        repeat(4) { queue.complete(item, EndCallResult.UNCONFIRMED) }
        queue.complete(add("bad"), EndCallResult.REJECTED)
        assertSame(item, queue.snapshot(owner, "vm").single())
        assertNotNull(pause)
        queue.complete(item, EndCallResult.ACKNOWLEDGED)
        assertNull(pause)
    }

    @Test fun queueIsBoundedAndExpiresAtTenMinutes() {
        repeat(5) { add(it.toString()) }
        now = 599_999L
        assertEquals(listOf("1", "2", "3", "4"), queue.snapshot(owner, "vm").map { it.callId })
        assertNotNull(pause)
        now = 600_000L
        assertTrue(queue.snapshot(owner, "vm").isEmpty())
        assertNull(pause)
    }

    @Test fun eachVmKeepsItsOwnEntryAndOwnerChangesDiscardBoth() {
        val previous = add("call")
        add("call", "other")
        assertSame(previous, queue.snapshot(owner, "vm").single())
        owner = "b"
        queue.retainOwner(owner)
        assertFalse(queue.enqueue("a", "vm", "stale", byteArrayOf()))
        assertFalse(queue.hasPending("a"))
        assertNull(pause)
    }
}
