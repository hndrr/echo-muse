package dev.hndr.echomuse.household

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import kotlin.random.Random

class HouseholdLifeTest {
    @Test fun resumeRequiresASessionCompletedTurnAndValidSpeaker() {
        val id = "e456bfe4-f4e5-4ea0-9ffe-06b49d92c484"
        assertEquals(0, resumeSpeaker("$id/2/0"))
        assertEquals(1, resumeSpeaker("$id/1/1"))
        for (key in listOf("", "invalid/2/1", "$id/2", "$id/0/1", "$id/-1/0", "$id/2147483648/0",
            "$id/2/", "$id/2/bad", "$id/2/-1", "$id/2/2", "$id/2/01", "$id/2/1/0")) {
            assertNull(key, resumeSpeaker(key))
        }
    }

    @Test fun aPendingTurnCanOnlyResumeForItsOriginalSpeakerThreadAndVm() {
        val thread = java.util.UUID.randomUUID().toString()
        val key = "${java.util.UUID.randomUUID()}/3/1"
        val pending = PendingHouseholdTurn(key, java.util.UUID.randomUUID().toString(), thread, "vm", false)
        val saved = mapOf("thread" to thread, "vm" to "vm", "alias" to "key", "pin" to "pin",
            PendingHouseholdTurn.PREF to pending.encode())
        assertEquals(key, householdResumeKey(saved, 1))
        assertEquals("", householdResumeKey(saved, 0))
        for (invalid in listOf(saved - "pin", saved - "alias", saved + ("thread" to "other"),
            saved + ("vm" to "other"), saved + (PendingHouseholdTurn.PREF to "{}"))) {
            assertEquals("", householdResumeKey(invalid, 1))
        }
        val newer = "${java.util.UUID.randomUUID()}/2/0"
        assertEquals(newer, householdResumeKey(saved + ("resume" to newer), 1))
    }

    @Test fun eventsStayWithinDailyLimitWithQuietHoursAndRestart() {
        val options = JSONObject()
        var schedule = AmbientScheduler(random = Random(9))
        val morning = LocalDateTime.of(2026, 5, 1, 8, 0)
        val talks = mutableListOf<Int>()
        var visits = 0
        assertNull(schedule.poll(morning, options, false, true, true))
        for (m in 0 until 14 * 60) {
            if (m == 276) schedule = AmbientScheduler(JSONObject(schedule.state.toString()), Random(9))
            val event = schedule.poll(morning.plusMinutes(m.toLong()), options, true, true, true) ?: continue
            if (event.type == "ambient") {
                talks.add(m)
                assertTrue(event.turns in 4..10 && event.turns % 2 == 0)
            }
            if (event.type == "visit") visits++
        }
        assertTrue(talks.size in 3..5)
        assertTrue(talks.zipWithNext().all { (a,b) -> b-a >= 90 })
        assertTrue(visits <= 1)
        val off = JSONObject().put("frequency", 0)
        repeat(840) { assertNull(schedule.poll(morning.plusDays(1).plusMinutes(it.toLong()), off, true, false, false)) }
    }

    @Test fun seasonsAndRadioAreOptInAndOffSuppressesVisits() {
        val start = LocalDateTime.of(2026, 7, 7, 8, 0)
        fun day(settings: JSONObject): List<AmbientEvent> {
            val schedule = AmbientScheduler(random = Random(42))
            return (0L until 840L).mapNotNull { schedule.poll(start.plusMinutes(it), settings, true, false, true) }
        }
        val settings = JSONObject()
        assertFalse(day(settings).any { it.type == "radio" || "七夕" in it.topic })
        settings.put("season", true)
        assertTrue("七夕" in day(settings).first().topic)
        settings.put("anniversary", "--07-07").put("morning", true).put("evening", true)
        val events = day(settings)
        assertEquals(2, events.count { it.type == "radio" })
        assertTrue("記念日" in events.first { it.type == "ambient" }.topic)
        assertTrue(day(JSONObject().put("frequency", 0)).isEmpty())
    }

    @Test fun diaryOnlyKeepsTheLastExchangeAndBoundsItsSize() {
        val record = ConversationRecord()
        record.add(1, "B", "古い発言")
        assertNull(record.summary("話題"))
        record.add(0, "A", "今日の話")
        record.add(1, "B", "あ".repeat(500))
        assertEquals(1, record.lastSpeaker)
        assertEquals(2, record.diary().size)
        val summary = record.summary("話題")!!
        assertFalse("古い発言" in summary)
        assertTrue("今日の話" in summary && summary.length < 240)
    }

    @Test fun nightOwlCanBeAwakeAfterMidnight() {
        val owl = PresenceController(10, 2)
        assertEquals("活動中", owl.state(0))
        assertEquals("眠そう", owl.state(1))
        assertEquals("就寝中", owl.state(2))
        assertEquals("のんびり", owl.state(10))
        assertFalse(PresenceController.active(22, 8, 22))
        assertTrue(PresenceController.active(0, 21, 4))
        assertFalse(PresenceController.active(4, 21, 4))
    }

    @Test fun mailIsDeduplicatedAndOnlyRecipientCanMarkRead() {
        val store = SharedMemoryStore()
        val mail = SharedMemoryStore.edit("mail", "add", "早めに帰る")
        repeat(2) { store.change(0, mail) }
        assertEquals(1, store.inbox.unread(1))
        val read = SharedMemoryStore.edit("mail", "read", id = mail.getString("id"))
        store.change(0, read)
        assertEquals(1, store.inbox.unread(1))
        store.change(1, read)
        val other = SharedMemoryStore(store.data)
        assertEquals(0, other.inbox.unread(1))
        assertTrue(other.list("mail").single().read)
        other.change(1, SharedMemoryStore.edit("mail", "delete", id = mail.getString("id")))
        assertTrue(other.list("mail").isEmpty())
    }

    @Test fun memoriesAreLimitedEditableAndSeparateFromMail() {
        val store = SharedMemoryStore()
        val favorite = SharedMemoryStore.edit("memory", "add", "森に散歩")
        store.change(0, favorite, 1)
        repeat(5) { store.change(1, SharedMemoryStore.edit("memory", "add", "朝の出来事 $it")) }
        store.change(1, SharedMemoryStore.edit("mail", "add", "散歩"))
        assertEquals(3, store.related("散歩").size)
        assertEquals("森に散歩", store.related("散歩").first())
        store.change(1, SharedMemoryStore.edit("memory", "edit", "山登り", favorite.getString("id")))
        assertEquals("山登り", store.related("山登り").first())
        store.change(1, SharedMemoryStore.edit("memory", "clear"))
        assertTrue(store.list("memory").isEmpty())
        assertEquals(1, store.list("mail").size)
    }
}
