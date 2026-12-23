package jp.nuits.echomuse.service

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
        val living = empty.create(" リビング ", true, "vm", send)
        val food = living.create("料理", false, "vm", send)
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
        val existing = ChatTargets().create("料理", true, "vm") { _, _ -> }
        for (name in listOf(" ", "メイン", "MAIN", "メインチャット", " 料理 ", "a\nb", "あ".repeat(33))) {
            val error = runCatching { existing.create(name, true, "vm") { _, _ -> fail() } }.exceptionOrNull()
            assertTrue(error is CommandFailure)
        }
        val changed = runCatching { existing.create("別", true, "other") { _, _ -> fail() } }.exceptionOrNull()
        assertTrue(changed is CommandFailure)
        assertThrows(CommandFailure::class.java) { existing.select("未登録") }
        assertEquals("料理", existing.selected)
    }

    @Test fun failedPostIsNotRetriedOrSelected() = runBlocking {
        var sends = 0
        val before = ChatTargets()
        val failure = runCatching {
            before.create("料理", true, "vm") { _, _ ->
                sends++
                throw IOException()
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(1, sends)
        assertEquals(ChatTargets(), before)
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
