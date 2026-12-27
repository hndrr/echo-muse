package dev.hndr.echomuse.youtube

import dev.hndr.echomuse.ui.YouTubeLayout
import jp.nuits.muse.protocol.CommandFailure
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeTest {
    @Test fun avatarStaysOutsideTheCenteredVideoAndAboveControls() {
        for (height in 480..600) with(YouTubeLayout(height)) {
            assertEquals(16 * videoHeight, 9 * videoWidth)
            assertEquals(480, sideWidth + videoWidth / 2)
            assertTrue(avatarSize >= 80)
            assertTrue(avatarLeft > sideWidth + videoWidth)
            assertTrue(avatarLeft + avatarSize < 960)
            assertTrue(avatarTop > 64) // Below close button
            assertTrue(avatarTop + avatarSize < videoHeight)
            assertTrue(progressY >= videoHeight)
            assertTrue(progressY + 40 <= controlsY - 36)
            assertTrue(controlsY + 36 <= height)
        }
    }

    private val video = Selection(Kind.VIDEO, "aBc_1234-56", "夜のJAZZ")
    private val playlist = Selection(Kind.PLAYLIST, "PLxx-123", "お散歩")
    private fun request(query: Any, type: String? = null) = JSONObject().put("query", query).put("type", type)
    private fun fails(code: String, run: () -> Unit) {
        try {
            run()
            throw AssertionError("expected $code")
        } catch (e: CommandFailure) {
            assertEquals(code, e.code)
            assertFalse(e.message.orEmpty().contains("private-key"))
        }
    }

    @Test fun namesResolveBeforeAnyNetworkOrKeyIsRequired() {
        val saved = listOf(video, playlist)
        assertEquals(video, resolveSelection(request(" 夜 の ｊａｚｚ "), saved) { _, _ -> error("network") })
        assertEquals(playlist, resolveSelection(request("お散歩"), saved) { _, _ -> error("network") })
        assertEquals(playlist, resolveSelection(request("夜のJAZZ", "playlist"), saved) { _, kind ->
            assertEquals(Kind.PLAYLIST, kind)
            playlist
        })
        assertEquals(video, resolveSelection(request(" 曲名 "), saved) { query, kind ->
            assertEquals("曲名", query)
            assertEquals(Kind.VIDEO, kind)
            video
        })
    }

    @Test fun savedNamesThatLookLikeLinksStillRespectTheRequestedKind() {
        val name = video.copy(title = "youtube.com/music")
        assertEquals(name, resolveSelection(request(name.title), listOf(name)) { _, _ -> error("network") })
        fails("invalid_params") {
            resolveSelection(request(name.title, "playlist"), listOf(name)) { _, _ -> error("network") }
        }
    }

    @Test fun cueDoesNotReplaceTheSavedPositionWithAnUnloadedZero() {
        val item = Playback(playlist)
        item.snapshot(JSONObject("""{"state":2,"seconds":42,"duration":188,"count":3,"index":1}"""))
        item.snapshot(JSONObject("""{"state":5,"seconds":0,"duration":0,"count":3,"index":1}"""))
        assertEquals(42, item.seconds)
        assertEquals(188, item.duration)
        assertFalse(item.play)
    }

    @Test fun acceptsOnlyYouTubeLinksAndSelectsRequestedKind() {
        val url = "https://www.youtube.com/watch?v=aBc_1234-56&list=PLxx-123"
        assertEquals(video.id, youtubeLink(url, null)?.id)
        assertEquals(playlist.id, youtubeLink(url, Kind.PLAYLIST)?.id)
        assertEquals(playlist.id, youtubeLink("https://music.youtube.com/playlist?list=PLxx-123", null)?.id)
        assertEquals(video.id, youtubeLink("https://youtu.be/aBc_1234-56?si=ignore", null)?.id)
        assertEquals(video.id, youtubeLink("https://m.youtube.com/shorts/aBc_1234-56", null)?.id)
        for (bad in listOf("https://youtube.com.attacker.org/watch?v=aBc_1234-56",
            "https://attacker.org@youtube.com/watch?v=aBc_1234-56", "https://youtube.com/watch?v=wrong",
            "https://youtu.be/</script>", "http://youtu.be/aBc_1234-56", "file:///sdcard/test")) {
            fails("invalid_params") { youtubeLink(bad, null) }
        }
        for (bad in listOf(request(3), request("   "), request("abc", "audio"), request("0".repeat(201)))) {
            fails("invalid_params") { resolveSelection(bad, emptyList()) { _, _ -> error("network") } }
        }
    }

    @Test fun searchesPublicVideoAndPlaylistSeparatelyAndKeepsCredentialsOutOfUrl() {
        MockWebServer().use { server ->
            val api = YouTubeSearch("private-key", "pkg", "ABCD", server.url("/search").toString())
            for (item in listOf(video, playlist)) {
                val id = JSONObject().put(item.kind.wire + "Id", item.id)
                val info = JSONObject().put("title", item.title).put("channelTitle", "Artist")
                server.enqueue(MockResponse().setBody("""{"items":[{"id":$id,"snippet":$info}]}"""))
                assertEquals(item.copy(channel = "Artist"), api.find("夜の JAZZ & 朝", item.kind))
                val sent = server.takeRequest()
                val url = requireNotNull(sent.requestUrl)
                assertEquals("private-key", sent.getHeader("X-Goog-Api-Key"))
                assertEquals("pkg", sent.getHeader("X-Android-Package"))
                assertEquals("ABCD", sent.getHeader("X-Android-Cert"))
                assertFalse(url.toString().contains("private-key"))
                assertEquals("夜の JAZZ & 朝", url.queryParameter("q"))
                assertEquals(item.kind.wire, url.queryParameter("type"))
                val filter = if (item.kind == Kind.VIDEO) "true" else null
                assertEquals(filter, url.queryParameter("videoEmbeddable"))
                assertEquals(filter, url.queryParameter("videoSyndicated"))
            }
        }
    }

    @Test fun handlesMissingKeyEmptyResultsQuotaInvalidDataAndRedirects() {
        fails("setup_required") { YouTubeSearch("", "", "").find("朝", Kind.VIDEO) }
        MockWebServer().use { server ->
            val api = YouTubeSearch("private-key", "pkg", "ABCD", server.url("/search").toString())
            fun expect(code: String, response: MockResponse) {
                server.enqueue(response)
                fails(code) { api.find("朝", Kind.VIDEO) }
            }
            expect("not_found", MockResponse().setBody("""{"items":[]}"""))
            expect("search_denied", MockResponse().setResponseCode(403).setBody("private-key"))
            expect("search_failed", MockResponse().setBody("bad data"))
            expect("network_error", MockResponse().setResponseCode(302).addHeader("Location", server.url("/other")))
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun preservesPauseAndListPositionAcrossVoiceTurns() {
        val item = Playback(playlist)
        item.snapshot(JSONObject("""{"state":1,"index":1,"count":3,"seconds":23.45,"duration":180,"title":"Song"}"""))
        assertEquals("playing", item.state)
        assertEquals(23, item.config().getInt("seconds"))
        assertEquals(1, item.config().getInt("index"))
        assertEquals("Song", item.title)
        item.control("media.pause", attached = false)
        assertFalse(item.config().getBoolean("play"))
        item.control("media.next", attached = false)
        assertEquals(2, item.index)
        assertEquals(0, item.seconds)
        assertTrue(item.play)
        fails("unsupported") { item.control("media.next", attached = false) }
        item.control("media.previous", attached = false)
        assertEquals(1, item.index)
        fails("unsupported") { Playback(video).control("media.previous", attached = false) }
        item.snapshot(JSONObject("""{"state":-1,"blocked":true}"""))
        assertFalse(item.play)
        assertEquals("blocked", item.state)
    }
}
