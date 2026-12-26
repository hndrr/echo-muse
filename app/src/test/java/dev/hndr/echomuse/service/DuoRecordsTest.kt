package dev.hndr.echomuse.service

import dev.hndr.echomuse.ui.pickerLabel
import jp.nuits.muse.protocol.ChatReceipt
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
