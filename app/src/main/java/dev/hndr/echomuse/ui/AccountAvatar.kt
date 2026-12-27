package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.media.MediaMetadataRetriever
import android.util.LruCache
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import dev.hndr.echomuse.service.AccountReach
import dev.hndr.echomuse.service.PairingAccount
import jp.nuits.muse.protocol.AvatarAssets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.hypot

// Large enough for the swipe preview; smaller avatars share the same bitmap.
private const val IMAGE_SIZE = 382
private val avatarImages = LruCache<String, Bitmap>(6)

private fun loadAvatarImage(assets: AvatarAssets): Bitmap? {
    val still = assets.stillFile
    val source = still ?: assets.idleClip ?: return null
    val key = "${source.absolutePath}|${source.lastModified()}|${source.length()}"
    avatarImages.get(key)?.let { return it }
    val image = still?.let(::decodeStill) ?: assets.idleClip?.let(::firstFrame)
    return image?.also { avatarImages.put(key, it) }
}

private fun decodeStill(file: File): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    val size = minOf(options.outWidth, options.outHeight)
    options.inSampleSize = 1
    while (size / (options.inSampleSize * 2) >= IMAGE_SIZE) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    return BitmapFactory.decodeFile(file.absolutePath, options)
}

private fun firstFrame(clip: File): Bitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(clip.absolutePath)
        retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, IMAGE_SIZE, IMAGE_SIZE)
    } catch (_: RuntimeException) {
        null
    } finally {
        retriever.release()
    }
}

// Uses the same proportions as the 420 px character on the call screen.
internal class AccountAvatar(
    context: Context, private val size: Int, private val animated: Boolean = false,
) : FrameLayout(context) {
    private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val sampler = if (animated) TextureView(context).apply {
        isOpaque = false
        visibility = GONE
    } else null
    private val initial = context.label("", size * 2 / 5, true).apply { setTextColor(ink) }
    private var loading: Job? = null
    private var motion: Job? = null
    var motionPaused = false
        set(value) {
            if (field == value) return
            field = value
            updateMotion()
        }
    private var visible = false
    private var startMotion: (() -> Job)? = null
    private var still: Bitmap? = null

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        visible = false
        updateMotion()
        if (animated) loading?.cancel()
        super.onDetachedFromWindow()
    }

    private fun updateMotion() {
        if (!motionPaused && visible && startMotion != null) {
            if (motion == null) motion = startMotion?.invoke()
        } else if (motion != null) {
            motion?.cancel()
            motion = null
            image.setImageBitmap(still)
        }
    }

    init {
        setBackgroundColor(Color.WHITE)
        place(image, size * 19 / 420, size * 38 / 420, size * 382 / 420, size * 382 / 420)
        sampler?.let { place(it, size * 19 / 420, size * 38 / 420, size * 382 / 420, size * 382 / 420) }
        addView(initial, MATCH_PARENT, MATCH_PARENT)
    }

    /** Dims the character unless the account can be switched to, and removes its color if it cannot. */
    fun showReach(reach: AccountReach) {
        motionPaused = reach != AccountReach.READY
        val gone = reach == AccountReach.SUSPENDED || reach == AccountReach.UNREACHABLE
        image.colorFilter = if (gone) ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) else null
        val strength = if (reach == AccountReach.READY) 1f else 0.45f
        image.alpha = strength
        initial.alpha = strength
        setBackgroundColor(if (gone) 0xFFC3C9D6.toInt() else Color.WHITE)
    }

    fun makeRound(borderColor: Int, borderWidth: Int) {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
        }
        clipToOutline = true
        foreground = roundedBg(Color.TRANSPARENT, size / 2f, borderColor, borderWidth)
    }

    fun show(account: PairingAccount, scope: CoroutineScope) {
        loading?.cancel()
        startMotion = null
        still = null
        updateMotion()
        image.setImageBitmap(null)
        initial.text = ""
        loading = scope.launch {
            val (assets, bitmap) = withContext(Dispatchers.IO) {
                val assets = account.avatar()
                assets to loadAvatarImage(assets)
            }
            image.setImageBitmap(bitmap)
            if (sampler != null && assets.idleClip != null && bitmap != null) {
                still = bitmap
                startMotion = {
                    scope.launch play@{
                        val loop = idleAvatarLoop(assets, sampler) ?: return@play
                        var index = 0
                        while (isActive) {
                            image.setImageBitmap(loop.frames[index])
                            index = (index + 1) % loop.frames.size
                            delay(loop.intervalMs)
                        }
                    }
                }
                updateMotion()
            }
            if (bitmap == null) {
                val name = account.label()
                initial.text = name.substring(0, name.offsetByCodePoints(0, 1))
            }
        }
    }
}

