package dev.hndr.echomuse.household

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.MonthDay
import java.util.UUID
import kotlin.random.Random

// Both devices must agree on the session, completed turn and next speaker.
internal fun resumeSpeaker(key: String): Int? {
    val parts = key.split('/', limit = 4)
    if (parts.size != 3) return null
    val count = parts[1].toIntOrNull() ?: return null
    if (count <= 0 || count.toString() != parts[1]) return null
    if (runCatching { UUID.fromString(parts[0]).toString() }.getOrNull() != parts[0]) return null
    return when (parts[2]) {
        "0" -> 0
        "1" -> 1
        else -> null
    }
}

internal data class PresenceController(val wake: Int = 8, val sleep: Int = 23) {
    fun state(hour: Int): String {
        val awake = (hour - wake + 24) % 24
        val duration = (sleep - wake + 24) % 24
        return when {
            awake >= duration -> "就寝中"
            awake == duration - 1 -> "眠そう"
            awake == 0 || awake in 5..6 -> "のんびり"
            else -> "活動中"
        }
    }
    companion object {
        val presets = linkedMapOf("朝型" to PresenceController(6, 21), "普通" to PresenceController(),
            "夜型" to PresenceController(10, 2))
        fun active(hour: Int, from: Int, until: Int) = (hour - from + 24) % 24 < (until - from + 24) % 24
    }
}

internal data class AmbientEvent(val type: String, val topic: String = "", val turns: Int = 0)

/** Runs on the inviter. A date change or process restart must never replay missed events. */
internal class AmbientScheduler(val state: JSONObject = JSONObject(), private val random: Random = Random.Default) {
    private fun seasonalTopic(now: LocalDateTime, anniversary: String): String {
        val today = MonthDay.from(now).toString()
        return when (today) {
            anniversary -> "ふたりが同居を始めた記念日。これから一緒にしたいこと"
            "--01-01" -> "新年の挨拶と今年の抱負"
            "--03-03" -> "ひな祭りに食べたいおやつ"
            "--07-07" -> "七夕の短冊に書きたい願い事"
            "--10-31" -> "ハロウィンにふたりでしてみたい仮装"
            "--12-24", "--12-25" -> "クリスマスに贈りたいもの"
            "--12-31" -> "大みそかに振り返る今年の思い出"
            else -> when (now.monthValue) {
                in 3..5 -> "春の散歩で見つけたいもの"
                in 6..8 -> "夏の夕暮れの過ごし方"
                in 9..11 -> "秋にふたりで楽しみたいこと"
                else -> "冬に飲みたい温かい飲み物"
            }
        }
    }

    fun poll(now: LocalDateTime, settings: JSONObject, bothIdle: Boolean, gestures: Boolean, visit: Boolean): AmbientEvent? {
        if (!bothIdle) return null
        val date = now.toLocalDate().toString()
        val freq = settings.optInt("frequency", 2).coerceIn(0, 3)
        if (state.optString("date") != date) {
            state.put("date", date).put("count", 0).put("normal", random.nextInt(3, 6))
                .put("visited", false).put("morning", false).put("evening", false)
                .put("next", 0L).put("gesture", 0L)
        }
        val minute = now.toLocalDate().toEpochDay() * 1440 + now.hour * 60 + now.minute
        val next = state.optLong("next")
        if (next == 0L) {
            state.put("next", minute + random.nextInt(3, 11)).put("gesture", minute + random.nextInt(1, 4))
            return null
        }
        val count = state.optInt("count")
        val limit = listOf(0, 2, state.optInt("normal", 4), 8)[freq]
        val slot = when (now.hour) { in 6..10 -> "morning"; in 19..22 -> "evening"; else -> "" }
        if (minute >= next && slot.isNotEmpty() && settings.optBoolean(slot) && !state.optBoolean(slot)) {
            state.put(slot, true).put("next", minute + 90)
            val title = if (slot == "morning") "朝のラジオ。今日の楽しみを語る" else "夜のラジオ。今日を振り返る"
            return AmbientEvent("radio", title, 8)
        }
        if (minute >= next && count < limit) {
            state.put("count", count + 1).put("next", minute + random.nextInt(90, if (freq == 3) 106 else 151))
            val topic = when {
                count == 0 && settings.optBoolean("season") -> seasonalTopic(now, settings.optString("anniversary"))
                count == 0 && now.hour < 11 -> "おはようの挨拶と今日の楽しみ"
                now.hour >= 20 -> "おやすみの挨拶"
                else -> listOf("最近気になったこと", "今日の小さな楽しみ", "ふたりで行きたい場所", "のんびり世間話").random(random)
            }
            return AmbientEvent("ambient", topic, random.nextInt(2, 6) * 2)
        }
        if (minute >= state.optLong("gesture")) {
            state.put("gesture", minute + random.nextInt(12, 26))
            if (visit && freq > 0 && !state.optBoolean("visited") && now.hour in 10..17 && random.nextInt(5) == 0) {
                state.put("visited", true)
                return AmbientEvent("visit")
            }
            if (gestures) return AmbientEvent(listOf("ball", "nod", "wave").random(random))
        }
        return null
    }
}

