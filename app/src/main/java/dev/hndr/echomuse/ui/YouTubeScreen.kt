package dev.hndr.echomuse.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.text.TextUtils
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import dev.hndr.echomuse.R
import dev.hndr.echomuse.youtube.Kind
import dev.hndr.echomuse.youtube.Playback
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun Context.mediaIcon(icon: Int, description: String, inset: Int, fill: Int = Color.TRANSPARENT,
                               action: () -> Unit) = ImageView(this).apply {
    contentDescription = description
    setImageResource(icon)
    setPadding(inset, inset, inset, inset)
    background = RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), roundedBg(fill, 60f), roundedBg(Color.WHITE, 60f))
    setOnClickListener { action() }
}

/** Coordinates before MainActivity scales the 960-wide canvas to the display. */
internal class YouTubeLayout(canvasHeight: Int) {
    val center = 480
    // Keep the iframe centered and leave room for the avatar on the taller Show 8.
    private val units = 40 + (canvasHeight - 480) / 15
    val videoWidth = units * 16
    val videoHeight = units * 9
    val sideWidth = center - videoWidth / 2
    val avatarSize = sideWidth - 16
    val avatarLeft = sideWidth + videoWidth + 8
    val avatarTop = videoHeight - avatarSize - 8
    val progressY = videoHeight + (canvasHeight - videoHeight - 120) / 4
    val controlsY = (progressY + 40 + canvasHeight) / 2 - 2
}

