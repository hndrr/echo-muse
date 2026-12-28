package dev.hndr.echomuse.youtube

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private val playlist = Selection(Kind.PLAYLIST, "PL123", "List")
    private val video = Selection(Kind.VIDEO, "J7DzL2_Na80", "Lecture")
    private val states = mapOf(0 to "ended", 1 to "playing", 2 to "paused", 3 to "buffering", -1 to "error")

    private fun playback(selection: Selection, state: Int) = Playback(selection).apply {
        snapshot(JSONObject("""{"index":1,"count":3,"seconds":42,"duration":120,"state":1}"""))
        val seconds = if (state == 0) 120 else 42
        snapshot(JSONObject("""{"index":1,"count":3,"seconds":$seconds,"duration":120,"state":$state,"error":${if (state == -1) 101 else 0}}"""))
    }

    // The conversation rows in docs/youtube-interruptions.md all use the same detached player.
    @Test fun transportWhileDetachedPreservesTheRequestedTrackPositionAndState() {
        for ((code, state) in states) for (selection in listOf(playlist, video)) {
            for (command in listOf(null, "media.pause", "media.play", "media.next", "media.previous")) {
                val item = playback(selection, code)
                item.detached()
                val label = "$selection / $state / $command"
                val delta = when (command) { "media.next" -> 1; "media.previous" -> -1; else -> 0 }
                val skip = delta != 0 && selection == playlist
                if (command != null) try {
                    item.control(command, attached = false)
                    assertTrue(label, delta == 0 || skip)
                } catch (e: CommandFailure) {
                    assertTrue(label, delta != 0 && !skip)
                    assertEquals("unsupported", e.code)
                }
                val expected = when {
                    skip -> "buffering"
                    command == "media.pause" -> "paused"
                    command == "media.play" && state != "playing" -> "buffering"
                    state == "ended" -> "paused"
                    else -> state
                }
                assertEquals(label, expected, item.state)
                assertEquals(label, expected == "playing" || expected == "buffering", item.play)
                assertEquals(label, if (skip || state == "ended") 0 else 42, item.config().getInt("seconds"))
                if (selection == playlist) assertEquals(label, 1 + delta, item.index)
                assertEquals(label, if (expected == "error") 101 else 0, item.error)
            }
        }
    }

    @Test fun replayAfterDetachingAtTheEndKeepsTheFinalTrackAndStartsAtZero() {
        for (selection in listOf(video, playlist)) for (replay in listOf(false, true)) {
            val item = Playback(selection)
            item.snapshot(JSONObject("""{"index":2,"count":3,"seconds":12,"duration":12,"state":0}"""))
            assertEquals("ended", item.state)
            assertEquals(12, item.seconds)
            item.detached()
            if (replay) item.control("media.play", attached = false)
            val config = item.config()
            assertEquals(0, config.getInt("seconds"))
            assertEquals(if (selection == playlist) 2 else 0, config.getInt("index"))
            assertFalse(item.canSkip(1))
            assertEquals(replay, config.getBoolean("play"))
            if (!replay) {
                item.snapshot(JSONObject("""{"state":5,"seconds":0,"duration":0}"""))
                assertEquals("paused", item.state)
                assertEquals(PlayerAction.PLAY, item.control("media.play", attached = true))
                assertEquals(0, item.seconds)
            }
        }
    }

    @Test fun attachedPlayerReportsMeasurementsUntilTheIframeAcknowledgesPause() {
        val item = playback(video, 1)
        assertEquals(PlayerAction.PAUSE, item.control("media.pause", attached = true))
        assertEquals("playing", item.state)
        item.snapshot(JSONObject("""{"state":2,"seconds":43}"""))
        assertEquals("paused", item.state)
    }

    @Test fun failedEntriesRetainBothDirectionsAndRestartAtTheNewIndex() {
        for (error in listOf(100, 101, 150)) for (index in 0..2) for (delta in listOf(-1, 1)) {
            val item = Playback(playlist)
            item.snapshot(JSONObject("""{"error":$error,"count":3,"index":$index}"""))
            assertEquals(index, item.index)
            assertEquals(3, item.count)
            assertEquals(index + delta in 0..2, item.canSkip(delta))
            if (item.canSkip(delta)) {
                val command = if (delta == 1) "media.next" else "media.previous"
                assertEquals(PlayerAction.OPEN, item.control(command, attached = true))
                assertEquals(index + delta, item.config().getInt("index"))
                assertTrue(item.play)
                assertEquals("buffering", item.state)
            }
        }
        val first = Playback(playlist)
        first.snapshot(JSONObject("""{"error":100,"count":3,"index":-1}"""))
        assertTrue(first.canSkip(1))
    }

    @Test fun webChatWaitsForRecordingAndReplyAndStillClosesOnQuietOrError() {
        val timer = PlaybackHandoff()
        assertFalse(timer.webReady(0, "listening", false, 0))
        assertFalse(timer.webReady(1400, "listening", true, 1400))
        assertFalse(timer.webReady(4500, "listening", true, 4300))
        assertFalse(timer.webReady(4600, "thinking", false, 4300))
        assertFalse(timer.webReady(13500, "thinking", false, 4300))
        assertFalse(timer.webReady(15300, "speaking", false, 4300))
        assertFalse(timer.webReady(16000, "listening", false, 4300))
        assertFalse(timer.webReady(17500, "listening", false, 17400))
        assertTrue(timer.webReady(18900, "listening", false, 17400))

        for (phase in listOf("listening", "error")) {
            val noReply = PlaybackHandoff()
            assertFalse(noReply.webReady(0, phase, false, 0))
            assertFalse(noReply.webReady(1499, phase, false, 0))
            assertTrue(noReply.webReady(1500, phase, false, 0))
        }
    }

    @Test fun webChatFinishesOnlyAfterTheLastPlaybackOrTheReceiveError() {
        for (phases in listOf(
            listOf("loading", "listening", "thinking", "speaking", "speaking", "listening"),
            listOf("thinking", "listening"),
            listOf("thinking", "error"),
            listOf("thinking", "speaking", "error"),
        )) {
            val timer = PlaybackHandoff()
            for ((i, phase) in phases.withIndex()) {
                val at = i * 12000L
                assertFalse(timer.webReady(at, phase, false, 0))
                if (phase != "listening" && phase != "error") assertFalse(timer.webReady(at + 10000, phase, false, 0))
            }
            val end = phases.lastIndex * 12000L
            assertFalse(timer.webReady(end + 1499, phases.last(), false, 0))
            assertTrue(timer.webReady(end + 1500, phases.last(), false, 0))
        }
    }

    @Test fun voiceFollowUpBetweenPollsRestartsTheFullQuietPeriod() {
        val timer = PlaybackHandoff()
        assertFalse(timer.ready(4800, listening = true))
        assertFalse(timer.ready(6200, listening = true))
        assertFalse(timer.ready(6300, listening = true, lastSpeech = 6290))
        assertFalse(timer.ready(7789, listening = true, lastSpeech = 6290))
        assertTrue(timer.ready(7790, listening = true, lastSpeech = 6290))
    }
}
