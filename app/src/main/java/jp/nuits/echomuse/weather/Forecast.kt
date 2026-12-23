package jp.nuits.echomuse.weather

import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.round
import kotlin.math.roundToInt

internal data class Place(val name: String, val latitude: Double, val longitude: Double) {
    init {
        require(name.isNotBlank() && latitude in -90.0..90.0 && longitude in -180.0..180.0)
    }

    fun toJson(): JSONObject = JSONObject().put("name", name)
        .put("latitude", latitude).put("longitude", longitude)

    companion object {
        fun nearby(latitude: Double, longitude: Double) =
            Place("現在地", round(latitude * 20) / 20, round(longitude * 20) / 20)

        fun fromJson(json: JSONObject) =
            Place(json.getString("name"), json.getDouble("latitude"), json.getDouble("longitude"))

        fun results(json: JSONObject): List<Place> {
            val list = json.optJSONArray("results") ?: return emptyList()
            return (0 until list.length()).mapNotNull { i ->
                val entry = list.optJSONObject(i) ?: return@mapNotNull null
                val place = runCatching { fromJson(entry) }.getOrNull() ?: return@mapNotNull null
                val region = entry.optString("admin1")
                if (region.isBlank() || region == place.name) place
                else place.copy(name = "${place.name}（$region）")
            }.distinctBy { it.name }
        }
    }
}

internal enum class Sky(val label: String) {
    CLEAR("快晴"), FAIR("晴れ"), PARTLY("晴れ時々曇り"), CLOUD("曇り"), FOG("霧"),
    DRIZZLE("霧雨"), RAIN("雨"), SHOWERS("にわか雨"), SNOW("雪"), THUNDER("雷雨"), UNKNOWN("不明");

    companion object {
        fun fromCode(code: Int) = when (code) {
            0 -> CLEAR
            1 -> FAIR
            2 -> PARTLY
            3 -> CLOUD
            45, 48 -> FOG
            51, 53, 55, 56, 57 -> DRIZZLE
            61, 63, 65, 66, 67 -> RAIN
            80, 81, 82 -> SHOWERS
            71, 73, 75, 77, 85, 86 -> SNOW
            95, 96, 99 -> THUNDER
            else -> UNKNOWN
        }
    }
}

internal data class Outlook(
    val date: LocalDate, val sky: Sky, val high: Int, val low: Int, val rainChance: Int?,
)

internal data class Forecast(
    val time: LocalDateTime, val temp: Int, val sky: Sky, val daylight: Boolean,
    val days: List<Outlook>,
) {
    fun isRecent(now: LocalDateTime): Boolean = time.toLocalDate() == now.toLocalDate() &&
        !time.isBefore(now.minusHours(3)) && !time.isAfter(now.plusMinutes(15))

    companion object {
        fun parse(json: JSONObject): Forecast {
            val current = json.getJSONObject("current")
            val daily = json.getJSONObject("daily")
            val dates = daily.getJSONArray("time")
            require(dates.length() > 0)
            val days = List(minOf(5, dates.length())) { index ->
                Outlook(
                    date = LocalDate.parse(dates.getString(index)),
                    sky = Sky.fromCode(daily.getJSONArray("weather_code").optInt(index, -1)),
                    high = daily.getJSONArray("temperature_2m_max").getDouble(index).roundToInt(),
                    low = daily.getJSONArray("temperature_2m_min").getDouble(index).roundToInt(),
                    rainChance = daily.optJSONArray("precipitation_probability_max")
                        ?.optInt(index, -1)?.takeIf { it in 0..100 },
                )
            }
            return Forecast(
                LocalDateTime.parse(current.getString("time")),
                current.getDouble("temperature_2m").roundToInt(),
                Sky.fromCode(current.optInt("weather_code", -1)),
                current.getInt("is_day") == 1, days,
            )
        }
    }
}
