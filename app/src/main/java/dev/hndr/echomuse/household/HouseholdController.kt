package dev.hndr.echomuse.household

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.hndr.echomuse.service.EchoMuseRuntime
import dev.hndr.echomuse.service.EchoMuseUiState
import dev.hndr.echomuse.service.ScreenStage
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.time.LocalDateTime
import java.time.MonthDay
import java.util.UUID

internal fun clearHousehold(context: Context, owner: String, scope: CoroutineScope? = null) {
    if (owner.isBlank()) return
    val name = "household-$owner"
    val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    val cleared = clearHousehold(prefs) { alias ->
        fun deleteKey() = runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
        // Account removal must finish before the pairing is forgotten. A
        // standalone unlink from the foreground screen can free its key on IO.
        if (scope == null) deleteKey() else scope.launch(Dispatchers.IO) { deleteKey() }
    }
    if (!cleared) context.deleteSharedPreferences(name)
}

internal fun clearHousehold(prefs: SharedPreferences, deleteKey: (String) -> Unit): Boolean {
    val alias: String?
    val cleared = synchronized(prefs) {
        alias = prefs.all["alias"] as? String
        // An asynchronous apply can lose the erase if the service exits on unpair.
        prefs.edit().clear().commit()
    }
    if (alias != null) deleteKey(alias)
    return cleared
}

// The control link may revoke the account on IO before Main sees the
// state change. A late sync or handshake must not repopulate cleared data.
internal fun SharedPreferences.updateHousehold(
    expectedAlias: String? = null, change: SharedPreferences.Editor.() -> Unit,
): Boolean = synchronized(this) {
    val alias = all["alias"] as? String ?: return false
    if (expectedAlias != null && alias != expectedAlias) return false
    edit().apply(change).apply()
    true
}

