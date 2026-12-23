package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.ImageView
import jp.nuits.echomuse.R

/** Only a deliberate drag from the handle to the far end stops a ringing alarm. */
internal class SlideToStop(context: Context) : FrameLayout(context) {
    private val caption = context.label("スライドで停止", 25)
    private val handle = ImageView(context).apply {
        background = roundedBg(Color.WHITE, 40f)
        setImageResource(R.drawable.ic_slide_stop)
        scaleType = ImageView.ScaleType.CENTER
    }
    private var offset = 0f
    private var dragging = false
    private val travel get() = (width - handle.width - 16).coerceAtLeast(1).toFloat()

    init {
        background = roundedBg(0xFF303034.toInt(), 48f)
        contentDescription = "アラームを停止"
        isFocusable = true
        addView(caption, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            leftMargin = 54
        })
        addView(handle, LayoutParams(80, 80, Gravity.CENTER_VERTICAL).apply { leftMargin = 8 })
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x > handle.x + handle.width + 12) return false
                handle.animate().cancel()
                caption.animate().cancel()
                offset = event.x - handle.translationX
                dragging = true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                handle.translationX = (event.x - offset).coerceIn(0f, travel)
                caption.alpha = (1f - 2f * handle.translationX / travel).coerceAtLeast(0f)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                if (!dragging) return false
                dragging = false
                if (event.actionMasked == MotionEvent.ACTION_UP && handle.translationX >= travel * 0.85f) {
                    performClick()
                }
                handle.animate().translationX(0f).setDuration(180).start()
                caption.animate().alpha(1f).setDuration(180).start()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
