package dev.hndr.echomuse.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RectF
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
import dev.hndr.echomuse.service.ConversationFailure
import dev.hndr.echomuse.service.EchoMuseUiState
import dev.hndr.echomuse.service.ErrorSeverity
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
    private val playbackStates = listOf("playing", "paused", "buffering", "error", "ended")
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

    private fun banner(text: String) = root.tree().filterIsInstance<TextView>().singleOrNull {
        it.isShown && it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE && it.text == text
    }

    @Test fun failedCallShowsItsReasonOnceOverTheRestoredPlayer() = onMain {
        play()
        // The isolated demo cannot reach Muse. Exercise a real connection failure, including onNewIntent.
        waitFor { SystemClock.elapsedRealtime() >= runtime.state.value.postHangupGuardUntilElapsedMs }
        assertTrue(runtime.startVoiceCall())
        waitFor { runtime.callGeneration == 0L && runtime.state.value.errorMessage.isNotBlank() &&
            root.tree().any { it is YouTubeScreen && it.isShown } }
        val reason = activity.getString(R.string.youtube_call_failed) + "\n" + runtime.state.value.errorMessage
        delay(200)
        assertEquals(reason, banner(reason)?.createAccessibilityNodeInfo()?.contentDescription?.toString())
        delay(5100)
        assertNull(banner(reason))
        val frame = root.tree().filterIsInstance<YouTubeScreen>().single()
        activity.startActivity(intent())
        waitFor { !frame.isAttachedToWindow && root.tree().any { it is YouTubeScreen && it.isShown } }
        assertNull(banner(reason))
        runtime.applyUiPreview("listening")
        waitFor { root.tree().none { it is YouTubeScreen } }
        runtime.applyUiPreview("standby")
        waitFor { root.tree().any { it is YouTubeScreen && it.isShown } }
        assertNull(banner(reason))
    }

    @Test fun suspensionAndPendingEndKeepTheSamePlayerAndWakeGuard() = onMain {
        play()
        val screen = root.tree().filterIsInstance<YouTubeScreen>().single()
        runtime.applyUiPreview("suspended")
        delay(250)
        assertTrue("suspension closed the player", screen.isShown)
        assertNotNull(banner(activity.getString(R.string.suspended_title)))
        runtime.applyUiPreview("standby")
        delay(250)
        assertTrue(screen.isShown)
        val expire = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            runtime.enqueuePendingEndCall("demo", "vm", "demo-call", byteArrayOf(), autoFlush = false) { expire.await() }
            val id = requireNotNull(runtime.state.value.wakePauseId)
            delay(250)
            assertTrue("pending hangup closed the player", screen.isShown)
            assertNotNull(banner(activity.getString(R.string.error_end_call_pending)))
            assertFalse(runtime.state.value.wakeListeningActive)
            root.tree().first { it.isShown && it.contentDescription == activity.getString(R.string.youtube_close) }.performClick()
            waitFor { root.tree().any { it.isShown && it.contentDescription == activity.getString(R.string.standby_confirm_end) } }
            runtime.confirmCallEnded(id - 1)
            assertEquals(id, runtime.state.value.wakePauseId)
            runtime.confirmCallEnded(id)
            assertNull(runtime.state.value.wakePauseId)
        } finally {
            expire.complete(Unit)
        }
    }

    @Test fun alarmReturnsTheMovingClipToStandby() = onMain {
        check(runtime.state.value.avatarAssets.idleClip != null)
        for (state in playbackStates) {
            play()
            waitFor { root.tree().any { it is TextureView && it.alpha == 1f && it.isShown && it.width < 300 } }
            root.tree().filterIsInstance<YouTubeScreen>().single().item.at(state)
            runtime.applyUiPreview("alarm")
            waitFor { root.tree().any { it is TextView && it.text == "一時停止" && it.isShown } }
            assertFalse(root.tree().filterIsInstance<YouTubePanel>().single().hasPlayer)
            root.tree().first { it is TextView && it.text == "一時停止" && it.isShown }.performClick()
            assertMovingStandby()
        }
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
        // The new iframe can report buffering with the saved position before it confirms the cue.
        waitFor {
            val screen = root.tree().filterIsInstance<YouTubeScreen>().singleOrNull() ?: return@waitFor false
            assertFalse("restoring a paused video must not request playback", screen.item.play)
            screen.item.state == "paused" && (slider()?.progress ?: 0) in 85..100
        }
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

    private fun Playback.at(state: String) {
        snapshot(JSONObject("""{"state":1,"count":3,"index":1,"seconds":42,"duration":120}"""))
        when (state) {
            "ended" -> snapshot(JSONObject("""{"state":0,"seconds":120,"duration":120}"""))
            "error" -> failed(100)
            "paused" -> snapshot(JSONObject("""{"state":2,"seconds":42,"duration":120}"""))
            "buffering" -> snapshot(JSONObject("""{"state":3}"""))
        }
    }

    private fun YouTubeScreen.layoutForTest(height: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        layout(0, 0, 960, height)
    }

    @Test fun noticesDoNotMoveADraggingSlider() = onMain {
        for (kind in listOf(Kind.PLAYLIST, Kind.VIDEO)) for (height in listOf(480, 600)) {
            val item = Playback(Selection(kind, if (kind == Kind.VIDEO) "J7DzL2_Na80" else "PL123", "Title")).apply { at("playing") }
            val screen = YouTubeScreen(activity, item, TextureView(activity), height) {}
            try {
                screen.update(0)
                screen.layoutForTest(height)
                for (bar in screen.tree().filterIsInstance<SeekBar>()) {
                    val volume = bar.contentDescription == activity.getString(R.string.youtube_volume)
                    if (volume) {
                        // Exercise real SeekBar input without changing the emulator's system volume.
                        bar.setOnSeekBarChangeListener(null)
                        bar.max = 15
                    }
                    val x = if (volume) 830f else 480f
                    val y = bar.y + bar.height / 2f
                    val down = SystemClock.uptimeMillis()
                    fun touch(action: Int, at: Float) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at, y, 0)
                        try { assertTrue(screen.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    touch(MotionEvent.ACTION_DOWN, x - 40)
                    touch(MotionEvent.ACTION_MOVE, x)
                    val start = bar.progress
                    assertTrue(bar.isPressed && start in 1 until bar.max)
                    for ((i, count) in listOf(2, 3, 1, 0, 3, 2, 0).withIndex()) {
                        val messages = List(count) { "Notice $it" }
                        screen.showNotice(messages, messages)
                        screen.layoutForTest(height)
                        touch(MotionEvent.ACTION_MOVE, if (i % 2 == 0) x + 1 else x)
                        assertTrue("$kind / $height / ${bar.contentDescription} / $count notices: $start → ${bar.progress}",
                            bar.isPressed && kotlin.math.abs(bar.progress - start) <= 1)
                    }
                    touch(MotionEvent.ACTION_UP, x)
                    assertFalse(bar.isPressed)
                    if (!volume) assertEquals(start, item.seconds)
                }
            } finally { screen.release() }
        }
    }

    @Test fun simultaneousNoticesFitBothDisplaysAndLanguages() = onMain {
        for (language in listOf(Locale.ENGLISH, Locale.JAPANESE)) for (height in listOf(480, 600)) {
            val local = activity.createConfigurationContext(Configuration(context.resources.configuration).apply {
                setLocale(language)
            })
            for (url in listOf("https://youtu.be/J7DzL2_Na80", "https://youtube.com/playlist?list=PL123")) {
                val panel = YouTubePanel(local, height) {}
                try {
                    panel.command("youtube.play", JSONObject().put("query", url), "demo") { true }
                    val home = runtime.state.value
                    fun bind(st: EchoMuseUiState) = requireNotNull(panel.bind(st, true) { TextureView(local) })
                    val player = bind(home)
                    player.item.at("playing")
                    player.update(0)
                    player.layoutForTest(height)
                    fun bounds() = (0 until player.childCount).map { player.getChildAt(it) }.filterNot { it is TextView }.map {
                        RectF(it.x, it.y, it.x + it.width, it.y + it.height)
                    }
                    val original = bounds()
                    val sliders = player.tree().filterIsInstance<SeekBar>().toList()
                    val controls = player.tree().filter {
                        it.contentDescription != null && it.visibility == View.VISIBLE && it.top > sliders.first().top
                    }.sortedBy { it.x }.toList()
                    assertTrue(controls.last().x + controls.last().width <= 960)
                    for ((left, right) in controls.zipWithNext()) assertTrue(left.x + left.width <= right.x)
                    val notice = player.tree().filterIsInstance<TextView>().single {
                        it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE
                    }
                    val pending = local.getString(R.string.error_end_call_pending)
                    val suspended = local.getString(R.string.suspended_title)
                    for (web in listOf(false, true)) {
                        val title = local.getString(if (web) R.string.youtube_chat_failed else R.string.youtube_call_failed)
                        val reason = local.getString(if (web) R.string.web_chat_reply_error else R.string.error_vm_connect_timeout)
                        val failure = ConversationFailure(reason, web)
                        // Visit every subset, adding and removing notices in the same player.
                        for (mask in listOf(1, 3, 7, 6, 4, 5, 2, 0)) {
                            val label = "$language / $height / $url / $title / $mask"
                            val st = home.copy(wakePauseId = 1L.takeIf { mask and 1 != 0 },
                                suspendedVmId = "vm".takeIf { mask and 2 != 0 },
                                conversationFailure = failure.takeIf { mask and 4 != 0 })
                            assertSame(label, player, bind(st))
                            player.layoutForTest(height)
                            assertEquals(label, original, bounds())
                            assertEquals(label, mask != 0, notice.visibility == View.VISIBLE)
                            if (mask == 0) continue
                            fun active(lines: List<String>) = lines.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.joinToString("\n")
                            val full = active(listOf(pending, suspended, "$title\n$reason"))
                            val short = active(listOf(local.getString(R.string.youtube_end_pending), suspended, title))
                            assertEquals(label, full, notice.contentDescription.toString())
                            assertEquals(label, if (mask.countOneBits() > 1) short else full, notice.text.toString())
                            assertEquals(label, 24, notice.left)
                            assertEquals(label, 318, notice.width)
                            assertTrue(label, notice.top >= sliders.first().bottom && notice.bottom <= height)
                            assertTrue(label, notice.right <= controls.first().x)
                            if (mask.countOneBits() > 1) assertEquals(label, mask.countOneBits(), notice.lineCount)
                            val layout = notice.layout
                            assertTrue(label, layout.height <= notice.height)
                            assertEquals(label, notice.text.length, layout.getLineEnd(layout.lineCount - 1))
                            for (line in 0 until layout.lineCount) {
                                assertEquals(label, 0, layout.getEllipsisCount(line))
                                assertTrue(label, layout.getLineWidth(line) <= notice.width)
                            }
                        }
                        val long = reason.repeat(20)
                        bind(home.copy(conversationFailure = ConversationFailure(long, web)))
                        player.layoutForTest(height)
                        assertEquals(original, bounds())
                        assertTrue(notice.text.startsWith("$title\n"))
                        assertEquals("$title\n$long", notice.contentDescription.toString())
                        assertTrue(notice.layout.getEllipsisCount(notice.lineCount - 1) > 0)
                        assertTrue(notice.layout.height <= notice.height)
                    }
                } finally { panel.close() }
            }
        }
    }

    @Test fun noticeMatrix() = onMain {
        val home = runtime.state.value
        var now = 0L
        val panel = YouTubePanel(activity, 480, { now }) {}
        fun messages() = panel.tree().filterIsInstance<TextView>().filter {
            it.visibility == View.VISIBLE && it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.map { it.contentDescription.toString() }.toList()
        val callFailure = activity.getString(R.string.youtube_call_failed) + "\noffline"
        val chatFailure = activity.getString(R.string.youtube_chat_failed) + "\nunavailable"
        fun bind(st: EchoMuseUiState) = panel.bind(st, true) { TextureView(activity) }
        val pending = activity.getString(R.string.error_end_call_pending)
        val suspended = activity.getString(R.string.suspended_title)
        try {
            // Bit 0 = pending end, 1 = suspended, 2 = failure. At each second any subset
            // can appear or clear, including multiple changes in the same render.
            panel.command("youtube.play", JSONObject().put("query", "https://youtu.be/J7DzL2_Na80"), "demo") { true }
            val failure = ConversationFailure("offline")
            val states = (0..7).map { mask -> home.copy(
                wakePauseId = 1L.takeIf { mask and 1 != 0 },
                suspendedVmId = "vm".takeIf { mask and 2 != 0 },
                conversationFailure = failure.takeIf { mask and 4 != 0 },
            ) }
            val texts = (0..7).map { mask -> listOf(pending, suspended, callFailure)
                .filterIndexed { i, _ -> mask and (1 shl i) != 0 }.joinToString("\n") }
            // Interleave the arrival and removal of each kind in all 90 possible orders.
            fun checkOrder(order: List<Int>, remaining: List<Int>) {
                if (remaining.isEmpty()) {
                    var mask = 0
                    for (bit in order) {
                        now += 500
                        mask = mask xor bit
                        bind(states[mask])
                        assertEquals("changes $order", texts[mask], messages().joinToString())
                    }
                } else for (bit in remaining.distinct()) checkOrder(order + bit, remaining - bit)
            }
            checkOrder(emptyList(), listOf(1, 1, 2, 2, 4, 4))
            for (first in 0..7) for (second in 0..7) for (third in 0..7) {
                bind(home)
                val start = now
                fun checkAt(ms: Long, mask: Int, expected: Int = mask) {
                    now = start + ms
                    bind(states[mask])
                    assertEquals("$first → $second → $third at $ms", texts[expected], messages().joinToString())
                }
                checkAt(0, first)
                checkAt(1000, second)
                checkAt(2000, third)
                checkAt(4999, third)
                checkAt(5000, third, third and (first and second).inv())
                checkAt(6000, third, third and second.inv())
                checkAt(7000, third, 0)
            }
            bind(home)
            bind(states[7])
            panel.detachPlayer()
            bind(states[7])
            assertTrue(messages().isEmpty())
            bind(home.callFailed("offline"))
            assertEquals(listOf(callFailure), messages())
            bind(requireNotNull(home.preview("connecting")))
            bind(home)
            assertTrue(messages().isEmpty())
            bind(home.callFailed("offline"))
            now += 1000
            val retry = home.callFailed("offline")
            bind(retry)
            now += 4000
            bind(retry)
            assertEquals(listOf(callFailure), messages())
            panel.close()
            assertTrue(messages().isEmpty())
            for (state in playbackStates) {
                for (event in listOf("normal", "failure", "web failure", "suspension", "pending", "both", "call then pending")) {
                    val label = "$state / $event"
                    panel.command("youtube.play", JSONObject().put("query", "https://youtube.com/playlist?list=PL123"), "demo") { true }
                    val before = requireNotNull(bind(home))
                    val item = before.item
                    item.at(state)
                    assertFalse(label, runtime.audioMaintenance("acquire", reservation))
                    assertTrue(label, messages().isEmpty())
                    val call = event in listOf("normal", "failure", "web failure", "call then pending")
                    if (call) {
                        val modes = if (event == "web failure") listOf("webchat") else listOf("connecting", "waking", "listening")
                        for (mode in modes) {
                            assertNull(label, bind(requireNotNull(home.preview(mode))))
                            assertTrue(label, panel.hasPlayer)
                            assertTrue(label, messages().isEmpty())
                        }
                    }
                    val (after, expected) = when (event) {
                        "failure" -> home.callFailed("offline") to listOf(callFailure)
                        "web failure" -> home.copy(conversationFailure = ConversationFailure("unavailable", webChat = true)) to listOf(chatFailure)
                        "suspension" -> home.copy(suspendedVmId = "vm") to listOf(suspended)
                        "pending", "call then pending" -> home.copy(wakePauseId = 1L) to listOf(pending)
                        "both" -> home.copy(wakePauseId = 1L, suspendedVmId = "vm") to listOf("$pending\n$suspended")
                        else -> home.copy(errorSeverity = ErrorSeverity.NETWORK_WARNING, errorMessage = "old") to emptyList()
                    }
                    val screen = requireNotNull(bind(after))
                    if (!call) assertSame(label, before, screen)
                    assertSame(label, item, screen.item)
                    assertEquals(label, 1, item.index)
                    val ended = state == "ended" && call
                    assertEquals(label, if (ended) "paused" else state, item.state)
                    assertEquals(label, if (ended) 0 else if (state == "ended") 120 else 42, item.seconds)
                    assertEquals(label, state == "playing" || state == "buffering", item.play)
                    assertEquals(label, expected, messages())
                    now += 5000
                    assertSame(label, screen, bind(after))
                    assertTrue(label, messages().isEmpty())
                    panel.detachPlayer()
                    assertSame(label, item, bind(after)?.item)
                    assertTrue(label, messages().isEmpty())
                    if (event == "failure") {
                        bind(requireNotNull(home.preview("connecting")))
                        bind(home.callFailed("offline"))
                        assertEquals(label, listOf(callFailure), messages())
                    }
                    bind(home)
                    panel.close()
                }
            }
        } finally {
            panel.close()
        }
    }

    @Test fun webFailureDoesNotReplayOnNormalExit() = onMain {
        play()
        val reason = activity.getString(R.string.web_chat_reply_error)
        val message = activity.getString(R.string.youtube_chat_failed) + "\n" + reason
        for (failed in listOf(true, false)) {
            runtime.applyUiPreview("webchat")
            waitFor { root.tree().any { it is WebChatPanel && it.isShown } }
            assertNull(banner(message))
            val session = requireNotNull(runtime.state.value.webChat)
            if (failed) session.failure = reason
            runtime.endWebChat(session)
            waitFor { root.tree().any { it is YouTubeScreen && it.isShown } }
            assertEquals(failed, banner(message) != null)
        }
    }

    // Keep the view tree detached here so no network request or real iframe poll can race
    // the input snapshots. The Activity tests above exercise actual WebView destruction.
    @Test fun interruptionMatrix() = onMain {
        val standby = runtime.state.value
        val panel = YouTubePanel(activity, 480) {}
        val operations = listOf("", "media.pause", "media.play", "media.next", "media.previous", "youtube.play", "youtube.close")
        val states = playbackStates + "playlist"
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
                old.at(state)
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
