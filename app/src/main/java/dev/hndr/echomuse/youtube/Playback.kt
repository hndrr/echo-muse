package dev.hndr.echomuse.youtube

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject

internal enum class PlayerAction { OPEN, PLAY, PAUSE, NEXT, PREVIOUS }

// Keep only enough state to recreate the iframe after a conversation. Never keep a
// hidden WebView playing behind the call screen.
internal class Playback(val selection: Selection) {
    var index = 0
        private set
    var count = 0
        private set
    var seconds = 0
    var duration = 0
        private set
    var play = true
        private set
    var state = "buffering"
        private set
    var error = 0
        private set
    var title = selection.title
        private set

    fun config(): JSONObject = JSONObject().put("kind", selection.kind.wire).put("id", selection.id)
        .put("index", index).put("seconds", seconds).put("play", play)

    fun failed(code: Int) {
        error = code
        play = false
        state = "error"
    }

    private fun moveTo(position: Int) {
        index = position
        title = selection.title
        seconds = 0
        duration = 0
    }

    fun snapshot(data: JSONObject) {
        // Even the first entry can fail. YouTube can know the list before reporting its index.
        if (selection.kind == Kind.PLAYLIST && data.optInt("count", 0) > 0) {
            count = data.getInt("count")
            val position = data.optInt("index", -1)
            if (position in 0 until count && position != index) moveTo(position)
        }
        val code = data.optInt("error", 0)
        if (code != 0) return failed(code)
        val measured = data.optInt("state", -1)
        state = when {
            data.optBoolean("blocked") -> "blocked"
            measured == 0 -> "ended"
            measured == 1 -> "playing"
            measured == 2 || (measured == 5 && !play) -> "paused"
            else -> "buffering"
        }
        if (state != "buffering") play = state == "playing"
        // A cued iframe can still report zero for both fields until playback starts.
        if (measured in 0..2 && state != "blocked") {
            duration = data.optInt("duration", 0).coerceAtLeast(0)
            seconds = data.optInt("seconds", 0).coerceAtLeast(0)
            val text = data.optString("title")
            if (text.isNotBlank() && !text.equals("YouTube video player", true)) title = text
        }
    }

    fun canSkip(delta: Int) = selection.kind == Kind.PLAYLIST && index + delta in 0 until count

    /** While detached there will be no poll to acknowledge a pending play/pause request. */
    fun detached() {
        // A new iframe must cue a finished track at the beginning, even when play comes later.
        if (state == "ended") {
            seconds = 0
            state = "paused"
        }
        if (!play && (state == "playing" || state == "buffering")) state = "paused"
        if (play && state != "playing") state = "buffering"
    }

    fun control(name: String, attached: Boolean): PlayerAction? {
        val restart = error != 0
        val action = when (name) {
            "media.pause" -> {
                play = false
                if (!attached) {
                    error = 0
                    state = "paused"
                }
                PlayerAction.PAUSE
            }
            "media.play" -> {
                play = true
                error = 0
                if (restart) state = "buffering"
                PlayerAction.PLAY
            }
            "media.next", "media.previous" -> {
                val delta = if (name == "media.next") 1 else -1
                if (!canSkip(delta)) throw CommandFailure("unsupported", "このプレイリストに移動先がありません。")
                moveTo(index + delta)
                play = true
                error = 0
                state = "buffering"
                if (delta == 1) PlayerAction.NEXT else PlayerAction.PREVIOUS
            }
            else -> return null
        }
        if (!attached) detached()
        return if (restart && play) PlayerAction.OPEN else action
    }
}

/** Listening is a turn, not a silence signal. A short utterance can fall between two UI polls. */
internal class PlaybackHandoff(private val videoReplyAtRequest: Long? = null) {
    private var quietSince: Long? = null

    fun webReady(now: Long, phase: String?, recording: Boolean, lastSpeech: Long) =
        ready(now, phase == "listening" || phase == "error", recording, lastSpeech)

    fun ready(
        now: Long, listening: Boolean, recording: Boolean = false, lastSpeech: Long = 0L,
        videoReplyEndMs: Long? = null,
    ): Boolean {
        if (!listening || recording) {
            quietSince = null
            return false
        }
        // Video has no THINKING event. A follow-up utterance starts another bounded wait.
        val waiting = videoReplyEndMs != null &&
            (videoReplyEndMs <= (videoReplyAtRequest ?: 0L) || lastSpeech > videoReplyEndMs)
        val start = maxOf(quietSince ?: now, lastSpeech, videoReplyEndMs ?: 0L)
        quietSince = start
        return now - start >= if (waiting) 8_000L else 1_500L
    }
}