// Holds round views only, and leaves taps beside them to whatever is behind.
internal class RoundButtons(context: Context) : FrameLayout(context) {
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && (0 until childCount).none {
                val child = getChildAt(it)
                val radius = child.width / 2f
                hypot(event.x - child.left - radius, event.y - child.top - radius) <= radius
            }) return false
        return super.dispatchTouchEvent(event)
    }
}

internal fun reachColor(reach: AccountReach) = when (reach) {
    AccountReach.READY -> mint
    AccountReach.UNKNOWN -> 0xFFD5DCEC.toInt()
    AccountReach.SUSPENDED -> 0xFFFFD38A.toInt()
    AccountReach.UNREACHABLE -> 0xFFFF949A.toInt()
}

// The round standby character. A tap keeps its click action; a horizontal drag
// slides the neighboring character in and switches to it when released. The
// neighbor slides back out if onSwipe reports that the switch did not happen.
internal class CharacterCard(
    context: Context,
    private val scope: CoroutineScope,
    private val neighbor: (next: Boolean) -> PairingAccount?,
    private val reach: (PairingAccount) -> AccountReach,
    private val onSwipe: (PairingAccount) -> Boolean,
) : FrameLayout(context) {
    val content = FrameLayout(context)
    private val previewAvatar = AccountAvatar(context, 368)
    private val previewReach = context.label("", 25, true).apply { setTextColor(ink) }
    private val preview = FrameLayout(context).apply {
        visibility = View.GONE
        addView(previewAvatar, MATCH_PARENT, MATCH_PARENT)
        place(previewReach, 84, 272, 200, 50)
    }
    private val gesture = SwipeGesture(ViewConfiguration.get(context).scaledTouchSlop.toFloat())
    private var settling = false
    private var target: PairingAccount? = null

    init {
        addView(content, MATCH_PARENT, MATCH_PARENT)
        addView(preview, MATCH_PARENT, MATCH_PARENT)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val before = gesture.phase
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (settling || hypot(event.x - width / 2f, event.y - height / 2f) > width / 2f) return false
                gesture.down(event.x, event.y)
                // Swiping must work even while tapping the character is turned off.
                return super.dispatchTouchEvent(event) || neighbor(true) != null
            }
            MotionEvent.ACTION_POINTER_DOWN -> gesture.secondFinger()
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP ->
                gesture.move(event.x, event.y) { neighbor(it) != null }
        }
        if (gesture.phase == SwipeGesture.Phase.TAP) return super.dispatchTouchEvent(event)
        if (before == SwipeGesture.Phase.TAP) {
            // Drop the pending click and long press.
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        val swiping = gesture.phase == SwipeGesture.Phase.SWIPE
        if (swiping && event.actionMasked != MotionEvent.ACTION_CANCEL) drag(gesture.dx)
        when (event.actionMasked) {
            MotionEvent.ACTION_UP -> if (swiping) settle(gesture.switches(width))
            MotionEvent.ACTION_CANCEL -> if (swiping) settle(false)
            MotionEvent.ACTION_POINTER_DOWN -> if (before == SwipeGesture.Phase.SWIPE) settle(false)
        }
        return true
    }

    /** Puts the character back without switching, even if the finger has already been lifted. */
    fun cancelSwipe() {
        gesture.secondFinger()
        cancelPendingInputEvents()
        content.animate().setUpdateListener(null).cancel() // Skips the end action.
        rest()
    }

    private fun drag(dx: Float) {
        val account = neighbor(dx < 0)
        if (account !== target) {
            target = account
            account?.let {
                val state = reach(it)
                previewAvatar.show(it, scope)
                previewAvatar.showReach(state)
                previewReach.visibility = if (state == AccountReach.READY) View.GONE else View.VISIBLE
                previewReach.text = state.text
                previewReach.background = roundedBg(reachColor(state), 25f)
            }
        }
        preview.visibility = View.VISIBLE
        slide(dx.coerceIn(-width.toFloat(), width.toFloat()))
    }

    private fun slide(x: Float) {
        content.translationX = x
        preview.translationX = if (x < 0) x + width else x - width
    }

    private fun settle(switch: Boolean) {
        val account = target
        val from = content.translationX
        settling = true
        val side = if (from < 0) width else -width
        if (!switch || account == null) {
            glide(0f, side, ::rest)
            return
        }
        glide(-side.toFloat(), side) {
            if (onSwipe(account)) rest() else glide(0f, side, ::rest)
        }
    }

    // The preview keeps to its own side, even at zero.
    private fun glide(to: Float, side: Int, end: () -> Unit) {
        content.animate().translationX(to).setDuration(180).setUpdateListener {
            preview.translationX = content.translationX + side
        }.withEndAction {
            content.animate().setUpdateListener(null)
            end()
        }.start()
    }

    private fun rest() {
        settling = false
        target = null
        content.translationX = 0f
        preview.visibility = View.GONE
    }
}
