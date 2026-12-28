package dev.hndr.echomuse.youtube

import dev.hndr.echomuse.R
import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

internal enum class Kind(val wire: String, val label: Int) {
    VIDEO("video", R.string.youtube_video), PLAYLIST("playlist", R.string.youtube_playlist);

    fun valid(id: String) = when (this) {
        VIDEO -> id.matches(Regex("[a-zA-Z0-9_-]{11}"))
        PLAYLIST -> id.matches(Regex("[a-zA-Z0-9_-]{2,128}"))
    }
}

internal data class Selection(val kind: Kind, val id: String, val title: String, val channel: String = "") {
    init { require(kind.valid(id)) }
}

internal fun aliasKey(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).filterNot { it.isWhitespace() }

// Parse IDs only. Never navigate the player to a user-provided URL.
internal fun youtubeLink(text: String, requested: Kind?): Selection? {
    if (!text.contains("://") && !text.startsWith("www.youtube.com/") &&
        !text.startsWith("youtube.com/") && !text.startsWith("youtu.be/")) return null
    val uri = try {
        URI(if (text.contains("://")) text else "https://$text")
    } catch (_: Exception) { null }
    fun invalid(): Nothing = throw CommandFailure("invalid_params", "YouTube の動画またはプレイリストのリンクを指定してください。")
    if (uri == null || uri.scheme != "https" || uri.userInfo != null || uri.port != -1) invalid()
    val host = uri.host?.lowercase(Locale.ROOT)
    if (host !in setOf("www.youtube.com", "youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")) invalid()
    val args = uri.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
    val path = uri.path.trimEnd('/')
    val video = when {
        host == "youtu.be" -> path.removePrefix("/")
        path == "/watch" -> args["v"]
        path.startsWith("/shorts/") || path.startsWith("/live/") || path.startsWith("/embed/") -> path.substringAfterLast('/')
        path == "/playlist" -> null
        else -> invalid()
    }
    val kind = requested ?: if (video == null) Kind.PLAYLIST else Kind.VIDEO
    val id = (if (kind == Kind.VIDEO) video else args["list"]) ?: invalid()
    if (!kind.valid(id)) invalid()
    return Selection(kind, id, "")
}

internal fun resolveSelection(
    params: JSONObject,
    saved: List<Selection>,
    search: (String, Kind) -> Selection,
): Selection {
    val query = (params.opt("query") as? String)?.trim().orEmpty()
    if (query.length !in 1..2000) throw CommandFailure("invalid_params", "曲名またはプレイリスト名を指定してください。")
    val requested = when (params.opt("type")) {
        null -> null
        "video" -> Kind.VIDEO
        "playlist" -> Kind.PLAYLIST
        else -> throw CommandFailure("invalid_params", "type must be video or playlist")
    }
    val alias = aliasKey(query)
    saved.firstOrNull { (requested == null || requested == it.kind) && alias == aliasKey(it.title) }?.let { return it }
    youtubeLink(query, requested)?.let { return it }
    if (query.length > 200) throw CommandFailure("invalid_params", "検索語は200文字以内で指定してください。")
    return search(query, requested ?: Kind.VIDEO)
}

/** Public search only. The key is sent to the Data API, never to the WebView or Muse. */
internal class YouTubeSearch(
    private val key: String,
    private val packageName: String,
    private val certificate: String,
    private val endpoint: String = "https://www.googleapis.com/youtube/v3/search",
) {
    fun find(query: String, kind: Kind): Selection {
        if (key.isBlank()) throw CommandFailure("setup_required", "設定の YouTube で検索用の API キーを登録するか、保存した名前を指定してください。")
        val filters = if (kind == Kind.VIDEO) "&videoEmbeddable=true&videoSyndicated=true" else ""
        val url = URL("$endpoint?part=snippet&type=" + kind.wire + filters +
            "&maxResults=1&relevanceLanguage=ja&regionCode=JP&q=" + URLEncoder.encode(query, "UTF-8"))
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5000
            connection.readTimeout = 6000
            connection.useCaches = false
            connection.setRequestProperty("X-Goog-Api-Key", key)
            connection.setRequestProperty("X-Android-Package", packageName)
            connection.setRequestProperty("X-Android-Cert", certificate)
            when (connection.responseCode) {
                200 -> Unit
                400, 401, 403, 429 -> throw CommandFailure("search_denied", "YouTube Data API のキー、有効化、利用上限を確認してください。")
                else -> throw IOException()
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val items = JSONObject(body).getJSONArray("items")
            if (items.length() == 0) throw CommandFailure("not_found", "YouTube で見つかりませんでした。別の名前を試してください。")
            val first = items.getJSONObject(0)
            val id = first.getJSONObject("id").getString(kind.wire + "Id")
            if (!kind.valid(id)) throw JSONException("invalid id")
            val info = first.getJSONObject("snippet")
            return Selection(kind, id, info.getString("title"), info.optString("channelTitle"))
        } catch (_: JSONException) {
            throw CommandFailure("search_failed", "YouTube の検索結果を読み取れませんでした。")
        } catch (_: IOException) {
            throw CommandFailure("network_error", "YouTube に接続できません。通信を確認してください。")
        } finally {
            connection.disconnect()
        }
    }
}
