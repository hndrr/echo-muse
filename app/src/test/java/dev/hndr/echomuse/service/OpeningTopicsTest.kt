package dev.hndr.echomuse.service

import dev.hndr.echomuse.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalTime
import kotlin.random.Random

class OpeningTopicsTest {
    private val general = "映画や音楽"
    private val extra = BuildConfig.EXTRA_TOPIC
    private val night = BuildConfig.NIGHT_TOPIC
    private val nightMessage = BuildConfig.NIGHT_MESSAGE.ifBlank { "「$night」を話題に、そっちから短く話しかけて。" }
    private val random = OpeningTopics().toggle(general).toggle(night)

    @Test fun eightPresetsAndCustomTopicsKeepTheirSelectionsWhenRenamed() {
        assertEquals(8, OpeningTopics.presets.distinct().size)
        assertEquals(1, OpeningTopics.presets.count { it == night })
        val plan = random.copy(custom = listOf("旅"), fixed = "旅", hours = mapOf("旅" to TopicHours.MORNING))
            .toggle("旅").rename("旅", "旅の思い出")
        assertEquals(listOf("旅の思い出"), plan.custom)
        assertEquals("旅の思い出", plan.fixed)
        assertTrue(plan.selected("旅の思い出"))
        assertEquals(TopicHours.MORNING, plan.hoursFor("旅の思い出"))
        assertEquals(plan, OpeningTopics.decode(plan.encode()))
        assertEquals(random, plan.remove("旅の思い出"))
    }

    @Test fun presetChangesKeepRemainingSelectionsAndSchedulesWithoutDuplicates() {
        if (BuildConfig.BUILD_TYPE != "personal") {
            assertEquals("最近ハマった話", extra)
            assertEquals("おやすみ前の話", night)
        }
        val previous = OpeningTopics(
            mode = OpeningMode.RANDOM, pool = listOf("今の気分", general, night, "もしも話"),
            fixed = "もしも話", custom = listOf(general, "旅"),
            hours = mapOf(general to TopicHours.DAY, "旅" to TopicHours.MORNING, "今の気分" to TopicHours.NIGHT),
        )
        val expected = random.copy(custom = previous.custom, requiresReview = true,
            hours = mapOf(general to TopicHours.DAY, "旅" to TopicHours.MORNING))
        assertEquals(1, OpeningTopics.decode(previous.encode()).choices.count { it == general })
        val migrated = OpeningTopics.decode(previous.encode())
        assertEquals(expected, migrated)
        assertNull(migrated.messageAt(LocalTime.MIDNIGHT))
        assertEquals(expected.copy(mode = OpeningMode.FREE),
            OpeningTopics.decode(previous.copy(mode = OpeningMode.FIXED).encode()))
        assertEquals(expected.copy(mode = OpeningMode.FREE, pool = emptyList()),
            OpeningTopics.decode(previous.copy(pool = listOf("今の気分")).encode()))
    }

    @Test fun newTopicsKeepOnlyMatchingNamesFromThePreviousLineup() {
        assertEquals(listOf("ちょっといい話", "おいしい話", "恋の話", "もう大変！",
            "腹の立つ話", "映画や音楽", extra, night), OpeningTopics.presets)
        val removed = listOf("今日の楽しみ", "最近の趣味", "食べたいもの", "今日の振り返り", "恋バナ")
        val kept = listOf(general, extra, night, "恋の話", "旅")
        val previous = OpeningTopics(
            mode = OpeningMode.RANDOM, pool = removed + kept, fixed = "恋バナ",
            custom = listOf("恋の話", "旅"),
            hours = mapOf("恋バナ" to TopicHours.NIGHT, "恋の話" to TopicHours.DAY, "旅" to TopicHours.MORNING),
        )
        val expected = OpeningTopics(OpeningMode.RANDOM, pool = kept, custom = previous.custom, requiresReview = true,
            hours = mapOf("恋の話" to TopicHours.DAY, "旅" to TopicHours.MORNING))
        val migrated = OpeningTopics.decode(previous.encode())
        assertEquals(expected, migrated)
        assertNull(migrated.messageAt(LocalTime.MIDNIGHT))
        assertEquals(expected.copy(mode = OpeningMode.FREE),
            OpeningTopics.decode(previous.copy(mode = OpeningMode.FIXED).encode()))
        assertEquals(expected.copy(mode = OpeningMode.FREE, pool = emptyList()),
            OpeningTopics.decode(previous.copy(pool = removed).encode()))
    }

