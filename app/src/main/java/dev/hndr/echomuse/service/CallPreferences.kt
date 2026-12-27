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
    val webSelected get() = available && prefs.getBoolean(ENABLED, false)

    fun usesSideChat(owner: String) = owner.isNotBlank() && prefs.getBoolean("useSideChat.$owner", false)

    fun selectSideChat(owner: String, side: Boolean) {
        if (owner.isBlank()) return
        // Pin the previous topic selection before changing the route, even without a UI render.
        optionsFor(owner)
        prefs.edit().putBoolean("useSideChat.$owner", side).apply()
    }

    fun saveTopics(owner: String, topics: OpeningTopics) {
        require(owner.isNotBlank() && topics.valid)
        prefs.edit().putString("chat.$owner.topics", topics.encode()).apply()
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
        fun read(raw: String?, wasSide: Boolean): OpeningTopics {
            if (raw != null && topicImport.isNotEmpty() && !prefs.getBoolean("importedTopics.$owner.$wasSide", false)) {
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
        if (imported) saveTopics(owner, combined)
        return combined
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
        // Do not expand legacy consent to a thread that didn't have it. Start prompts
        // may also differ even when both threads had automatic greetings enabled.
        fun both(name: String) = prefs.getBoolean("$name.$owner.false", false) &&
            prefs.getBoolean("$name.$owner.true", false)
        val greet = both("greet") && prefs.getString("openingTopics.$owner.false", null) ==
            prefs.getString("openingTopics.$owner.true", null)
        val nudge = prefs.getInt("nudge.$owner.false", 0).takeIf { it == prefs.getInt("nudge.$owner.true", 0) }
        val pause = prefs.getInt("sendPauseMs", WebChatPause.DEFAULT_MS)
        WebChatOptions(
            greet = prefs.getBoolean("chat.$owner.greet", greet),
            nudgeSeconds = prefs.getInt("chat.$owner.nudge", nudge ?: 0).takeIf { it in NUDGE_SECONDS } ?: 0,
            topics = topics(owner),
            shortVoiceHint = prefs.getBoolean("chat.$owner.shortVoiceHint", both("shortVoiceHint")),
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
