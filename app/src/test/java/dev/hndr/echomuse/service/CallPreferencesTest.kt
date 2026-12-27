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
                "edit" -> proxy
                "putBoolean", "putString" -> { changes[args[0] as String] = args[1]; proxy }
                "apply" -> { values.putAll(changes); changes.clear() }
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
        return CallPreferences(prefs, available = true, topicImport = topicImport)
    }

    @Test fun onlyASuccessfulImportMarksTheDestinationAndItRunsOnce() {
        newCalls("").optionsFor("a")
        newCalls("invalid").optionsFor("a")
        assertEquals(mapOf("openingTopics.a.false" to previous), values)
        val imported = newCalls().optionsFor("a").topics
        assertEquals("星を探そう。", imported.messages["星の旅"])
        assertEquals(true, values["importedTopics.a.false"])
        assertEquals(imported, newCalls("").optionsFor("a").topics)
        // Even if the older selection reappears, a fresh preferences instance must skip import.
        values["openingTopics.a.false"] = previous
        assertEquals(OpeningTopics.decode(previous), newCalls().optionsFor("a").topics)
        assertEquals(previous, values["openingTopics.a.false"])
    }

    @Test fun destinationsAndOwnersImportIndependently() {
        values["openingTopics.a.true"] = previous
        values["openingTopics.b.false"] = previous
        val calls = newCalls()
        val main = calls.optionsFor("a", side = false).topics
        assertEquals(listOf("空の旅", "星の旅"), main.custom)
        assertEquals(previous, values["openingTopics.a.true"])
        assertEquals(previous, values["openingTopics.b.false"])
        assertEquals(main, calls.optionsFor("a", side = true).topics)
        assertEquals(true, values["importedTopics.a.true"])
        assertEquals(main, calls.optionsFor("b", side = false).topics)
        assertEquals(true, values["importedTopics.b.false"])
    }

    @Test fun deletedTopicStaysDeletedAfterReopeningWithImportEnabled() {
        val calls = newCalls()
        val edited = calls.optionsFor("a").topics.remove("空の旅")
        calls.prefs.edit().putString("openingTopics.a.false", edited.encode()).apply()
        assertEquals(listOf("星の旅"), newCalls().optionsFor("a").topics.custom)
        assertEquals(edited, newCalls("").optionsFor("a").topics)
    }

    @Test fun savingInAnOrdinaryBuildRemovesTheSelectionNeededForImport() {
        val ordinary = newCalls("")
        val topics = ordinary.optionsFor("a").topics
        ordinary.prefs.edit().putString("openingTopics.a.false", topics.encode()).apply()
        assertTrue(newCalls().optionsFor("a").topics.custom.isEmpty())
        assertFalse(values.containsKey("importedTopics.a.false"))
    }
}