    @Test fun randomPicksOnlyFromEligibleTopicsAcrossMidnight() {
        assertEquals(OpeningMode.RANDOM, random.mode)
        for (time in listOf("18:00", "23:59", "00:00", "04:59")) {
            assertEquals(listOf(general, night), random.eligible(LocalTime.parse(time)))
        }
        for (time in listOf("05:00", "12:00", "17:59")) {
            assertEquals(listOf(general), random.eligible(LocalTime.parse(time)))
        }
        val seed = Random(1)
        val messages = List(50) { random.messageAt(LocalTime.MIDNIGHT, seed)!! }
        assertTrue(nightMessage in messages)
        assertTrue(messages.any { general in it })
        assertEquals(2, messages.distinct().size)
    }

    @Test fun fixedIgnoresHoursAndKeepsRandomPool() {
        val fixed = random.copy(mode = OpeningMode.FIXED).toggle(night)
        assertEquals(nightMessage, fixed.messageAt(LocalTime.NOON))
        assertEquals(random.pool, fixed.pool)
        assertEquals(random.messageAt(LocalTime.NOON), fixed.copy(mode = OpeningMode.RANDOM).messageAt(LocalTime.NOON))
    }

    @Test fun randomWithoutEligibleTopicsDoesNotSendEvenAnUnspecifiedGreeting() {
        val options = WebChatOptions(greet = true, topics = OpeningTopics().toggle(night))
        val chat = WebChatSession("a", options = options, openedAt = LocalTime.NOON)
        assertNull(chat.openingMessage)
        assertFalse(chat.canGreet)
        assertThrows(IllegalStateException::class.java) { chat.acceptInput(ChatInput.Invitation.START) }
        val atNight = WebChatSession("a", options = options, openedAt = LocalTime.MIDNIGHT)
        assertTrue(atNight.canGreet)
        atNight.acceptInput(ChatInput.Invitation.START)
        assertFalse(atNight.canGreet)
        for (mode in listOf(ChatMode.PREVIEW, ChatMode.RECOGNITION_TEST)) {
            val test = WebChatSession("a", mode, options = options, openedAt = LocalTime.MIDNIGHT)
            assertFalse(test.canGreet)
        }
        assertNull(WebChatSession("a", options = options.copy(greet = false), openedAt = LocalTime.MIDNIGHT).openingMessage)
    }

    @Test fun eachTopicKeepsItsOwnWindowIncludingCustomAndAllDay() {
        val custom = "旅の思い出"
        val plan = random.copy(custom = listOf(custom), hours = mapOf(
            custom to TopicHours(LocalTime.of(6, 10), LocalTime.of(7, 35)),
            general to TopicHours.DAY, night to TopicHours.ALL,
        )).toggle(custom)
        val restored = OpeningTopics.decode(plan.encode())
        assertEquals(plan, restored)
        assertEquals(listOf(night, custom), restored.eligible(LocalTime.of(6, 10)))
        assertEquals(listOf(night), restored.eligible(LocalTime.of(7, 35)))
        assertEquals(listOf(general, night), restored.eligible(LocalTime.of(11, 0)))
        assertFalse(restored.remove(custom).encode().contains(custom))
        assertTrue(TopicHours.ALL.includes(LocalTime.MIDNIGHT))
    }

    @Test fun addingToTheLibraryNeverChangesWhatIsSent() {
        val name = OpeningTopics.presets.first()
        for (before in listOf(OpeningTopics(), OpeningTopics().toggle(name),
                OpeningTopics(mode = OpeningMode.FIXED, fixed = name))) {
            val after = before.editCustom(null, "旅", "試しの文", TopicHours.ALL)
            assertEquals(before.mode, after.mode)
            assertEquals(before.pool, after.pool)
            assertEquals(before.fixed, after.fixed)
            assertEquals(before.messageAt(LocalTime.NOON), after.messageAt(LocalTime.NOON))
        }
    }

    @Test fun oversizedSavedMessageIsRetainedButNotSent() {
        assertTrue(OpeningTopics.fitsMessage("あ".repeat(81919)))
        assertFalse(OpeningTopics.fitsMessage("あ".repeat(81920)))
        assertFalse(OpeningTopics.fitsMessage("\"".repeat(122880)))
        val value = "あ".repeat(100000)
        val topics = OpeningTopics().editCustom(null, "旅", value, TopicHours.ALL).toggle("旅")
        val options = WebChatOptions(greet = true, topics = OpeningTopics.decode(topics.encode()))
        assertEquals(value, options.topics.messages["旅"])
        val chat = WebChatSession("a", options = options)
        assertTrue(chat.openingTooLong)
        assertFalse(chat.canGreet)
        assertNull(chat.openingMessage)
    }

