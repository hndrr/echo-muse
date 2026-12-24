package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout

/** The call mode is shared. Only Web chat has a second page of settings. */
internal class CallSettingsPages(context: Context) : FrameLayout(context) {
    val conversation = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        dividerDrawable = GradientDrawable().apply { setColor(0x21FFFFFF); setSize(1, 1) }
        showDividers = LinearLayout.SHOW_DIVIDER_BEGINNING or LinearLayout.SHOW_DIVIDER_MIDDLE
    }
    val controls = FrameLayout(context)
    private val heading = context.label("操作と待受", 20, true).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setTextColor(SettingsColors.muted)
        isAccessibilityHeading = true
    }
    private val tabs = FrameLayout(context)
    private val chatTab = context.label("チャット設定", 20, true)
    private val controlsTab = context.label("操作と待受", 20, true)
    private val indicator = View(context).apply { setBackgroundColor(SettingsColors.navigation) }
    private var mode: TalkMode? = null

    init {
        tabs.place(chatTab, 0, 0, TAB_WIDTH, 50)
        tabs.place(controlsTab, TAB_WIDTH + GAP, 0, TAB_WIDTH, 50)
        tabs.place(indicator, 0, 46, TAB_WIDTH, 4)
        place(heading, 40, 8, 880, 50)
        place(tabs, 40, 8, 880, 50)
        place(conversation, 40, 58, 880, 280)
        place(controls, 0, 58, 960, 280)
        chatTab.setOnClickListener { showPage(chat = true) }
        controlsTab.setOnClickListener { showPage(chat = false) }
    }

    fun showMode(active: TalkMode) {
        // Preference and service updates must not reset the tab the user is reading.
        if (mode == active) return
        mode = active
        val web = active == TalkMode.WEB
        tabs.visibility = if (web) VISIBLE else GONE
        heading.visibility = if (web) GONE else VISIBLE
        showPage(chat = web)
    }

    private fun showPage(chat: Boolean) {
        conversation.visibility = if (chat) VISIBLE else GONE
        controls.visibility = if (chat) GONE else VISIBLE
        chatTab.selectSettingsTab(chat)
        controlsTab.selectSettingsTab(!chat)
        indicator.translationX = if (chat) 0f else (TAB_WIDTH + GAP).toFloat()
    }

    private companion object {
        const val GAP = 8
        const val TAB_WIDTH = (880 - GAP) / 2
    }
}
