package dev.hndr.echomuse.ui

import dev.hndr.echomuse.service.OpeningMode
import dev.hndr.echomuse.service.OpeningTopics
import dev.hndr.echomuse.service.TopicHours
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

class OpeningTopicsPanelTest {
    private val saved = OpeningTopics().editCustom(null, "空の旅", "雲の形は？", TopicHours.MORNING).toggle("空の旅")

    @Test fun addingAndEditingConfirmOnlyUnappliedChanges() {
        val add = TopicEdit(saved, null)
        val edit = TopicEdit(saved, "空の旅")
        assertEquals("追加", add.action)
        assertEquals("変更", edit.action)
        for (input in listOf(add, edit)) {
            fun confirm(value: TopicEdit) = TopicDraft(saved, value).confirmBack(saved)
            assertFalse(confirm(input))
            assertTrue(confirm(input.copy(name = "星の旅")))
            assertTrue(confirm(input.copy(message = "月まで飛ぼう。")))
            assertTrue(confirm(input.copy(hours = TopicHours.NIGHT)))
            assertFalse(confirm(input.copy(message = "書きかけ").copy(message = input.message)))
        }
        assertTrue(TopicDraft(saved, edit.copy(message = "")).confirmBack(saved))
    }

    @Test fun backOnlyChecksTheSheetBeingDismissed() {
        val list = saved.toggle("空の旅")
        assertFalse(TopicDraft(saved).confirmBack(saved))
        assertTrue(TopicDraft(list).confirmBack(saved))
        val edit = TopicEdit(list, "空の旅")
        assertFalse(TopicDraft(list, edit).confirmBack(saved))
        val changed = edit.copy(hours = TopicHours.NIGHT)
        val hours = HoursEdit("空の旅", TopicHours.NIGHT)
        assertFalse(TopicDraft(list, changed, hours).confirmBack(saved))
        assertTrue(TopicDraft(list, edit, hours).confirmBack(saved))
        assertTrue(TopicDraft(list, hours = hours).confirmBack(saved))
    }

    @Test fun reselectingACandidateOrConfirmingDefaultHoursDoesNotCreateChanges() {
        val night = OpeningTopics.NIGHT_TOPIC
        val initial = saved.toggle(night).editCustom(null, "月の丘", "", TopicHours.ALL)
        val reordered = initial.toggle("空の旅").toggle("空の旅")
        assertNotEquals(initial.pool, reordered.pool)
        val explicit = initial.copy(hours = initial.hours + (night to TopicHours.NIGHT) +
            ("映画や音楽" to TopicHours.ALL))
        val reversed = initial.copy(custom = initial.custom.reversed())
        for (topics in listOf(reordered, reversed, explicit, reordered.copy(hours = explicit.hours))) {
            val draft = TopicDraft(topics)
            assertFalse(draft.confirmBack(initial))
            assertFalse(draft.hasChanges(initial))
        }
    }

    @Test fun realListChangesStillRequireConfirmationAndSurviveInterruption() {
        val night = OpeningTopics.NIGHT_TOPIC
        val initial = saved.toggle(night)
        for (topics in listOf(
            initial.toggle(night),
            initial.copy(hours = initial.hours + (night to TopicHours.ALL)),
            initial.copy(hours = emptyMap()),
            initial.copy(mode = OpeningMode.FREE),
            initial.copy(fixed = night),
            initial.copy(custom = initial.custom + "月の旅"),
            initial.copy(messages = emptyMap()),
        )) {
            val draft = TopicDraft(topics)
            assertTrue(draft.confirmBack(initial))
            assertTrue(draft.hasChanges(initial))
        }
    }

    @Test fun callRestoresManagementAndUnappliedInputOnlyForTheSameAccount() {
        val pending = InterruptedTopicDrafts()
        val edit = TopicEdit(saved, null).copy(message = "未完成の文\n続き")
        val draft = TopicDraft(saved, edit, HoursEdit("新しい話題", TopicHours.ALL), managing = true)
        assertFalse(draft.confirmBack(saved))
        pending.keep("a", saved, draft)
        assertNull(pending.resume("c"))
        assertEquals(draft, pending.resume("a"))
        assertNull(pending.resume("a"))
        assertFalse(saved.encode().contains("未完成"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun interruptedDraftsSurviveConfigurationChangesButAreConsumedOnlyOnce() {
        Dispatchers.setMain(StandardTestDispatcher())
        val activity = try { MainActivity() } finally { Dispatchers.resetMain() }
        val drafts = activity.onRetainNonConfigurationInstance() as InterruptedTopicDrafts
        val first = TopicDraft(saved, TopicEdit(saved, null).copy(message = "月への旅を続けよう。"))
        val second = TopicDraft(saved, hours = HoursEdit("空の旅", TopicHours.NIGHT))
        drafts.keep("a", saved, first)
        drafts.keep("b", saved, second)

        val recreated = InterruptedTopicDrafts.restore(activity.onRetainNonConfigurationInstance())
        assertNull(recreated.resume("c"))
        assertNull(InterruptedTopicDrafts.restore(null).resume("a"))
        assertEquals(first, recreated.resume("a"))
        // Once reopened, saving, discarding or deleting must not bring back the old snapshot.
        val next = InterruptedTopicDrafts.restore(recreated)
        assertNull(next.resume("a"))
        assertEquals(second, next.resume("b"))
        assertNull(InterruptedTopicDrafts.restore(next).resume("b"))
    }

    @Test fun callKeepsChangesToTheListOrHoursWithoutKeepingAnUnchangedDraft() {
        val pending = InterruptedTopicDrafts()
        pending.keep("a", saved, TopicDraft(saved, TopicEdit(saved, "空の旅")))
        assertNull(pending.resume("a"))
        val list = TopicDraft(saved.remove("空の旅"))
        val hours = TopicDraft(saved, hours = HoursEdit("空の旅", TopicHours.NIGHT))
        pending.keep("a", saved, list)
        pending.keep("b", saved, hours)
        assertEquals(list, pending.resume("a"))
        assertEquals(hours, pending.resume("b"))
    }
}