    @Test fun customMessageSurvivesSavingRenamingAndTimeChanges() {
        val text = "旅先の朝のことを聞いて。"
        val draft = OpeningTopics().editCustom(null, "お出かけ", text, TopicHours.NIGHT).toggle("お出かけ")
        val saved = OpeningTopics.decode(draft.encode())
        assertEquals("お出かけ", saved.custom.single())
        assertNull(saved.messageAt(LocalTime.NOON))
        assertEquals(text, saved.messageAt(LocalTime.MIDNIGHT))
        assertEquals(text, saved.copy(mode = OpeningMode.FIXED, fixed = "お出かけ").messageAt(LocalTime.NOON))
        val window = TopicHours(LocalTime.of(22, 30), LocalTime.of(4, 15))
        val updated = saved.editCustom("お出かけ", "旅", "次はどこへ行く？", window)
        val restored = OpeningTopics.decode(updated.encode())
        assertEquals(listOf("旅"), restored.pool)
        assertFalse(restored.encode().contains("お出かけ"))
        assertEquals("次はどこへ行く？", restored.messageAt(window.start))
        assertNull(restored.messageAt(window.end))
        assertFalse(restored.remove("旅").encode().contains("次はどこ"))
    }

    @Test fun customLabelAndMessageAreIndependentAndRespectConsent() {
        val original = OpeningTopics(mode = OpeningMode.FIXED)
            .editCustom(null, "話題A", "最初の一言。", TopicHours.DAY).toggle("話題A")
        val edited = original.editCustom("話題A", "話題A", "短く聞いて。", TopicHours.NIGHT)
        val options = WebChatOptions(greet = true, topics = OpeningTopics.decode(edited.encode()))
        assertEquals("短く聞いて。", WebChatSession("a", options = options).openingMessage)
        assertNull(WebChatSession("a", options = options.copy(greet = false)).openingMessage)
        assertEquals("最初の一言。", original.messageAt(LocalTime.NOON))
        assertEquals("話題A", edited.fixed)
        val reset = edited.editCustom("話題A", "話題B", "   ", TopicHours.ALL)
        assertEquals("話題B", reset.fixed)
        assertTrue(reset.messages.isEmpty())
        assertEquals("「話題B」を話題に、そっちから短く話しかけて。", reset.messageAt(LocalTime.NOON))
        assertThrows(IllegalArgumentException::class.java) {
            reset.editCustom(null, "話題B", "", TopicHours.ALL)
        }
        assertThrows(IllegalArgumentException::class.java) {
            reset.editCustom("話題B", general, "", TopicHours.ALL)
        }
    }

    @Test fun savingWithAnOverlappingPresetKeepsTheImportedTopicEvenWithoutAMessage() {
        // An imported extra has a custom name and no entry in messages.
        val imported = OpeningTopics(OpeningMode.FIXED, pool = listOf(extra), fixed = extra,
            custom = listOf(extra), hours = mapOf(extra to TopicHours.MORNING))
        val loaded = OpeningTopics.decode(imported.encode())
        assertEquals(1, loaded.choices.count { it == extra })
        assertEquals("「$extra」を話題に、そっちから短く話しかけて。", loaded.messageAt(LocalTime.NOON))
        val saved = OpeningTopics.decode(loaded.encode())
        assertEquals(imported, saved)
        assertEquals(listOf(extra), saved.eligible(LocalTime.of(8, 0)))
        assertTrue(saved.eligible(LocalTime.NOON).isEmpty())
    }

    @Test fun clearingACustomMessageRestoresTheNightPresetWithoutRemovingTheTopic() {
        val plan = OpeningTopics(OpeningMode.FIXED, fixed = night, custom = listOf(night),
            messages = mapOf(night to "架空の惑星を探そう。"))
        val cleared = plan.editCustom(night, night, "", TopicHours.NIGHT)
        val restored = OpeningTopics.decode(cleared.encode())
        assertEquals(cleared, restored)
        assertEquals(1, restored.choices.count { it == night })
        assertEquals(nightMessage, restored.messageAt(LocalTime.MIDNIGHT))
    }

    @Test fun customMessageWinsOverASameNamedPresetAndSurvivesSaving() {
        val message = "架空の星座を一つ教えて。"
        val previous = OpeningTopics(OpeningMode.FIXED, pool = listOf(night), fixed = night,
            custom = listOf(night), messages = mapOf(night to message), hours = mapOf(night to TopicHours.DAY))
        val loaded = OpeningTopics.decode(previous.encode())
        assertEquals(1, loaded.choices.count { it == night })
        assertEquals(message, loaded.messageAt(LocalTime.MIDNIGHT))
        val saved = OpeningTopics.decode(loaded.encode())
        assertEquals(previous, saved)
        assertEquals(message, saved.copy(mode = OpeningMode.RANDOM).messageAt(LocalTime.NOON))
        val edited = saved.editCustom(night, night, "星座の名前を考えて。", TopicHours.ALL)
        assertEquals("星座の名前を考えて。", OpeningTopics.decode(edited.encode()).messageAt(LocalTime.NOON))
        assertThrows(IllegalArgumentException::class.java) {
            OpeningTopics().editCustom(null, night, message, TopicHours.ALL)
        }
    }

