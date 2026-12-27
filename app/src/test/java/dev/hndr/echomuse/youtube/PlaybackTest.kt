package dev.hndr.echomuse.youtube

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private val playlist = Selection(Kind.PLAYLIST, "PL123", "List")
    private val video = Selection(Kind.VIDEO, "J7DzL2_Na80", "Lecture")
    private val states = mapOf(1 to "playing", 2 to "paused", 3 to "buffering", -1 to "error")

    private fun playback(selection: Selection, state: Int) = Playback(selection).apply {
        snapshot(JSONObject("""{"index":1,"count":3,"seconds":42,"duration":120,"state":1}"""))
        snapshot(JSONObject("""{"index":1,"count":3,"seconds":42,"duration":120,"state":$state,"error":${if (state == -1) 101 else 0}}"""))
    }

    // The conversation rows in docs/youtube-interruptions.md all use the same detached player.
    @Test fun transportWhileDetachedPreservesTheRequestedTrackPositionAndState() {
        for ((code, state) in states) for (selection in listOf(playlist, video)) {
            for (command in listOf(null, "media.pause", "media.play", "media.next", "media.previous")) {
                val item = playback(selection, code)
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
                    else -> state
                }
                assertEquals(label, expected, item.state)
                assertEquals(label, expected == "playing" || expected == "buffering", item.play)
                assertEquals(label, if (skip) 0 else 42, item.seconds)
                if (selection == playlist) assertEquals(label, 1 + delta, item.index)
                assertEquals(label, if (expected == "error") 101 else 0, item.error)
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

    @Test fun webChatDoesNotHangUpWhileRecordingOrWaitingForAReply() {
        val timer = PlaybackHandoff()
        assertFalse(timer.ready(0, listening = true))
        assertFalse(timer.ready(1400, listening = true, recording = true))
        assertFalse(timer.ready(4500, listening = true, recording = true))
        assertFalse(timer.ready(4600, listening = false))
        assertFalse(timer.ready(4800, listening = true))
        assertFalse(timer.ready(6299, listening = true))
        assertTrue(timer.ready(6300, listening = true))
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