/** Foreground-only, bound to the selected pairing, with no remote access to device commands. */
internal class HouseholdController(
    private val context: Context, private val scope: CoroutineScope,
    private val changed: () -> Unit, private val message: (String) -> Unit,
    private val gesture: (String) -> Unit, private val avatar: () -> Bitmap?,
) {
    var owner = ""
        private set
    private lateinit var prefs: SharedPreferences
    private var discovery: PeerDiscovery? = null
    private var runner: Job? = null
    private var connection: PeerConnection? = null
    private var confirmation: CompletableDeferred<Boolean>? = null
    var code: String? = null
        private set
    var status = ""
        private set
    private var host = true
    val me get() = if (host) 0 else 1
    val linked get() = owner.isNotBlank() && (demo || prefs.contains("pin"))
    val enabled get() = linked && (demo || prefs.getBoolean("enabled", false))
    val pairing get() = !linked && runner?.isActive == true
    val online get() = (connection != null || demo) && peer.has("name")
    val busy get() = talk?.active == true
    var talk: HouseholdCoordinator? = null
        private set
    var device: HouseholdMuse? = null
        private set
    var peer = JSONObject()
        private set
    var picture: Bitmap? = null
        private set
    var settings = JSONObject()
        private set
    var book = SharedMemoryStore()
        private set
    private var scheduler = AmbientScheduler()
    private var standby = false
    private var lastProfile = ""
    private var lastSaved = ""
    private var wasMuted = false
    private var invited = false
    private var inviteDeadline = 0L
    var incoming = false
        private set
    var draft: String? = null
        private set
    private var demo = false
    private var demoPeer: HouseholdCoordinator? = null
    private var photoSent = false
    val myName get() = when {
        demo -> "アオイ"
        state.museName == state.bleName || state.museName.isBlank() -> "Muse"
        else -> state.museName.take(24)
    }
    val otherName get() = peer.optString("name", if (linked) prefs.getString("name", "相手") ?: "相手" else "相手")
    val left get() = settings.optString("place", "左") == "左"
    val separate get() = settings.optString("place") == "別室"
    // SharedPreferences updates memory before commit() finishes. Never publish
    // a key while the receiver is still writing it or rolling back a failed write.
    private val resumeKey get() = synchronized(prefs) { householdResumeKey(prefs.all, me) }
    val canResume get() = online && resumeKey.let { it == peer.optString("resume") && resumeSpeaker(it) != null }
    val life get() = PresenceController(settings.optInt("wake", 8), settings.optInt("sleep", 23))
    val muted get() = settings.optLong("quiet") > System.currentTimeMillis()
    val preview get() = EchoMuseRuntime.householdPreview
    private val state get() = EchoMuseRuntime.state.value

    fun bind(st: EchoMuseUiState) {
        val key = st.pairedOwnerKey.takeIf { st.isPaired } ?: ""
        if (key != owner) {
            disconnect()
            owner = key
            draft = null
            if (owner.isBlank()) {
                resetSharedData()
                return
            }
            prefs = context.getSharedPreferences("household-$owner", Context.MODE_PRIVATE)
            host = prefs.getBoolean("host", true)
            settings = JSONObject(prefs.getString("settings", "{}")!!)
            book = SharedMemoryStore(JSONObject(prefs.getString("book", "{}")!!))
            scheduler = AmbientScheduler(JSONObject(prefs.getString("schedule", "{}")!!))
            lastSaved = scheduler.state.toString()
        }
        if (owner.isBlank()) return
        if (busy && (st.webChat?.household != true || !st.linkConnected || st.suspendedVmId != null))
            talk?.stop(failed = true)
        val blocked = !st.hasMicPermission || st.hardwareMicMuted
        if (blocked && !wasMuted && busy) talk?.control("leave")
        wasMuted = blocked
        if (demo && !preview) disconnect()
    }

    fun modify(edit: JSONObject.() -> Unit) {
        settings.edit()
        if (!demo) prefs.updateHousehold { putString("settings", settings.toString()) }
        refresh()
        changed()
    }

    fun position(value: String) {
        modify { put("place", value) }
        send(Packet("place").set("place", when (value) { "左" -> "右"; "右" -> "左"; else -> "別室" }))
    }

    fun allow(on: Boolean) {
        if (demo) { disconnect(); changed(); return }
        prefs.updateHousehold { putBoolean("enabled", on) }
        if (on) connect(host) else disconnect()
        changed()
    }

    fun unpair() {
        if (demo) return allow(false)
        disconnect()
        clearHousehold(context, owner, scope)
        resetSharedData()
        changed()
    }

    private fun resetSharedData() {
        settings = JSONObject()
        book = SharedMemoryStore()
        draft = null
        scheduler = AmbientScheduler()
    }

    fun disconnect() {
        runner?.cancel()
        runner = null
        discovery?.stop()
        discovery = null
        confirmation?.complete(false)
        confirmation = null
        code = null
        connection?.close()
        disconnected()
        status = ""
    }

    private fun disconnected() {
        connection = null
        talk?.stop(notify = false, failed = true)
        demoPeer?.stop(notify = false, failed = true)
        demoPeer = null
        talk = null
        device = null
        peer = JSONObject()
        lastProfile = ""
        draft = null
        photoSent = false
        picture = null
        invited = false
        incoming = false
        if (demo) {
            demo = false
            book = SharedMemoryStore(JSONObject(prefs.getString("book", "{}")!!))
            settings = JSONObject(prefs.getString("settings", "{}")!!)
            host = prefs.getBoolean("host", true)
        }
    }

    fun confirm(yes: Boolean) { confirmation?.complete(yes) }

    fun connect(inviter: Boolean) {
        if (owner.isEmpty() || runner?.isActive == true || preview) return
        host = inviter
        val alias = synchronized(prefs) {
            if (!EchoMuseRuntime.selectedAccount().store.pairingMatchesOwner(owner)) return
            prefs.getString("alias", null) ?: ("muse-home-" + UUID.randomUUID()).also {
                prefs.edit().putString("alias", it).apply()
            }
        }
        val pairingPrefs = prefs
        val pair = PeerDiscovery(context) { pairingPrefs.getString("alias", null) == alias }
        discovery = pair
        runner = scope.launch {
            val start = android.os.SystemClock.elapsedRealtime()
            while (isActive && discovery === pair) {
                status = if (linked) "再接続中" else if (host) "相手の参加を待っています" else "招待を探しています"
                changed()
                try {
                    withContext(Dispatchers.IO) {
                        pair.connect(inviter, pairingPrefs.getString("id", null), alias, pairingPrefs.getString("pin", null),
                            confirm = { number ->
                                withContext(Dispatchers.Main.immediate) {
                                    val decision = CompletableDeferred<Boolean>()
                                    confirmation = decision
                                    code = number
                                    changed()
                                    try { decision.await() } finally {
                                        if (confirmation === decision) { confirmation = null; code = null; changed() }
                                    }
                                }
                            }) { key, id, link ->
                            withContext(Dispatchers.Main.immediate) {
                                check(discovery === pair && state.pairedOwnerKey == owner)
                                if (!linked) {
                                    check(prefs.updateHousehold(alias) {
                                        putString("id", id).putString("pin", key)
                                            .putBoolean("host", host).putBoolean("enabled", true)
                                            .putString("anniversary", MonthDay.now().toString())
                                    })
                                    modify { put("place", if (host) "左" else "右") }
                                }
                                connection = link
                                device = HouseholdMuse(owner, prefs, me, changed, message, ::completed, ::canEnter)
                                talk = HouseholdCoordinator(me, scope, device!!, ::send)
                                status = "接続中"
                                refresh()
                                if (host) sync()
                            }
                            link.run { p -> withContext(Dispatchers.Main.immediate) {
                                if (connection === link && state.pairedOwnerKey == owner) receive(p)
                            } }
                        }
                    }
                } catch (e: Exception) {
                    ensureActive()
                } finally {
                    if (discovery === pair) {
                        disconnected()
                        changed()
                    }
                }
                if (!linked && (android.os.SystemClock.elapsedRealtime() - start > 120_000 || !isActive)) break
                delay(3000)
            }
            if (discovery === pair) {
                status = "接続できません。同じWi-Fiを確認してください。"
                runner = null
                changed()
            }
        }
        changed()
    }

    private fun send(packet: Packet) {
        if (demo) {
            scope.launch { yield(); if (demo) demoPeer?.receive(packet) }
        } else connection?.send(packet)
    }

    private fun receive(p: Packet) {
        when (p.type) {
            "profile" -> {
                peer = p.json.getJSONObject("info")
                if (peer.optString("vm").isNotBlank() && peer.optString("vm") == vmTag()) {
                    allow(false)
                    message("2台で異なる Muse を選んでください。")
                    return
                }
                if (prefs.getString("name", null) != otherName) prefs.updateHousehold { putString("name", otherName) }
                if (host && prefs.contains(HouseholdCheckpoint.OFFER)) refresh()
                if (!host) {
                    val opposite = when (peer.optString("place")) { "左" -> "右"; "右" -> "左"; else -> "別室" }
                    if (settings.optString("place") != opposite) modify { put("place", opposite) }
                }
                changed()
            }
            "photo" -> p.bytes?.takeIf { it.size <= 128 * 1024 }?.let { bytes ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth in 1..256 && bounds.outHeight in 1..256) {
                    picture = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    changed()
                }
            }
            "place" -> if (host) modify { put("place", p.json.getString("place")) }
            "gesture" -> if (standby && quietAllowed() && settings.optBoolean("gestures", true)) gesture(p.json.getString("kind"))
            "ring" -> if (ready() && !muted && !state.nightDimEnabled) {
                incoming = true
                inviteDeadline = System.currentTimeMillis() + 30_000
                changed()
            } else send(Packet("decline"))
            "decline" -> message("相手は今、応答できません。")
            "sync" -> if (!host) {
                book = SharedMemoryStore(p.json.getJSONObject("book"))
                saveBook()
            }
            "edit" -> if (host) {
                book.change(1, p.json.getJSONObject("change"))
                sync()
            }
            "draft" -> { draft = p.json.optString("text").take(240).ifEmpty { null }; changed() }
            else -> talk?.receive(p)
        }
    }

    private fun vmTag() = EchoMuseRuntime.householdLink(owner)?.vmId?.let {
        UUID.nameUUIDFromBytes((prefs.getString("id", "") + it).toByteArray()).toString()
    } ?: ""

    private fun ready() = standby && !busy && !incoming && state.linkConnected &&
        state.suspendedVmId == null && state.effectiveStage == ScreenStage.STANDBY

    private fun quietAllowed(): Boolean {
        val hour = LocalDateTime.now().hour
        return !muted && !state.nightDimEnabled && life.state(hour) != "就寝中" &&
            PresenceController.active(hour, settings.optInt("from", 8), settings.optInt("until", 22))
    }

    private fun refresh() {
        if (connection == null) return
        // A profile may arrive before the old talk has finished stopping, or
        // before the local VM reconnects. The idle tick retries in either case.
        if (host && !busy && prefs.contains(HouseholdCheckpoint.OFFER) &&
            HouseholdCheckpoint.reconcile(prefs, peer.optString("resume"), EchoMuseRuntime.householdLink(owner)?.vmId))
            changed()
        val info = JSONObject().put("name", myName).put("room", settings.optString("room", "お部屋"))
            .put("place", settings.optString("place", if (host) "左" else "右"))
            .put("ready", ready()).put("auto", ready() && quietAllowed()).put("vm", vmTag())
            .put("resume", resumeKey).put("life", life.state(LocalDateTime.now().hour))
            .put("frequency", settings.optInt("frequency", 2)).put("visits", settings.optBoolean("visits", true))
            .put("gestures", settings.optBoolean("gestures", true))
            .put("season", settings.optBoolean("season"))
            .put("morning", settings.optBoolean("morning")).put("evening", settings.optBoolean("evening"))
        val encoded = info.toString()
        if (encoded != lastProfile) { send(Packet("profile").set("info", info)); lastProfile = encoded }
        if (!photoSent) avatar()?.let { bitmap ->
            photoSent = true
            val target = connection
            scope.launch {
                val jpeg = withContext(Dispatchers.Default) {
                    val out = ByteArrayOutputStream()
                    Bitmap.createScaledBitmap(bitmap, 192, 192, true).compress(Bitmap.CompressFormat.JPEG, 84, out)
                    out.toByteArray()
                }
                if (connection === target) send(Packet("photo").binary(jpeg))
            }
        }
    }

    fun tick(idle: Boolean, alarm: Boolean) {
        if (owner.isBlank()) return
        standby = idle && !alarm
        if (!enabled) return
        if (!demo && runner == null && !preview) connect(host)
        if (!online) { refresh(); return }
        if (alarm || state.pairedOwnerKey != owner || !state.linkConnected || state.suspendedVmId != null ||
            state.effectiveStage != ScreenStage.STANDBY && state.webChat?.household != true) {
            if (busy) talk?.stop(failed = true)
            if (incoming) decline()
        }
        if (incoming && System.currentTimeMillis() >= inviteDeadline) decline()
        refresh()
        val active = talk
        if (active?.active == true) {
            if (active.spec.optBoolean("auto") && !quietAllowed()) active.stop()
            else active.tick()
            return
        }
        if (!host || !ready() || !quietAllowed() || !peer.optBoolean("auto")) return
        val now = LocalDateTime.now()
        val effective = JSONObject(settings.toString())
            .put("frequency", minOf(settings.optInt("frequency", 2), peer.optInt("frequency", 2)))
            .put("anniversary", prefs.getString("anniversary", ""))
        for (slot in listOf("morning", "evening", "season")) effective.put(slot, settings.optBoolean(slot) && peer.optBoolean(slot))
        val event = scheduler.poll(now, effective, true, settings.optBoolean("gestures", true) && peer.optBoolean("gestures"),
            settings.optBoolean("visits", true) && peer.optBoolean("visits"))
        val saved = scheduler.state.toString()
        if (!demo && saved != lastSaved) {
            prefs.updateHousehold { putString("schedule", saved) }
            lastSaved = saved
        }
        if (event != null) when (event.type) {
            "visit" -> start("お出かけ", "遊びに来たよ", 6, visitor = (0..1).random(), auto = true)
            "radio", "ambient" -> start(if (event.type == "radio") "ラジオ" else "ひとこと", event.topic, event.turns, auto = true)
            else -> { gesture(event.type); send(Packet("gesture").set("kind", event.type)) }
        }
    }

    private fun canEnter(options: JSONObject): Boolean {
        val local = invited
        invited = false
        if (!online || busy || state.pairedOwnerKey != owner || (!local && !ready())) return false
        if (options.optBoolean("auto") && (!quietAllowed() ||
                options.optInt("turns") !in 4..10 ||
                settings.optInt("frequency", 2) == 0 && options.optString("kind") != "ラジオ" ||
                options.optInt("visitor", -1) >= 0 && !settings.optBoolean("visits", true))) return false
        val resume = options.optString("resume")
        if (resume.isNotEmpty() && (resume != resumeKey || resume != peer.optString("resume") ||
                resumeSpeaker(resume) != options.optInt("first", -1))) return false
        return options.optInt("visitor", -1) in -1..1 && options.optInt("turns") in 0..10 &&
            options.optInt("first") in 0..1 && options.getJSONArray("names").length() == 2
    }

    fun start(kind: String, topic: String = "", turns: Int = 0, visitor: Int = -1, auto: Boolean = false,
              resume: Boolean = false, privateSession: Boolean = false, game: Boolean = false) {
        if (!online || busy || owner != state.pairedOwnerKey) return message("相手の接続を確認してください。")
        val key = if (resume) resumeKey else ""
        val first = if (resume) {
            resumeSpeaker(key)?.takeIf { key == peer.optString("resume") }
                ?: return message("前回の対談を確認できません。新しく始めてください。")
        } else if (visitor >= 0) visitor else me
        val names = if (host) listOf(myName, otherName) else listOf(otherName, myName)
        val speakers = if (names[0] == names[1]) listOf(names[0] + " A", names[1] + " B") else names
        val title = if (game) "$kind。次のお題への答えだけを一言で。$topic" else topic
        val options = JSONObject().put("kind", kind).put("first", first).put("topic", title)
            .put("turns", turns).put("visitor", visitor).put("resume", key)
            .put("names", JSONArray(speakers)).put("auto", auto).put("game", game)
            .put("manual", !auto && !game && visitor < 0)
            .put("private", privateSession || game || (resume && prefs.getBoolean("participated", false)))
            .put("memories", if (game || privateSession) "" else book.related(topic).joinToString("\n"))
        invited = !auto
        incoming = false
        talk?.start(options)
        if (!host) scope.launch {
            delay(10_000)
            if (invited && !busy) { invited = false; message("相手の準備ができませんでした。") }
        }
    }

    fun ring() { send(Packet("ring")); message("相手を呼び出しました。") }
    fun decline() { incoming = false; send(Packet("decline")); changed() }

    private fun saveBook() {
        if (!demo) prefs.updateHousehold { putString("book", book.data.toString()) }
        changed()
    }
    private fun sync() {
        saveBook()
        if (!demo) send(Packet("sync").set("book", book.data))
    }
    fun edit(kind: String, action: String, text: String = "", id: String = UUID.randomUUID().toString()) {
        if (!online) return message("接続後に変更してください。")
        val change = SharedMemoryStore.edit(kind, action, text, id)
        if (host) { book.change(0, change); sync() } else send(Packet("edit").set("change", change))
    }
    fun forgetDraft() {
        draft = null
        if (!demo) send(Packet("draft"))
        changed()
    }

    private fun completed(spec: JSONObject, record: ConversationRecord) {
        val summary = record.summary(spec.optString("topic")) ?: return
        if (record.privateSession) {
            draft = summary
            if (!demo) send(Packet("draft").set("text", summary))
            message("「思い出」から今回の対談を選んで残せます。")
            return
        }
        edit("memory", "add", summary)
        val today = LocalDateTime.now().toLocalDate().toString()
        if (demo || prefs.getString("diaryDate", "") != today) {
            record.diary().forEachIndexed { i, text ->
                book.change((1 - record.lastSpeaker + i) % 2, SharedMemoryStore.edit("diary", "add", text))
            }
            if (!demo) prefs.updateHousehold { putString("diaryDate", today) }
            sync()
        }
    }

    /** Two isolated in-process participants for the debug UI. No LAN or real Muse traffic. */
    fun simulate() {
        if (!preview || linked || pairing) return
        demo = true
        host = true
        peer = JSONObject().put("name", "スミレ").put("room", "リビング").put("life", "活動中").put("ready", true)
        val demoDevice = DemoHouseholdDevice(owner, changed, ::completed)
        talk = HouseholdCoordinator(0, scope, demoDevice, ::send)
        demoPeer = HouseholdCoordinator(1, scope, DemoHouseholdDevice(null, {}, { _, _ -> }), { packet ->
            scope.launch { yield(); if (demo) talk?.receive(packet) }
        })
        status = "デモ接続"
        book = SharedMemoryStore()
        book.change(1, SharedMemoryStore.edit("mail", "add", "夕方になったら、一緒に散歩に行こうよ。"))
        changed()
    }
}

