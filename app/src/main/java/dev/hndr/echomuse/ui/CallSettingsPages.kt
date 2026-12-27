package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import dev.hndr.echomuse.R

/** Web chat adds separate pages for routing and automatic messages. */
internal class CallSettingsPages(context: Context) : FrameLayout(context) {
    private fun rows() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        dividerDrawable = GradientDrawable().apply { setColor(0x21FFFFFF); setSize(1, 1) }
        showDividers = LinearLayout.SHOW_DIVIDER_BEGINNING or LinearLayout.SHOW_DIVIDER_MIDDLE
    }
    val conversation = rows()
    val invitations = rows()
    val controls = FrameLayout(context)
    val destination = FrameLayout(context)
    private val tabs = FrameLayout(context)
    private val pages = listOf<View>(conversation, invitations, controls)
    private val buttons = listOf("チャット設定", "Museからの話しかけ", context.getString(R.string.settings_controls)).map { context.label(it, 20, true) }
    private val indicator = View(context).apply { setBackgroundColor(SettingsColors.navigation) }
    private var mode: TalkMode? = null

    init {
        buttons.forEachIndexed { index, tab ->
            tabs.place(tab, index * (TAB_WIDTH + GAP), 0, TAB_WIDTH, 50)
            tab.setOnClickListener { showPage(pages[index]) }
        }
        tabs.place(indicator, 0, 46, TAB_WIDTH, 4)
        place(destination, 40, 0, 880, 58)
        place(tabs, 40, 8, 880, 50)
        place(conversation, 40, 58, 880, 280)
        place(invitations, 40, 58, 880, 280)
        place(controls, 0, 58, 960, 280)
    }

    fun showMode(active: TalkMode) {
        // Preference and service updates must not reset the tab the user is reading.
        if (mode == active) return
        mode = active
        val web = active == TalkMode.WEB
        tabs.visibility = if (web) VISIBLE else GONE
        destination.visibility = if (web) GONE else VISIBLE
        showPage(if (web) conversation else controls)
    }

    private fun showPage(page: View) {
        pages.forEachIndexed { index, view ->
            view.visibility = if (view == page) VISIBLE else GONE
            buttons[index].selectSettingsTab(view == page)
        }
        indicator.translationX = pages.indexOf(page) * (TAB_WIDTH + GAP).toFloat()
    }

    private companion object {
        const val GAP = 8
        const val TAB_WIDTH = (880 - 2 * GAP) / 3
    }
}
