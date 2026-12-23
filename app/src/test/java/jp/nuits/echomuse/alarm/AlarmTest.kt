package jp.nuits.echomuse.alarm

import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class AlarmTest {
    private val friday = ZonedDateTime.parse("2026-12-25T07:00:00+09:00[Asia/Tokyo]")
    private val seven = LocalTime.of(7, 0)
    private fun ZonedDateTime.ms() = toInstant().toEpochMilli()
    private fun parse(json: String) = AlarmCommands.parse(JSONObject(json), friday)
    private fun restore(alarm: Alarm) = Alarm.fromJson(JSONObject(alarm.toJson().toString()))

    @Test fun volumeIsAdjustableInBothDirectionsAndDuckingNeverRaisesIt() {
        assertEquals(1, AlarmVolume.clamp(0))
        assertEquals(100, AlarmVolume.clamp(105))
        assertEquals(0.25f, AlarmVolume.gain(AlarmVolume.DEFAULT), 0.0001f)
        for (value in 1..100) {
            val normal = AlarmVolume.gain(value)
            assertTrue(normal in 0.00001f..1f)
            if (value > 1) assertTrue(normal > AlarmVolume.gain(value - 1))
            assertTrue(AlarmVolume.gain(value, quiet = true) < normal)
        }
    }

    @Test fun onceDefaultsToNextLocalTimeAndStopsPermanently() {
        val alarm = parse("""{"time":"07:00"}""")
        assertEquals(friday.plusDays(1).ms(), alarm.nextAt)
        assertEquals(friday.plusDays(1).toLocalDate(), alarm.date)
        assertEquals(alarm, restore(alarm).advance(friday.plusHours(23)))
        val ring = alarm.advance(friday.plusDays(1))
        assertNull(ring.nextAt)
        assertTrue(restore(ring).enabled)
        val stopped = ring.dismiss(friday.plusDays(1).ms(), false)
        assertFalse(restore(stopped).enabled)
        assertEquals(stopped, stopped.advance(friday.plusDays(2)))
        assertEquals(friday.plusMinutes(1).ms(), parse("""{"time":"07:01"}""").nextAt)
        assertEquals(friday.plusDays(4).ms(), parse("""{"time":"07:00","date":"2026-12-29"}""").nextAt)
    }

    @Test fun weekdaysSkipWeekendDailyIncludesSaturdayAndWeeklyCanAdvanceSevenDays() {
        val weekdays = parse("""{"time":"07:00","weekdays":[1,2,3,4,5]}""")
        assertEquals(friday.plusDays(3).ms(), weekdays.nextAt)
        assertEquals(friday.plusDays(4).ms(), weekdays.advance(friday.plusDays(3)).nextAt)
        val daily = parse("""{"time":"07:00","weekdays":[1,2,3,4,5,6,7]}""")
        assertEquals(friday.plusDays(1).ms(), daily.nextAt)
        assertEquals(friday.plusDays(7).ms(), parse("""{"time":"07:00","weekdays":[5]}""").nextAt)
        assertEquals(friday.plusDays(3).ms(), parse("""{"time":"07:00","weekdays":[1,3,5]}""").nextAt)
    }

    @Test fun snoozeAndStopApplyOncePerRingAndPreserveTheNextRepeat() {
        val weekly = Alarm.create(seven, setOf(DayOfWeek.FRIDAY), friday.minusMinutes(1),
            soundUri = "content://media/internal/audio/media/34")
        val once = Alarm.create(seven, emptySet(), friday.minusHours(1))
        val future = parse("""{"time":"10:00"}""")
        val ringing = listOf(weekly, once, future).map { it.advance(friday) }
        val id = requireNotNull(ringing.ringId())
        val at = friday.plusSeconds(23)
        val snoozed = requireNotNull(ringing.dismissRing(id, at.ms(), true)).map(::restore)
        assertNull(snoozed.ringId())
        assertNull(snoozed.dismissRing(id, at.ms(), false))
        assertEquals(at.plusMinutes(5).ms(), snoozed.first().scheduledAt)
        assertEquals(friday.plusWeeks(1).ms(), snoozed.first().nextAt)
        assertNull(snoozed.map { it.advance(at.plusSeconds(299)) }.ringId())
        val again = snoozed.map { it.advance(at.plusMinutes(5)) }
        assertNull(again.dismissRing(id, at.ms(), true))
        val stopped = requireNotNull(again.dismissRing(requireNotNull(again.ringId()), at.plusMinutes(5).ms(), false))
        assertEquals(friday.plusWeeks(1).ms(), stopped.first().scheduledAt)
        assertEquals(weekly.soundUri, stopped.first().soundUri)
        assertFalse(stopped[1].enabled)
        assertEquals(future, stopped.last())
    }

    @Test fun timezoneChangePreservesWallClockTimeWithoutReenablingDisabledAlarm() {
        val differentZone = friday.withZoneSameInstant(ZoneId.of("Europe/Paris"))
        val alarm = parse("""{"time":"08:00"}""")
        val expected = friday.withHour(8).withZoneSameLocal(differentZone.zone)
        assertEquals(expected.ms(), alarm.reschedule(differentZone).nextAt)
        assertNull(alarm.copy(nextAt = null).reschedule(differentZone).scheduledAt)
    }

    @Test fun voiceCommandsCanSnoozeAndStopOnlyTheCurrentRing() {
        val device = object : AlarmActions {
            var list = emptyList<Alarm>()
            var now = friday
            override fun save(alarm: Alarm, original: Alarm?): Alarm {
                list = listOf(alarm)
                return alarm
            }
            override fun currentRingId() = list.ringId()
            override fun dismiss(ringId: String, snooze: Boolean): Boolean {
                list = list.dismissRing(ringId, now.ms(), snooze) ?: return false
                return true
            }
        }
        fun command(name: String, params: JSONObject = JSONObject()) =
            AlarmCommands.execute(device, "alarm.$name", params)

        val result = command("set", JSONObject("""{"time":"07:00","weekdays":[1,2,3,4,5]}"""))
        assertEquals("07:00", result.getString("time"))
        assertFalse(command("ringing").getBoolean("ringing"))
        val next = java.time.Instant.ofEpochMilli(result.getLong("next_at_ms")).atZone(ZoneId.systemDefault())
        device.now = next
        device.list = device.list.map { it.advance(next) }
        val first = command("ringing")
        assertTrue(first.getBoolean("ringing"))
        assertEquals(5, command("snooze", first).getInt("snooze_minutes"))
        device.now = next.plusMinutes(5)
        device.list = device.list.map { it.advance(device.now) }
        assertEquals("not_ringing", assertThrows(CommandFailure::class.java) { command("stop", first) }.code)
        command("stop", command("ringing"))
        assertFalse(command("ringing").getBoolean("ringing"))
        assertTrue(device.list.single().enabled)
        assertNull(device.list.single().snoozeAt)
    }

    @Test fun malformedVoiceParamsNeverScheduleAnAlarm() {
        listOf(
            """{}""", """{"time":"7:0"}""", """{"time":"24:00"}""", """{"time":"07:60"}""",
            """{"time":"07:00","date":"2026-12-25"}""", """{"time":"07:00","date":"2027-02-29"}""",
            """{"time":"07:00","date":"2027-01-01","weekdays":[1]}""", """{"time":"07:00","date":null}""",
            """{"time":"07:00","weekdays":[]}""", """{"time":"07:00","weekdays":[0,8]}""",
            """{"time":"07:00","weekdays":[1.5]}""", """{"time":"07:00","weekdays":["1"]}""",
        ).forEach { params ->
            assertEquals("invalid_params", assertThrows(CommandFailure::class.java) { parse(params) }.code)
        }
    }
}