    @Test fun legacyTopicsAndUnknownMessageKeysAreSafe() {
        val old = """{"mode":"RANDOM","pool":["旅"],"custom":["旅"],"hours":{"旅":["18:00","05:00"]}}"""
        val restored = OpeningTopics.decode(old)
        assertEquals(TopicHours.NIGHT, restored.hoursFor("旅"))
        assertEquals("「旅」を話題に、そっちから短く話しかけて。", restored.messageAt(LocalTime.MIDNIGHT))
        val invalid = org.json.JSONObject(old).put("messages", org.json.JSONObject()
            .put("旅", 7).put("未登録", "別の依頼").put(general, "候補外"))
        assertEquals(restored, OpeningTopics.decode(invalid.toString()))
    }

    @Test fun importKeepsThePreviousSelectionAndSurvivesAnOrdinaryBuild() {
        val local = """{"extra":"昼の散歩","night":"星空","nightMessage":"今夜は何が見える？"}"""
        val old = """{"mode":"FIXED","fixed":"星空","pool":["昼の散歩"],"custom":["旅"],"hours":{}}"""
        val saved = requireNotNull(OpeningTopics.importPresets(old, local)).encode()
        val restored = OpeningTopics.decode(saved)
        assertEquals(listOf("旅", "昼の散歩", "星空"), restored.custom)
        assertEquals("星空", restored.fixed)
        assertEquals("今夜は何が見える？", restored.messageAt(LocalTime.NOON))
        assertEquals(TopicHours.NIGHT, restored.hoursFor("星空"))
        assertEquals(TopicHours.ALL, restored.hoursFor("昼の散歩"))
        assertEquals(listOf("昼の散歩"), restored.pool)
        assertNull(OpeningTopics.importPresets(saved, local))
        assertNull(OpeningTopics.importPresets(random.encode(), local))
        assertNull(OpeningTopics.importPresets("bad", local))
    }

    @Test fun importKeepsTheOldNightMessageEvenWhenBothNamesArePublicPresets() {
        val message = "月の裏側の旅について聞いて。"
        val source = org.json.JSONObject().put("extra", extra).put("night", night).put("nightMessage", message)
        val previous = OpeningTopics(OpeningMode.FIXED, fixed = night, hours = mapOf(night to TopicHours.MORNING))
        val imported = requireNotNull(OpeningTopics.importPresets(previous.encode(), source.toString()))
        val restored = OpeningTopics.decode(imported.encode())
        assertEquals(listOf(night), restored.custom)
        assertEquals(1, restored.choices.count { it == night })
        assertEquals(TopicHours.MORNING, restored.hoursFor(night))
        assertEquals(message, restored.messageAt(LocalTime.NOON))
        assertNull(OpeningTopics.importPresets(OpeningTopics().toggle(general).encode(), source.toString()))
        assertNull(OpeningTopics.importPresets(previous.encode(), source.put("nightMessage", " ").toString()))
    }

    @Test fun importHonorsTheDefaultNightNameAndNeverReplacesAnExistingCustomTopic() {
        val source = """{"nightMessage":"月の砂漠を歩こう。"}"""
        val previous = OpeningTopics().toggle(night)
        val imported = requireNotNull(OpeningTopics.importPresets(previous.encode(), source))
        assertEquals("月の砂漠を歩こう。", imported.messageAt(LocalTime.MIDNIGHT))
        for (messages in listOf(emptyMap(), mapOf(night to "手入力の文"))) {
            val manual = previous.copy(custom = listOf(night), messages = messages)
            assertNull(OpeningTopics.importPresets(manual.encode(), source))
        }
    }

    @Test fun importDoesNotOverwriteAUserDefinedMessageOrWindow() {
        val local = """{"extra":"昼の散歩","night":"星空","nightMessage":"設定ファイルの文"}"""
        val previous = OpeningTopics().editCustom(null, "星空", "手入力の文", TopicHours.MORNING)
            .copy(fixed = "昼の散歩")
        val imported = requireNotNull(OpeningTopics.importPresets(previous.encode(), local))
        assertEquals("手入力の文", imported.messages["星空"])
        assertEquals(TopicHours.MORNING, imported.hoursFor("星空"))
        assertEquals(previous.mode, imported.mode)
        assertEquals(previous.pool, imported.pool)
    }

    @Test fun oldSettingsKeepTheOriginalGreeting() {
        assertEquals(OpeningTopics(), OpeningTopics.decode(null))
        assertTrue(OpeningTopics.decode("invalid").requiresReview)
        assertEquals(ChatInput.Invitation.START.message, OpeningTopics().messageAt(LocalTime.NOON))
        assertFalse(OpeningTopics().copy(mode = OpeningMode.RANDOM).valid)
        assertFalse(OpeningTopics().copy(mode = OpeningMode.FIXED).valid)
    }
}
