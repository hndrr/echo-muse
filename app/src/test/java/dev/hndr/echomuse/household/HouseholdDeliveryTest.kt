package dev.hndr.echomuse.household

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCoroutinesApi::class)
class HouseholdDeliveryTest {
    private enum class Cut {
        THINKING, PAUSED_REPLY, HOST_PREPARE, PAUSED_PREPARE, LINE, GUEST_WRITE, LINE_ACK, HOST_WRITE,
        PLAYBACK, PAUSED_PLAYBACK, COMMIT, COMMIT_ACK, UNLINK,
    }

    @Test fun eitherScreenCanEndOrDisconnectThroughoutAnEstablishedTurn() = runTest {
        for (speaker in 0..1) for (side in 0..1) for (end in listOf(false, true))
            for (cut in Cut.entries) interrupt(speaker, side, end, cut, turn = 2)
    }

    @Test fun lostDeliveryAcrossASessionBoundaryUsesTheCorrectLocalThreads() = runTest {
        // First resumed line (new session ID) and second fresh line (new threads).
        for (turn in 0..1) for (speaker in 0..1) for (side in 0..1)
            for (cut in listOf(Cut.LINE, Cut.LINE_ACK, Cut.HOST_WRITE))
                interrupt(speaker, side, end = false, cut, turn)
    }

    private fun TestScope.interrupt(speaker: Int, side: Int, end: Boolean, cut: Cut, turn: Int) {
        val scenario = "speaker=$speaker side=$side end=$end cut=$cut turn=$turn"
        val home = TestHome(backgroundScope)
        val (host, guest) = home.devices
        val previous = "${UUID.randomUUID()}/4/$speaker"
        val oldThreads = home.devices.map {
            val thread = if (turn == 0) it.thread else UUID.randomUUID().toString()
            HouseholdCheckpoint(previous, thread, it.vm, true).write(householdPreferences(it.saved), false)
            thread
        }
        val ready = CompletableDeferred<Unit>()
        val talker = home.devices[speaker]
        talker.responder = { n, _, _ ->
            if (n == turn) {
                if (turn != 1) talker.stagePost()
                if (cut == Cut.THINKING || cut == Cut.PAUSED_REPLY) ready.await()
                if (cut == Cut.PLAYBACK || cut == Cut.PAUSED_PLAYBACK) talker.gate = ready
            }
            "reply-$n"
        }
        var lineSeq = -1L
        var commitSeq = -1L
        var lines = 0
        home.drop = { p ->
            val seq = p.json.optLong("seq")
            when {
                p.type == "line" && p.json.getInt("turn") == turn -> {
                    lines++
                    lineSeq = seq
                    cut == Cut.LINE
                }
                p.type == "commit" && p.json.getInt("turn") == turn -> {
                    commitSeq = seq
                    cut == Cut.COMMIT
                }
                p.type == "ack" && seq == lineSeq -> cut == Cut.LINE_ACK || cut == Cut.UNLINK
                p.type == "ack" && seq == commitSeq -> cut == Cut.COMMIT_ACK
                else -> false
            }
        }
        host.beforeSave = { count, preparing ->
            if (count == turn + 1 && preparing && cut == Cut.PAUSED_PREPARE) ready.await()
            if (count == turn + 1 && cut == (if (preparing) Cut.HOST_PREPARE else Cut.HOST_WRITE))
                awaitCancellation()
        }
        guest.beforeSave = { count, _ -> if (count == turn + 1 && cut == Cut.GUEST_WRITE) awaitCancellation() }

        home.start(turn + 2, via = side, first = (speaker + turn) % 2, resume = if (turn == 0) previous else "")
        runCurrent()
        val session = home.ends[0].spec.getString("session")
        val from = if (turn == 2) "$session/2/$speaker" else previous
        val to = "$session/${turn + 1}/${1 - speaker}"
        if (cut == Cut.PAUSED_REPLY || cut == Cut.PAUSED_PREPARE || cut == Cut.PAUSED_PLAYBACK) {
            home.ends[side].control("pause")
            runCurrent()
            ready.complete(Unit)
            runCurrent()
            assertTrue(scenario, home.ends.all { it.paused })
        }
        assertTrue(scenario, home.ends.all { it.active })
        assertEquals(scenario, if (cut < Cut.LINE) 0 else 1, lines)
        val delivered = cut >= Cut.LINE_ACK
        val lostAck = cut == Cut.LINE_ACK || cut == Cut.HOST_WRITE || cut == Cut.UNLINK
        assertEquals(scenario, if (delivered && !lostAck) to else from, host.resume)
        assertEquals(scenario, if (delivered) to else from, guest.resume)
        if (end) home.ends[side].control("end")
        else home.ends[side].stop(notify = false, failed = true)
        runCurrent()
        if (!end) home.ends[1 - side].stop(notify = false, failed = true)
        runCurrent()
        assertTrue(scenario, home.ends.none { it.active })
        assertTrue(scenario, home.devices.all { it.failures.isEmpty() })
        assertEquals(scenario, (0..turn).toList(), home.devices.flatMap { it.turns }.sorted())

        // Restart from disk with no live coordinator. Neither profile contains
        // an SDK thread, an unfinished receipt or a privately staged next key.
        if (cut == Cut.UNLINK) home.devices[side].saved.clear()
        val restarted = householdPreferences(host.saved)
        assertEquals(scenario, lostAck && cut != Cut.UNLINK,
            HouseholdCheckpoint.reconcile(restarted, guest.resume.orEmpty(), host.vm))
        assertFalse(scenario, HouseholdCheckpoint.reconcile(restarted, guest.resume.orEmpty(), host.vm))
        if (cut == Cut.UNLINK) {
            assertTrue(scenario, home.devices[side].saved.isEmpty())
            return
        }
        for (dev in home.devices) {
            assertEquals(scenario, if (delivered) to else from, dev.resume)
            assertEquals(scenario, if (turn == 1 && !delivered) oldThreads[dev.id] else dev.thread, dev.saved["thread"])
            val lookupOnly = !delivered && turn != 1 && dev.id == speaker
            assertEquals(scenario, lookupOnly, PendingHouseholdTurn.load(dev.saved, dev.id) != null)
        }
    }

