package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.UUID

class ChatTargetsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun mainAtFirstThenPersistMultipleChatsWithoutChangingAnActiveCall() = runBlocking {
        val dir = temp.newFolder()
        val empty = requireNotNull(ChatTargets.load(dir, "owner"))
        assertNull(empty.threadId)
        val ids = mutableListOf<String>()
        val send: suspend (String, String) -> Unit = { message, id ->
            assertEquals(ChatTargets.FIRST_MESSAGE, message)
            assertEquals(id, UUID.fromString(id).toString())
            ids.add(id)
        }
        val persist: (ChatTargets) -> Unit = { it.save(dir, "owner") }
        val living = empty.create(" リビング ", true, "vm", persist, send = send)
        val food = living.create("料理", false, "vm", persist, send = send)
        assertEquals(2, ids.distinct().size)
        assertEquals("リビング", food.selected)
        assertEquals(ids[0], food.threadId)
        val next = food.select("料理")
        assertEquals(ids[0], living.threadId)
        assertEquals(ids[1], next.threadId)
        next.save(dir, "owner")
        assertEquals(next, ChatTargets.load(dir, "owner"))
        assertEquals(ChatTargets(), ChatTargets.load(dir, "other"))
        next.select(ChatTargets.MAIN).save(dir, "owner")
        val restored = requireNotNull(ChatTargets.load(dir, "owner"))
        assertNull(restored.threadId)
        assertEquals(ids[0], restored.select("リビング").threadId)
    }

    @Test fun refuseInvalidDuplicateOrForeignNamesBeforeSending() = runBlocking {
        val existing = ChatTargets().create("料理", true, "vm", {}) { _, _ -> }
        for (name in listOf(" ", "メイン", "MAIN", "メインチャット", " 料理 ", "a\nb", "あ".repeat(33))) {
            val error = runCatching { existing.create(name, true, "vm", { fail() }) { _, _ -> fail() } }.exceptionOrNull()
            assertTrue(error is CommandFailure)
        }
        val changed = runCatching { existing.create("別", true, "other", { fail() }) { _, _ -> fail() } }.exceptionOrNull()
        assertTrue(changed is CommandFailure)
        assertThrows(CommandFailure::class.java) { existing.select("未登録") }
        assertEquals("料理", existing.selected)
    }

    @Test fun failedPostStaysUnselectedAndCannotBeRetriedWithoutALookup() = runBlocking {
        var sends = 0
        val before = ChatTargets()
        val dir = temp.newFolder()
        val failure = runCatching {
            before.create("料理", true, "vm", { it.save(dir, "owner") }) { _, id ->
                val reserved = requireNotNull(ChatTargets.load(dir, "owner"))
                assertEquals(id, reserved.pending["料理"])
                assertEquals("vm", reserved.vmId)
                assertThrows(CommandFailure::class.java) { reserved.select("料理") }
                sends++
                throw IOException()
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(1, sends)
        assertEquals(ChatTargets(), before)
        val restored = requireNotNull(ChatTargets.load(dir, "owner"))
        assertEquals(ChatTargets.MAIN, restored.selected)
        assertEquals(ChatTargets(), ChatTargets.load(dir, "other"))
        val retry = runCatching { restored.create("料理", true, "vm", { fail() }) { _, _ -> fail() } }
        assertEquals("create_unconfirmed", (retry.exceptionOrNull() as? CommandFailure)?.code)
        assertEquals(restored, ChatTargets.load(dir, "owner"))
    }

    @Test fun aNewVmReservesAFreshIdEvenForTheSameName() = runBlocking {
        val dir = temp.newFolder()
        val old = UUID.randomUUID().toString()
        val before = ChatTargets(vmId = "old", pending = mapOf("料理" to old))
        before.save(dir, "owner")
        val created = before.create("料理", true, "new", { it.save(dir, "owner") }, exists = {
            error("Old VM IDs must not be queried")
        }) { _, id ->
            assertNotEquals(old, id)
            val saved = requireNotNull(ChatTargets.load(dir, "owner"))
            assertEquals("new", saved.vmId)
            assertEquals(mapOf("料理" to id), saved.pending)
        }
        assertEquals("料理", created.selected)
        assertTrue(created.pending.isEmpty())
    }

    @Test fun failedReservationPreventsTheFirstMessage() = runBlocking {
        val error = runCatching {
            ChatTargets().create("料理", true, "vm", { throw IOException() }) { _, _ -> fail() }
        }.exceptionOrNull()
        assertTrue(error is IOException)
    }

    @Test fun corruptedSelectionIsNotMain() {
        val dir = temp.newFolder()
        val file = File(dir, "call-chats.json")
        for (data in listOf("{", "{}", """{"owner":"owner","vm":"v","selected":"lost","threads":{}}""",
            """{"owner":"owner","vm":"v","selected":"lost","threads":{"lost":""}}""")) {
            file.writeText(data)
            assertNull(ChatTargets.load(dir, "owner"))
        }
    }
}
