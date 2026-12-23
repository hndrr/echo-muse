package jp.nuits.echomuse.weather

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class ForecastTest {
    private val response = """{
        "current": {"temperature_2m":-2.8,"weather_code":2,"is_day":0,"time":"2026-12-23T21:30"},
        "daily": {"time":["2026-12-23","2026-12-24"],"temperature_2m_max":[4.7,6.3],
                  "temperature_2m_min":[-6,-4],"weather_code":[71,95],
                  "precipitation_probability_max":[null,75]}
    }"""

    @Test fun parsesTemperaturesAndMissingPrecipitation() {
        val result = Forecast.parse(JSONObject(response))
        assertEquals(-3, result.temp)
        assertEquals(Sky.PARTLY, result.sky)
        assertFalse(result.daylight)
        assertEquals(Sky.SNOW, result.days.first().sky)
        assertEquals(5, result.days.first().high)
        assertEquals(-6, result.days.first().low)
        assertNull(result.days.first().rainChance)
        assertEquals(75, result.days.last().rainChance)
        assertEquals(Sky.THUNDER, result.days.last().sky)
        assertEquals(Sky.UNKNOWN, Sky.fromCode(-1))
    }

    @Test fun staleOrPreviousDayReadingsAreNotShownAsCurrent() {
        val result = Forecast.parse(JSONObject(response))
        assertTrue(result.isRecent(result.time.plusMinutes(30)))
        assertFalse(result.isRecent(result.time.minusHours(1)))
        assertFalse(result.isRecent(LocalDateTime.parse("2026-12-24T00:01")))
        val noon = result.copy(time = result.time.withHour(12))
        assertFalse(noon.isRecent(noon.time.plusHours(4)))
    }

    @Test fun approximateLocationAndManualSelectionRoundTrip() {
        val current = Place.nearby(35.687654, 139.661234)
        assertEquals(Place("現在地", 35.7, 139.65), current)
        val results = Place.results(JSONObject("""{"results":[
            {"name":"横浜市","admin1":"神奈川県","latitude":35.44,"longitude":139.64},
            {"name":"Invalid","latitude":93,"longitude":0}]}"""))
        val place = results.single()
        assertEquals("横浜市（神奈川県）", place.name)
        assertEquals(place, Place.fromJson(place.toJson()))
        assertTrue(Place.results(JSONObject()).isEmpty())
    }
}