    @Test fun aFailedDiskWriteCannotAdvertiseDeliveryOrLoseTheOnlyReceipt() {
        val dev = TestDevice(0)
        val id = UUID.randomUUID().toString()
        val previous = "$id/2/0"
        HouseholdCheckpoint(previous, dev.thread, dev.vm, true).write(householdPreferences(dev.saved), false)
        dev.stagePost()
        val before = dev.saved.toMap()
        val next = HouseholdCheckpoint("$id/3/1", dev.thread, dev.vm, true)
        for (prepare in listOf(true, false)) {
            val prefs = householdPreferences(dev.saved, commitSucceeds = false)
            assertThrows(IllegalStateException::class.java) { next.write(prefs, prepare) }
            assertEquals(before, dev.saved)
            assertEquals(previous, dev.resume)
            assertNotNull(PendingHouseholdTurn.load(dev.saved, 0))
        }
    }

    @Test fun aProfileCannotSkipRollBackOrResurrectAnUnrelatedCheckpoint() {
        val id = UUID.randomUUID().toString()
        val thread = UUID.randomUUID().toString()
        val saved = ConcurrentHashMap<String, Any>(mapOf("alias" to "device", "pin" to "peer"))
        val prefs = householdPreferences(saved)
        val key = "$id/3/1"
        HouseholdCheckpoint("$id/2/0", thread, "vm", false).write(prefs, false)
        HouseholdCheckpoint(key, thread, "vm", true).write(prefs, true)
        val staged = saved.toMap()
        for (wrong in listOf("", "$id/2/0", "$id/3/0", "$id/4/0", "${UUID.randomUUID()}/3/1")) {
            assertFalse(HouseholdCheckpoint.reconcile(prefs, wrong, "vm"))
            assertEquals(staged, saved)
        }
        for (vm in listOf(null, "another")) assertFalse(HouseholdCheckpoint.reconcile(prefs, key, vm))
        for (field in listOf("alias", "pin", "resume", "thread", "vm", HouseholdCheckpoint.OFFER)) {
            val changed = ConcurrentHashMap(staged + (field to "other"))
            assertFalse(HouseholdCheckpoint.reconcile(householdPreferences(changed), key, "vm"))
            assertEquals(staged + (field to "other"), changed)
        }
        assertTrue(HouseholdCheckpoint.reconcile(prefs, key, "vm"))
        assertEquals(true, saved["participated"])
        assertFalse(saved.containsKey(HouseholdCheckpoint.OFFER))
        HouseholdCheckpoint("$id/4/0", thread, "vm", true).write(prefs, false)
        assertFalse(HouseholdCheckpoint.reconcile(prefs, key, "vm"))
        assertEquals("$id/4/0", saved["resume"])
    }
}
