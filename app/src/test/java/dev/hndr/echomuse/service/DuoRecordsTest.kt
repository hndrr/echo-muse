package dev.hndr.echomuse.service

import dev.hndr.echomuse.ui.pickerLabel
import jp.nuits.muse.protocol.ChatReceipt
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.Instant
import java.time.ZoneId

class DuoRecordsTest {
    @get:Rule val files = TemporaryFolder()
    private val owners = listOf("a", "b")
    private val time = Instant.parse("2026-12-25T19:05:06Z").toEpochMilli()
    private val tokyo = ZoneId.of("Asia/Tokyo")

    private var sequence = 0
    private fun thread() = "%08x-0000-4000-8000-000000000000".format(++sequence shl 8)

    private fun pending() = DuoThreads(owners, listOf(thread(), thread()), startedAt = time).apply {
        bind(listOf("vm-a", "vm-b"))
        accepted(files.root, ChatReceipt("first", ids[0], isThread = true))
        sending(files.root)
    }

    private fun choices() = DuoThreads.previous(files.root, owners)?.choices.orEmpty()

    @Test fun emptyFileNeverBlocksTheSecondSpeakerOrBecomesAResumeCandidate() {
        val stale = pending()
        val target = files.root.listFiles()!!.single()
        target.writeText("")
        val fresh = pending() // Save directly, even without opening the picker first.
        val backup = files.root.listFiles()!!.single { it != target }
        assertEquals(0L, backup.length())
        assertEquals(fresh.pending, choices().single().pending)
        assertThrows(IllegalStateException::class.java) {
            stale.accepted(files.root, ChatReceipt("late", stale.ids[1], isThread = true))
        }
        fresh.accepted(files.root, ChatReceipt("second", fresh.ids[1], isThread = true))
        assertEquals("second", choices().single().last?.messageId)
        assertTrue(choices().single().delete(files.root))
        assertTrue(choices().isEmpty())
        assertTrue(backup.isFile)
        DuoThreads.removeOwner(files.root, "not-a")
        assertTrue(backup.exists())
        DuoThreads.removeOwner(files.root, "b")
        assertFalse(backup.exists())
    }

    @Test fun repeatedCorruptionKeepsOneExactBackupAcrossAccountOrderAndAbortedSend() {
        pending()
        val target = files.root.listFiles()!!.single()
        val damaged = target.readBytes().dropLast(7).toByteArray()
        target.writeBytes(damaged)
        assertNull(DuoThreads.previous(files.root, owners.reversed()))
        assertFalse(target.exists())
        val backup = files.root.listFiles()!!.single()
        assertArrayEquals(damaged, backup.readBytes())
        pending()
        val latest = """{"members":{"a":""".toByteArray()
        target.writeBytes(latest)
        val fresh = DuoThreads(owners).apply {
            bind(listOf("vm-a", "vm-b"))
            accepted(files.root, ChatReceipt("first", ids[0], isThread = true))
        }
        var checks = 0
        assertThrows(RecordingDiscarded::class.java) {
            fresh.sending(files.root, withVoice = true) { if (++checks == 2) throw RecordingDiscarded() }
        }
        assertNull(fresh.pending)
        assertFalse(target.exists())
        assertEquals(listOf(backup), files.root.listFiles()!!.toList())
        assertArrayEquals(latest, backup.readBytes())
        fresh.sending(files.root)
        assertEquals(fresh.pending, choices().single().pending)
        assertArrayEquals(latest, backup.readBytes())
        DuoThreads.removeOwner(files.root, "a")
        assertTrue(files.root.listFiles()!!.isEmpty())
    }

    @Test fun failedQuarantineNeverOverwritesTheDamagedFileOrStagesASend() {
        pending()
        val target = files.root.listFiles()!!.single()
        target.writeText("")
        assertNull(DuoThreads.previous(files.root, owners))
        val backup = files.root.listFiles()!!.single()
        assertTrue(backup.delete())
        assertTrue(backup.mkdir()) // Force the atomic move to fail.
        val broken = "{".toByteArray()
        target.writeBytes(broken)
        val fresh = DuoThreads(owners).apply {
            bind(listOf("vm-a", "vm-b"))
            accepted(files.root, ChatReceipt("first", ids[0], isThread = true))
        }
        assertThrows(IOException::class.java) { fresh.sending(files.root) }
        assertNull(fresh.pending)
        assertArrayEquals(broken, target.readBytes())
        assertTrue(backup.delete())
        fresh.sending(files.root)
        assertArrayEquals(broken, backup.readBytes())
        assertEquals(fresh.pending, choices().single().pending)
    }

