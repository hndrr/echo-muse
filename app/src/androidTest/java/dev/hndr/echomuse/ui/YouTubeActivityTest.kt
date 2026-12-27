package dev.hndr.echomuse.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hndr.echomuse.R
import dev.hndr.echomuse.alarm.Alarm
import dev.hndr.echomuse.alarm.DeviceAlarms
import dev.hndr.echomuse.service.CallInput
import dev.hndr.echomuse.service.EchoMuseRuntime
import dev.hndr.echomuse.youtube.Kind
import dev.hndr.echomuse.youtube.Playback
import dev.hndr.echomuse.youtube.Selection
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/** Run on an isolated emulator with the demo pairing, an idle clip and only public embeds allowed. */
class YouTubeActivityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val runtime = EchoMuseRuntime
    private val reservation = "a".repeat(32)
    private lateinit var activity: MainActivity
    private val root get() = activity.window.decorView

    private fun intent() = Intent(context, MainActivity::class.java).addFlags(
        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)

    @Before fun start() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val pairing = File(context.filesDir, "musegadget/pairing.json")
        assumeTrue(pairing.exists() && JSONObject(pairing.readText()).optString("pairing_id") == "demo")
        activity = instrumentation.startActivitySync(intent()) as MainActivity
        instrumentation.runOnMainSync { check(runtime.applyUiPreview("standby")) }
    }

    @After fun stop() {
        if (::activity.isInitialized) instrumentation.runOnMainSync {
            runtime.audioMaintenance("release", reservation)
            activity.finish()
        }
        instrumentation.waitForIdleSync()
    }

    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(25_000L) {
        while (!condition()) delay(100)
    }

    private suspend fun send(name: String): JSONObject? {
        val params = JSONObject()
        if (name == "youtube.play") params.put("query", "https://youtu.be/J7DzL2_Na80")
        return requireNotNull(runtime.foregroundMedia)(name, params, "demo") { true }
    }

    private suspend fun play() {
        assertEquals("queued", send("youtube.play")?.getString("result"))
        waitFor { root.tree().any { it is WebView && it.isShown } }
    }

    private fun onMain(test: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main) { test() } }

    @Test fun voiceDetectionObservesTheSamePcmFramesAsTheCall() = runBlocking {
        val buffer = PreRollFrameBuffer()
        buffer.startCapture(includePreRoll = false)
        var detected = false
        val input = CallInput(buffer, detectSpeech = { true }, onSpeech = { detected = true }) { true }
        input.use {
            // A short burst exercises the native VAD and resampling without opening a microphone.
            val quiet = ByteArray(1920)
            buffer.pushFrame(quiet, 0)
            assertArrayEquals(quiet, input.nextFrame())
            assertFalse(detected)
            val burst = kotlin.random.Random(42).nextBytes(1920)
            buffer.pushFrame(burst, 40)
            assertArrayEquals(burst, input.nextFrame())
            assertTrue(detected)
        }
    }

    @Test fun singleTaskWakeRecreatesTheFrameAndKeepsCommandsInTheSamePlayer() = onMain {
        play()
        val frame = root.tree().filterIsInstance<WebView>().first()
        val stages = mutableListOf<Stage>()
        val callback = ActivityLifecycleCallback { host, stage -> if (host === activity) stages.add(stage) }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        monitor.addLifecycleCallback(callback)
        try {
            // Deliver a real onNewIntent with the same flags as wakeDisplayAndBringToFront.
            activity.startActivity(intent())
            waitFor { Stage.RESUMED in stages }
            assertEquals(listOf(Stage.PAUSED, Stage.RESUMED), stages)
            assertFalse(frame.isAttachedToWindow)
            assertNotNull(send("media.now_playing"))
            waitFor { root.tree().any { it is WebView && it !== frame && it.isShown } }
            runtime.applyUiPreview("listening")
            waitFor { root.tree().none { it is WebView } }
            assertEquals("queued", send("media.pause")?.getString("result"))
            assertEquals("paused", send("media.now_playing")?.getString("state"))
            runtime.applyUiPreview("standby")
            waitFor { root.tree().any { it is WebView && it.isShown } }
            assertEquals("paused", send("media.now_playing")?.getString("state"))
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun alarmReturnsTheMovingClipToStandby() = onMain {
        check(runtime.state.value.avatarAssets.idleClip != null)
        play()
        waitFor { root.tree().any { it is TextureView && it.alpha == 1f && it.isShown && it.width < 300 } }
        runtime.applyUiPreview("alarm")
        waitFor { root.tree().any { it is TextView && it.text == "一時停止" && it.isShown } }
        root.tree().first { it is TextView && it.text == "一時停止" && it.isShown }.performClick()
        assertMovingStandby()
    }

    @Test fun ringingAlarmAlsoReleasesThePlayerAndRestartsTheClip() = onMain {
        val alarms = DeviceAlarms.get(context)
        assumeTrue(alarms.canSchedule() && alarms.alarms.value.isEmpty())
        play()
        val alarm = Alarm("test", LocalTime.NOON, emptySet(), LocalDate.now(), null,
            ringingSince = System.currentTimeMillis())
        try {
            alarms.save(alarm, null)
            waitFor { root.tree().any { it is AlarmPanel && it.isShown } }
            assertTrue(alarms.dismiss(requireNotNull(alarms.currentRingId()), snooze = false))
            waitFor { runtime.foregroundMedia != null && root.tree().none { it is AlarmPanel && it.isShown } }
            assertMovingStandby()
        } finally {
            alarms.delete(alarm)
        }
    }

    private suspend fun assertMovingStandby() {
        assertNull(send("media.now_playing"))
        var before: Bitmap? = null
        waitFor {
            val now = root.tree().filterIsInstance<TextureView>().firstOrNull { it.isShown && it.alpha == 1f }?.bitmap
            if (before == null) before = now
            now != null && !now.sameAs(before)
        }
    }

    @Test fun maintenanceAndPlaybackExcludeEachOther() = onMain {
        waitFor { runtime.state.value.deployStatus() in listOf("muted", "listening", "disabled") }
        play()
        assertFalse(runtime.audioMaintenance("acquire", reservation))
        send("youtube.close")
        assertTrue(runtime.audioMaintenance("acquire", reservation))
        for (command in listOf("youtube.play", "media.play", "media.next", "media.previous")) {
            try {
                send(command)
                fail("reserved: $command")
            } catch (e: CommandFailure) {
                assertEquals("busy", e.code)
            }
        }
        assertNull(send("media.now_playing"))
        assertTrue(runtime.audioMaintenance("release", reservation))
        play()
    }

    @Test fun accessibilitySeekChangesTheRealPositionAndSurvivesACall() = onMain {
        play()
        fun slider() = root.tree().filterIsInstance<SeekBar>().firstOrNull { it.max > 2000 }
        waitFor { slider() != null }
        val bar = requireNotNull(slider())
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 60f) }
        assertTrue(bar.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
        delay(2000)
        assertTrue(bar.progress in 55..68)
        bar.keyProgressIncrement = 30
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        delay(1500)
        assertTrue(bar.progress in 85..100)
        send("media.pause")
        waitFor { root.tree().any { it.isShown && it.contentDescription == context.getString(R.string.youtube_play) } }
        runtime.applyUiPreview("listening")
        waitFor { !bar.isAttachedToWindow }
        runtime.applyUiPreview("standby")
        waitFor { (slider()?.progress ?: 0) in 85..100 }
        assertEquals("paused", send("media.now_playing")?.getString("state"))
    }

    @Test fun leavingTheActivityClosesThePlayerEvenDuringStartup() = onMain {
        play()
        val frame = root.tree().filterIsInstance<WebView>().first()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        assertTrue(activity.moveTaskToBack(true))
        waitFor { monitor.getLifecycleStageOf(activity) == Stage.STOPPED }
        assertFalse(frame.isAttachedToWindow)
        assertNull(runtime.foregroundMedia)
        assertFalse(root.tree().filterIsInstance<YouTubePanel>().single().hasPlayer)
    }

    @Test fun controlsAndErrorsFollowTheDisplayLanguage() = onMain {
        for ((locale, add, next) in listOf(
            Triple(Locale.ENGLISH, "Add link", "Next track"), Triple(Locale.JAPANESE, "リンクを登録", "次の曲"),
        )) {
            val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
            val local = activity.createConfigurationContext(config)
            val panel = YouTubePanel(local, 480) {}
            panel.showLibrary("demo")
            assertTrue(panel.tree().any { it is TextView && it.text == add })
            panel.close()
            val item = Playback(Selection(Kind.PLAYLIST, "PL123", "Test"))
            item.snapshot(JSONObject("""{"index":0,"count":2,"error":101}"""))
            val screen = YouTubeScreen(local, item, TextureView(local), 480) {}
            screen.start()
            assertTrue(screen.tree().any { it is TextView && it.text == local.getString(R.string.youtube_restricted) })
            val button = screen.tree().first { it.contentDescription == next }
            assertTrue(button.isEnabled)
            button.performClick()
            assertEquals(1, item.index)
            assertTrue(item.play)
            screen.release()
        }
    }

    @Test fun interruptedDragDoesNotFreezeTheSeekBarOnTheNextTrack() = onMain {
        val reasons = listOf("error", "restart", "unknown duration", "track", "recreate", "conversation", "late release")
        for (reason in reasons) for (input in listOf("key", "accessibility", "touch")) {
            val panel = YouTubePanel(activity, 480) {}
            try {
                panel.command("youtube.play", JSONObject().put("query", "https://youtube.com/playlist?list=PL123"), "demo") { true }
                checkInterruptedDrag(panel, reason, input)
            } finally {
                panel.close()
            }
        }
    }

    private fun checkInterruptedDrag(panel: YouTubePanel, reason: String, input: String) {
        val label = "$reason / $input"
        fun bind(mode: String) = panel.bind(requireNotNull(runtime.state.value.preview(mode)), true) { TextureView(activity) }
        var player = requireNotNull(bind("standby"))
        val item = player.item
        fun slider() = player.tree().filterIsInstance<SeekBar>().single {
            it.contentDescription == activity.getString(R.string.youtube_position)
        }.apply { layout(0, 0, 824, 40) }
        fun tick(index: Int, seconds: Int, duration: Int = 120) {
            item.snapshot(JSONObject("""{"state":1,"index":$index,"count":3,"duration":$duration,"seconds":$seconds}"""))
            player.update(0)
        }
        fun touch(action: Int, x: Float = 412f) {
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, action, x, 20f, 0)
            try { slider().dispatchTouchEvent(event) } finally { event.recycle() }
        }
        tick(0, 10)
        touch(MotionEvent.ACTION_DOWN, 220f)
        touch(MotionEvent.ACTION_MOVE)
        tick(0, 11)
        assertEquals(label, 60, slider().progress)
        when (reason) {
            "error", "restart", "unknown duration", "late release" -> {
                when (reason) {
                    "error", "late release" -> player.update(101)
                    "restart" -> player.start()
                    else -> tick(0, 0, 0)
                }
                assertFalse(label, slider().isEnabled)
                if (reason != "late release") touch(MotionEvent.ACTION_UP)
                if (reason == "error" || reason == "late release") player.control(requireNotNull(item.control("media.next", attached = true)))
            }
            "track" -> {
                tick(1, 1)
                touch(MotionEvent.ACTION_UP)
                assertEquals(label, 1, item.seconds)
            }
            "recreate", "conversation" -> {
                if (reason == "conversation") assertNull(bind("listening")) else panel.detachPlayer()
                assertEquals(label, 11, item.seconds)
                player = requireNotNull(bind("standby"))
            }
        }
        val bar = slider()
        tick(item.index, 2)
        assertTrue(label, bar.isEnabled)
        assertEquals(label, 2, bar.progress)
        if (reason == "late release") {
            touch(MotionEvent.ACTION_UP)
            assertEquals(label, 2, item.seconds)
        }
        tick(item.index, 3)
        assertEquals(label, 3, bar.progress)
        assertFalse(label, bar.isPressed)
        val expected = when (input) {
            "key" -> {
                bar.keyProgressIncrement = 30
                val right = KeyEvent.KEYCODE_DPAD_RIGHT
                assertTrue(label, bar.onKeyDown(right, KeyEvent(KeyEvent.ACTION_DOWN, right)))
                33
            }
            "accessibility" -> {
                val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 45f) }
                assertTrue(label, bar.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
                45
            }
            else -> {
                touch(MotionEvent.ACTION_DOWN, 220f)
                touch(MotionEvent.ACTION_MOVE)
                touch(MotionEvent.ACTION_UP)
                60
            }
        }
        assertEquals("$label pressed=${bar.isPressed}", expected, item.seconds)
        assertEquals(label, expected, bar.progress)
        tick(item.index, expected + 1)
        assertEquals(label, expected + 1, bar.progress)
    }

    // Keep the view tree detached here so no network request or real iframe poll can race
    // the input snapshots. The Activity tests above exercise actual WebView destruction.
    @Test fun interruptionMatrix() = onMain {
        val standby = runtime.state.value
        val panel = YouTubePanel(activity, 480) {}
        val operations = listOf("", "media.pause", "media.play", "media.next", "media.previous", "youtube.play", "youtube.close")
        val states = listOf("playing", "paused", "buffering", "ended", "error", "playlist")
        suspend fun command(name: String, link: String = "https://youtu.be/J7DzL2_Na80") =
            panel.command(name, JSONObject().put("query", link), "demo") { true }
        fun bind(mode: String, resumed: Boolean = true) =
            panel.bind(requireNotNull(standby.preview(mode)), resumed) { TextureView(activity) }
        try {
            for (state in states) for (mode in listOf("waking", "listening", "webchat")) for (op in operations) {
                val label = "$state / $mode / $op"
                val list = state == "playlist" || state == "error"
                if (!list && (op == "media.next" || op == "media.previous")) continue // See PlaybackTest for unsupported.
                command("youtube.play", if (list) "https://youtube.com/playlist?list=PL123" else "https://youtu.be/jNQXAC9IVRw")
                val old = requireNotNull(bind("standby")).item
                old.snapshot(JSONObject("""{"state":1,"count":3,"index":1,"seconds":42,"duration":120}"""))
                when (state) {
                    "ended" -> old.snapshot(JSONObject("""{"state":0,"seconds":120,"duration":120}"""))
                    "error" -> old.failed(100)
                    "paused" -> old.snapshot(JSONObject("""{"state":2,"seconds":42,"duration":120}"""))
                    "buffering" -> old.snapshot(JSONObject("""{"state":3}"""))
                }
                assertFalse(label, runtime.audioMaintenance("acquire", reservation))
                assertNull(label, bind("standby", resumed = false))
                assertNull(label, bind(mode))
                if (op.isNotEmpty()) command(op)
                val response = command("media.now_playing")
                val restored = bind("standby")?.item
                if (op == "youtube.close") {
                    assertNull(label, response)
                    assertNull(label, restored)
                    continue
                }
                val item = requireNotNull(restored)
                val delta = when (op) { "media.next" -> 1; "media.previous" -> -1; else -> 0 }
                val replaced = op == "youtube.play"
                assertEquals(label, if (replaced) "J7DzL2_Na80" else old.selection.id, item.selection.id)
                assertEquals(label, if (list && !replaced) 1 + delta else 0, item.index)
                assertEquals(label, if (replaced || delta != 0 || state == "ended") 0 else 42, item.seconds)
                val expected = when {
                    replaced || delta != 0 -> "buffering"
                    op == "media.pause" -> "paused"
                    state == "playlist" || state == "playing" -> "playing"
                    op == "media.play" -> "buffering"
                    state == "ended" -> "paused"
                    else -> state
                }
                assertEquals(label, expected, response?.getString("state"))
                assertEquals(label, expected == "playing" || expected == "buffering", item.play)
                panel.close()
            }
        } finally {
            panel.close()
        }
    }
}
