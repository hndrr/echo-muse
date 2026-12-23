package jp.nuits.echomuse.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ScaleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.SeekBar
import jp.nuits.echomuse.R
import jp.nuits.echomuse.alarm.AlarmVolume
import java.text.NumberFormat
import java.util.Locale

internal class AlarmVolumeControl(context: Context) : LinearLayout(context) {
    private val caption = context.label("音量", 19)
    private val level = context.label("", 19, true)
    private val percent = NumberFormat.getPercentInstance(Locale.JAPAN)
    private val slider = SeekBar(context).apply {
        contentDescription = "アラームの音量"
        min = 1
        max = 100
        progressBackgroundTintList = ColorStateList.valueOf(0x55FFFFFF)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(caption, 55, 56)
        addView(stepButton("−", -1), 53, 53)
        addView(slider, LayoutParams(0, 58, 1f))
        addView(stepButton("＋", 1), 53, 53)
        addView(level, 70, 56)
    }

    private fun useWideLayout() {
        caption.apply {
            layoutParams.width = 130
            gravity = Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 22f)
            val icon = context.getDrawable(R.drawable.ic_volume)!!.apply { setBounds(0, 0, 30, 30) }
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = 12
        }
        level.apply {
            layoutParams.width = 91
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 23f)
        }
        slider.apply {
            setPadding(26, 0, 26, 0)
            progressDrawable = LayerDrawable(arrayOf(
                roundedBg(0x45FFFFFF, 4f),
                ScaleDrawable(roundedBg(mint, 4f), Gravity.START, 1f, -1f),
            )).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
                for (i in 0..1) {
                    setLayerHeight(i, 8)
                    setLayerGravity(i, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
                }
            }
            thumb = roundedBg(mint, 12f).apply { setSize(24, 24) }
            splitTrack = false
        }
    }

    fun bind(initial: Int, color: Int, wide: Boolean, onChange: (Int) -> Unit) {
        if (wide) useWideLayout()
        slider.progress = initial
        slider.progressTintList = ColorStateList.valueOf(color)
        slider.thumbTintList = ColorStateList.valueOf(color)
        level.text = percent.format(initial / 100.0)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                level.text = percent.format(progress / 100.0)
                onChange(progress)
            }
            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = Unit
        })
    }

    private fun stepButton(text: String, direction: Int) = context.label(text, 26, true).apply {
        contentDescription = if (direction > 0) "アラームの音量を上げる" else "アラームの音量を下げる"
        background = roundedBg(0x20FFFFFF, 27f)
        setOnClickListener { step(direction) }
    }

    private fun step(direction: Int) {
        slider.progress = AlarmVolume.clamp(slider.progress + direction * AlarmVolume.STEP)
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (!isShown) return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) step(direction)
        return true
    }
}
