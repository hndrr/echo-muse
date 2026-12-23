package dev.hndr.echomuse.weather

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume

internal class WeatherSource(private val context: Context) {
    private val prefs = context.getSharedPreferences("weather", Context.MODE_PRIVATE)
    private val manager = context.getSystemService(LocationManager::class.java)

    var manual: Place? = runCatching {
        prefs.getString("place", null)?.let { Place.fromJson(JSONObject(it)) }
    }.getOrNull()
        private set

    fun select(place: Place?) {
        manual = place
        prefs.edit().putString("place", place?.toJson()?.toString()).remove("forecast").apply()
    }

    fun cached(): Forecast? = runCatching {
        prefs.getString("forecast", null)?.let { Forecast.parse(JSONObject(it)) }
            ?.takeIf { it.isRecent(LocalDateTime.now(ZoneId.of("Asia/Tokyo"))) }
    }.getOrNull()

    // Only while the activity is visible. Never save the device's coordinates.
    suspend fun locate(): Place? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Location permission required")
        }
        val provider = manager ?: return null
        val name = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { provider.isProviderEnabled(it) } ?: return null
        val last = provider.getLastKnownLocation(name)
        val fix = last?.takeIf {
            SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in 0..TimeUnit.MINUTES.toNanos(30)
        } ?: withTimeoutOrNull(10_000L) {
            suspendCancellableCoroutine<Location?> { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                provider.getCurrentLocation(name, signal, context.mainExecutor) { cont.resume(it) }
            }
        }
        return fix?.let { Place.nearby(it.latitude, it.longitude) }
    }

    suspend fun forecast(place: Place): Forecast {
        val json = withContext(Dispatchers.IO) {
            fetch("https://api.open-meteo.com/v1/forecast" +
                "?latitude=${place.latitude}&longitude=${place.longitude}" +
                "&current=temperature_2m,weather_code,is_day" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&timezone=Asia%2FTokyo&forecast_days=5")
        }
        val data = Forecast.parse(json)
        // The response also contains geographic coordinates. Keep only weather data.
        val cache = JSONObject().put("current", json.getJSONObject("current"))
            .put("daily", json.getJSONObject("daily"))
        prefs.edit().putString("forecast", cache.toString()).apply()
        return data
    }

    suspend fun search(input: String): List<Place> = withContext(Dispatchers.IO) {
        fun find(name: String) = Place.results(fetch(
            "https://geocoding-api.open-meteo.com/v1/search?language=ja&countryCode=JP&count=10" +
                "&name=" + URLEncoder.encode(name, "UTF-8")
        ))
        // Two-character queries require an exact match in the geocoder.
        val matches = find(input)
        if (matches.isNotEmpty() || input.none { it in '一'..'龯' }) return@withContext matches
        val alternate = when {
            input == "東京" -> "東京都"
            input.last() in "市区町村" -> input.dropLast(1)
            else -> input + "市"
        }
        find(alternate)
    }

    private fun fetch(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            if (connection.responseCode != 200) throw IOException("Weather unavailable")
            return connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }
}
