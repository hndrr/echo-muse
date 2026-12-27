package dev.hndr.echomuse.ui

import dev.hndr.echomuse.service.OpeningTopics
import dev.hndr.echomuse.service.TopicHours
import org.junit.Assert.*
import org.junit.Test

class OpeningTopicsPanelTest {
    private val saved = OpeningTopics().editCustom(null, "空の旅", "雲の形は？", TopicHours.MORNING)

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

    @Test fun callRestoresUnappliedInputOnlyForTheSameAccountAndThread() {
        val pending = InterruptedTopicDrafts()
        val edit = TopicEdit(saved, null).copy(message = "未完成の文\n続き")
        val draft = TopicDraft(saved, edit, HoursEdit("新しい話題", TopicHours.ALL))
        assertFalse(draft.confirmBack(saved))
        pending.keep("a.false", saved, draft)
        assertNull(pending.resume("b.false"))
        assertNull(pending.resume("a.true"))
        assertEquals(draft, pending.resume("a.false"))
        assertNull(pending.resume("a.false"))
        assertFalse(saved.encode().contains("未完成"))
    }

    @Test fun callKeepsChangesToTheListOrHoursWithoutKeepingAnUnchangedDraft() {
        val pending = InterruptedTopicDrafts()
        pending.keep("a.false", saved, TopicDraft(saved, TopicEdit(saved, "空の旅")))
        assertNull(pending.resume("a.false"))
        val list = TopicDraft(saved.remove("空の旅"))
        val hours = TopicDraft(saved, hours = HoursEdit("空の旅", TopicHours.NIGHT))
        pending.keep("a.false", saved, list)
        pending.keep("a.true", saved, hours)
        assertEquals(list, pending.resume("a.false"))
        assertEquals(hours, pending.resume("a.true"))
    }
}