internal data class Entry(val id: String, val kind: String, val author: Int, val body: String, val time: Long, val read: Boolean)

/** The inviter serializes edits. The other device receives a bounded snapshot on reconnect.
 * There are no chat logs, VM addresses, credentials or recordings in this data set. */
internal class SharedMemoryStore(private val book: JSONObject = JSONObject()) {
    val data: JSONObject get() = JSONObject(book.toString())
    val inbox = MessageInbox(this)

    fun list(kind: String): List<Entry> = book.keys().asSequence().mapNotNull { id ->
        val row = book.optJSONObject(id) ?: return@mapNotNull null
        if (row.optString("kind") != kind) return@mapNotNull null
        Entry(id, kind, row.getInt("author"), row.getString("text"), row.getLong("time"), row.optBoolean("read"))
    }.sortedByDescending { it.time }.toList()

    fun change(author: Int, action: JSONObject, now: Long = System.currentTimeMillis()) {
        val kind = action.optString("kind")
        require(kind in listOf("memory", "diary", "mail") && author in 0..1)
        val text = action.optString("text").trim().take(240)
        val id = action.optString("id")
        val row = book.optJSONObject(id)?.takeIf { it.optString("kind") == kind }
        when (action.optString("action")) {
            "add" -> {
                if (text.isBlank() || id.isEmpty() || book.has(id)) return
                require(UUID.fromString(id).toString() == id)
                book.put(id, JSONObject().put("kind", kind).put("author", author).put("text", text).put("time", now))
                list(kind).drop(48).forEach { book.remove(it.id) }
            }
            "read" -> if (kind == "mail" && row != null && row.getInt("author") != author) row.put("read", true)
            "edit" -> if (kind != "mail" && text.isNotEmpty()) row?.put("text", text)
            "delete" -> if (row != null) book.remove(id)
            "clear" -> if (kind == "memory") list(kind).forEach { book.remove(it.id) }
        }
    }

    fun related(topic: String): List<String> {
        val words = topic.windowed(2).filter { it.isNotBlank() }.distinct()
        return list("memory").sortedByDescending { item -> words.count { item.body.contains(it) } }
            .take(3).map { it.body }
    }

    companion object {
        fun edit(kind: String, action: String, text: String = "", id: String = UUID.randomUUID().toString()) =
            JSONObject().put("kind", kind).put("action", action).put("id", id).put("text", text)
    }
}

internal class MessageInbox(private val store: SharedMemoryStore) {
    fun unread(me: Int) = store.list("mail").count { it.author != me && !it.read }
}

internal class ConversationRecord {
    private val lines = ArrayDeque<String>()
    var privateSession = false
    var lastSpeaker = 0
        private set
    fun add(speaker: Int, name: String, text: String) {
        lastSpeaker = speaker
        lines.addLast(name.take(15) + "「" + text.lineSequence().first().take(60) + "」")
        while (lines.size > 2) lines.removeFirst()
    }

    fun diary(): List<String> = lines.toList()

    fun summary(topic: String): String? = if (lines.size < 2) null else
        (listOf(topic.take(36)) + lines).filter { it.isNotBlank() }.joinToString("　").take(240)
}
