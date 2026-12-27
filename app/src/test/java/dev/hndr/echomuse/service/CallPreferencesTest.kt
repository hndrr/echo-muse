package dev.hndr.echomuse.service

import android.app.Activity
import android.content.SharedPreferences
import dev.hndr.echomuse.ui.WebChatSettings
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class CallPreferencesTest {
    private val source = """{"extra":"空の旅","night":"星の旅","nightMessage":"星を探そう。"}"""
    private val previous = OpeningTopics(OpeningMode.FIXED, pool = listOf("空の旅"), fixed = "星の旅").encode()
    private val values = mutableMapOf<String, Any>("openingTopics.a.false" to previous)

    private fun newCalls(topicImport: String = source, beforeApply: () -> Unit = {}): CallPreferences {
        val type = SharedPreferences::class.java
        val changes = mutableMapOf<String, Any?>()
        val prefs = Proxy.newProxyInstance(type.classLoader, arrayOf(type, SharedPreferences.Editor::class.java)) {
                proxy, method, args ->
            when (method.name) {
                "getAll" -> values.toMap()
                "getBoolean", "getString", "getInt" -> values[args[0] as String] ?: args[1]
                "contains" -> values.containsKey(args[0] as String)
                "edit" -> proxy
                "putBoolean", "putString", "putInt" -> { changes[args[0] as String] = args[1]; proxy }
                "remove" -> { changes[args[0] as String] = null; proxy }
                "apply" -> {
                    beforeApply()
                    changes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                    changes.clear()
                }
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
        return CallPreferences(prefs, available = true, topicImport = topicImport)
    }

    @Test fun onlySuccessfulImportOrSaveReplacesLegacySources() {
        newCalls("").optionsFor("a")
        newCalls("invalid").optionsFor("a")
        assertEquals(mapOf("openingTopics.a.false" to previous), values)
        values["openingTopics.a.true"] = previous
        values["greet.a.false"] = true
        values["greet.a.true"] = true
        val imported = newCalls().optionsFor("a").topics
        assertEquals("星を探そう。", imported.messages["星の旅"])
        assertFalse(values.containsKey("openingTopics.a.false"))
        assertFalse(values.containsKey("openingTopics.a.true"))
        assertEquals(true, values["chat.a.greet"])
        assertEquals(imported, newCalls("").optionsFor("a").topics)
        val edited = imported.remove("空の旅")
        newCalls().saveTopics("a", edited)
        assertEquals(edited, newCalls().optionsFor("a").topics)
        assertEquals(edited, newCalls("").optionsFor("a").topics)
    }

    @Test fun savingRemovesBothOldCopiesAndPreservesConsentInOneEdit() {
        val main = OpeningTopics().editCustom(null, "雲の森", "雲の森を歩こう。", TopicHours.MORNING)
        val side = OpeningTopics().editCustom(null, "月の丘", "月の丘を登ろう。", TopicHours.NIGHT)
        values["openingTopics.a.false"] = main.encode()
        values["openingTopics.a.true"] = side.encode()
        values["openingTopics.b.true"] = previous
        values["greet.a.false"] = true
        values["greet.a.true"] = true
        val initial = newCalls("").optionsFor("a")
        assertFalse(initial.greet)
        assertEquals(listOf("雲の森", "月の丘"), initial.topics.custom)
        val edited = initial.topics.remove("月の丘")
        val before = values.toMap()
        val interrupted = newCalls("") { error("Interrupted before applying the edit") }
        assertThrows(IllegalStateException::class.java) { interrupted.saveTopics("a", edited) }
        assertEquals(before, values)
        assertEquals(initial, newCalls("").optionsFor("a"))

        var writes = 0
        newCalls("") { writes++ }.saveTopics("a", edited)
        assertEquals(1, writes)
        assertFalse(values.containsKey("openingTopics.a.false"))
        assertFalse(values.containsKey("openingTopics.a.true"))
        assertEquals(previous, values["openingTopics.b.true"])
        assertEquals(false, values["chat.a.greet"])
        assertEquals(initial.copy(topics = main), newCalls().optionsFor("a"))
    }

    @Test fun legacyImportMarkerSkipsOnlyTheMarkedThread() {
        for (markedSide in listOf(false, true)) {
            val owner = if (markedSide) "b" else "a"
            values["openingTopics.$owner.false"] = previous
            values["openingTopics.$owner.true"] = previous
            values["useSideChat.$owner"] = markedSide
            values["importedTopics.$owner.$markedSide"] = true
            values["greet.$owner.false"] = true
            values["greet.$owner.true"] = true
            val options = newCalls().optionsFor(owner)
            assertFalse(options.greet)
            val topics = options.topics
            // Only the other library is imported. It must not restore the marked thread's selection.
            assertEquals(OpeningMode.FREE, topics.mode)
            assertNull(topics.fixed)
            assertEquals(listOf("空の旅", "星の旅"), topics.custom)
            assertEquals("星を探そう。", topics.messages["星の旅"])
            assertEquals(options, newCalls("").optionsFor(owner))
        }
    }

    @Test fun importReadsBothLibrariesButNeverAnotherAccount() {
        values["openingTopics.a.true"] = OpeningTopics().toggle("映画や音楽").encode()
        values["useSideChat.a"] = true
        values["openingTopics.b.false"] = previous
        val calls = newCalls()
        val topics = calls.optionsFor("a").topics
        assertEquals(listOf("空の旅", "星の旅"), topics.custom)
        assertEquals(listOf("映画や音楽"), topics.pool)
        calls.selectSideChat("a", false)
        assertEquals(topics, newCalls("").optionsFor("a").topics)
        assertTrue(newCalls("").optionsFor("b").topics.custom.isEmpty())
        assertEquals("星の旅", calls.optionsFor("b").topics.fixed)
    }

    @Test fun savingInAnOrdinaryBuildRemovesTheSelectionNeededForImport() {
        val ordinary = newCalls("")
        ordinary.saveTopics("a", ordinary.optionsFor("a").topics)
        assertTrue(newCalls().optionsFor("a").topics.custom.isEmpty())
    }

    @Test fun switchingBeforeFirstRenderKeepsBothVersionsOfANameWithoutChangingSelection() {
        val main = OpeningTopics().editCustom(null, "旅", "朝の旅", TopicHours.MORNING).toggle("旅")
        val side = OpeningTopics().editCustom(null, "旅", "夜の旅", TopicHours.NIGHT).toggle("旅")
            .editCustom(null, "旅 (2)", "", TopicHours.ALL)
        values["openingTopics.a.false"] = main.encode()
        values["openingTopics.a.true"] = side.encode()
        newCalls("").selectSideChat("a", true)
        val calls = newCalls("")
        val merged = calls.optionsFor("a").topics
        assertEquals(main.pool, merged.pool)
        assertEquals("朝の旅", merged.messages["旅"])
        assertEquals("夜の旅", merged.messages["旅 (3)"])
        assertEquals(TopicHours.NIGHT, merged.hoursFor("旅 (3)"))
        assertEquals(3, merged.custom.size)
        calls.selectSideChat("a", false)
        assertEquals(merged, calls.optionsFor("a").topics)
        calls.saveTopics("a", merged.remove("旅 (3)"))
        assertFalse(newCalls("").optionsFor("a").topics.custom.contains("旅 (3)"))
    }

    private fun legacyGreet(main: String?, side: String?): Boolean {
        values["greet.a.false"] = true
        values["greet.a.true"] = true
        if (main == null) values.remove("openingTopics.a.false") else values["openingTopics.a.false"] = main
        if (side == null) values.remove("openingTopics.a.true") else values["openingTopics.a.true"] = side
        return newCalls("").optionsFor("a").greet
    }

    @Test fun legacyGreetingIgnoresSelectionAndLibraryOrderAndExplicitDefaultHours() {
        val night = OpeningTopics.NIGHT_TOPIC
        val main = OpeningTopics(OpeningMode.RANDOM, pool = listOf(night, "映画や音楽"),
            custom = listOf("雲の森", "月の丘"), messages = mapOf("月の丘" to "丘まで歩こう。"))
        val hours = mapOf(night to TopicHours.NIGHT, "映画や音楽" to TopicHours.ALL, "月の丘" to TopicHours.ALL)
        assertTrue(legacyGreet(main.encode(), main.copy(pool = main.pool.reversed()).encode()))
        assertTrue(legacyGreet(main.encode(), main.copy(custom = main.custom.reversed()).encode()))
        assertTrue(legacyGreet(main.encode(), main.copy(hours = hours).encode()))
        newCalls("").saveTopics("a", main)
        assertEquals(true, values["chat.a.greet"])
        assertFalse(values.containsKey("openingTopics.a.false"))
        assertFalse(values.containsKey("openingTopics.a.true"))
        assertTrue(newCalls("").optionsFor("a").greet)
    }

    @Test fun legacyGreetingAcceptsEquivalentJsonAndRetainsUnimportedNames() {
        val main = OpeningTopics(OpeningMode.RANDOM, pool = listOf("空の旅", "星の旅"),
            hours = mapOf("空の旅" to TopicHours.MORNING))
        val side = """{ "hours": {"空の旅":["05:00:00","11:00"]}, "custom": [],
            "pool": ["空の旅","星の旅"], "mode":"RANDOM" }"""
        assertFalse(legacyGreet(main.encode(), side))
        assertFalse(legacyGreet(main.encode(), main.copy(pool = main.pool.reversed()).encode()))
        assertTrue(newCalls().optionsFor("a").greet)
        assertEquals(true, values["chat.a.greet"])
        assertEquals("星を探そう。", newCalls("").optionsFor("a").topics.messages["星の旅"])
    }

    @Test fun legacyGreetingRejectsDifferentSettingsEvenForUnknownPresets() {
        val main = OpeningTopics(OpeningMode.RANDOM, pool = listOf("空の旅", "映画や音楽"), fixed = "星の旅",
            custom = listOf("月の丘"), messages = mapOf("月の丘" to "丘まで歩こう。"))
        for (other in listOf(
            main.copy(mode = OpeningMode.FIXED),
            main.copy(pool = listOf("雲の旅", "映画や音楽")),
            main.copy(fixed = "雲の旅"),
            main.copy(custom = main.custom + "空の森"),
            main.copy(messages = mapOf("月の丘" to "空を見よう。")),
            main.copy(hours = mapOf("空の旅" to TopicHours.MORNING)),
            main.copy(hours = mapOf("空の旅" to TopicHours.ALL)),
        )) assertFalse(legacyGreet(main.encode(), other.encode()))
    }

    @Test fun importedNightPresetUsesItsOriginalDefaultWhenComparingHours() {
        val main = OpeningTopics(OpeningMode.RANDOM, pool = listOf("星の旅", "空の旅"))
        for ((owner, hours) in listOf("a" to TopicHours.ALL, "b" to TopicHours.NIGHT)) {
            values["greet.$owner.false"] = true
            values["greet.$owner.true"] = true
            values["openingTopics.$owner.false"] = main.encode()
            values["openingTopics.$owner.true"] = main.copy(hours = mapOf(
                "星の旅" to hours, "空の旅" to TopicHours.ALL,
            )).encode()
            assertEquals(hours == TopicHours.NIGHT, newCalls().optionsFor(owner).greet)
            assertEquals(hours == TopicHours.NIGHT, newCalls("").optionsFor(owner).greet)
        }
    }

    @Test fun identicalInvalidSettingsDoNotAuthorizeTheFallback() {
        val defaults = OpeningTopics().encode()
        assertTrue(legacyGreet(null, null))
        assertFalse(legacyGreet(null, defaults))
        assertFalse(legacyGreet(defaults, null))
        assertFalse(legacyGreet("bad", "bad"))
        assertFalse(legacyGreet("bad", "broken"))
        assertFalse(legacyGreet(defaults, "{}"))
        assertFalse(legacyGreet(defaults, OpeningTopics(OpeningMode.FIXED).encode()))
        assertFalse(legacyGreet(defaults, org.json.JSONObject(defaults).put("messages", 1).toString()))
    }

    @Test fun missingNightPresetCannotSendAtNoonAndCanStillBeImported() {
        val night = OpeningTopics().toggle("星の旅").encode()
        assertFalse(legacyGreet(night, night))
        val blocked = newCalls("").optionsFor("a").topics
        assertTrue(blocked.requiresReview)
        assertNull(blocked.messageAt(java.time.LocalTime.NOON))
        assertEquals(night, values["openingTopics.a.false"])
        val restored = newCalls().optionsFor("a")
        assertTrue(restored.greet)
        assertNull(restored.topics.messageAt(java.time.LocalTime.NOON))
        assertEquals("星を探そう。", restored.topics.messageAt(java.time.LocalTime.MIDNIGHT))
        assertFalse(values.containsKey("greet.a.false"))
        assertFalse(values.containsKey("greet.a.true"))
        assertTrue(newCalls("").optionsFor("a").greet)
    }

    @Test fun acceptingReplacementDoesNotEnableItOrLeaveRollbackConsent() {
        val mixed = OpeningTopics().toggle("星の旅").toggle("映画や音楽").encode()
        assertFalse(legacyGreet(mixed, mixed))
        val calls = newCalls("")
        calls.saveTopics("a", calls.optionsFor("a").topics)
        assertFalse(calls.optionsFor("a").topics.requiresReview)
        assertFalse(calls.optionsFor("a").greet)
        assertFalse(values.containsKey("greet.a.false"))
        assertFalse(values.containsKey("greet.a.true"))
        // An earlier shared-settings release would have left these behind.
        values["greet.a.false"] = true
        values["greet.a.true"] = true
        values["chat.a.greet"] = true
        assertTrue(newCalls("").optionsFor("a").greet)
        assertFalse(values.containsKey("greet.a.false"))
        assertFalse(values.containsKey("greet.a.true"))
    }

    @Test fun savedTopicsMigrateOnlyUnambiguousConsentAndOnlyOnce() {
        val free = OpeningTopics().encode()
        val fixed = OpeningTopics(OpeningMode.FIXED, fixed = "映画や音楽").encode()
        val random = OpeningTopics().toggle("映画や音楽").encode()
        val partial = OpeningTopics().toggle("映画や音楽").toggle("星の旅").encode()
        val switches = listOf(true to true, true to false, false to true, true to null, null to true,
            false to false, null to null)
        val legacy = listOf(null to null, fixed to null, null to fixed, fixed to random, fixed to fixed)
        for ((main, side) in switches) for (common in listOf(null, false, true)) {
            for ((oldMain, oldSide) in legacy) for (raw in listOf(free, fixed, random, previous, partial, "bad")) {
                values.clear()
                values["chat.a.topics"] = raw
                main?.let { values["greet.a.false"] = it }
                side?.let { values["greet.a.true"] = it }
                common?.let { values["chat.a.greet"] = it }
                oldMain?.let { values["openingTopics.a.false"] = it }
                oldSide?.let { values["openingTopics.a.true"] = it }
                val both = main == true && side == true
                val retire = oldMain == null && oldSide == null && (main != null || side != null)
                val inherit = both && oldMain == oldSide && (raw == fixed || raw == random)
                val expected = when (raw) {
                    fixed, random -> common ?: inherit
                    free -> common == true && !(retire && both)
                    else -> false
                }
                val case = "main=$main side=$side common=$common old=($oldMain,$oldSide) saved=$raw"
                val options = newCalls("").optionsFor("a")
                assertEquals(case, expected, options.greet)
                assertEquals(case, expected, WebChatSession("a", options = options).canGreet)
                assertEquals(case, common ?: inherit.takeIf { retire }, values["chat.a.greet"])
                assertEquals(case, main.takeUnless { retire }, values["greet.a.false"])
                assertEquals(case, side.takeUnless { retire }, values["greet.a.true"])
                assertEquals(case, oldMain, values["openingTopics.a.false"])
                assertEquals(case, oldSide, values["openingTopics.a.true"])
                assertEquals(case, raw, values["chat.a.topics"])
                val migrated = values.toMap()
                assertEquals(case, options, newCalls("").optionsFor("a"))
                assertEquals(case, migrated, values)
            }
        }
    }

    @Test fun unreadableOtherThreadWarnsBeforeSaveWithoutBlockingTheChosenTopic() {
        for (side in listOf(false, true)) {
            values.clear()
            val fixed = OpeningTopics(OpeningMode.FIXED, fixed = "映画や音楽")
            values["openingTopics.a.$side"] = fixed.encode()
            values["openingTopics.a.${!side}"] = previous
            values["useSideChat.a"] = side
            values["chat.a.greet"] = true
            val calls = newCalls("")
            val options = calls.optionsFor("a")
            assertTrue(options.topics.hasUnreadableLegacySelection)
            assertFalse(options.topics.requiresReview)
            assertTrue(options.greet)
            assertEquals(fixed.messageAt(java.time.LocalTime.NOON), WebChatSession("a", options = options).openingMessage)
            assertEquals(options, newCalls("").optionsFor("a"))
            assertEquals(previous, values["openingTopics.a.${!side}"])

            // Cancel leaves the personal preset available to a subsequent import.
            val beforeSave = values.toMap()
            val imported = newCalls().optionsFor("a")
            assertEquals("星を探そう。", imported.topics.messages["星の旅"])
            assertFalse(imported.topics.hasUnreadableLegacySelection)
            assertEquals(imported, newCalls("").optionsFor("a"))

            // Confirming the replacement retires both sources, but keeps the valid selection and switch.
            values.clear()
            values.putAll(beforeSave)
            calls.saveTopics("a", options.topics)
            assertEquals(options.copy(topics = fixed), newCalls().optionsFor("a"))
        }
    }

    @Test fun replacingAnUnreadableSelectionRequiresFreshConsentEvenWithASavedSwitch() {
        values["chat.a.greet"] = true
        val calls = newCalls("")
        val unreadable = calls.optionsFor("a").topics
        assertTrue(unreadable.requiresReview)
        calls.saveTopics("a", unreadable)
        assertEquals(true, values["chat.a.greet"])
        val saved = newCalls("").optionsFor("a")
        assertFalse(saved.topics.requiresReview)
        assertFalse(saved.topics.hasUnreadableLegacySelection)
        assertTrue(saved.greetConfirmationPending)
        assertFalse(saved.greet)
        assertNull(WebChatSession("a", options = saved).openingMessage)
        calls.setGreet("a", true)
        assertTrue(newCalls("").optionsFor("a").greet)
    }

    @Test fun choosingOffWhilePausedClearsSavedConsentBeforeDowngrade() {
        EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState(pairedOwnerKey = "a"))
        try {
            val free = OpeningTopics().encode()
            val fixed = OpeningTopics(OpeningMode.FIXED, fixed = "映画や音楽").encode()
            // The saved switch can also be on before the unreadable topic is replaced.
            for (raw in listOf(free, fixed, previous)) {
                values.clear()
                values["chat.a.topics"] = raw
                values["chat.a.greet"] = true
                if (raw != previous) values["chat.a.confirmGreet"] = true
                val calls = newCalls("")
                val paused = calls.optionsFor("a")
                assertFalse(paused.greet)
                assertEquals(raw != previous, paused.greetConfirmationPending)
                assertEquals(true, values["chat.a.greet"])
                var changes = 0
                val settings = WebChatSettings(Activity(), { error(it) }, calls) { changes++ }
                settings.greet(false)
                assertEquals(1, changes)
                assertEquals(false, values["chat.a.greet"])
                assertFalse(values.containsKey("chat.a.confirmGreet"))
                val saved = newCalls("").optionsFor("a")
                assertEquals(paused.copy(greetConfirmationPending = false), saved)
                assertNull(WebChatSession("a", options = saved).openingMessage)
            }
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    private fun chooseOff() {
        EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState(pairedOwnerKey = "a"))
        try {
            WebChatSettings(Activity(), { error(it) }, newCalls("")) {}.greet(false)
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test fun choosingOffPersistsEvenWithoutPriorSettings() {
        values.clear()
        chooseOff()
        assertEquals(false, values["chat.a.greet"])
    }

    @Test fun choosingOffOverridesBothLegacySwitchesWithoutDiscardingTopics() {
        val fixed = OpeningTopics(OpeningMode.FIXED, fixed = "映画や音楽").encode()
        values["chat.a.topics"] = OpeningTopics().encode()
        values["greet.b.true"] = true
        assertFalse(legacyGreet(fixed, fixed))
        val initial = newCalls("").optionsFor("a")
        assertFalse(initial.greetConfirmationPending)
        assertFalse(initial.topics.requiresReview)
        assertFalse(values.containsKey("chat.a.greet"))

        chooseOff()

        assertEquals(false, values["chat.a.greet"])
        assertFalse(values.containsKey("greet.a.false"))
        assertFalse(values.containsKey("greet.a.true"))
        assertEquals(true, values["greet.b.true"])
        assertEquals(fixed, values["openingTopics.a.false"])
        assertEquals(fixed, values["openingTopics.a.true"])
        val saved = newCalls("").optionsFor("a")
        assertEquals(initial, saved)
        assertNull(WebChatSession("a", options = saved).openingMessage)
    }

    @Test fun choosingOffStillAllowsLaterPresetImport() {
        assertFalse(legacyGreet(previous, previous))
        chooseOff()
        val imported = newCalls().optionsFor("a")
        assertEquals("星を探そう。", imported.topics.messages["星の旅"])
        assertFalse(imported.greet)
        assertEquals(false, values["chat.a.greet"])
    }

    @Test fun ambiguousPreviouslySavedFallbackRequiresFreshConsentOnlyOnce() {
        values.remove("openingTopics.a.false")
        values["chat.a.topics"] = OpeningTopics().encode()
        values["chat.a.greet"] = true
        values["greet.a.false"] = true
        values["greet.a.true"] = true
        assertFalse(newCalls("").optionsFor("a").greet)
        assertEquals(true, values["chat.a.greet"])
        val calls = newCalls("")
        assertTrue(calls.optionsFor("a").greetConfirmationPending)
        assertFalse(calls.optionsFor("a").greet)
        calls.setGreet("a", true)
        assertTrue(newCalls("").optionsFor("a").greet)
    }

    @Test fun upgradeRetiresOnlyOrphanedSwitchesEvenForUnopenedAccounts() {
        values["greet.a.false"] = true
        val saved = OpeningTopics().toggle("映画や音楽").encode()
        values["chat.b.topics"] = saved
        values["chat.b.greet"] = true
        values["greet.b.false"] = true
        values["greet.b.true"] = true
        newCalls("")
        assertFalse(values.containsKey("greet.b.false"))
        assertFalse(values.containsKey("greet.b.true"))
        assertEquals(true, values["chat.b.greet"])
        assertEquals(saved, values["chat.b.topics"])
        assertEquals(previous, values["openingTopics.a.false"])
        assertEquals(true, values["greet.a.false"])
    }

    @Test fun conflictingLegacyConsentNeverExpandsAutomaticPosts() {
        values["greet.a.true"] = true
        values["shortVoiceHint.a.false"] = true
        values["nudge.a.false"] = 10
        values["nudge.a.true"] = 15
        val calls = newCalls("")
        val initial = calls.optionsFor("a")
        assertFalse(initial.greet)
        assertFalse(initial.shortVoiceHint)
        assertEquals(0, initial.nudgeSeconds)
        values["greet.a.false"] = true
        assertFalse(calls.optionsFor("a").greet) // Different opening topics.
        val known = OpeningTopics().toggle("映画や音楽").encode()
        values["openingTopics.a.false"] = known
        values["openingTopics.a.true"] = known
        values["shortVoiceHint.a.true"] = true
        values["nudge.a.true"] = 10
        val options = calls.optionsFor("a")
        assertTrue(options.greet)
        assertTrue(options.shortVoiceHint)
        assertEquals(10, options.nudgeSeconds)
        calls.selectSideChat("a", true)
        assertEquals(options, calls.optionsFor("a"))
        assertEquals(WebChatOptions(), calls.optionsFor("b"))
    }

    @Test fun accountSettingsOverrideLegacyDefaultsOnBothThreads() {
        values["chat.a.greet"] = true
        values["chat.a.nudge"] = 5
        values["chat.a.shortVoiceHint"] = true
        values["sendPauseMs"] = 1600
        val calls = newCalls("")
        calls.setSendPause("a", 2000)
        val topics = OpeningTopics().toggle("映画や音楽")
        calls.saveTopics("a", topics)
        val expected = WebChatOptions(true, 5, topics, shortVoiceHint = true, sendPauseMs = 2000)
        assertEquals(expected, calls.optionsFor("a"))
        calls.selectSideChat("a", true)
        assertEquals(expected, newCalls("").optionsFor("a"))
        assertEquals(WebChatOptions(sendPauseMs = 1600), calls.optionsFor("b"))
        assertEquals(WebChatOptions(), calls.optionsFor(""))
    }
}
