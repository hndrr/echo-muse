package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.hndr.echomuse.calendar.AgendaItem
import dev.hndr.echomuse.calendar.CalendarAccess
import dev.hndr.echomuse.calendar.DeviceCalendar
import dev.hndr.echomuse.calendar.MonthGrid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class CalendarPanel(context: Context) : FrameLayout(context) {
    private val calendar = DeviceCalendar(context)
    private val muted = 0xFFB4C1DF.toInt()
    private val faint = 0xFF77819B.toInt()
    private val sunday = 0xFFFF9F99.toInt()
    private val saturday = 0xFF94CFFF.toInt()
    private val monthFormat = DateTimeFormatter.ofPattern("yyyy年 M月", Locale.JAPAN)
    private val dateFormat = DateTimeFormatter.ofPattern("M月d日（E）", Locale.JAPAN)
    private var today = LocalDate.now()
    private var selected = today
    private var zone = ZoneId.systemDefault()
    private var grid = MonthGrid(YearMonth.from(today), zone)
    private var items = emptyList<AgendaItem>()
    private var access = CalendarAccess.LOCKED
    private var loading = false
    private var failed = false
    private var query: Job? = null
    private lateinit var scope: CoroutineScope
    private lateinit var requestAccess: () -> Unit

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(0xFF11172E.toInt())
    }

    fun open(scope: CoroutineScope, requestAccess: () -> Unit) {
        this.scope = scope
        this.requestAccess = requestAccess
        today = LocalDate.now()
        visibility = VISIBLE
        load(today)
    }

    fun close() {
        visibility = GONE
        clearContent()
    }

    // Discard titles, dots and accessibility descriptions before the screen can relock.
    fun clearContent() {
        query?.cancel()
        query = null
        items = emptyList()
        removeAllViews()
    }

    fun refresh() {
        if (visibility == VISIBLE) load(selected)
    }

    fun checkForChanges() {
        if (visibility != VISIBLE) return
        val now = LocalDate.now()
        if (childCount == 0 || today != now || zone != ZoneId.systemDefault() || access != calendar.access) {
            val followToday = selected == today
            today = now
            load(if (followToday) now else selected)
        }
    }

    private fun load(date: LocalDate) {
        query?.cancel()
        selected = date
        zone = ZoneId.systemDefault()
        grid = MonthGrid(YearMonth.from(date), zone)
        items = emptyList()
        failed = false
        access = calendar.access
        loading = access == CalendarAccess.ALLOWED
        render()
        if (!loading) return
        query = scope.launch {
            try {
                items = calendar.read(grid, zone)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                failed = true
            }
            loading = false
            render()
        }
    }

    private fun select(date: LocalDate) {
        if (YearMonth.from(date) != grid.month) load(date)
        else {
            selected = date
            render()
        }
    }

    private fun button(text: String, primary: Boolean = false, size: Int = 21, action: () -> Unit): TextView =
        context.label(text, size, true).apply {
            setTextColor(if (primary) ink else Color.WHITE)
            background = if (primary) roundedBg(mint, 28f) else roundedBg(0x14FFFFFF, 28f, 0x30FFFFFF, 1)
            setOnClickListener { action() }
        }

    private fun color(column: Int) = when (column) {
        0 -> sunday
        6 -> saturday
        else -> Color.WHITE
    }

    private fun render() {
        // A query may have finished after the screen locked or permission was revoked.
        if (access == CalendarAccess.ALLOWED) {
            access = calendar.access
            if (access != CalendarAccess.ALLOWED) {
                query?.cancel()
                items = emptyList()
                loading = false
            }
        }
        removeAllViews()
        place(context.label(grid.month.format(monthFormat), 31, true).apply {
            gravity = Gravity.CENTER_VERTICAL
        }, 40, 26, 244, 58)
        place(button("‹", size = 36) { load(selected.minusMonths(1)) }.apply {
            contentDescription = "前の月"
        }, 302, 26, 58, 56)
        place(button("今日") { load(today) }, 372, 26, 108, 56)
        place(button("›", size = 36) { load(selected.plusMonths(1)) }.apply {
            contentDescription = "次の月"
        }, 492, 26, 58, 56)
        place(button("閉じる") { close() }, 788, 26, 130, 56)
        for ((column, name) in "日月火水木金土".withIndex()) {
            place(context.label(name.toString(), 20, true).apply {
                setTextColor(if (column in 1..5) muted else color(column))
            }, 32 + column * 75, 102, 75, 38)
        }
        for ((index, date) in grid.dates.withIndex()) {
            val column = index % 7
            val x = 32 + column * 75
            val y = 145 + (index / 7) * 52
            val active = date == selected
            val inMonth = YearMonth.from(date) == grid.month
            val hasEvents = items.any { it.occursOn(date) }
            val day = FrameLayout(context).apply {
                isSelected = active
                contentDescription = date.format(dateFormat) + if (hasEvents) "、予定あり" else ""
                if (active || date == today) place(View(context).apply {
                    background = if (active) roundedBg(mint, 24f) else roundedBg(Color.TRANSPARENT, 24f, mint, 2)
                }, 13, 2, 48, 48)
                place(context.label(date.dayOfMonth.toString(), 23, active || date == today).apply {
                    setTextColor(when {
                        active -> ink
                        !inMonth -> faint
                        else -> color(column)
                    })
                }, 0, 0, 74, 50)
                if (hasEvents) place(View(context).apply {
                    background = roundedBg(if (active) ink else mint, 3f)
                }, 34, 40, 6, 6)
                setOnClickListener { select(date) }
            }
            place(day, x, y, 75, 52)
        }
        place(View(context).apply { setBackgroundColor(0x30FFFFFF) }, 580, 107, 1, 343)
        val title = if (selected == today) "今日の予定" else selected.format(dateFormat)
        place(context.label(title, 25, true).apply { gravity = Gravity.CENTER_VERTICAL }, 610, 105, 305, 46)
        when {
            access == CalendarAccess.LOCKED -> hint("予定を見るには端末のロックを解除してください")
            access == CalendarAccess.NEEDS_PERMISSION -> {
                place(context.label("本体のカレンダーに同期した予定を表示します。どの Muse アカウントからも見られます。", 19).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setTextColor(muted)
                    setLineSpacing(5f, 1f)
                }, 610, 157, 310, 148)
                place(button("予定を表示", true) { requestAccess() }, 610, 326, 265, 60)
            }
            loading -> hint("読み込み中…")
            failed -> {
                hint("予定を取得できませんでした")
                place(button("再試行") { refresh() }, 610, 245, 160, 56)
            }
            else -> showAgenda()
        }
    }

    private fun hint(text: String) {
        place(context.label(text, 20).apply {
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(muted)
        }, 610, 163, 310, 68)
    }

    private fun showAgenda() {
        val events = items.filter { it.occursOn(selected) }
        if (events.isEmpty()) {
            hint("予定はありません")
            return
        }
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (event in events) {
            val row = FrameLayout(context).apply {
                place(context.label(event.timeLabel(selected), 18, true).apply {
                    setTextColor(mint)
                    gravity = Gravity.CENTER_VERTICAL
                }, 0, 0, 300, 30)
                place(context.label(event.title, 21, true).apply {
                    gravity = Gravity.TOP
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, 0, 34, 300, 58)
                place(View(context).apply { setBackgroundColor(0x21FFFFFF) }, 0, 95, 304, 1)
            }
            rows.addView(row, 310, 107)
        }
        place(ScrollView(context).apply { addView(rows) }, 610, 163, 316, 291)
    }
}
