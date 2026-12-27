package dev.hndr.echomuse.youtube

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject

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
    var state = "buffering"
        private set
    var title = selection.title
        private set

    fun config(): JSONObject = JSONObject().put("kind", selection.kind.wire).put("id", selection.id)
        .put("index", index).put("seconds", seconds).put("play", play)

    fun failed() {
        play = false
        state = "error"
    }

    fun snapshot(data: JSONObject) {
        state = when {
            data.optInt("error", 0) != 0 -> "error"
            data.optBoolean("blocked") -> "blocked"
            else -> when (data.optInt("state", -1)) {
                0 -> "ended"
                1 -> "playing"
                2 -> "paused"
                5 -> if (play) "buffering" else "paused"
                else -> "buffering"
            }
        }
        if (state != "buffering") play = state == "playing"
        if (state == "playing" || state == "paused" || state == "ended") {
            duration = data.optInt("duration", 0).coerceAtLeast(0)
            seconds = data.optInt("seconds", 0).coerceAtLeast(0)
            val text = data.optString("title")
            if (text.isNotBlank() && !text.equals("YouTube video player", true)) title = text
        }
        if (data.optInt("count", 0) > 0 && data.optInt("index", -1) >= 0) {
            count = data.getInt("count")
            index = data.getInt("index")
        }
    }

    fun skip(delta: Int) {
        if (selection.kind != Kind.PLAYLIST || count <= 0 || index + delta !in 0 until count) {
            throw CommandFailure("unsupported", "このプレイリストに移動先がありません。")
        }
        index += delta
        title = selection.title
        seconds = 0
        duration = 0
        play = true
        state = "buffering"
    }
}
