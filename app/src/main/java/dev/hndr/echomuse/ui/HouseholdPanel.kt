package dev.hndr.echomuse.ui

import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import dev.hndr.echomuse.household.*
import dev.hndr.echomuse.service.*
import kotlinx.coroutines.*
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Native controls and portraits. No peer-supplied markup, network media or WebView bridge. */
@android.annotation.SuppressLint("ViewConstructor")
internal class HouseholdPanel(
    private val activity: Activity, private val scope: CoroutineScope, private val toast: (String) -> Unit,
    private val bitmap: () -> Bitmap?, private val hideSettings: () -> Unit,
) : FrameLayout(activity) {
    private val home = HouseholdController(activity, scope, ::draw, toast, ::animatePair, bitmap)
    private val runtime get() = EchoMuseRuntime
    private val state get() = runtime.state.value
    private val available by lazy { CallPreferences.available(context) }
    private val lilac = 0xFFCAB5FF.toInt()
    private var page = ""
    private var dialog: AlertDialog? = null
    private var mail: Job? = null
    private var listening = false
    private var mailboxStatus = ""
    private var anim: View? = null
    private var lastSession = ""
    private var lastReaction = -1
    private var showInvite = false
    private var previousMic = false
    private var active = false
    private var portrait: View? = null
    private var wasRinging = false
    val badge = FrameLayout(activity).apply {
        background = roundedBg(0xF21A2543.toInt(), 25f, 0x889AF4E3.toInt(), 1)
        visibility = GONE
        setOnClickListener { show() }
    }
    private val badgeLabel = context.label("", 16, true).apply { oneLine() }
    private val badgeImage = ImageView(activity).apply {
        outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        clipToOutline = true
    }
    private val dot = View(activity)
    val occupied get() = page.isNotEmpty() || home.busy || mail != null || home.incoming || dialog?.isShowing == true

    init {
        badge.place(badgeImage, 7, 5, 38, 38)
        badge.place(badgeLabel, 48, 0, 150, 48)
        badge.place(dot, 204, 18, 12, 12)
        visibility = GONE
    }

    fun attachPortrait(view: View) { portrait = view }

    private fun canInvite(st: EchoMuseUiState) = home.online && (st.effectiveStage == ScreenStage.CALL ||
        st.webChat?.let { it.duo == null && !it.household && !it.testOnly } == true)

    fun bind(st: EchoMuseUiState) {
        if (!available) return
        val changed = home.owner != st.pairedOwnerKey
        if (changed) { page = ""; dialog?.dismiss(); mail?.cancel() }
        home.bind(st)
        val invite = canInvite(st)
        val mic = st.hasMicPermission && !st.hardwareMicMuted
        val leaving = st.effectiveStage != ScreenStage.STANDBY && st.webChat?.household != true && page.isNotEmpty()
        if (leaving) {
            if (home.pairing) home.disconnect()
            page = ""
            dialog?.dismiss()
        }
        if (leaving || showInvite != invite || previousMic != mic || changed || active != home.busy) {
            showInvite = invite
            previousMic = mic
            draw()
        }
    }

    fun tick(idle: Boolean, alarm: Boolean) {
        if (!available) return
        if (alarm) {
            mail?.cancel()
            dialog?.dismiss()
            page = ""
        }
        home.tick(idle && !occupied, alarm)
        if (alarm && !wasRinging) draw()
        wasRinging = alarm
        if (home.enabled) updateBadge()
    }

    fun shutdown() {
        mail?.cancel()
        dialog?.dismiss()
        page = ""
        home.disconnect()
        draw()
    }

    private fun updateBadge() {
        badge.visibility = if (home.linked && home.enabled) VISIBLE else GONE
        if (badge.visibility != VISIBLE) return
        val count = home.book.inbox.unread(home.me)
        badgeImage.setImageBitmap(home.picture)
        badgeImage.background = roundedBg(if (home.picture == null) lilac else Color.WHITE, 19f)
        val label = when {
            count > 0 -> "伝言　${count}件"
            !home.online -> "再接続中"
            else -> home.otherName + " · " + home.peer.optString("life")
        }
        if (badgeLabel.text != label) badgeLabel.text = label
        dot.background = roundedBg(if (home.online) mint else Color.GRAY, 6f)
    }

    private fun animatePair(kind: String) {
        if (occupied || !home.enabled) return
        val target = portrait ?: return
        val direction = if (home.left) 1f else -1f
        val wave = if (kind == "nod") "うんうん" else if (kind == "ball") "●" else "やっほー"
        val bubble = context.label(wave, if (kind == "ball") 50 else 24, true).apply {
            setTextColor(mint)
            if (kind != "ball") background = roundedBg(0xEE1B2A48.toInt(), 30f)
        }
        anim?.let { removeView(it) }
        anim = bubble
        visibility = VISIBLE
        place(bubble, if (home.left) 760 else 40, 126, 160, 60)
        if (kind == "ball") {
            val offset = if (home.me == 0) 210f else -210f
            ObjectAnimator.ofFloat(bubble, TRANSLATION_X, 0f, direction * offset, 0f)
                .apply { duration = 1900; start() }
            ObjectAnimator.ofFloat(bubble, TRANSLATION_Y, 0f, -75f, 0f, 72f, 0f)
                .apply { duration = 1900; start() }
        }
        ObjectAnimator.ofFloat(target, ROTATION, 0f, 5f * direction, 0f, 4f * direction, 0f)
            .apply { duration = 1500; start() }
        postDelayed({ if (anim === bubble) { anim = null; draw() } }, 2300)
    }

    fun show() {
        if (!available || home.owner.isBlank()) return toast("先に Muse を登録してください。")
        hideSettings()
        page = "home"
        draw()
    }

    fun back(): Boolean {
        when {
            mail != null -> mail?.cancel()
            home.busy -> home.talk?.stop()
            home.incoming -> home.decline()
            page.isNotEmpty() -> {
                if (home.pairing) home.disconnect()
                page = if (page == "home") "" else "home"
            }
            else -> return false
        }
        draw()
        return true
    }

    private fun TextView.oneLine() {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun label(text: String, x: Int, y: Int, w: Int, h: Int, size: Int = 20,
                      color: Int = Color.WHITE, bold: Boolean = false, center: Boolean = false) =
        context.label(text, size, bold).apply {
            setTextColor(color)
            if (!center) gravity = Gravity.CENTER_VERTICAL or Gravity.START
            place(this, x, y, w, h)
        }

    private fun button(text: String, x: Int, y: Int, w: Int, actionColor: Int? = null, h: Int = 58,
                       click: () -> Unit) = label(text, x, y, w, h, 20, bold = true, center = true).apply {
        oneLine()
        setPadding(8, 0, 8, 0)
        background = if (actionColor != null) roundedBg(actionColor, h / 2f) else navigationBackground(18f)
        setTextColor(if (actionColor == null) SettingsColors.navigation else ink)
        setOnClickListener { click() }
    }

    private fun page(title: String) {
        label(title, 38, 18, 520, 60, 29, bold = true).oneLine()
        button(if (page == "home") "閉じる" else "戻る", 795, 20, 125, h = 54) { back() }
    }

    private fun go(next: String) { page = next; draw() }

    private fun face(mine: Boolean, x: Int, y: Int, size: Int, lit: Boolean): FrameLayout {
        val picture = if (mine) bitmap() else home.picture
        val name = if (mine) home.myName else home.otherName
        val tint = if (mine) mint else lilac
        val circle = FrameLayout(context).apply {
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            background = roundedBg(Color.WHITE, size / 2f)
            if (picture == null) place(context.label(name.take(1), size / 3, true).apply { setTextColor(ink) }, 0, 0, size, size)
            else place(ImageView(context).apply { setImageBitmap(picture); scaleType = ImageView.ScaleType.FIT_CENTER },
                8, 8, size - 16, size - 16)
            foreground = roundedBg(Color.TRANSPARENT, size / 2f, if (lit) tint else 0x6655638B, if (lit) 7 else 3)
        }
        place(circle, x, y, size, size)
        return circle
    }

    private fun draw() {
        if (activity.isDestroyed) return
        updateBadge()
        showInvite = canInvite(state)
        removeAllViews()
        active = home.busy
        if (active) page = ""
        val cover = active || page.isNotEmpty() || home.incoming || mail != null
        isClickable = cover
        background = if (cover) GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF18264A.toInt(), 0xFF101832.toInt(), 0xFF201B39.toInt())) else null
        visibility = if (cover || showInvite || anim != null) VISIBLE else GONE
        when {
            mail != null -> {
                label(if (listening) "話せます" else mailboxStatus, 36, 123, 888, 100, 28, mint, true, true)
                button("中止", 370, 306, 220) { mail?.cancel() }
            }
            active -> conversation(checkNotNull(home.talk))
            home.incoming -> {
                face(false, 403, 60, 154, true)
                label(home.otherName + " が呼んでいます", 40, 226, 880, 70, 26, bold = true, center = true)
                button("あとで", 225, 332, 235) { home.decline() }
                button("応答する", 500, 332, 235, mint) { home.start("呼び出し", privateSession = true) }
            }
            page == "home" -> mainPage()
            page == "options" -> options()
            page == "life" -> life()
            page == "topics" -> topics()
            page == "play" -> games()
            page.isNotEmpty() -> entries(page)
            showInvite -> button("もう1人を呼ぶ", 24, 18, 192, h = 50) { invite() }
            else -> anim?.let { addView(it) }
        }
    }

    private fun mainPage() {
        page("Muse同居モード")
        if (!home.linked) {
            label("2台の Echo Muse をつなぐ", 45, 112, 870, 52, 27, mint, true, true)
            if (home.code != null) {
                label("両方の画面でコードが同じことを確認してください", 40, 173, 880, 54, 20, center = true)
                label(home.code!!, 38, 220, 884, 74, 40, lilac, true, true)
                button("キャンセル", 221, 337, 236) { home.confirm(false); home.disconnect(); draw() }
                button("一致しています", 492, 337, 244, mint) { home.confirm(true) }
            } else {
                label("同じWi-Fiで、片方は「招待する」、もう片方は「参加する」を選びます。\n対談内容は双方のMuseに届きます。日中の雑談と訪問は設定で変更できます。", 35, 165, 890, 90, 19, center = true)
                label(home.status, 40, 254, 880, 50, 18, lilac, center = true)
                if (home.pairing) button("キャンセル", 357, 327, 246) { home.disconnect(); draw() }
                else if (home.preview) button("デモで2台をつなぐ", 325, 327, 310, mint) { home.simulate() }
                else {
                    button("招待する", 215, 327, 250, mint) { home.connect(true) }
                    button("参加する", 495, 327, 250) { home.connect(false) }
                }
            }
            return
        }
        val status = if (!home.enabled) "オフ" else if (!home.online) "再接続中" else home.status
        button(status, 598, 20, 180, if (home.online) mint else null, 54) { home.allow(!home.enabled) }
        face(true, 67, 120, 146, true)
        face(false, 239, 120, 146, home.online)
        label(home.myName, 45, 274, 190, 36, 21, mint, true, true).oneLine()
        label(home.otherName, 217, 274, 190, 36, 21, lilac, true, true).oneLine()
        val now = LocalDateTime.now()
        label(home.life.state(now.hour) + "　・　" + home.peer.optString("life", "接続待ち"), 40, 315, 378, 44,
            18, SettingsColors.muted, center = true)
        button("配置・交流", 42, 379, 172) { go("options") }
        button("生活リズム", 232, 379, 172) { go("life") }
        fun online(action: () -> Unit) { if (home.online) action() else toast("相手の接続を確認してください。") }
        button("キャラトーク", 452, 112, 223, mint) { online { go("topics") } }
        button("お出かけ", 693, 112, 224) { online { choose("お出かけ", listOf("遊びに行く", "遊びに来てもらう")) {
            home.start("お出かけ", "お互いの部屋に遊びに来たよ", 6, if (it == 0) home.me else 1-home.me)
        } } }
        button("思い出" + if (home.draft != null) " ●" else "", 452, 190, 223) { go("memory") }
        button("交換日記", 693, 190, 224) { go("diary") }
        val unread = home.book.inbox.unread(home.me)
        button(if (unread > 0) "伝言　$unread 件" else "伝言", 452, 268, 223) { go("mail") }
        button("呼び出す", 693, 268, 224) { online { home.ring(); go("") } }
        button("遊び・番組", 452, 346, 223) { online { go("play") } }
        button(if (home.muted) "静かにするを解除" else "静かにする", 693, 346, 224) { quiet() }
        val room = home.settings.optString("room", "お部屋")
        label("$room   /   " + home.settings.optString("place", "左") + "　　" + home.peer.optString("room"), 449, 415, 470, 41, 17, SettingsColors.muted, center = true).oneLine()
    }

    private fun buttonRow(y: Int, title: String, value: String, click: () -> Unit) {
        label(title, 42, y, 410, 52, 21)
        button(value, 478, y, 440, h = 52, click = click)
    }
    private fun switch(y: Int, title: String, key: String, default: Boolean = true) {
        val enabled = home.settings.optBoolean(key, default)
        buttonRow(y, title, if (enabled) "オン" else "オフ") { home.modify { put(key, !enabled) } }
    }
    private fun options() {
        page("配置・交流")
        val prefs = home.settings
        buttonRow(90, "部屋の名前", prefs.optString("room", "お部屋")) {
            input("部屋の名前", prefs.optString("room"), 14) { name -> home.modify { put("room", name) } }
        }
        buttonRow(151, "この端末の位置", prefs.optString("place", "左")) {
            val options = listOf("左", "右", "別室")
            choose("横並びの位置・別室", options) { home.position(options[it]) }
        }
        val choices = listOf("なし", "少なめ", "普通", "多め")
        buttonRow(212, "日中のおしゃべり", choices[prefs.optInt("frequency", 2)]) {
            choose("2台のうち少ない方に合わせます", choices) { home.modify { put("frequency", it) } }
        }
        switch(273, "無言の交流", "gestures")
        switch(334, "自動お出かけ（1日1回まで）", "visits")
        button("連携解除", 40, 402, 225, 0xFFFF9999.toInt(), 52) {
            confirm("この端末の連携を解除しますか？", "この端末の思い出・日記・伝言も削除します。もう1台の記録やMuse側の履歴は残ります。") {
                home.unpair(); go("home")
            }
        }
        label("「Hey Muse」は各端末の通話設定で切り替えます。", 301, 400, 615, 54, 18, SettingsColors.muted)
    }

    private fun hours(title: String, set: (Int, Int) -> Unit) {
        val times = (0..23).map { "%02d時".format(it) }
        choose("$title ・ 開始", times) { first ->
            choose("$title ・ 終了", times) { end ->
                if (first == end) toast("異なる時刻を選んでください。") else set(first, end)
            }
        }
    }

    private fun life() {
        page("生活リズム")
        val prefs = home.settings
        val rhythm = home.life
        val name = PresenceController.presets.entries.firstOrNull { it.value == rhythm }?.key ?: "カスタム"
        buttonRow(91, "起床・就寝", "$name　${rhythm.wake}時〜${rhythm.sleep}時") {
            val names = PresenceController.presets.keys.toList()
            choose("生活リズム", names + "カスタム") { i ->
                if (i == names.size) hours("起きている時間") { a, b -> home.modify { put("wake", a); put("sleep", b) } }
                else {
                    val item = PresenceController.presets.getValue(names[i])
                    home.modify { put("wake", item.wake); put("sleep", item.sleep) }
                }
            }
        }
        buttonRow(154, "自発的に交流できる時間", "${prefs.optInt("from", 8)}時〜${prefs.optInt("until", 22)}時") {
            hours("交流できる時間") { a, b -> home.modify { put("from", a); put("until", b) } }
        }
        switch(217, "朝のラジオ", "morning", false)
        switch(280, "夜のラジオ", "evening", false)
        switch(343, "季節と記念日の話題", "season", false)
        label("2台とも起きている時間に交流します。自動番組とイベントは両方でオンにしてください。",
            40, 411, 880, 54, 18, SettingsColors.muted, center = true)
    }

    private fun quiet() {
        if (home.muted) return home.modify { put("quiet", 0L) }
        choose("自動の交流をお休み", listOf("1時間", "3時間", "翌朝まで")) {
            val until = if (it == 2) LocalDate.now().plusDays(1).atTime(home.life.wake, 0)
                else LocalDateTime.now().plusHours(if (it == 0) 1 else 3)
            home.modify { put("quiet", until.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()) }
        }
    }

    private fun topics() {
        page("キャラトーク")
        face(true, 95, 121, 194, true)
        face(false, 275, 121, 194, true)
        label(home.myName + "　＋　" + home.otherName, 49, 328, 460, 55, 23, mint, true, true).oneLine()
        button("Museにおまかせ", 529, 108, 385, mint) { home.start("キャラトーク") }
        button("話題を選ぶ", 529, 182, 385) {
            val titles = OpeningTopics.presets
            choose("話題を選ぶ", titles) { home.start("キャラトーク", titles[it]) }
        }
        button("話題を入力", 529, 256, 385) {
            input("話題を入力", "", 32) { home.start("キャラトーク", it, privateSession = true) }
        }
        button("前回の続き", 529, 330, 385) { home.start("キャラトーク", resume = true) }
            .apply { isEnabled = home.canResume; alpha = if (isEnabled) 1f else .45f }
        label("「聞くだけ」で開始します。参加時の録音は次の話者、文字起こしは両方のMuseに届きます。",
            23, 401, 914, 60, 17, SettingsColors.muted, center = true)
    }

    private fun games() {
        page("遊び・番組")
        label("ふたりの答えを同時に公開します", 44, 94, 850, 53, 21, mint)
        for ((i, title) in listOf("じゃんけん", "クイズ", "大喜利").withIndex()) {
            button(title, 42 + 298 * i, 154, 278) {
                if (i == 0) home.start(title, game = true)
                else input("お題を入力", "", 64) { home.start(title, it, game = true) }
            }
        }
        label("ふたりのラジオ", 44, 248, 850, 53, 21, mint)
        button("朝の番組", 42, 306, 420) { home.start("朝のラジオ", "おはよう。今日楽しみなことを語る朝の番組", 8) }
        button("夜の番組", 492, 306, 420) { home.start("夜のラジオ", "今日を振り返り、明日を楽しみにする夜の番組", 8) }
        label("個人の予定やカレンダーは共有しません。", 42, 382, 872, 68, 18, SettingsColors.muted)
    }

    private fun confirm(title: String, body: String, ok: () -> Unit) {
        dialog = AlertDialog.Builder(context).setTitle(title).setMessage(body)
            .setNegativeButton("キャンセル", null).setPositiveButton("決定") { _, _ -> ok() }.showWithTouchSounds()
    }
    private fun choose(title: String, items: List<String>, ok: (Int) -> Unit) {
        dialog = AlertDialog.Builder(context).setTitle(title)
            .setItems(items.toTypedArray()) { _, i -> ok(i) }.showWithTouchSounds()
    }
    private fun input(title: String, original: String, size: Int = 240, ok: (String) -> Unit) {
        val input = EditText(context).apply {
            maxLines = 4
            filters = arrayOf(InputFilter.LengthFilter(size))
            setText(original)
        }
        dialog = AlertDialog.Builder(context).setTitle(title).setView(input)
            .setNegativeButton("キャンセル", null).setPositiveButton("確認") { _, _ ->
                val body = input.text.toString().trim()
                if (body.isNotEmpty()) ok(body)
            }.showWithTouchSounds()
    }

    private fun invite() {
        val current = state
        if (!home.online) return toast("相手の接続を確認してください。")
        confirm("もう1人を呼ぶ", "現在の会話を終了して、ここから2台で新しく話します。これまでの会話は共有しません。") {
            if (current.pairedOwnerKey != home.owner || current.webChat !== state.webChat) return@confirm
            if (current.webChat != null) runtime.endWebChat(current.webChat) else runtime.hangupCall("household")
            val owner = home.owner
            scope.launch {
                val ready = withTimeoutOrNull(12_000) {
                    while (!activity.hasWindowFocus() || state.effectiveStage != ScreenStage.STANDBY || !runtime.householdReady(owner)) delay(200)
                    true
                }
                if (ready == true && owner == home.owner && activity.hasWindowFocus()) home.start("3人の会話", privateSession = true)
                else toast("通話終了後にキャラトークを開いてください。")
            }
        }
    }

    private fun entries(kind: String) {
        val memory = kind == "memory"
        val inbox = kind == "mail"
        page(if (memory) "ふたりの思い出" else if (inbox) "伝言" else "交換日記")
        if (memory) {
            if (home.draft != null) button("前回を残す", 338, 20, 154, mint, 54) {
                input("残す内容を確認", home.draft.orEmpty()) {
                    home.edit("memory", "add", it); home.forgetDraft()
                }
            }
            button("全削除", 510, 20, 130, h = 54) {
                confirm("思い出を全削除", "2台の思い出を削除します。Muse側の履歴は残ります。") { home.edit(kind, "clear") }
            }
        } else if (inbox) button("声で入力", 440, 20, 160, h = 54) {
            confirm("声で伝言を入力", "文字起こし用にこの端末のMuseに録音を送ります。送信前に文面を確認できます。") { mailAction(null) }
        }
        button(if (inbox) "新規伝言" else "書き込む", 652, 20, 131, mint, 54) {
            if (inbox) compose("") else input("ふたりに残す内容", "") { home.edit(kind, "add", it) }
        }
        val hint = when (kind) {
            "mail" -> "受け取った伝言を選んで読み上げ・返信できます。"
            "memory" -> "2人だけの会話は自動で記録。参加した回は選んで保存できます。"
            else -> "2人だけで話した日の記録です。あなたもコメントを残せます。"
        }
        label(hint, 40, 78, 880, 48, 18, SettingsColors.muted)
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val list = ScrollView(context).apply { addView(rows) }
        place(list, 40, 132, 880, 320)
        val entries = home.book.list(kind)
        if (entries.isEmpty()) label("まだ記録はありません", 40, 205, 880, 66, 22, center = true)
        for (entry in entries) {
            val mine = home.me == entry.author
            val date = Instant.ofEpochMilli(entry.time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("M/d  HH:mm"))
            val sender = if (mine) "送信" else "受信"
            val status = when {
                inbox -> sender + if (entry.read) "・既読" else "・未読"
                kind == "diary" -> (if (mine) home.myName else home.otherName).take(7)
                else -> ""
            }
            val row = FrameLayout(context).apply { background = navigationBackground(16f) }
            row.place(context.label("$date\n$status", 17, true).apply { setTextColor(mint) }, 6, 3, 161, 80)
            row.place(context.label(entry.body, 19).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }, 178, 0, 673, 87)
            row.setOnClickListener { details(entry) }
            rows.addView(row, LinearLayout.LayoutParams(872, 87).apply { bottomMargin = 10 })
        }
    }

    private fun details(entry: Entry) {
        val mail = entry.kind == "mail"
        val received = mail && entry.author != home.me
        if (received && !entry.read) home.edit("mail", "read", id = entry.id)
        val options = AlertDialog.Builder(context).setMessage(entry.body)
            .setNegativeButton("削除") { _, _ ->
                confirm("両方の端末から削除", entry.body) { home.edit(entry.kind, "delete", id = entry.id) }
            }
        if (received) {
            options.setNeutralButton("読み上げ") { _, _ -> mailAction(entry.body) }
            options.setPositiveButton("返信") { _, _ -> compose("") }
        } else if (!mail) options.setPositiveButton("編集") { _, _ ->
            input("内容を編集", entry.body) { home.edit(entry.kind, "edit", it, entry.id) }
        }
        dialog = options.showWithTouchSounds()
    }

    private fun compose(initial: String) = input("伝言の内容", initial) { text ->
        confirm("この内容で送りますか？", text) { home.edit("mail", "add", text) }
    }

    private fun mailAction(text: String?) {
        if (home.preview) return toast("デモでは音声を使用できません。")
        if (mail != null || !home.online) return
        val owner = home.owner
        mailboxStatus = if (text == null) "文字起こし中" else "伝言を読み上げています"
        mail = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val reply = householdMail(owner, text) { listening = it; draw() }
                if (text == null && home.owner == owner) compose(reply)
            } catch (e: Throwable) {
                if (e !is Exception && e !is LinkageError) throw e
                ensureActive()
                toast(if (text == null) "聞き取れませんでした。文字でも入力できます。" else "音声を確認できませんでした。")
            } finally {
                mail = null
                listening = false
                draw()
            }
        }
        mail?.start()
        draw()
    }

    private fun conversation(chat: HouseholdCoordinator) {
        val spec = chat.spec
        val away = chat.visitor == home.me
        val visiting = chat.visitor >= 0
        val game = spec.optBoolean("game")
        val local = chat.speaker == home.me
        val stage = when {
            chat.paused -> "一時停止中"
            home.device?.recording == true -> "録音中"
            home.device?.reading == true -> "字幕でお届け"
            away -> "お出かけ中"
            visiting || game || chat.phase == "話せます" -> chat.phase
            !local -> "聞いています"
            chat.phase == "再生中" -> "話しています"
            else -> chat.phase
        }
        label(spec.optString("kind"), 35, 18, 245, 54, 25, bold = true).oneLine()
        val joined = chat.joined == home.me
        label(when {
            visiting -> "あと ${chat.minutesLeft} 分"
            joined -> "参加中"
            chat.joined >= 0 -> "相手の部屋で参加中"
            else -> "聞くだけ"
        }, 36, 68, 241, 38, 17, SettingsColors.muted)
        label(stage, 677, 25, 245, 48, 22, if (local) mint else lilac, true, true).oneLine()
        val first = lastSession != spec.optString("session")
        if (first) { lastSession = spec.optString("session"); lastReaction = -1 }
        when {
            away -> {
                label("留守にしています", 240, 36, 480, 60, 30, lilac, true, true)
                label(home.otherName + " のところで遊んでいます", 240, 99, 480, 53, 20, center = true).oneLine()
                if (first) face(true, 425, 22, 137, true).animate().translationX(if (home.left) 600f else -600f)
                    .alpha(0f).setDuration(800).start()
            }
            visiting || game -> {
                face(true, 305, 20, 136, local || game)
                val guest = face(false, 510, 20, 136, !local || game)
                if (first && visiting) {
                    guest.translationX = if (home.left) 550f else -700f
                    guest.animate().translationX(0f).setDuration(850).start()
                }
            }
            else -> {
                val face = face(true, 392, 14, 166, local && !chat.paused)
                val shift = if (home.left) 28f else -28f
                if (!local && !home.separate) face.translationX = shift
                if (!local && chat.phase == "再生中" && !chat.paused && lastReaction != chat.lines.hashCode()) {
                    lastReaction = chat.lines.hashCode()
                    ObjectAnimator.ofFloat(face, TRANSLATION_Y, 0f, 9f, 0f, 7f, 0f).apply { duration = 900; start() }
                }
            }
        }
        val lines = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(lines) }
        place(scroll, 40, 193, 880, 177)
        if (chat.lines.isEmpty()) {
            label(spec.optString("topic").ifBlank { "ふたりの会話を準備しています…" }, 55, 240, 850, 72, 22,
                SettingsColors.muted, center = true)
        }
        for (line in chat.lines) {
            val mine = line.speaker == home.me
            val name = if (line.speaker < 0) "あなた" else spec.getJSONArray("names").getString(line.speaker)
            val row = LinearLayout(context)
            row.addView(context.label(name, 20, true).apply {
                oneLine(); setTextColor(if (line.speaker < 0) 0xFFFFDAAC.toInt() else if (mine) mint else lilac)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }, 160, 46)
            row.addView(context.label(line.text, 22).apply {
                setPadding(20, 7, 0, 7); gravity = Gravity.START; setLineSpacing(4f, 1f)
            }, 696, LayoutParams.WRAP_CONTENT)
            lines.addView(row)
        }
        scroll.post { scroll.fullScroll(FOCUS_DOWN) }
        val end = if (away) "呼び戻す" else if (visiting) "帰ってもらう" else "終了"
        button(end, 733, 388, 188, 0xFFFF9999.toInt(), 64) { chat.control("end") }
        if (game) {
            if (chat.lines.size == 2) button("もう一度", 40, 388, 202, mint, 64) {
                chat.stop()
                val kind = spec.getString("kind")
                home.start(kind, spec.optString("topic").substringAfter("一言で。"), game = true)
            }
            if (chat.phase == "せーの！") {
                button("こちらの勝ち", 260, 388, 207, h = 64) { chat.control("vote" + home.me) }
                button("相手の勝ち", 486, 388, 207, h = 64) { chat.control("vote" + (1 - home.me)) }
            }
            return
        }
        if (visiting) {
            button("10分延長", 38, 388, 190, mint, 64) { chat.control("extend") }
            button("戻って話す", 244, 388, 193, h = 64) {
                val owner = home.owner
                chat.stop()
                scope.launch {
                    delay((state.postHangupGuardUntilElapsedMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    if (activity.hasWindowFocus() && home.owner == owner && !occupied && !runtime.startSelectedCall())
                        toast("待機画面からもう一度お試しください。")
                }
            }
        } else {
            button(if (joined) "聞くだけに戻る" else if (previousMic) "参加する" else "マイクOFF",
                38, 388, 208, mint, 64) { chat.control(if (joined) "leave" else "join") }
                .apply { isEnabled = previousMic; alpha = if (isEnabled) 1f else .45f }
            if (joined && chat.phase == "再生中" && !chat.paused)
                button("割り込む", 262, 388, 172, h = 64) { chat.control("interrupt") }
        }
        button(if (chat.paused) "再開" else "一時停止", 454, 388, 168, h = 64) {
            chat.control(if (chat.paused) "resume" else "pause")
        }
    }
}
