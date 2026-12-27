package dev.hndr.echomuse.ui

import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.text.TextUtils
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import dev.hndr.echomuse.R
import dev.hndr.echomuse.service.CallPreferences
import dev.hndr.echomuse.service.DuoChatSession
import dev.hndr.echomuse.service.DuoThreads
import dev.hndr.echomuse.service.EchoMuseRuntime
import dev.hndr.echomuse.service.OpeningTopics
import dev.hndr.echomuse.service.PairingAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal suspend fun loadDuoThreads(directory: File, owners: List<String>, closing: Job?): DuoThreads? {
    closing?.join()
    return withContext(Dispatchers.IO) { DuoThreads.previous(directory, owners) }
}

private val talkDate = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss", Locale.JAPAN)

private fun DuoThreads.startLabel(zone: ZoneId = ZoneId.systemDefault()) =
    startedAt?.let { talkDate.format(Instant.ofEpochMilli(it).atZone(zone)) } ?: "開始日時不明"

internal fun DuoThreads.pickerLabel(zone: ZoneId = ZoneId.systemDefault()): String {
    // Stable for legacy entries, simultaneous starts and reversed account order.
    val tag = ids.min().take(6)
    val status = when {
        pending != null -> "送信結果を確認"
        !presented -> "返信を確認"
        else -> "続きを話す"
    }
    return "${startLabel(zone)}  #$tag　$status"
}

