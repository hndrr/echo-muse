package dev.hndr.echomuse.service

import dev.hndr.echomuse.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalTime
import kotlin.random.Random

internal enum class OpeningMode(val label: String) {
    FREE("Museにおまかせ"), RANDOM("カスタム抽選"), FIXED("固定")
}

/** Local wall clock. Include the start and exclude the end, even across midnight. */
internal data class TopicHours(val start: LocalTime, val end: LocalTime) {
    fun includes(now: LocalTime) = when {
        start == end -> true
        start < end -> now >= start && now < end
        else -> now >= start || now < end
    }

    val label get() = when {
        start == end -> "終日"
        this == NIGHT -> "夜のみ"
        this == MORNING -> "朝のみ"
        this == DAY -> "昼のみ"
        else -> "$start〜$end"
    }

    companion object {
        val ALL = TopicHours(LocalTime.MIDNIGHT, LocalTime.MIDNIGHT)
        val MORNING = TopicHours(LocalTime.of(5, 0), LocalTime.of(11, 0))
        val DAY = TopicHours(LocalTime.of(11, 0), LocalTime.of(18, 0))
        val NIGHT = TopicHours(LocalTime.of(18, 0), LocalTime.of(5, 0))
    }
}

internal data class OpeningTopics(
    val mode: OpeningMode = OpeningMode.FREE,
    val pool: List<String> = emptyList(),
    val fixed: String? = null,
    val custom: List<String> = emptyList(),
    val hours: Map<String, TopicHours> = emptyMap(),
    // Only Web chat reads these. The other conversation modes share names, never prompts.
    val messages: Map<String, String> = emptyMap(),
    // Derived on read. Only an explicit save may accept a replacement selection.
    val requiresReview: Boolean = false,
    // Saving replaces both legacy sources, even when the active selection is usable.
    val hasUnreadableLegacySelection: Boolean = false,
) {
    val choices get() = (presets + custom).distinct()

    val valid get() = when (mode) {
        OpeningMode.RANDOM -> pool.isNotEmpty()
        OpeningMode.FIXED -> fixed != null
        OpeningMode.FREE -> true
    }

    fun hoursFor(topic: String) = hours[topic] ?: if (topic == NIGHT_TOPIC) TopicHours.NIGHT else TopicHours.ALL

    fun sameSettings(other: OpeningTopics) =
        mode == other.mode && fixed == other.fixed && messages == other.messages &&
            pool.toSet() == other.pool.toSet() && custom.toSet() == other.custom.toSet() &&
            (hours.keys + other.hours.keys).all { topic ->
                // An unavailable preset could have been the old night preset. Don't guess its default.
                if (topic in presets || topic in custom) hoursFor(topic) == other.hoursFor(topic)
                else hours[topic] == other.hours[topic]
            }

    fun selected(topic: String) = when (mode) {
        OpeningMode.RANDOM -> topic in pool
        OpeningMode.FIXED -> topic == fixed
        OpeningMode.FREE -> false
    }

    fun toggle(topic: String): OpeningTopics = when (mode) {
        OpeningMode.FIXED -> copy(fixed = topic)
        OpeningMode.RANDOM -> copy(pool = if (topic in pool) pool - topic else pool + topic)
        OpeningMode.FREE -> copy(mode = OpeningMode.RANDOM, pool = (pool + topic).distinct())
    }

    fun remove(topic: String) = copy(custom = custom - topic, pool = pool - topic,
        fixed = fixed?.takeUnless { it == topic }, hours = hours - topic, messages = messages - topic)

    fun rename(old: String, name: String): OpeningTopics {
        require(old in custom && (name == old || name !in choices))
        fun replace(value: String) = if (value == old) name else value
        return copy(custom = custom.map(::replace), pool = pool.map(::replace),
            fixed = fixed?.let(::replace), hours = hours.mapKeys { replace(it.key) },
            messages = messages.mapKeys { replace(it.key) })
    }

    fun editCustom(original: String?, name: String, message: String, window: TopicHours): OpeningTopics {
        require(name.isNotBlank() && name.length <= MAX_LENGTH)
        require(name == original || name !in choices)
        val next = if (original == null) copy(custom = custom + name) else rename(original, name)
        return next.copy(
            messages = if (message.isBlank()) next.messages - name else next.messages + (name to message.trim()),
            hours = next.hours + (name to window),
        )
    }

    /** Keep the active thread's choices. Import the other library without opting its topics in. */
    fun includeCustomTopics(other: OpeningTopics): OpeningTopics {
        var result = this
        for (topic in other.custom) {
            val message = other.messages[topic]
            val time = other.hoursFor(topic)
            val same = message == result.messages[topic] && time == result.hoursFor(topic)
            if (topic in result.custom && same) continue
            var name = topic
            if (topic in result.custom || (!same && (topic in pool || topic == fixed || topic in hours))) {
                var index = 2
                do {
                    val suffix = " ($index)"
                    name = topic.take(MAX_LENGTH - suffix.length).trimEnd { it.isHighSurrogate() } + suffix
                    index++
                } while (name in result.choices || name in other.custom)
            }
            result = result.copy(
                custom = result.custom + name,
                hours = result.hours + (name to time),
                messages = if (message == null) result.messages else result.messages + (name to message),
            )
        }
        return result
    }

    fun eligible(now: LocalTime) = pool.filter { hoursFor(it).includes(now) }

    fun messageAt(now: LocalTime, random: Random = Random.Default): String? {
        if (requiresReview) return null
        val topic = when (mode) {
            OpeningMode.FREE -> return ChatInput.Invitation.START.message
            OpeningMode.FIXED -> fixed
            OpeningMode.RANDOM -> eligible(now).randomOrNull(random)
        } ?: return null // No eligible topic means no automatic post.
        messages[topic]?.let { return it }
        if (topic == NIGHT_TOPIC && BuildConfig.NIGHT_MESSAGE.isNotBlank()) return BuildConfig.NIGHT_MESSAGE
        return "「$topic」を話題に、そっちから短く話しかけて。"
    }

    fun encode(): String = JSONObject()
        .put("mode", mode.name).put("fixed", fixed).put("pool", JSONArray(pool))
        .put("custom", JSONArray(custom))
        .put("messages", JSONObject(messages))
        .put("hours", JSONObject().also { obj ->
            for ((topic, time) in hours) obj.put(topic, JSONArray(listOf(time.start.toString(), time.end.toString())))
        }).toString()

    companion object {
        const val NIGHT_TOPIC = BuildConfig.NIGHT_TOPIC
        const val MAX_LENGTH = 32

        // Leave room for event metadata in the SDK's 256 KiB receive buffer.
        private const val MESSAGE_BYTES = 240 * 1024
        fun fitsMessage(text: String) = text.length <= MESSAGE_BYTES &&
            JSONObject.quote(text).toByteArray(Charsets.UTF_8).size <= MESSAGE_BYTES
        val presets = listOf("ちょっといい話", "おいしい話", "恋の話", "もう大変！",
            "腹の立つ話", "映画や音楽", BuildConfig.EXTRA_TOPIC, NIGHT_TOPIC)

        private fun JSONArray.strings() = List(length()) { getString(it) }.distinct()

        private fun JSONArray.window() = TopicHours(LocalTime.parse(getString(0)), LocalTime.parse(getString(1)))

        fun sameLegacySettings(main: String?, side: String?, source: String): Boolean {
            if (main == side) return true
            if (main == null || side == null) return false
            val old = if (source.isEmpty()) null else runCatching { JSONObject(source) }.getOrNull()
            val defaults = buildMap {
                (old?.opt("extra") as? String)?.takeUnless { it in presets }?.let { put(it, TopicHours.ALL) }
                (old?.opt("night") as? String)?.let { put(it, TopicHours.NIGHT) }
            }
            // Compare before decode drops unavailable presets or falls back to an empty selection.
            return runCatching {
                readLegacy(main, defaults).sameSettings(readLegacy(side, defaults))
            }.getOrDefault(false)
        }

        private fun readLegacy(raw: String, defaults: Map<String, TopicHours>): OpeningTopics {
            val json = JSONObject(raw)
            val times = json.getJSONObject("hours")
            val messages = if (json.has("messages")) json.getJSONObject("messages") else JSONObject()
            fun name(value: Any) = (value as String).also { require(it.isNotBlank() && it.length <= MAX_LENGTH) }
            fun names(key: String) = json.getJSONArray(key).let { array ->
                List(array.length()) { name(array.get(it)) }
            }
            val custom = names("custom")
            return OpeningTopics(
                mode = OpeningMode.valueOf(json.getString("mode")),
                pool = names("pool"),
                fixed = if (json.isNull("fixed")) null else name(json.get("fixed")),
                custom = custom,
                hours = (defaults - custom.toSet()) + times.keys().asSequence().associateWith { topic ->
                    times.getJSONArray(topic).also { require(it.length() == 2) }.window()
                },
                messages = messages.keys().asSequence().associateWith { messages.get(it) as String },
            ).also { require(it.valid) }
        }

        // Run before decode filters out names missing from the public presets. Only migrate
        // destinations that used an old preset, and never replace a user's custom message.
        fun importPresets(raw: String, source: String): OpeningTopics? = runCatching {
            val json = JSONObject(raw)
            val data = JSONObject(source)
            val custom = json.getJSONArray("custom")
            val hours = json.getJSONObject("hours")
            val messages = json.optJSONObject("messages") ?: JSONObject()
            val extra = data.optString("extra")
            // A message-only override used the built-in night name in the old Personal build.
            val night = data.optString("night", NIGHT_TOPIC)
            val nightMessage = (data.opt("nightMessage") as? String).orEmpty()
            val existing = custom.strings()
            val names = listOf(extra, night).distinct().filter {
                it.isNotBlank() && it.length <= MAX_LENGTH && it !in existing &&
                    (it !in presets || (it == night && nightMessage.isNotBlank()))
            }
            val previous = json.getJSONArray("pool").strings() + json.optString("fixed")
            if (names.none { it in previous }) return@runCatching null
            names.forEach { name ->
                custom.put(name)
                if (name == night) {
                    if (!hours.has(name)) {
                        val window = TopicHours.NIGHT
                        hours.put(name, JSONArray(listOf(window.start.toString(), window.end.toString())))
                    }
                    if (nightMessage.isNotBlank()) messages.put(name, nightMessage)
                }
            }
            json.put("messages", messages)
            decode(json.toString()).takeIf { !it.requiresReview && it.custom.containsAll(names) }
        }.getOrNull()

        fun decode(raw: String?): OpeningTopics {
            if (raw == null) return OpeningTopics()
            return runCatching {
                val json = JSONObject(raw)
                // Presets can change between builds. Deduplicate choices, never drop a saved custom name.
                val custom = json.getJSONArray("custom").strings()
                require(custom.all { it.isNotBlank() && it.length <= MAX_LENGTH })
                val messages = json.optJSONObject("messages")
                val prompts = custom.mapNotNull { name ->
                    (messages?.opt(name) as? String)?.takeIf { it.isNotBlank() }?.let { name to it }
                }.toMap()
                val choices = presets.toSet() + custom
                val fixed = (json.opt("fixed") as? String)?.takeIf { it in choices }
                val originalPool = json.getJSONArray("pool").strings()
                val pool = originalPool.filter { it in choices }
                val times = json.getJSONObject("hours")
                val hours = choices.filter { times.has(it) }.associateWith { times.getJSONArray(it).window() }
                val saved = OpeningTopics(OpeningMode.valueOf(json.getString("mode")), pool, fixed, custom, hours, prompts)
                when {
                    !saved.valid -> saved.copy(mode = OpeningMode.FREE, requiresReview = true)
                    saved.mode == OpeningMode.RANDOM && pool != originalPool -> saved.copy(requiresReview = true)
                    else -> saved
                }
            }.getOrElse { OpeningTopics(requiresReview = true) }
        }
    }
}
