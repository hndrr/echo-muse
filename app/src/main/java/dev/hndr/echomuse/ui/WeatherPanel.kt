package dev.hndr.echomuse.ui

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.text.TextUtils
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.hndr.echomuse.R
import dev.hndr.echomuse.weather.Forecast
import dev.hndr.echomuse.weather.Place
import dev.hndr.echomuse.weather.WeatherSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class WeatherPanel(context: Context) : FrameLayout(context) {
    private val source = WeatherSource(context.applicationContext)
    private var forecast: Forecast? = source.cached()
    private var status = "取得中"
    private var nextRefresh = 0L
    private var fetch: Job? = null
    private var search: Job? = null
    private var choosing = false
    private val muted = 0xFFB4C1DF.toInt()
    private val warm = 0xFFFFCE85.toInt()
    private val cool = 0xFF8FD5FF.toInt()
    private val placeName get() = source.manual?.name ?: "現在地"
    private val icon = WeatherIcon(context)
    private val temp = context.label("", 26, true)
    private val high = context.label("", 16, true).apply { setTextColor(warm) }
    private val low = context.label("", 16, true).apply { setTextColor(cool) }
    private val message = context.label("--°C", 25, true)
    val summary = FrameLayout(context).apply {
        background = roundedBg(0x550B142C, 29f, 0x30FFFFFF, 1)
        place(icon, 9, 9, 40, 40)
        place(temp, 49, 0, 85, 58)
        place(high, 134, 6, 62, 23)
        place(low, 134, 29, 62, 23)
        place(message, 0, 0, 202, 58)
    }

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(0xFF11172E.toInt())
        render()
    }

    fun open(scope: CoroutineScope) {
        visibility = VISIBLE
        details(scope)
        refreshIfDue(scope)
    }

    fun close() {
        hideKeyboard()
        search?.cancel()
        choosing = false
        visibility = GONE
    }

    fun back(scope: CoroutineScope): Boolean {
        if (!isShown) return false
        if (choosing) details(scope) else close()
        return true
    }

    fun stop() {
        fetch?.cancel()
        if (choosing) close()
        nextRefresh = 0
    }

    fun refreshIfDue(scope: CoroutineScope) {
        if (SystemClock.elapsedRealtime() >= nextRefresh && fetch?.isActive != true) refresh(scope)
    }

    private fun refresh(scope: CoroutineScope) {
        fetch?.cancel()
        status = "更新中…"
        render()
        if (isShown && !choosing) details(scope)
        fetch = scope.launch {
            try {
                val location = source.manual ?: source.locate()
                if (location == null) {
                    status = "現在地を取得できません"
                } else {
                    val result = source.forecast(location)
                    ensureActive()
                    forecast = result
                    status = ""
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                status = "位置情報の許可が必要です"
            } catch (_: Exception) {
                status = "天気を取得できません"
            }
            ensureActive()
            if (forecast?.isRecent(LocalDateTime.now(ZoneId.of("Asia/Tokyo"))) == false) forecast = null
            nextRefresh = SystemClock.elapsedRealtime() + if (status.isEmpty()) 900_000L else 180_000L
            render()
            if (isShown && !choosing) details(scope)
        }
    }

    private fun render() {
        val data = forecast
        val today = data?.days?.firstOrNull { it.date == LocalDate.now(ZoneId.of("Asia/Tokyo")) }
        val available = data != null && today != null && data.time.toLocalDate() == today.date
        icon.visibility = if (available) VISIBLE else GONE
        temp.visibility = if (available) VISIBLE else GONE
        high.visibility = temp.visibility
        low.visibility = temp.visibility
        message.visibility = if (available) GONE else VISIBLE
        if (available && data != null && today != null) {
            icon.show(data.sky, data.daylight)
            temp.text = context.getString(R.string.weather_temp, data.temp)
            high.text = context.getString(R.string.weather_high, today.high)
            low.text = context.getString(R.string.weather_low, today.low)
            summary.contentDescription = "$placeName の天気、${data.sky.label}、${data.temp}度、最高${today.high}度、最低${today.low}度。予報を開く"
        } else {
            summary.contentDescription = "天気　$status"
        }
    }

    private fun action(text: String, primary: Boolean = false, click: () -> Unit) =
        context.label(text, 20, true).apply {
            background = if (primary) roundedBg(mint, 28f) else roundedBg(0x14FFFFFF, 28f, 0x30FFFFFF, 1)
            setTextColor(if (primary) ink else Color.WHITE)
            setOnClickListener { click() }
        }

    private fun hideKeyboard() {
        if (choosing) context.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun details(scope: CoroutineScope) {
        hideKeyboard()
        choosing = false
        search?.cancel()
        removeAllViews()
        place(context.label(placeName, 29, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }, 44, 26, 420, 58)
        place(action("地域を変更") { locations(scope) }, 483, 26, 165, 56)
        place(action("更新") { refresh(scope) }, 662, 26, 112, 56)
        place(action("閉じる") { close() }, 788, 26, 130, 56)
        val data = forecast
        if (data == null) {
            place(context.label(status, 27), 60, 165, 840, 64)
            place(action("地域を選ぶ", true) { locations(scope) }, 358, 252, 244, 64)
        } else {
            place(WeatherIcon(context).apply { show(data.sky, data.daylight) }, 126, 106, 126, 126)
            place(context.label("${data.temp}°C", 76, true), 28, 227, 322, 94)
            place(context.label(data.sky.label, 26), 28, 319, 322, 48)
            val stamp = data.time.format(DateTimeFormatter.ofPattern("M/d HH:mm", Locale.JAPAN))
            place(context.label(status.ifEmpty { "$stamp 時点" }, 18).apply {
                setTextColor(if (status.isEmpty()) muted else warm)
            }, 22, 373, 334, 42)
            val dayFormat = DateTimeFormatter.ofPattern("M/d（E）", Locale.JAPAN)
            val today = LocalDate.now(ZoneId.of("Asia/Tokyo"))
            for ((i, heading) in listOf("日付", "天気", "降水確率", "最高", "最低").withIndex()) {
                val x = listOf(377, 521, 612, 728, 822)[i]
                place(context.label(heading, 17).apply { setTextColor(muted) }, x, 98, if (i == 0) 138 else 96, 34)
            }
            data.days.forEachIndexed { i, day ->
                val y = 137 + i * 56
                if (day.date == today) place(View(context).apply { background = roundedBg(0x159AF4E3, 16f) }, 370, y, 548, 54)
                place(context.label(if (day.date == today) "今日" else day.date.format(dayFormat), 20, true), 377, y, 138, 54)
                place(WeatherIcon(context).apply { show(day.sky); contentDescription = day.sky.label }, 548, y + 6, 42, 42)
                place(context.label(day.rainChance?.let { "$it%" } ?: "—", 20), 612, y, 96, 54)
                place(context.label("${day.high}°", 23, true).apply { setTextColor(warm) }, 728, y, 96, 54)
                place(context.label("${day.low}°", 23, true).apply { setTextColor(cool) }, 822, y, 96, 54)
            }
        }
        place(context.label("天気データ　Open-Meteo.com　·　日本時間", 15).apply {
            setTextColor(muted)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }, 340, 434, 578, 30)
    }

    private fun choose(scope: CoroutineScope, place: Place?) {
        source.select(place)
        forecast = null
        hideKeyboard()
        choosing = false
        search?.cancel()
        refresh(scope)
    }

    private fun locations(scope: CoroutineScope) {
        choosing = true
        removeAllViews()
        place(context.label("天気の地域", 30, true).apply { gravity = Gravity.CENTER_VERTICAL }, 44, 26, 320, 56)
        place(action("現在地を使う", true) { choose(scope, null) }, 573, 26, 198, 56)
        place(action("戻る") { details(scope) }, 788, 26, 130, 56)
        val input = EditText(context).apply {
            setSingleLine()
            hint = "市区町村名・ローマ字（例　横浜市、Yokohama）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filters = arrayOf(InputFilter.LengthFilter(60))
            setTextColor(Color.WHITE)
            setHintTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 21f)
            background = roundedBg(0x15FFFFFF, 18f)
            setPadding(22, 0, 22, 0)
        }
        place(input, 42, 105, 718, 64)
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(rows) }
        place(scroll, 42, 190, 876, 242)
        fun results(places: List<Place>, note: String) {
            rows.removeAllViews()
            scroll.scrollTo(0, 0)
            rows.addView(context.label(note, 18).apply {
                setTextColor(muted)
                gravity = Gravity.CENTER_VERTICAL
            }, 870, 40)
            places.chunked(3).forEach { group ->
                val row = LinearLayout(context)
                group.forEach { place ->
                    row.addView(action(place.name) { choose(scope, place) }.apply {
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(14, 0, 14, 0)
                    }, LinearLayout.LayoutParams(278, 58).apply { rightMargin = 14 })
                }
                rows.addView(row, 876, 68)
            }
        }
        fun submit() {
            hideKeyboard()
            search?.cancel()
            val query = input.text.toString().trim()
            if (query.length < 2) {
                results(emptyList(), "地域名を2文字以上で入力してください")
                return
            }
            search = scope.launch {
                results(emptyList(), "検索中…")
                try {
                    val places = source.search(query)
                    results(places, if (places.isEmpty()) "地域が見つかりません。ローマ字でも検索できます" else "検索結果")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    results(emptyList(), "検索できませんでした。通信状態を確認してください")
                }
            }
        }
        input.setOnEditorActionListener { _, _, _ -> submit(); true }
        place(action("検索") { submit() }, 776, 105, 142, 64)
        results(listOf(
            Place("札幌", 43.06, 141.35), Place("仙台", 38.27, 140.87), Place("東京", 35.68, 139.69),
            Place("横浜", 35.44, 139.64), Place("名古屋", 35.18, 136.91), Place("大阪", 34.69, 135.50),
            Place("広島", 34.40, 132.46), Place("福岡", 33.59, 130.40), Place("那覇", 26.21, 127.68),
        ), "主な都市")
        place(context.label("地域検索　Open-Meteo / GeoNames", 15).apply {
            setTextColor(muted)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }, 400, 438, 518, 30)
    }
}
