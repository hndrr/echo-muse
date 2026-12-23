package dev.hndr.echomuse.alarm

import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.Parameter
import org.json.JSONArray
import org.json.JSONObject
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

internal interface AlarmActions {
    fun save(alarm: Alarm, original: Alarm? = null): Alarm
    fun currentRingId(): String?
    fun dismiss(ringId: String, snooze: Boolean): Boolean
}

internal object AlarmCommands {
    private val ringing = mapOf(
        "ring_id" to Parameter(JsonType.STRING, "The current ring_id from alarm.ringing."),
    )

    fun commands(invoke: suspend (String, JSONObject) -> JSONObject) = listOf(
        Command(
            "alarm.set",
            "Schedule an alarm on this Echo Show in local time. Omit date and weekdays for the next occurrence.",
            required = mapOf("time" to Parameter(JsonType.STRING, "24-hour local time HH:mm")),
            optional = mapOf(
                "date" to Parameter(JsonType.STRING, "One-time date YYYY-MM-DD. Omit for repeating alarms."),
                "weekdays" to Parameter(JsonType.ARRAY, "Repeating ISO weekday numbers, Monday=1 to Sunday=7. Use [1,2,3,4,5,6,7] for daily."),
            ),
        ) { invoke("alarm.set", it) },
        Command("alarm.ringing", "Get the current ring_id before stopping or snoozing an alarm.") {
            invoke("alarm.ringing", it)
        },
        Command("alarm.stop", "Stop this ring only, preserving future repeats.", required = ringing) {
            invoke("alarm.stop", it)
        },
        Command("alarm.snooze", "Snooze this ring for five minutes.", required = ringing) {
            invoke("alarm.snooze", it)
        },
    )

    fun parse(params: JSONObject, now: ZonedDateTime): Alarm {
        try {
            val raw = params.opt("time") as? String
            require(raw != null && raw.matches(Regex("[0-9]{2}:[0-9]{2}")))
            val date = if (params.has("date")) {
                val value = params.opt("date")
                require(value is String)
                LocalDate.parse(value)
            } else null
            val days = mutableSetOf<DayOfWeek>()
            if (params.has("weekdays")) {
                val values = params.optJSONArray("weekdays")
                require(values != null && values.length() in 1..7 && date == null)
                for (i in 0 until values.length()) {
                    val value = values.opt(i)
                    require(value is Int || value is Long)
                    val number = (value as Number).toLong()
                    require(number in 1L..7L)
                    days.add(DayOfWeek.of(number.toInt()))
                }
            }
            return Alarm.create(LocalTime.parse(raw), days, now, date)
        } catch (_: DateTimeException) {
            throw CommandFailure("invalid_params", "Invalid local date or time.")
        } catch (_: IllegalArgumentException) {
            throw CommandFailure("invalid_params", "Use HH:mm and either a future date or weekdays 1-7.")
        }
    }

    fun execute(device: AlarmActions, name: String, params: JSONObject): JSONObject {
        val result = JSONObject()
        try {
            when (name) {
                "alarm.set" -> {
                    val alarm = device.save(parse(params, ZonedDateTime.now()))
                    result.put("time", alarm.time.toString())
                        .put("weekdays", JSONArray(alarm.days.map { it.value }.sorted()))
                        .put("date", alarm.date?.toString())
                        .put("next_at_ms", alarm.nextAt)
                }
                "alarm.ringing" -> {
                    val id = device.currentRingId()
                    result.put("ringing", id != null).put("ring_id", id)
                }
                "alarm.stop", "alarm.snooze" -> {
                    val snooze = name == "alarm.snooze"
                    if (!device.dismiss(params.optString("ring_id"), snooze)) {
                        throw CommandFailure("not_ringing", "That alarm is no longer ringing.")
                    }
                    result.put("snooze_minutes", if (snooze) 5 else 0)
                }
                else -> throw CommandFailure("unsupported", "Unknown alarm command.")
            }
        } catch (_: SecurityException) {
            throw CommandFailure("permission_required", "Allow alarms and reminders in Android Settings.")
        } catch (_: java.io.IOException) {
            throw CommandFailure("failed", "Could not save the alarm.")
        }
        return result
    }
}
