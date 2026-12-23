package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

internal val mint = 0xFF9AF4E3.toInt()
internal val ink = 0xFF072E36.toInt()

internal fun Context.label(value: String, size: Int, bold: Boolean = false) = TextView(this).apply {
    text = value
    setTextSize(TypedValue.COMPLEX_UNIT_PX, size.toFloat())
    setTextColor(Color.WHITE)
    gravity = Gravity.CENTER
    includeFontPadding = false
    if (bold) typeface = Typeface.DEFAULT_BOLD
}

// Pixel coordinates match the fixed 960 x 480 Echo Show panel.
internal fun FrameLayout.place(view: View, x: Int, y: Int, w: Int, h: Int) {
    addView(view, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
}

internal fun roundedBg(
    fillColor: Int,
    radiusPx: Float,
    strokeColor: Int = 0,
    strokeWidthPx: Int = 0,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = radiusPx
    setColor(fillColor)
    if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
}
