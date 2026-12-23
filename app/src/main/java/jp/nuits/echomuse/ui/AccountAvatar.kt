package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.media.MediaMetadataRetriever
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import jp.nuits.echomuse.service.PairingAccount
import jp.nuits.muse.protocol.AvatarAssets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

// Uses the same proportions as the 420 px character on the standby screen.
internal class AccountAvatar(context: Context, private val size: Int) : FrameLayout(context) {
    private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val initial = context.label("", size * 2 / 5, true).apply { setTextColor(ink) }
    private var loading: Job? = null

    init {
        setBackgroundColor(Color.WHITE)
        place(image, size * 19 / 420, size * 38 / 420, size * 382 / 420, size * 382 / 420)
        addView(initial, MATCH_PARENT, MATCH_PARENT)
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
        image.setImageBitmap(null)
        initial.text = ""
        loading = scope.launch {
            val bitmap = withContext(Dispatchers.IO) { loadAvatarImage(account.avatar()) }
            image.setImageBitmap(bitmap)
            if (bitmap == null) {
                val name = account.label()
                initial.text = name.substring(0, name.offsetByCodePoints(0, 1))
            }
        }
    }
}

// The round standby character. A tap keeps its click action; a horizontal drag
// slides the neighboring character in and switches to it when released.
internal class CharacterCard(
    context: Context,
    private val scope: CoroutineScope,
    private val neighbor: (next: Boolean) -> PairingAccount?,
    private val onSwipe: (PairingAccount) -> Unit,
) : FrameLayout(context) {
    val content = FrameLayout(context)
    private val preview = AccountAvatar(context, 420).apply { visibility = View.GONE }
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

    private fun drag(dx: Float) {
        val account = neighbor(dx < 0)
        if (account !== target) {
            target = account
            account?.let { preview.show(it, scope) }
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
        val to = if (!switch) 0f else if (from < 0) -width.toFloat() else width.toFloat()
        settling = true
        // Keep the preview on its own side while returning to zero.
        content.animate().translationX(to).setDuration(180).setUpdateListener {
            preview.translationX = content.translationX + if (from < 0) width else -width
        }.withEndAction {
            content.animate().setUpdateListener(null)
            if (switch && account != null) onSwipe(account)
            settling = false
            target = null
            content.translationX = 0f
            preview.visibility = View.GONE
        }.start()
    }
}