/** A one-shot choice. Does not modify the standby account or single-chat settings. */
@android.annotation.SuppressLint("ViewConstructor")
internal class DuoSetup(
    context: Context, private val scope: CoroutineScope, private val onOpenChange: (Boolean) -> Unit,
) : FrameLayout(context) {
    private var dialog: AlertDialog? = null
    private var owner = ""
    private var topic: String? = null
    private var continuing = false
    private var pair = emptyList<PairingAccount>()
    private var ids = emptyList<String>()
    private var previous: DuoThreads? = null
    private val portraits = List(2) { AccountAvatar(context, 134, animated = true) }
    private val labels = List(2) { context.label("", 23, true) }
    private val startButton = button("対談を始める") { start() }
    private val fresh = button("新しく始める") { select(false) }
    private val resume = button("前回の続き") { select(true) }
    // Keep the ordinary one-tap resume path after the user has cleaned up.
    private val singleTalk get() = previous?.takeIf { continuing && it.earlier == null && it.presented }
    private val subjectLabel = context.label("話題", 20, true)
    private val subject = button("") {
        if (!continuing) topics() else singleTalk?.let { confirmDelete(it, it.pickerLabel()) }
    }
    private val hint = context.label("", 17).apply { setTextColor(SettingsColors.muted) }

    init {
        isClickable = true
        visibility = GONE
        setBackgroundColor(0xFF11172E.toInt())
        place(context.label("キャラトーク", 30, true), 30, 20, 206, 54)
        place(button("閉じる") { close() }, 804, 20, 120, 54)
        place(context.label("＋", 30).apply { setTextColor(SettingsColors.muted) }, 201, 140, 48, 54)
        for (i in 0..1) {
            val x = 126 + 198 * i
            portraits[i].makeRound(if (i == 0) mint else lilac, 4)
            place(portraits[i], x - 67, 100, 134, 134)
            place(labels[i].apply {
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, x - 92, 242, 184, 38)
        }
        place(context.label("選択中", 19).apply { setTextColor(mint) }, 46, 290, 160, 52)
        place(button("相手を変更") { chooseGuest() }, 244, 290, 160, 52)
        place(context.label("会話", 20, true), 444, 109, 70, 60)
        place(fresh, 530, 109, 193, 60)
        place(resume, 735, 109, 183, 60)
        place(subjectLabel, 444, 198, 70, 60)
        place(subject, 530, 198, 388, 60)
        place(context.label("「聞くだけ」で始まります。途中で参加できます。", 18).apply {
            setTextColor(SettingsColors.muted)
        }, 434, 286, 496, 52)
        place(hint, 34, 365, 556, 86)
        place(startButton.apply {
            setTextColor(ink)
            background = roundedBg(mint, 34f)
        }, 626, 374, 292, 68)
    }

    private fun button(title: String, action: () -> Unit) = context.label(title, 21, true).apply {
        styleButton(SettingsButton.NAVIGATE)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setPadding(12, 0, 12, 0)
        setOnClickListener { action() }
    }

    fun open(current: PairingAccount, others: List<PairingAccount>) {
        owner = EchoMuseRuntime.state.value.pairedOwnerKey
        topic = null
        onOpenChange(true)
        visibility = VISIBLE
        setPair(current, others.first())
    }

    fun validFor(key: String) = pair.size == 2 && owner == key && pair.indices.all { pair[it].store.pairingMatchesOwner(ids[it]) }

    fun close() {
        dialog?.dismiss()
        dialog = null
        visibility = GONE
        pair = emptyList()
        onOpenChange(false)
    }

    private fun setPair(a: PairingAccount, b: PairingAccount) {
        val owners = listOf(a, b).map { it.store.loadPairing()?.pairingId ?: return close() }
        if (owners.first() != owner || owners.distinct().size != 2) return close()
        pair = listOf(a, b)
        ids = owners
        previous = null
        startButton.isEnabled = false
        startButton.alpha = .42f
        pair.forEachIndexed { i, account ->
            portraits[i].show(account, scope)
            labels[i].text = account.label().let { if (it == account.identity.bleName) "Muse" else it }
        }
        select(false)
        scope.launch {
            val saved = loadDuoThreads(context.filesDir, owners, EchoMuseRuntime.closingDuo)
            if (ids === owners && pair.isNotEmpty()) {
                previous = saved
                startButton.isEnabled = true
                startButton.alpha = 1f
                select(continuing)
            }
        }
    }

    private fun select(resuming: Boolean) {
        continuing = resuming
        val single = singleTalk
        startButton.text = when {
            single != null -> "対談を続ける"
            continuing -> "対談を選ぶ"
            else -> "対談を始める"
        }
        fresh.selectSetting(!resuming)
        resume.selectSetting(resuming)
        resume.isEnabled = previous != null
        resume.alpha = if (previous == null) .42f else 1f
        subjectLabel.text = if (single != null) "記録" else "話題"
        subject.isEnabled = !continuing || single != null
        subject.text = when {
            single != null -> "${single.startLabel()}　削除…"
            continuing -> "前の話題を続ける"
            else -> context.getString(R.string.duo_topic, topic ?: "Museにおまかせ")
        }
        subject.alpha = if (subject.isEnabled) 1f else .55f
        hint.text = "対談の内容は双方の履歴に残ります。\n参加時の録音は次の話者に、文字起こしは相手にも送ります。"
    }

    private fun chooseGuest() {
        val others = EchoMuseRuntime.otherAccounts()
        val options = others.map { "${it.label()}　${it.identity.bleName}" }.toTypedArray()
        dialog = AlertDialog.Builder(context).setTitle("対談の相手を選ぶ")
            .setItems(options) { _, i -> setPair(pair.first(), others[i]) }.showWithTouchSounds()
    }

    private fun topics() {
        val custom = CallPreferences(context).optionsFor(owner, side = true).topics.custom
        val options = listOf("Museにおまかせ", "＋ 話題を入力") + OpeningTopics.presets + custom
        dialog = AlertDialog.Builder(context).setTitle("話題を選ぶ")
            .setItems(options.toTypedArray()) { _, i ->
                if (i == 1) enterTopic() else {
                    topic = options[i].takeUnless { i == 0 }
                    select(false)
                }
            }.showWithTouchSounds()
    }

    private fun enterTopic() {
        val input = EditText(context).apply {
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(OpeningTopics.MAX_LENGTH))
            hint = "話題を入力（32文字まで）"
        }
        dialog = AlertDialog.Builder(context).setView(input).setNegativeButton("キャンセル", null)
            .setPositiveButton("決定") { _, _ ->
                topic = input.text.toString().trim().ifEmpty { null }
                select(false)
            }.showWithTouchSounds()
    }

    private fun start() {
        if (!validFor(EchoMuseRuntime.state.value.pairedOwnerKey)) return close()
        if (!continuing) return startWith(DuoThreads(ids))
        singleTalk?.let { return startWith(it) }
        chooseTalk()
    }

    private fun chooseTalk(deleting: Boolean = false) {
        val choices = previous?.choices ?: return
        val labels = choices.map { it.pickerLabel() }.toTypedArray()
        val builder = AlertDialog.Builder(context)
            .setTitle(if (deleting) "削除する記録を選ぶ" else "再開する対談を選ぶ（新しい順）")
            .setItems(labels) { _, i ->
                if (deleting) confirmDelete(choices[i], labels[i]) else startWith(choices[i])
            }
            .setNegativeButton("キャンセル", null)
        if (!deleting) builder.setNeutralButton("記録を削除…") { _, _ -> chooseTalk(deleting = true) }
        dialog = builder.showWithTouchSounds()
    }

    private fun confirmDelete(talk: DuoThreads, label: String) {
        val owners = ids
        dialog = AlertDialog.Builder(context).setTitle("この記録を削除しますか？")
            .setMessage("$label\nこの端末では再開できなくなります。双方の Muse の履歴は残ります。")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("削除") { _, _ ->
                if (ids !== owners || pair.isEmpty() || !validFor(EchoMuseRuntime.state.value.pairedOwnerKey))
                    return@setPositiveButton
                startButton.isEnabled = false
                scope.launch {
                    val (removed, saved) = withContext(Dispatchers.IO) {
                        val ok = runCatching { talk.delete(context.filesDir) }.getOrDefault(false)
                        ok to DuoThreads.previous(context.filesDir, owners)
                    }
                    if (ids !== owners || pair.isEmpty()) return@launch
                    previous = saved
                    startButton.isEnabled = true
                    select(continuing && saved != null)
                    val message = if (removed) "この端末の再開記録を削除しました。" else "記録を削除できませんでした。"
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }.showWithTouchSounds()
    }

    private fun startWith(threads: DuoThreads) {
        if (!validFor(EchoMuseRuntime.state.value.pairedOwnerKey) || threads.owners != ids) return close()
        val duo = DuoChatSession(pair, threads, context.filesDir, topic.takeUnless { continuing })
        if (EchoMuseRuntime.startDuo(duo)) close()
        else hint.setText(R.string.duo_connection_error)
    }

    private companion object { val lilac = 0xFFCAB5FF.toInt() }
}