internal class YouTubeScreen(
    context: Context, private val item: Playback, val avatarVideo: TextureView, canvasHeight: Int, exit: () -> Unit,
) : FrameLayout(context) {
    private val frame = YouTubeFrame(context)
    val avatarImage = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val message = context.label("", 23).apply { visibility = GONE }
    private val clock = context.label("", 21).apply { setTextColor(0xFFCDD2DB.toInt()) }
    private val audio = context.getSystemService(AudioManager::class.java)
    private val volume = slider("音量", Color.WHITE).apply {
        max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        setOnSeekBarChangeListener(object : Changes() {
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (user) audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
            }
        })
    }
    private val title = line(item.title, 23)
    private val detail = line("", 16).apply { setTextColor(0xFFB5C3DA.toInt()) }
    private val elapsed = context.label("", 16)
    private val duration = context.label("", 16)
    private val seek = slider("再生位置", mint).apply {
        setOnSeekBarChangeListener(object : Changes() {
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (user) elapsed.text = format(value)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                item.seconds = bar.progress
                frame.seek(bar.progress)
            }
        })
    }
    private var failed = false
    private val toggle = context.mediaIcon(R.drawable.ic_player_play, "再生", 18, mint) {
        if (failed) {
            item.play = true
            start()
        } else {
            item.play = !item.play
            frame.toggle(item.play)
        }
    }.apply { setColorFilter(ink) }
    private val previous = context.mediaIcon(R.drawable.ic_player_skip, "前の曲", 14) {
        frame.skip(-1)
    }.apply { scaleX = -1f }
    private val next = context.mediaIcon(R.drawable.ic_player_skip, "次の曲", 14) { frame.skip(1) }

    private fun line(value: String, size: Int) = context.label(value, size, size > 20).apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }

    private open class Changes : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) = Unit
        override fun onStartTrackingTouch(bar: SeekBar) = Unit
        override fun onStopTrackingTouch(bar: SeekBar) = Unit
    }

    private fun slider(name: String, color: Int) = SeekBar(context).apply {
        contentDescription = name
        progressBackgroundTintList = ColorStateList.valueOf(0x4DFFFFFF)
        progressTintList = ColorStateList.valueOf(color)
        thumbTintList = ColorStateList.valueOf(color)
    }

    init {
        setBackgroundColor(Color.BLACK)
        val layout = YouTubeLayout(canvasHeight)
        val center = layout.center
        val progressY = layout.progressY
        val controlsY = layout.controlsY
        with(layout) {
            place(frame, sideWidth, 0, videoWidth, videoHeight)
            place(message, sideWidth, 0, videoWidth, videoHeight)
            place(clock, sideWidth / 2 - 32, 12, 64, 52)
            place(context.mediaIcon(R.drawable.ic_close, "YouTube を閉じる", 10, 0x26FFFFFF, exit),
                960 - sideWidth / 2 - 26, 12, 52, 52)
            place(avatarImage, avatarLeft, avatarTop, avatarSize, avatarSize)
            place(avatarVideo, avatarLeft, avatarTop, avatarSize, avatarSize)
            place(View(context).apply { setBackgroundColor(0xFF0D1323.toInt()) }, 0, videoHeight, 960, canvasHeight - videoHeight)
        }
        place(elapsed, 10, progressY, 70, 40)
        place(seek, 68, progressY, 824, 40)
        place(duration, 880, progressY, 70, 40)
        place(title, 28, controlsY - 33, 310, 36)
        place(detail, 28, controlsY + 3, 310, 26)
        place(previous, center - 96 - 31, controlsY - 31, 62, 62)
        place(toggle, center - 36, controlsY - 36, 72, 72)
        place(next, center + 96 - 31, controlsY - 31, 62, 62)
        place(ImageView(context).apply { setImageResource(R.drawable.ic_volume) }, 684, controlsY - 14, 28, 28)
        place(volume, 716, controlsY - 28, 230, 56)
        if (item.selection.kind != Kind.PLAYLIST) {
            previous.visibility = GONE
            next.visibility = GONE
        }
        tick(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")))
    }

    fun tick(value: String) {
        if (clock.text != value) clock.text = value
        if (!volume.isPressed) volume.progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    }

    private fun format(value: Int) = "%d:%02d".format(Locale.ROOT, value / 60, value % 60)

    fun start() {
        failed = false
        message.visibility = GONE
        detail.text = "YouTube  ·  接続中…"
        toggle.enabled(false)
        previous.enabled(false)
        next.enabled(false)
        seek.isEnabled = false
        frame.post { if (isShown) frame.open(item, ::update) }
    }

    fun control(name: String) {
        when (name) {
            "media.pause" -> frame.toggle(false)
            "media.play" -> if (failed) start() else frame.toggle(true)
            "media.next" -> frame.skip(1)
            "media.previous" -> frame.skip(-1)
        }
    }

    private fun View.enabled(value: Boolean) {
        isEnabled = value
        alpha = if (value) 1f else 0.36f
    }

    private fun update(error: Int) {
        if (error != 0) {
            failed = true
            item.failed()
            previous.enabled(false)
            next.enabled(false)
            seek.isEnabled = false
            toggle.enabled(true)
            toggle.contentDescription = "再試行"
            toggle.setImageResource(R.drawable.ic_player_replay)
            detail.text = "YouTube  ·  再生できません"
            // Only replace the video area after its iframe has been destroyed.
            message.visibility = VISIBLE
            message.text = when (error) {
                -1 -> "接続できません。通信を確認してください"
                -2 -> "Android System WebView を更新してください"
                100 -> "動画が非公開、または削除されています"
                101, 150 -> "この動画は埋め込み再生できません"
                153 -> "YouTube がアプリを識別できません（153）"
                else -> "再生できませんでした（$error）"
            }
            return
        }
        title.text = item.title
        val list = item.selection.kind == Kind.PLAYLIST && item.count > 0
        val source = if (list) (item.index + 1).toString() + " / " + item.count + "  ·  " + item.selection.title
            else item.selection.channel
        detail.text = when (item.state) {
            "blocked" -> "再生を押してください"
            "paused" -> "一時停止中  ·  YouTube"
            "ended" -> "再生終了  ·  YouTube"
            "buffering" -> "YouTube  ·  読み込み中…"
            else -> if (source.isBlank()) "YouTube" else "YouTube  ·  $source"
        }
        toggle.enabled(true)
        toggle.contentDescription = if (item.play) "一時停止" else "再生"
        toggle.setImageResource(if (item.play) R.drawable.ic_player_pause else R.drawable.ic_player_play)
        previous.enabled(list && item.index > 0)
        next.enabled(list && item.index + 1 < item.count)
        if (!seek.isPressed) {
            seek.isEnabled = item.duration > 0
            seek.max = item.duration
            seek.progress = item.seconds
            elapsed.text = format(item.seconds)
            duration.text = format(item.duration)
        }
    }

    fun release() = frame.close()
}
