package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import jp.nuits.echomuse.weather.Sky
import kotlin.math.cos
import kotlin.math.sin

internal class WeatherIcon(context: Context) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
    }
    private val bolt = Path().apply {
        moveTo(50f, 59f); lineTo(69f, 59f); lineTo(52f, 77f)
        lineTo(63f, 77f); lineTo(38f, 98f); lineTo(45f, 81f); lineTo(34f, 81f); close()
    }
    private val moon = Path().apply {
        moveTo(56f, 8f)
        cubicTo(0f, 11f, -3f, 91f, 54f, 91f)
        quadTo(81f, 91f, 93f, 65f)
        cubicTo(56f, 77f, 36f, 35f, 56f, 8f)
    }
    private var sky = Sky.PARTLY
    private var daylight = true

    fun show(condition: Sky, day: Boolean = true) {
        sky = condition
        daylight = day
        invalidate()
    }

    override fun onDraw(canvas: Canvas) = with(canvas) {
        scale(width / 100f, height / 100f)
        val gold = 0xFFFFCE62.toInt()
        val white = 0xFFE5F2FF.toInt()
        if (sky == Sky.CLEAR || sky == Sky.FAIR || sky == Sky.PARTLY) {
            save()
            if (sky == Sky.PARTLY) {
                translate(4f, 2f)
                scale(0.68f, 0.68f)
            }
            if (daylight) {
                brush.color = gold
                drawCircle(50f, 50f, 27f, brush)
                for (i in 0..7) {
                    val dx = cos(i * Math.PI / 4).toFloat()
                    val dy = sin(i * Math.PI / 4).toFloat()
                    drawLine(50 + 36 * dx, 50 + 36 * dy, 50 + 45 * dx, 50 + 45 * dy, brush)
                }
            } else {
                brush.color = 0xFFFFE3A4.toInt()
                drawPath(moon, brush)
            }
            restore()
            if (sky != Sky.PARTLY) return@with
        }
        save()
        if (sky == Sky.CLOUD || sky == Sky.UNKNOWN) translate(0f, 9f)
        if (sky == Sky.PARTLY) translate(3f, 19f)
        brush.color = white
        drawCircle(26f, 49f, 19f, brush)
        drawCircle(49f, 38f, 26f, brush)
        drawCircle(74f, 50f, 18f, brush)
        drawRect(26f, 48f, 75f, 68f, brush)
        restore()
        when (sky) {
            Sky.RAIN, Sky.DRIZZLE, Sky.SHOWERS -> {
                brush.color = 0xFF71CDFF.toInt()
                for (x in listOf(32f, 52f, 72f)) drawLine(x, 77f, x - 6f, 91f, brush)
            }
            Sky.THUNDER -> { brush.color = gold; drawPath(bolt, brush) }
            Sky.SNOW -> for (x in listOf(29f, 50f, 71f)) drawCircle(x, 83f, 5f, brush)
            Sky.FOG -> {
                drawLine(21f, 78f, 78f, 78f, brush)
                drawLine(32f, 89f, 68f, 89f, brush)
            }
            else -> Unit
        }
    }
}
