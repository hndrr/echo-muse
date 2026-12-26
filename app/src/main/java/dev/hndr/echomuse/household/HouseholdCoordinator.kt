package dev.hndr.echomuse.household

import dev.hndr.echomuse.service.DuoProblem
import dev.hndr.echomuse.service.RecordingDiscarded
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.util.UUID

internal class HouseholdNote(val bytes: ByteArray, val local: Boolean, private val valid: () -> Boolean) {
    fun requireUpload(localAllowed: () -> Boolean) {
        if (!valid() || local && !localAllowed()) throw RecordingDiscarded()
    }
}

/** A participant never accepts a peer-supplied local VM ID, filename or chat ID. */
internal interface HouseholdDevice {
    fun open(spec: JSONObject): Boolean
    fun close()
    fun render()
    fun mic(on: Boolean)
    suspend fun generate(turn: Int, previous: String, transcript: String, note: HouseholdNote?): Packet
    suspend fun play(index: Int, bytes: ByteArray?, captionMillis: Long)
    suspend fun clip(index: Int): ByteArray
    suspend fun capture(seconds: Int): ByteArray?
    suspend fun checkpoint(spec: JSONObject, next: Int, count: Int, participated: Boolean, prepare: Boolean = false)
    fun markPrivate(spec: JSONObject)
    fun finished(spec: JSONObject, record: ConversationRecord)
    fun error(text: String)
}

internal data class Caption(val speaker: Int, val text: String)

/** Both ends run on the main dispatcher. Only the inviter advances the conversation.
 * Every remote operation has a single response and a sequence number. A lost response
 * terminates the session. Only an explicit pre-send discard permits another attempt. */
