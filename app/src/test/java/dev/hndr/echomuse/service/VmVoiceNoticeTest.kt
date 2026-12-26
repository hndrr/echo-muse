package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.ChatReceipt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VmVoiceNoticeTest {
    private val receipt = ChatReceipt("mine", "main", "alias")
    private val stamp = 1_704_067_230_900L
    private fun row(id: String = "mine", ms: Long = stamp, device: String = "echo", session: String = "main") =
        JSONObject().put("occurred_at_ms", ms).put("payload", JSONObject().put("role", "user")
            .put("session_id", session).put("message_id", id)
            .put("chat_context", JSONObject().put("device_id", device)))

    private fun bind(vararg rows: JSONObject) = resolveVmVoiceTurn(
        JSONObject().put("chat_events", JSONArray(rows.toList())), receipt, "echo")

    private fun notice(time: String = "2024-01-01T09:00:30+09:00") =
        JSONObject().put("version", 2).put("device_id", "echo")
            .put("utterance_time", time).put("file", "reply_voice1.wav")

    @Test fun usesTheOriginalServerSecondTruncatedWithoutRounding() {
        for ((ms, second) in listOf(1_704_067_245_000L to 45, stamp to 30, 1_704_067_215_999L to 15)) {
            val turn = bind(row("alias", ms), row("other", ms, "other-device"))!!
            assertEquals("reply_voice1.wav", turn.match(notice("2024-01-01T09:00:$second+09:00"))?.file)
            assertEquals("reply_voice1.wav", turn.match(notice("2024-01-01T00:00:${second}Z"))?.file)
        }
    }

    @Test fun anUnrecognizedOrAmbiguousReceiptCannotAuthorizePlayback() {
        assertNull(bind())
        assertNull(bind(row("other")))
        assertNull(bind(row(session = "elsewhere")))
        assertNull(bind(row(device = "elsewhere")))
        assertNull(bind(row().apply { remove("occurred_at_ms") }))
        assertNull(bind(row(), row("other", stamp - 800)))
        assertNull(bind(row(), row("alias", stamp - 1000)))
        assertNull(bind(row(), row("newer", stamp + 1000)))
        assertNull(bind(row(), *Array(9) { row("other", stamp, "elsewhere") }))
        assertNotNull(bind(row("old", stamp - 1000), row()))
    }

    @Test fun sideNotificationsRequireTheAcknowledgedThreadAndMatchingUser() {
        val side = receipt.copy(sessionId = "echo-thread", isThread = true)
        fun resolve(row: JSONObject) = resolveVmVoiceTurn(
            JSONObject().put("chat_events", JSONArray().put(row)), side, "echo")
        val mine = row(session = "echo-thread")
        assertNull(resolve(mine))
        mine.getJSONObject("payload").put("is_thread", true)
        assertEquals("reply_voice1.wav", resolve(mine)?.match(notice())?.file)
        mine.getJSONObject("payload").put("session_id", "main")
        assertNull(resolve(mine))
        assertNull(bind(mine))
    }

    @Test fun rejectsWrongDeviceStaleOrAmbiguousTimeAndPaths() {
        val turn = bind(row())!!
        for (time in listOf("2024-01-01T09:00:31+09:00", "2024-01-01T09:00:30",
                "2024-01-01T09:00:30Z", "2024-01-01T09:00:30.900+09:00", "2024-13-01T09:00:30+09:00"))
            assertNull(turn.match(notice(time)))
        assertNull(turn.match(notice().put("version", 1)))
        assertNull(turn.match(notice().put("device_id", "other")))
        assertNull(turn.match(notice().put("file", "../reply_voice1.wav").put("text", "test")))
        assertNull(turn.match(notice().put("reply_to_message_id", "not-mine")))
        assertNull(turn.match(JSONObject().put("version", 2)))
    }

    @Test fun acceptsMp3OnlyForTheBoundTurnAndLocalFile() {
        val turn = bind(row())!!
        val ready = notice().put("file", "reply_voice129.mp3")
        assertEquals("reply_voice129.mp3", turn.match(ready)?.file)
        assertNull(turn.match(ready.put("file", "../reply_voice129.mp3")))
        assertNull(turn.match(ready.put("file", "a.mp3").put("device_id", "other")))
    }

    @Test fun textDoesNotRequireOrAuthorizeAWav() {
        val turn = bind(row())!!
        val early = notice().apply { remove("file") }.put("text", "おはよう。\n[voice](sandbox://irodori/1.wav)")
        assertEquals(VmReplyNotice(null, "おはよう。"), turn.match(early))
        assertNull(turn.match(early.put("device_id", "foreign")))
        assertNull(turn.match(early.put("device_id", "echo").put("text", "[[hatch_widget:abc]]")))
        assertNull(turn.match(early.put("text", "  ")))
        assertEquals(VmReplyNotice("reply_voice1.wav", "うん。"), turn.match(notice().put("text", "うん。")))
        assertEquals(VmReplyNotice("reply_voice1.wav", null), turn.match(notice().put("text", 1)))
    }

    @Test fun pollingBudgetIncludesTheReadAndSlowsDownAfterSixSeconds() {
        assertEquals(150L, nextNoticeDelay(0, 0))
        assertEquals(50L, nextNoticeDelay(5999, 100))
        assertEquals(25L, nextNoticeDelay(2500, 250))
        assertEquals(300L, nextNoticeDelay(6000, 100))
    }
}
