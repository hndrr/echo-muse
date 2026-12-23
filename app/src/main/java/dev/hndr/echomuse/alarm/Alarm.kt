package dev.hndr.echomuse.alarm

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID

internal const val SNOOZE_MS = 5 * 60_000L
private val LATE_GRACE = Duration.ofMinutes(10)
private const val RING_LIMIT_MS = 10 * 60_000L

internal data class Alarm(
    val id: String,
    val time: LocalTime,
    val days: Set<DayOfWeek>,
    val date: LocalDate?,
    val nextAt: Long?,
    val snoozeAt: Long? = null,
    val ringingSince: Long? = null,
    val soundUri: String? = null,
) {
    val scheduledAt: Long? get() = listOfNotNull(nextAt, snoozeAt).minOrNull()
    val autoStopAt: Long? get() = ringingSince?.plus(RING_LIMIT_MS)
    val enabled: Boolean get() = scheduledAt != null || ringingSince != null

    // Advance the calendar schedule independently of the current ring and snooze.
    fun advance(now: ZonedDateTime): Alarm {
        val millis = now.toInstant().toEpochMilli()
        // Check the persisted ring even when no further alarm is scheduled.
        val active = ringingSince?.takeIf { it <= millis && millis - it < RING_LIMIT_MS }
        val cutoff = millis - LATE_GRACE.toMillis()
        // After several days offline the stored repeat can be old, but today's
        // occurrence may still fall inside the grace period.
        val occurrence = if (nextAt != null && nextAt <= cutoff && days.isNotEmpty()) {
            nextOccurrence(time, days, now.minus(LATE_GRACE))
        } else nextAt
        val due = listOfNotNull(occurrence, snoozeAt).any { it > cutoff && it <= millis }
        val next = when {
            occurrence == null || occurrence > millis -> occurrence
            days.isEmpty() -> null
            else -> nextOccurrence(time, days, now)
        }
        return copy(
            nextAt = next,
            snoozeAt = snoozeAt?.takeIf { it > millis },
            ringingSince = if (due) millis else active,
        )
    }

    fun dismiss(nowMillis: Long, snooze: Boolean): Alarm {
        if (ringingSince == null) return this
        return copy(ringingSince = null, snoozeAt = if (snooze) nowMillis + SNOOZE_MS else null)
    }

    fun reschedule(now: ZonedDateTime): Alarm {
        if (nextAt == null) return this
        // A repeat that is already due has not been handled yet. Let advance decide
        // whether it rings or is skipped before moving to the next occurrence.
        if (days.isNotEmpty() && nextAt <= now.toInstant().toEpochMilli()) return this
        val next = date?.atTime(time)?.atZone(now.zone)?.toInstant()?.toEpochMilli()
            ?: nextOccurrence(time, days, now)
        return copy(nextAt = next)
    }

    fun toJson() = JSONObject()
        .put("id", id)
        .put("time", time.toString())
        .put("days", JSONArray(days.map { it.value }.sorted()))
        .put("date", date?.toString())
        .put("nextAt", nextAt)
        .put("snoozeAt", snoozeAt)
        .put("ringingSince", ringingSince)
        .put("soundUri", soundUri)

    companion object {
        fun create(
            time: LocalTime,
            days: Set<DayOfWeek>,
            now: ZonedDateTime,
            date: LocalDate? = null,
            id: String = UUID.randomUUID().toString(),
            soundUri: String? = null,
        ): Alarm {
            require(time.second == 0 && time.nano == 0)
            require(date == null || days.isEmpty())
            val once = if (days.isEmpty()) {
                date ?: now.toLocalDate().let { today ->
                    if (today.atTime(time).atZone(now.zone).isAfter(now)) today else today.plusDays(1)
                }
            } else null
            val next = if (once != null) {
                val at = once.atTime(time).atZone(now.zone)
                require(at.isAfter(now))
                at.toInstant().toEpochMilli()
            } else nextOccurrence(time, days, now)
            return Alarm(id, time, days, once, next, soundUri = soundUri)
        }

        private fun nextOccurrence(time: LocalTime, days: Set<DayOfWeek>, now: ZonedDateTime): Long {
            val candidate = (0L..7L).asSequence()
                .map { now.toLocalDate().plusDays(it) }
                .filter { it.dayOfWeek in days }
                .map { it.atTime(time).atZone(now.zone) }
                .first { it.isAfter(now) }
            return candidate.toInstant().toEpochMilli()
        }

        fun fromJson(json: JSONObject): Alarm {
            val days = json.getJSONArray("days")
            return Alarm(
                id = json.getString("id"),
                time = LocalTime.parse(json.getString("time")),
                days = (0 until days.length()).map { DayOfWeek.of(days.getInt(it)) }.toSet(),
                date = if (json.has("date")) LocalDate.parse(json.getString("date")) else null,
                nextAt = if (json.has("nextAt")) json.getLong("nextAt") else null,
                snoozeAt = if (json.has("snoozeAt")) json.getLong("snoozeAt") else null,
                ringingSince = if (json.has("ringingSince")) json.getLong("ringingSince") else null,
                soundUri = if (json.has("soundUri")) json.getString("soundUri") else null,
            )
        }
    }
}

internal fun List<Alarm>.nextAutoStop(): Long? = mapNotNull { it.autoStopAt }.minOrNull()

// All alarms sounding together share the buttons. A delayed operation must never
// stop a newer ring, even when the same alarm sounds again after five minutes.
internal fun List<Alarm>.ringId(): String? = mapNotNull { alarm ->
    alarm.ringingSince?.let { "${alarm.id}@$it" }
}.joinToString(",").ifEmpty { null }

internal fun List<Alarm>.dismissRing(id: String, nowMillis: Long, snooze: Boolean): List<Alarm>? {
    if (ringId() != id) return null
    return map { it.dismiss(nowMillis, snooze) }
}