internal class HouseholdCoordinator(
    val me: Int, private val scope: CoroutineScope, private val device: HouseholdDevice,
    private val send: (Packet) -> Unit,
    private val gapMillis: Long = 300,
) {
    private val host get() = me == 0
    private var lifetime: Job? = null
    private var pending: CompletableDeferred<Packet>? = null
    private var serial = 0L
    private var lastRequest = 0L
    private var running = false
    private var media: Job? = null
    private var localNote: ByteArray? = null
    private var armed = false
    @Volatile private var captureVersion = 0L
    private var pendingPauses = 0
    private var interrupted = false
    private var skipTurn = -1
    private var turn = -1
    private var generated = -1
    private var record = ConversationRecord()
    private val hold = MutableStateFlow(false)
    private var secondsLeft = 0
    var spec = JSONObject()
        private set
    val lines = ArrayDeque<Caption>()
    val active get() = lifetime?.isActive == true
    val paused get() = hold.value
    val visitor get() = spec.optInt("visitor", -1)
    val minutesLeft get() = (secondsLeft + 59) / 60
    private val id get() = spec.optString("session")
    var joined = -1
        private set
    var speaker = 0
        private set
    var phase = ""
        private set

    fun tick() {
        if (!active || visitor < 0 || secondsLeft <= 0) return
        secondsLeft--
        if (host && secondsLeft == 0) stop()
        else if (secondsLeft % 60 == 0) device.render()
    }

    fun start(options: JSONObject) {
        if (active) return
        if (!host) {
            send(Packet("propose").set("options", options))
            return
        }
        val request = Packet("open").set("session", UUID.randomUUID().toString()).set("options", options)
        if (!open(request)) return device.error("今は対談を開始できません。")
        task {
            remote(request)
            drive()
        }
    }

    private fun open(request: Packet): Boolean {
        if (active) return false
        val options = request.json.getJSONObject("options").put("session", request.json.getString("session"))
        if (!device.open(options)) return false
        spec = options
        lifetime = SupervisorJob(scope.coroutineContext.job)
        lines.clear()
        record = ConversationRecord().also { it.privateSession = options.optBoolean("private") }
        joined = -1
        armed = false
        generated = -1
        turn = -1
        hold.value = false
        pendingPauses = 0
        secondsLeft = 600
        interrupted = false
        skipTurn = -1
        speaker = options.optInt("first", 0)
        phase = "準備中"
        device.render()
        return true
    }

    private fun task(block: suspend () -> Unit) {
        val session = lifetime ?: return
        CoroutineScope(scope.coroutineContext + session).launch {
            try { block() }
            catch (e: Throwable) {
                if (e !is Exception && e !is LinkageError) throw e
                if (session === lifetime && session.isActive) {
                    stop(failed = true)
                    device.error((e as? DuoProblem)?.explanation ?: "対談を中断しました。送信済みの発言は再送しません。")
                }
            }
        }
    }

    fun receive(p: Packet) {
        if (p.type == "propose" && host) {
            if (!active) start(p.json.getJSONObject("options"))
            return
        }
        val session = p.json.optString("session")
        if (p.type == "open" && !host && !active) {
            val number = p.json.getLong("seq")
            if (number <= lastRequest) return
            lastRequest = number
            if (!open(p)) {
                send(Packet("abort").set("session", session))
                return
            }
            send(Packet("ack").set("session", session).set("seq", number))
            return
        }
        if (!active || id != session) return
        when (p.type) {
            "end", "abort" -> {
                stop(notify = false, failed = p.type == "abort")
                if (p.type == "abort") device.error("相手が応答できないため終了しました。")
            }
            "ack" -> if (host && p.json.optLong("seq") == serial) pending?.complete(p)
            "request" -> if (host) applyControl(p.json.getString("action"), 1)
            "control" -> if (!host) applyControl(p.json.getString("action"), p.json.getInt("by"))
            else -> if (!host) {
                val number = p.json.getLong("seq")
                if (number <= lastRequest) return
                check(!running && number == lastRequest + 1)
                lastRequest = number
                running = true
                task {
                    val result = execute(p)
                    running = false
                    send(result.set("session", session).set("seq", number))
                }
            }
        }
    }

    fun control(action: String) {
        if (!active) return
        when (action) {
            "join" -> armed = true
            "leave" -> {
                armed = false
                localNote = null
                device.mic(false)
                if (phase == "話せます") media?.cancel()
            }
            "end" -> return stop()
        }
        if (!host && action == "pause") {
            // A generate already on the wire may arrive before our pause is echoed.
            pendingPauses++
            captureVersion++
            localNote = null
            if (phase == "話せます") media?.cancel()
        }
        if (!host && action == "leave" && joined == me) captureVersion++
        if (host) applyControl(action, 0)
        else send(Packet("request").set("action", action).set("session", id))
    }

    private fun applyControl(action: String, by: Int) {
        if (host) send(Packet("control").set("action", action).set("by", by).set("session", id))
        if (action == "pause" || action == "join" || action == "leave" && joined == by) {
            captureVersion++
            localNote = null
            if (phase == "話せます") media?.cancel()
        }
        when (action) {
            "join" -> {
                joined = by
                record.privateSession = true
                if (turn >= 0 && phase in listOf("再生中", "ひとやすみ", "話せます"))
                    device.markPrivate(spec)
                if (me != by) armed = false
                device.mic(by == me && armed)
            }
            "leave" -> if (by == joined) {
                joined = -1
                device.mic(false)
            }
            "pause" -> {
                if (!host && by == me && pendingPauses > 0) pendingPauses--
                hold.value = true
                media?.cancel()
                localNote = null
            }
            "resume" -> hold.value = false
            "vote0", "vote1" -> if (spec.optBoolean("game") && lines.size == 2 && phase == "せーの！") {
                phase = spec.getJSONArray("names").getString(action.last().digitToInt()) + "の勝ち"
            }
            "interrupt" -> if (joined == by && phase == "再生中") {
                interrupted = true
                skipTurn = turn
                media?.cancel()
            }
            "extend" -> if (visitor >= 0) secondsLeft += 600
        }
        device.render()
    }

    fun stop(notify: Boolean = true, failed: Boolean = false) {
        val current = lifetime ?: return
        lifetime = null
        current.cancel()
        pending?.cancel()
        pending = null
        running = false
        armed = false
        localNote = null
        device.mic(false)
        device.close()
        if (notify) send(Packet(if (failed) "abort" else "end").set("session", id))
        if (!failed && host) device.finished(spec, record)
        lines.clear()
        record = ConversationRecord()
        spec = JSONObject()
        device.render()
    }

    private suspend fun remote(p: Packet): Packet {
        check(pending == null)
        val answer = CompletableDeferred<Packet>()
        pending = answer
        send(p.set("session", id).set("seq", ++serial))
        return try { withTimeout(150_000) { answer.await() } }
        finally { if (pending === answer) pending = null }
    }

    private suspend fun call(who: Int, p: Packet): Packet {
        currentCoroutineContext().ensureActive()
        return if (who == me) execute(p) else remote(p)
    }

    private suspend fun both(p: Packet) {
        call(0, p)
        call(1, p)
    }

    private suspend fun drive() {
        if (spec.optBoolean("game")) {
            both(Packet("gameStart"))
            val answers = coroutineScope {
                (0..1).map { i -> async { call(i, Packet("answer")) } }.awaitAll()
            }
            both(Packet("reveal").set("left", answers[0].json.getString("text")).set("right", answers[1].json.getString("text")))
            awaitCancellation()
        }
        var previous = ""
        var transcript = ""
        var note: ByteArray? = null
        var noteFrom = -1
        var version = -1L
        val limit = spec.optInt("turns")
        var n = 0
        while (limit == 0 || n < limit) {
            hold.first { !it }
            val who = (spec.optInt("first") + n) % 2
            both(Packet("turn").set("turn", n).set("speaker", who))
            hold.first { !it }
            val validNote = noteFrom >= 0 && noteFrom == joined && version == captureVersion
            fun request() = Packet("generate").set("turn", n).set("previous", previous).set("transcript", transcript)
            var answer = call(who, request().set("local", validNote && noteFrom == who).binary(note.takeIf { validNote }))
            if (answer.json.optBoolean("recordingDiscardedBeforeSend")) {
                check(validNote)
                // A guest's pause request precedes its ack. Wait here, outside the remote timeout.
                hold.first { !it }
                answer = call(who, request())
            }
            previous = answer.json.getString("text")
            transcript = answer.json.optString("transcript")
            hold.first { !it }
            // Keep the host on the previous shared line until the guest has
            // durably accepted this one. A lost ACK is resolved via its profile.
            device.checkpoint(spec, 1 - who, n + 1, record.privateSession, prepare = true)
            hold.first { !it } // A pause can arrive during the host's disk write.
            val line = Packet("line").set("turn", n).set("text", previous).set("transcript", transcript)
            call(1, line)
            call(0, line)
            val player = if (who == visitor) 1 - who else who
            val count = answer.json.optInt("clips").coerceIn(0, 8)
            for (i in 0 until count.coerceAtLeast(1)) {
                if (skipTurn == n || paused) break
                val data = if (who != player && count > 0) call(who, Packet("clip").set("index", i)).bytes else null
                call(player, Packet("play").set("index", if (count == 0 || who != player && data == null) -1 else i).binary(data))
            }
            both(Packet("commit").set("turn", n))
            n++
            if (n == limit) break
            delay(gapMillis)
            hold.first { !it }
            note = null
            noteFrom = joined
            version = captureVersion
            if (noteFrom >= 0) {
                val hear = Packet("listen").set("seconds", if (interrupted) 7 else 3)
                note = call(noteFrom, hear.set("keep", noteFrom != who)).bytes
            }
        }
        if (visitor >= 0) awaitCancellation()
        stop()
    }

    private suspend fun interruptible(block: suspend () -> Unit) = coroutineScope {
        val task = launch { block() }
        media = task
        try { task.join() } finally { media = null }
    }

    private suspend fun execute(p: Packet): Packet {
        val j = p.json
        val ack = Packet("ack")
        when (p.type) {
            "gameStart" -> {
                phase = "回答を準備中"
                record.privateSession = true
            }
            "answer" -> {
                check(spec.optBoolean("game") && generated == -1)
                generated = 0
                val answer = if (spec.optString("kind") == "じゃんけん") listOf("グー", "チョキ", "パー").random()
                    else device.generate(0, "", "", null).json.getString("text")
                return ack.set("text", answer)
            }
            "reveal" -> {
                lines.addLast(Caption(0, j.getString("left")))
                lines.addLast(Caption(1, j.getString("right")))
                phase = if (spec.optString("kind") == "じゃんけん") {
                    val hands = listOf("グー", "チョキ", "パー")
                    val left = hands.indexOf(lines[0].text)
                    val right = hands.indexOf(lines[1].text)
                    if (left == right) "あいこ" else {
                        val winner = if ((left + 1) % 3 == right) 0 else 1
                        spec.getJSONArray("names").getString(winner) + "の勝ち"
                    }
                } else "せーの！"
            }
            "turn" -> {
                check(j.getInt("turn") == turn + 1)
                turn++
                speaker = j.getInt("speaker")
                check(speaker == (spec.optInt("first") + turn) % 2)
                phase = "考えています"
                interrupted = false
            }
            "generate" -> {
                check(speaker == me && generated < turn && j.getInt("turn") == turn)
                val local = j.optBoolean("local")
                if ((local || p.bytes != null) && (pendingPauses > 0 || paused)) {
                    localNote = null
                    return ack.set("recordingDiscardedBeforeSend", true)
                }
                val lastGenerated = generated
                generated = turn
                val bytes = if (local) localNote.takeIf { armed && joined == me } else p.bytes.takeIf { joined == 1 - me }
                localNote = null
                val version = captureVersion
                val note = bytes?.let { HouseholdNote(it, local) { version == captureVersion && !paused } }
                val previous = j.getString("previous")
                val transcript = j.getString("transcript")
                return try {
                    device.generate(turn, previous, transcript, note)
                } catch (e: RecordingDiscarded) {
                    if (note == null) throw e
                    generated = lastGenerated
                    ack.set("recordingDiscardedBeforeSend", true)
                }
            }
            "line" -> {
                check(j.getInt("turn") == turn && phase == "考えています")
                val text = j.getString("text")
                val privateAtWrite = record.privateSession
                device.checkpoint(spec, 1 - speaker, turn + 1, privateAtWrite)
                if (!privateAtWrite && record.privateSession) device.markPrivate(spec)
                val transcript = j.optString("transcript")
                if (transcript.isNotBlank()) lines.addLast(Caption(-1, transcript))
                lines.addLast(Caption(speaker, text))
                while (lines.size > 12) lines.removeFirst()
                record.add(speaker, spec.getJSONArray("names").getString(speaker), text)
                phase = "再生中"
            }
            "clip" -> {
                check(visitor == me && speaker == me)
                val bytes = try { device.clip(j.getInt("index")) }
                catch (e: Exception) { currentCoroutineContext().ensureActive(); null }
                return ack.binary(bytes)
            }
            "play" -> {
                check(if (visitor == speaker) me != speaker else me == speaker)
                check(phase == "再生中" && lines.last().speaker == speaker)
                val captionMillis = (lines.last().text.length * 140L).coerceIn(2500, 12_000)
                if (!paused && skipTurn != turn) interruptible { device.play(j.getInt("index"), p.bytes, captionMillis) }
            }
            "commit" -> {
                check(j.getInt("turn") == turn)
                phase = "ひとやすみ"
            }
            "listen" -> {
                if (joined != me || !armed || pendingPauses > 0 || paused || phase != "ひとやすみ") return ack
                val version = captureVersion
                phase = "話せます"
                device.render()
                var note: ByteArray? = null
                interruptible { note = device.capture(j.getInt("seconds").coerceIn(3, 7)) }
                if (armed && joined == me && !paused && captureVersion == version) {
                    if (j.getBoolean("keep")) localNote = note else return ack.binary(note)
                }
            }
            else -> error("Unknown household action")
        }
        device.render()
        return ack
    }
}
