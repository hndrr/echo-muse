package dev.hndr.echomuse.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView
import dev.hndr.echomuse.R

// Blue locates pages, mint marks the current value. Commands never look selected.
internal object SettingsColors {
    val navigation = 0xFFAECEFF.toInt()
    val navigationSurface = 0xFF1B2A48.toInt()
    val navigationBorder = 0xFF3C567F.toInt()
    val currentTab = 0xFF3059A2.toInt()
    val otherTab = 0xFF202C46.toInt()
    val muted = 0xFFC2CEE5.toInt()
}

internal fun navigationBackground(radius: Float) =
    roundedBg(SettingsColors.navigationSurface, radius, SettingsColors.navigationBorder, 1)

internal enum class SettingsButton { BACK, NAVIGATE, ACTION, PRIMARY, OPTION }

internal fun TextView.setBackTarget(destination: CharSequence) {
    text = destination
    contentDescription = resources.getString(R.string.settings_back_to, destination)
}

internal fun TextView.styleButton(role: SettingsButton) {
    if (role == SettingsButton.BACK) {
        val arrow = requireNotNull(context.getDrawable(R.drawable.ic_back)).mutate()
        arrow.setTint(SettingsColors.navigation)
        arrow.setBounds(0, 0, 32, 32)
        setCompoundDrawablesRelative(arrow, null, null, null)
        compoundDrawablePadding = 4
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setBackTarget(text)
    }
    setTextColor(when (role) {
        SettingsButton.BACK, SettingsButton.NAVIGATE -> SettingsColors.navigation
        SettingsButton.PRIMARY -> 0xFF11172E.toInt()
        else -> Color.WHITE
    })
    background = when (role) {
        SettingsButton.BACK -> null
        SettingsButton.NAVIGATE -> navigationBackground(14f)
        SettingsButton.ACTION -> roundedBg(0x1AFFFFFF, 14f, 0x42FFFFFF, 1)
        SettingsButton.PRIMARY -> roundedBg(Color.WHITE, 14f)
        SettingsButton.OPTION -> roundedBg(0x12FFFFFF, 26f, 0x2BFFFFFF, 1)
    }
}

internal fun TextView.selectSetting(selected: Boolean) {
    if (tag == selected) return
    tag = selected
    isSelected = selected
    if (selected) {
        setTextColor(ink)
        background = roundedBg(mint, 26f)
    } else styleButton(SettingsButton.OPTION)
}

internal fun TextView.selectSettingsTab(current: Boolean) {
    isSelected = current
    setTextColor(if (current) Color.WHITE else SettingsColors.muted)
    background = GradientDrawable().apply {
        cornerRadii = floatArrayOf(14f, 14f, 14f, 14f, 0f, 0f, 0f, 0f)
        setColor(if (current) SettingsColors.currentTab else SettingsColors.otherTab)
    }
}
