package dev.hndr.echomuse.service

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class CallPreferencesTest {
    private val source = """{"extra":"空の旅","night":"星の旅","nightMessage":"星を探そう。"}"""
    private val previous = OpeningTopics(OpeningMode.FIXED, pool = listOf("空の旅"), fixed = "星の旅").encode()
    private val values = mutableMapOf<String, Any>("openingTopics.a.false" to previous)

    private fun newCalls(topicImport: String = source): CallPreferences {
        val type = SharedPreferences::class.java
        val changes = mutableMapOf<String, Any>()
        val prefs = Proxy.newProxyInstance(type.classLoader, arrayOf(type, SharedPreferences.Editor::class.java)) {
                proxy, method, args ->
            when (method.name) {
                "getBoolean", "getString", "getInt" -> values[args[0] as String] ?: args[1]
                "contains" -> values.containsKey(args[0] as String)
                "edit" -> proxy
                "putBoolean", "putString", "putInt" -> { changes[args[0] as String] = args[1]; proxy }
                "apply" -> { values.putAll(changes); changes.clear() }
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
        return CallPreferences(prefs, available = true, topicImport = topicImport)
    }

    @Test fun onlySuccessfulImportOrSaveReplacesLegacySources() {
        newCalls("").optionsFor("a")
        newCalls("invalid").optionsFor("a")
        assertEquals(mapOf("openingTopics.a.false" to previous), values)
        val imported = newCalls().optionsFor("a").topics
        assertEquals("星を探そう。", imported.messages["星の旅"])
        assertEquals(imported, newCalls("").optionsFor("a").topics)
        val edited = imported.remove("空の旅")
        newCalls().saveTopics("a", edited)
        assertEquals(edited, newCalls().optionsFor("a").topics)
        assertEquals(edited, newCalls("").optionsFor("a").topics)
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
        values["openingTopics.a.true"] = previous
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