private class DemoHouseholdDevice(
    val owner: String?, val redraw: () -> Unit, val completed: (JSONObject, ConversationRecord) -> Unit,
) : HouseholdDevice {
    var chat: dev.hndr.echomuse.service.WebChatSession? = null
    override fun open(spec: JSONObject): Boolean {
        if (owner != null) chat = EchoMuseRuntime.startHousehold(owner) ?: return false
        return true
    }
    override fun close() { chat?.let { EchoMuseRuntime.endWebChat(it) }; chat = null }
    override fun render() = redraw()
    override fun mic(on: Boolean) {}
    override suspend fun generate(turn: Int, previous: String, transcript: String, note: HouseholdNote?): Packet {
        delay(750)
        val lines = listOf("風が気持ちいいね。少し散歩しない？", "いいね、川沿いの道を歩こうよ。", "帰りにパン屋さんにも寄りたいな。", "じゃあ、焼きたての時間に合わせよう。")
        return Packet("ack").set("text", lines[turn % lines.size])
    }
    override suspend fun play(index: Int, bytes: ByteArray?, captionMillis: Long) { delay(captionMillis) }
    override suspend fun clip(index: Int) = ByteArray(0)
    override suspend fun capture(seconds: Int): ByteArray? { delay(seconds * 1000L); return null }
    override suspend fun checkpoint(spec: JSONObject, next: Int, count: Int, participated: Boolean, prepare: Boolean) {}
    override fun markPrivate(spec: JSONObject) {}
    override fun finished(spec: JSONObject, record: ConversationRecord) = completed(spec, record)
    override fun error(text: String) {}
}
