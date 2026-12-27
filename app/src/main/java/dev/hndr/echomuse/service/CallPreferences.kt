package dev.hndr.echomuse.service

import android.content.Context
import android.content.SharedPreferences
import dev.hndr.echomuse.BuildConfig
import dev.hndr.echomuse.audio.WebChatPause
import java.util.UUID

/** Both the foreground button and the resident wake listener read these settings. */
internal class CallPreferences(
    val prefs: SharedPreferences,
    val available: Boolean,
    private val topicImport: String = BuildConfig.TOPIC_IMPORT,
) {
    constructor(context: Context) : this(preferences(context), available(context))

    init {
        // Protect a downgrade even for accounts that are never opened in this
        // version. Never import, combine or change another account's topics.
        synchronized(prefs) {
            val saved = prefs.all
            var editor: SharedPreferences.Editor? = null
            for ((key, raw) in saved) {
                if (raw !is String || !key.startsWith("chat.") || !key.endsWith(".topics")) continue
                val owner = key.removePrefix("chat.").removeSuffix(".topics")
                val main = "greet.$owner.false"
                val side = "greet.$owner.true"
                if (owner.isBlank() || (main !in saved && side !in saved)) continue
                if ("openingTopics.$owner.false" in saved || "openingTopics.$owner.true" in saved) continue

                val edit = editor ?: prefs.edit().also { editor = it }
                edit.remove(main).remove(side)
                // An earlier release could save a lost preset as FREE. Only
                // both old switches together could have opted into this fallback.
                val common = "chat.$owner.greet"
                val both = saved[main] == true && saved[side] == true
                val topics = if (both) OpeningTopics.decode(raw) else null
                if (common !in saved) {
                    edit.putBoolean(common, topics?.canInheritGreet == true)
                } else if (saved[common] == true && topics?.mode == OpeningMode.FREE) {
                    // The earlier release could also have written the common switch automatically.
                    // Keep its value, but require fresh consent before sending.
                    edit.putBoolean("chat.$owner.confirmGreet", true)
                }
            }
            editor?.apply()
        }
    }

    val webSelected get() = available && prefs.getBoolean(ENABLED, false)

    fun usesSideChat(owner: String) = owner.isNotBlank() && prefs.getBoolean("useSideChat.$owner", false)

    fun selectSideChat(owner: String, side: Boolean) {
        if (owner.isBlank()) return
        // Pin the previous topic selection before changing the route, even without a UI render.
        optionsFor(owner)
        prefs.edit().putBoolean("useSideChat.$owner", side).apply()
    }

    private fun enabledOnBoth(owner: String, name: String) =
        prefs.getBoolean("$name.$owner.false", false) && prefs.getBoolean("$name.$owner.true", false)

    private val OpeningTopics.canInheritGreet get() = mode != OpeningMode.FREE && !requiresReview

    // Never expand automatic greetings to a thread that had different prompts or no consent.
    private fun legacyGreet(owner: String): Boolean {
        if (!enabledOnBoth(owner, "greet")) return false
        // Both generations of topics may coexist after a downgrade.
        val saved = prefs.getString("chat.$owner.topics", null)
        if (saved != null && !OpeningTopics.decode(saved).canInheritGreet) return false
        return OpeningTopics.sameLegacySettings(
            prefs.getString("openingTopics.$owner.false", null), prefs.getString("openingTopics.$owner.true", null),
            topicImport,
        )
    }

    fun setGreet(owner: String, enabled: Boolean) = synchronized(prefs) {
        require(owner.isNotBlank())
        val edit = prefs.edit().putBoolean("chat.$owner.greet", enabled).remove("chat.$owner.confirmGreet")
        // Per-thread versions read only these switches. Keep their topics available for import.
        if (!enabled) edit.remove("greet.$owner.false").remove("greet.$owner.true")
        edit.apply()
    }

    fun saveTopics(owner: String, topics: OpeningTopics) = synchronized(prefs) {
        require(owner.isNotBlank() && topics.valid)
        val edit = prefs.edit().putString("chat.$owner.topics", topics.encode())
        val main = "openingTopics.$owner.false"
        val side = "openingTopics.$owner.true"
        // Retire the per-thread consent together with the prompts. Otherwise an older
        // APK can start posting its default invitation after a downgrade.
        val greet = "chat.$owner.greet"
        if (!prefs.contains(greet)) edit.putBoolean(greet, !topics.requiresReview && legacyGreet(owner))
        else if (topics.requiresReview && prefs.getBoolean(greet, false)) edit.putBoolean("chat.$owner.confirmGreet", true)
        edit.remove(main).remove(side).remove("greet.$owner.false").remove("greet.$owner.true").apply()
    }

    // Keep old JSON intact until an explicit save or a successful import. Normal builds
    // filter unknown preset names on decode, but a subsequent import still needs them.
    private fun topics(owner: String): OpeningTopics {
        prefs.getString("chat.$owner.topics", null)?.let { return OpeningTopics.decode(it) }
        val main = prefs.getString("openingTopics.$owner.false", null)
        val side = prefs.getString("openingTopics.$owner.true", null)
        if (main == null && side == null) return OpeningTopics()
        val key = "chat.$owner.legacySide"
        val preferSide = when {
            main == null -> true
            side == null -> false
            prefs.contains(key) -> prefs.getBoolean(key, false)
            else -> usesSideChat(owner).also { prefs.edit().putBoolean(key, it).apply() }
        }
        var imported = false
        fun alreadyImported(side: Boolean) = prefs.getBoolean("importedTopics.$owner.$side", false)
        fun read(raw: String?, wasSide: Boolean): OpeningTopics {
            if (raw != null && topicImport.isNotEmpty() && !alreadyImported(wasSide)) {
                OpeningTopics.importPresets(raw, topicImport)?.let {
                    imported = true
                    return it
                }
            }
            return OpeningTopics.decode(raw)
        }
        val first = read(main, false)
        val second = read(side, true)
        val combined = if (preferSide) second.includeCustomTopics(first) else first.includeCustomTopics(second)
        // A marked thread must not resurrect deleted presets, but the other
        // library still needs to survive the return to an ordinary build.
        if (imported && (!first.requiresReview || alreadyImported(false)) &&
            (!second.requiresReview || alreadyImported(true))) {
            saveTopics(owner, combined)
            return combined.copy(requiresReview = false)
        }
        return combined.copy(hasUnreadableLegacySelection = first.requiresReview || second.requiresReview)
    }

    fun newSideChat(owner: String) = prefs.getBoolean("newSideChat.$owner", true)

    fun sideSessionFor(owner: String): String {
        if (!newSideChat(owner)) prefs.getString("sideSession.$owner", null)?.let { return it }
        return UUID.randomUUID().toString()
    }

    fun rememberSideChat(owner: String, session: String) {
        val key = "sideSession.$owner"
        if (prefs.getString(key, null) != session) prefs.edit().putString(key, session).apply()
    }

    fun setSendPause(owner: String, ms: Int) {
        if (owner.isNotBlank()) prefs.edit().putInt("chat.$owner.sendPauseMs", WebChatPause.validMs(ms)).apply()
    }

    fun optionsFor(owner: String): WebChatOptions = synchronized(prefs) {
        if (owner.isBlank()) return WebChatOptions()
        val nudge = prefs.getInt("nudge.$owner.false", 0).takeIf { it == prefs.getInt("nudge.$owner.true", 0) }
        val pause = prefs.getInt("sendPauseMs", WebChatPause.DEFAULT_MS)
        val selected = topics(owner)
        val confirmGreet = prefs.getBoolean("chat.$owner.confirmGreet", false)
        WebChatOptions(
            greetConfirmationPending = confirmGreet,
            greet = !selected.requiresReview && !confirmGreet &&
                prefs.getBoolean("chat.$owner.greet", legacyGreet(owner)),
            nudgeSeconds = prefs.getInt("chat.$owner.nudge", nudge ?: 0).takeIf { it in NUDGE_SECONDS } ?: 0,
            topics = selected,
            shortVoiceHint = prefs.getBoolean("chat.$owner.shortVoiceHint", enabledOnBoth(owner, "shortVoiceHint")),
            sendPauseMs = WebChatPause.validMs(prefs.getInt("chat.$owner.sendPauseMs", pause)),
        )
    }

    companion object {
        fun preferences(context: Context) = context.getSharedPreferences("webChat", Context.MODE_PRIVATE)
        val NUDGE_SECONDS = listOf(0, 5, 10, 15, 30, 60)
        const val ENABLED = "webChat"
        fun available(context: Context) = context.assets.list("chat")?.contains("device.html") == true
    }
}