    @Test fun aBadIndividualRowDoesNotQuarantineAnEntireReadableList() {
        val earlier = pending()
        pending()
        val target = files.root.listFiles()!!.single()
        target.writeText(JSONObject(target.readText()).put("next", "unknown").toString())
        assertEquals(earlier.pending, choices().single().pending)
        val fresh = pending()
        assertEquals(listOf(fresh.pending, earlier.pending), choices().map { it.pending })
        assertEquals(listOf(target), files.root.listFiles()!!.toList())
    }

    @Test fun pickerDistinguishesSameSecondStartsAndDeletesOnlyTheChosenMissingSend() {
        val lost = List(50) { pending() }
        val done = pending()
        done.accepted(files.root, ChatReceipt("second", done.ids[1], isThread = true))
        assertTrue(choices().first().pickerLabel(tokyo).contains("返信を確認"))
        done.markPresented(files.root)
        val saved = choices()
        assertEquals(51, saved.size)
        assertTrue(saved.first().pickerLabel(tokyo).contains("続きを話す"))
        assertTrue(saved.all { it.pickerLabel(tokyo).contains("2026/12/26 04:05:06") })
        assertTrue(saved.drop(1).all { it.pickerLabel(tokyo).contains("送信結果を確認") })
        val selected = saved[20]
        val reversed = DuoThreads.previous(files.root, owners.reversed())!!.choices[20]
        assertEquals(selected.pickerLabel(tokyo), reversed.pickerLabel(tokyo))
        assertNotEquals(selected.pickerLabel(tokyo), saved[21].pickerLabel(tokyo))
        val newer = pending() // The row index changed while the confirmation was open.
        assertTrue(reversed.delete(files.root))
        assertFalse(selected.delete(files.root))
        val remaining = choices()
        assertEquals(newer.ids, remaining.first().ids)
        assertEquals(done.ids, remaining[1].ids)
        assertEquals(lost.asReversed().map { it.pending } - selected.pending, remaining.drop(2).map { it.pending })
        assertThrows(IllegalStateException::class.java) {
            selected.accepted(files.root, ChatReceipt("late", selected.ids[1], isThread = true))
        }
        assertEquals(remaining.map { it.ids }, choices().map { it.ids })
    }

    @Test fun legacyDatesStayUnknownAndDeletingTheHeadPromotesTheRemainingTalk() {
        pending()
        val file = files.root.listFiles()!!.single()
        val older = JSONObject(file.readText()).apply { remove("startedAt") }
        pending()
        val head = JSONObject(file.readText()).apply {
            remove("startedAt")
            remove("others")
            put("earlier", older)
        }
        file.writeText(head.toString())
        val (first, second) = choices()
        assertTrue(first.pickerLabel(tokyo).contains("開始日時不明"))
        assertNotEquals(first.pickerLabel(tokyo), second.pickerLabel(tokyo))
        assertTrue(first.delete(files.root))
        val last = choices().single()
        assertEquals(second.ids, last.ids)
        assertNull(last.startedAt)
        assertTrue(last.delete(files.root))
        assertFalse(file.exists())
        assertTrue(choices().isEmpty())
    }

    @Test fun confirmationCannotEraseANewerReceiptOnTheSameThreads() {
        val active = pending()
        val snapshot = choices().single()
        active.accepted(files.root, ChatReceipt("arrived", active.ids[1], isThread = true))
        assertFalse(snapshot.delete(files.root))
        val unconfirmed = choices().single()
        assertEquals("arrived", unconfirmed.last?.messageId)
        assertTrue(unconfirmed.delete(files.root))
        assertTrue(choices().isEmpty())
    }
}
