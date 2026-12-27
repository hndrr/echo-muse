package dev.hndr.echomuse.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import dev.hndr.echomuse.R
import dev.hndr.echomuse.youtube.Kind
import dev.hndr.echomuse.youtube.Playback
import dev.hndr.echomuse.youtube.PlayerAction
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
    context: Context, val item: Playback, val avatarVideo: TextureView, canvasHeight: Int, exit: () -> Unit,
) : FrameLayout(context) {
    private val frame = YouTubeFrame(context)
    val avatarImage = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val message = context.label("", 23).apply { visibility = GONE }
    private val clock = context.label("", 21).apply { setTextColor(0xFFCDD2DB.toInt()) }
    private val audio = context.getSystemService(AudioManager::class.java)
    private val volumeIcon = ImageView(context).apply { setImageResource(R.drawable.ic_volume) }
    private val volume = SeekBar(context).apply {
        styleSlider(context.getString(R.string.youtube_volume), Color.WHITE)
        max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        setOnSeekBarChangeListener(object : Changes() {
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (user) audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
            }
        })
    }
    private val title = line(item.title, 23)
    private val detail = line("", 16).apply { setTextColor(0xFFB5C3DA.toInt()) }
    // Temporarily replace the metadata. Keep the iframe, seek bar and transport controls unobstructed.
    private val notice = context.label("", 21, true).apply {
        visibility = GONE
        setTextColor(mint)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        setAutoSizeTextTypeUniformWithConfiguration(13, 21, 1, TypedValue.COMPLEX_UNIT_PX)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val elapsed = context.label("", 16)
    private val duration = context.label("", 16)
    private var dragIndex: Int? = null
    private val seek = object : SeekBar(context) {
        private var discardGesture = false

        fun cancelDrag() {
            discardGesture = true
            isPressed = false
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // An old finger-up can arrive after the new track has already enabled seeking.
            if (event.actionMasked == MotionEvent.ACTION_DOWN) discardGesture = false
            if (event.actionMasked == MotionEvent.ACTION_CANCEL) dragIndex = null
            return discardGesture || super.dispatchTouchEvent(event)
        }
    }.apply {
        styleSlider(context.getString(R.string.youtube_position), mint)
        setOnSeekBarChangeListener(object : Changes() {
            override fun onStartTrackingTouch(bar: SeekBar) { dragIndex = item.index }
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (!user) return
                elapsed.text = format(value)
                if (dragIndex == null) seekTo(value)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (dragIndex == item.index) seekTo(bar.progress)
                dragIndex = null
            }
        })
    }

    private fun setSeekEnabled(enabled: Boolean) {
        // A disabled SeekBar can miss onStopTrackingTouch.
        if (dragIndex != null && (!enabled || dragIndex != item.index)) {
            dragIndex = null
            seek.cancelDrag()
        }
        seek.isEnabled = enabled
    }

    private fun seekTo(seconds: Int) {
        item.seconds = seconds
        frame.seek(seconds)
    }

    private val toggle = context.mediaIcon(R.drawable.ic_player_play, context.getString(R.string.youtube_play), 18, mint) {
        transport(if (item.play) "media.pause" else "media.play")
    }.apply { setColorFilter(ink) }
    private val previous = context.mediaIcon(R.drawable.ic_player_skip, context.getString(R.string.youtube_previous), 14) {
        transport("media.previous")
    }.apply { scaleX = -1f }
    private val next = context.mediaIcon(R.drawable.ic_player_skip, context.getString(R.string.youtube_next), 14) { transport("media.next") }

    private fun transport(name: String) {
        item.control(name, attached = true)?.let(::control)
    }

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

    private fun SeekBar.styleSlider(name: String, color: Int) {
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
            place(context.mediaIcon(R.drawable.ic_close, context.getString(R.string.youtube_close), 10, 0x26FFFFFF, exit),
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
        place(notice, 24, controlsY - 35, 318, 70)
        place(previous, center - 96 - 31, controlsY - 31, 62, 62)
        place(toggle, center - 36, controlsY - 36, 72, 72)
        place(next, center + 96 - 31, controlsY - 31, 62, 62)
        place(volumeIcon, 684, controlsY - 14, 28, 28)
        place(volume, 716, controlsY - 28, 230, 56)
        if (item.selection.kind != Kind.PLAYLIST) {
            previous.visibility = GONE
            next.visibility = GONE
        }
        tick(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")))
    }

    fun showNotice(messages: List<String>) {
        val showing = messages.isNotEmpty()
        title.visibility = if (showing) INVISIBLE else VISIBLE
        detail.visibility = title.visibility
        notice.visibility = if (showing) VISIBLE else GONE
        notice.text = messages.joinToString("\n")

        // Only playlists need room for skip buttons, so keep the full volume slider for single videos.
        val wide = messages.size > 1
        val playlist = item.selection.kind == Kind.PLAYLIST
        val shift = if (!wide) 0f else if (playlist) 160f else 80f
        previous.translationX = shift
        toggle.translationX = shift
        next.translationX = shift
        val inset = if (wide && playlist) 108 else 0
        volumeIcon.translationX = inset.toFloat()
        volume.translationX = inset.toFloat()
        volume.layoutParams = volume.layoutParams.apply { width = 230 - inset }
        notice.layoutParams = notice.layoutParams.apply { width = if (wide) 478 else 318 }
    }

    fun tick(value: String) {
        if (clock.text != value) clock.text = value
        if (!volume.isPressed) volume.progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    }

    private fun format(value: Int) = "%d:%02d".format(Locale.ROOT, value / 60, value % 60)

    fun start() {
        if (item.error != 0) return update(item.error)
        frame.close()
        message.visibility = GONE
        detail.text = context.getString(R.string.youtube_connecting)
        toggle.enabled(false)
        previous.enabled(false)
        next.enabled(false)
        setSeekEnabled(false)
        frame.post { if (isShown) frame.open(item, ::update) }
    }

    fun control(action: PlayerAction) {
        when (if (frame.ready) action else PlayerAction.OPEN) {
            PlayerAction.PAUSE -> frame.toggle(false)
            PlayerAction.PLAY -> frame.toggle(true)
            PlayerAction.NEXT -> frame.skip(1)
            PlayerAction.PREVIOUS -> frame.skip(-1)
            PlayerAction.OPEN -> return start()
        }
        updateSkipButtons()
    }

    private fun updateSkipButtons() {
        previous.enabled(item.canSkip(-1))
        next.enabled(item.canSkip(1))
    }

    private fun View.enabled(value: Boolean) {
        isEnabled = value
        alpha = if (value) 1f else 0.36f
    }

    fun update(error: Int) {
        title.text = item.title
        updateSkipButtons()
        if (error != 0) {
            item.failed(error)
            setSeekEnabled(false)
            toggle.enabled(true)
            toggle.contentDescription = context.getString(R.string.youtube_retry)
            toggle.setImageResource(R.drawable.ic_player_replay)
            detail.text = context.getString(R.string.youtube_failed)
            // Only replace the video area after its iframe has been destroyed.
            message.visibility = VISIBLE
            message.text = when (error) {
                -1 -> context.getString(R.string.youtube_offline)
                -2 -> context.getString(R.string.youtube_webview)
                100 -> context.getString(R.string.youtube_private)
                101, 150 -> context.getString(R.string.youtube_restricted)
                153 -> context.getString(R.string.youtube_identity)
                else -> context.getString(R.string.youtube_error, error)
            }
            return
        }
        val list = item.selection.kind == Kind.PLAYLIST && item.count > 0
        val source = if (list) (item.index + 1).toString() + " / " + item.count + "  ·  " + item.selection.title
            else item.selection.channel
        detail.text = when (item.state) {
            "blocked" -> context.getString(R.string.youtube_blocked)
            "paused" -> context.getString(R.string.youtube_paused)
            "ended" -> context.getString(R.string.youtube_ended)
            "buffering" -> context.getString(R.string.youtube_buffering)
            else -> if (source.isBlank()) context.getString(R.string.youtube_title) else context.getString(R.string.youtube_source, source)
        }
        toggle.enabled(true)
        toggle.contentDescription = context.getString(if (item.play) R.string.youtube_pause else R.string.youtube_play)
        toggle.setImageResource(if (item.play) R.drawable.ic_player_pause else R.drawable.ic_player_play)
        setSeekEnabled(item.duration > 0)
        if (dragIndex == null) {
            seek.max = item.duration
            seek.progress = item.seconds
            elapsed.text = format(item.seconds)
            duration.text = format(item.duration)
        }
    }

    fun release() = frame.close()
}
