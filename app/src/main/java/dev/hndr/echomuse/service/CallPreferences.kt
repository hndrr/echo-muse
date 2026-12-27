package dev.hndr.echomuse.service

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/** Both the foreground button and the resident wake listener read these settings. */
internal class CallPreferences(val prefs: SharedPreferences, val available: Boolean) {
    constructor(context: Context) : this(preferences(context), available(context))
    val webSelected get() = available && prefs.getBoolean(ENABLED, false)

    fun usesSideChat(owner: String) = owner.isNotBlank() && prefs.getBoolean("useSideChat.$owner", false)
    fun destination(owner: String) = "$owner.${usesSideChat(owner)}"

    fun topics(key: String) = OpeningTopics.decode(prefs.getString("openingTopics.$key", null))

    fun newSideChat(owner: String) = prefs.getBoolean("newSideChat.$owner", true)

    fun sideSessionFor(owner: String): String {
        if (!newSideChat(owner)) prefs.getString("sideSession.$owner", null)?.let { return it }
        return UUID.randomUUID().toString()
    }

    fun rememberSideChat(owner: String, session: String) {
        val key = "sideSession.$owner"
        if (prefs.getString(key, null) != session) prefs.edit().putString(key, session).apply()
    }

    fun optionsFor(owner: String, side: Boolean = usesSideChat(owner)): WebChatOptions {
        val key = "$owner.$side"
        return WebChatOptions(
            greet = owner.isNotBlank() && prefs.getBoolean("greet.$key", false),
            nudgeSeconds = prefs.getInt("nudge.$key", 0).takeIf { it in NUDGE_SECONDS } ?: 0,
            topics = topics(key),
            shortVoiceHint = owner.isNotBlank() && prefs.getBoolean("shortVoiceHint.$key", false),
        )
    }

    companion object {
        fun preferences(context: Context) = context.getSharedPreferences("webChat", Context.MODE_PRIVATE)
        val NUDGE_SECONDS = listOf(0, 5, 10, 15, 30, 60)
        const val ENABLED = "webChat"
        fun available(context: Context) = context.assets.list("chat")?.contains("device.html") == true
    }
}
