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
    fun destination(owner: String) = "$owner.${usesSideChat(owner)}"

    fun topics(key: String): OpeningTopics {
        val storage = "openingTopics.$key"
        val raw = prefs.getString(storage, null)
        // Only an explicitly built migration APK contains data for this one-time import.
        if (topicImport.isNotEmpty() && raw != null && !prefs.getBoolean("importedTopics.$key", false)) {
            val migrated = OpeningTopics.importPresets(raw, topicImport)
            if (migrated != null) {
                prefs.edit().putString(storage, migrated.encode()).putBoolean("importedTopics.$key", true).apply()
                return migrated
            }
        }
        return OpeningTopics.decode(raw)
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

    // The speaker's pace is shared across destinations and the offline recording test.
    var sendPauseMs: Int
        get() = WebChatPause.validMs(prefs.getInt(SEND_PAUSE, WebChatPause.DEFAULT_MS))
        set(value) { prefs.edit().putInt(SEND_PAUSE, WebChatPause.validMs(value)).apply() }

    fun optionsFor(owner: String, side: Boolean = usesSideChat(owner)): WebChatOptions {
        val key = "$owner.$side"
        return WebChatOptions(
            greet = owner.isNotBlank() && prefs.getBoolean("greet.$key", false),
            nudgeSeconds = prefs.getInt("nudge.$key", 0).takeIf { it in NUDGE_SECONDS } ?: 0,
            topics = topics(key),
            shortVoiceHint = owner.isNotBlank() && prefs.getBoolean("shortVoiceHint.$key", false),
            sendPauseMs = sendPauseMs,
        )
    }

    companion object {
        fun preferences(context: Context) = context.getSharedPreferences("webChat", Context.MODE_PRIVATE)
        val NUDGE_SECONDS = listOf(0, 5, 10, 15, 30, 60)
        const val ENABLED = "webChat"
        private const val SEND_PAUSE = "sendPauseMs"
        fun available(context: Context) = context.assets.list("chat")?.contains("device.html") == true
    }
}
