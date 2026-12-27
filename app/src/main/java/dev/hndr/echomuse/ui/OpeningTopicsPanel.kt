package dev.hndr.echomuse.ui

import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Color
import android.text.InputFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.FocusFinder
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.hndr.echomuse.R
import dev.hndr.echomuse.service.OpeningMode
import dev.hndr.echomuse.service.OpeningTopics
import dev.hndr.echomuse.service.TopicHours
import java.time.LocalTime

internal data class TopicEdit(val original: String?, val name: String, val message: String, val hours: TopicHours) {
    constructor(topics: OpeningTopics, original: String?) : this(
        original, original.orEmpty(), original?.let { topics.messages[it] }.orEmpty(),
        original?.let(topics::hoursFor) ?: TopicHours.ALL,
    )

    val action get() = if (original == null) "追加" else "変更"
}

internal data class HoursEdit(val topic: String, val value: TopicHours)

/** The back button discards only the top sheet. A call interrupts all three layers. */
internal data class TopicDraft(
    val topics: OpeningTopics,
    val edit: TopicEdit? = null,
    val hours: HoursEdit? = null,
    val managing: Boolean = false,
) {
    private val hoursChanged get() = hours != null && hours.value != (edit?.hours ?: topics.hoursFor(hours.topic))
    private val editChanged get() = edit != null && edit != TopicEdit(topics, edit.original)

    fun confirmBack(saved: OpeningTopics) = when {
        hours != null -> hoursChanged
        edit != null -> editChanged
        else -> !topics.sameSettings(saved)
    }

    fun hasChanges(saved: OpeningTopics) = hoursChanged || editChanged || !topics.sameSettings(saved)
}

internal class InterruptedTopicDrafts {
    private val pending = mutableMapOf<String, TopicDraft>()

    fun keep(key: String, saved: OpeningTopics, draft: TopicDraft) {
        if (draft.hasChanges(saved)) pending[key] = draft
    }

    fun resume(key: String) = pending.remove(key)

    companion object {
        fun restore(retained: Any?) = retained as? InterruptedTopicDrafts ?: InterruptedTopicDrafts()
    }
}

internal fun AlertDialog.Builder.showTopicDiscardDialog(discard: () -> Unit) =
    setTitle("変更を破棄しますか？")
        .setNegativeButton("編集を続ける", null)
        .setPositiveButton("破棄") { _, _ -> discard() }.showWithTouchSounds()

/** Edits a draft for one account. Saving never turns automatic posts on. */
@android.annotation.SuppressLint("ViewConstructor") // Only MainActivity supplies the retained drafts.
internal class OpeningTopicsPanel(
    context: Context,
    private val interrupted: InterruptedTopicDrafts,
) : FrameLayout(context) {
    private var account: String? = null
    private var saved = OpeningTopics()
    private var draft = OpeningTopics()
    private var onSave: ((OpeningTopics) -> Boolean)? = null
    private var dialog: android.app.Dialog? = null
    private val listPage = FrameLayout(context).apply { isFocusableInTouchMode = true }
    private var editor: FrameLayout? = null
    private var readEditor: (() -> TopicEdit)? = null
    private var hoursPanel: FrameLayout? = null
    private var readHours: (() -> HoursEdit)? = null
    private val grid = FrameLayout(context)
    private val scroll = ScrollView(context).apply { addView(grid) }
    private var managing = false
    private val title = context.label("", 27, true)
    private val switchPage = button("", SettingsButton.NAVIGATE) {
        managing = !managing
        scroll.scrollTo(0, 0)
        render()
    }
    private val add = button("＋ 話題を追加") { editTopic() }
    private val instructions = context.label("", 18).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(SettingsColors.muted)
    }
    private val hint = context.label("", 18).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        setTextColor(0xFFC2CEE5.toInt())
    }
    private val note = context.label("", 17).apply { setTextColor(0xFFC2CEE5.toInt()) }
    private val save: TextView = button(context.getString(R.string.dialog_save), SettingsButton.PRIMARY) {
        if (editor == null && hoursPanel == null && draft.valid) {
            if (saved.requiresReview || saved.hasUnreadableLegacySelection) {
                dialog = AlertDialog.Builder(context).setTitle(R.string.opening_topic_save_title)
                    .setMessage(if (saved.requiresReview) R.string.opening_topic_save_warning
                        else R.string.opening_topic_other_warning)
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .setPositiveButton(R.string.dialog_save) { _, _ -> saveDraft() }.showWithTouchSounds()
            } else saveDraft()
        }
    }

    private fun saveDraft() {
        // A chat can start before the next screen update reaches the panel.
        if (onSave?.invoke(draft) == true) close() else interrupt()
    }

    // Keep hardware keyboard and D-pad navigation inside the visible sheet.
    override fun focusSearch(focused: View, direction: Int): View {
        val page = hoursPanel ?: editor ?: listPage
        return FocusFinder.getInstance().findNextFocus(page, focused, direction) ?: focused
    }

    private val modes: Map<OpeningMode, TextView> = OpeningMode.entries.associateWith { mode ->
        button(mode.label) {
            draft = draft.copy(mode = mode)
            render()
        }
    }

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(0xFF11172E.toInt())
        place(listPage, 0, 0, 960, 480)
        listPage.place(button(context.getString(R.string.settings_calls), SettingsButton.BACK) { back() }, 40, 19, 146, 52)
        listPage.place(title, 200, 19, 176, 52)
        listPage.place(switchPage, 408, 19, 177, 52)
        listPage.place(add, 602, 19, 177, 52)
        listPage.place(instructions, 40, 81, 880, 66)
        listPage.place(save, 795, 19, 125, 52)
        listPage.place(modes.getValue(OpeningMode.FREE), 40, 91, 180, 46)
        listPage.place(modes.getValue(OpeningMode.RANDOM), 232, 91, 152, 46)
        listPage.place(modes.getValue(OpeningMode.FIXED), 396, 91, 90, 46)
        listPage.place(hint, 496, 81, 424, 66)
        listPage.place(scroll, 40, 154, 880, 262)
        listPage.place(note, 40, 424, 880, 46)
    }

    fun show(key: String, topics: OpeningTopics, enabled: Boolean, manage: Boolean, saveTopics: (OpeningTopics) -> Boolean) {
        account = key
        saved = topics
        val pending = interrupted.resume(key)
        managing = pending?.managing ?: manage
        draft = pending?.topics ?: topics
        onSave = saveTopics
        note.setText(when {
            topics.requiresReview -> R.string.opening_topic_paused
            enabled -> R.string.opening_topic_enabled
            else -> R.string.opening_topic_disabled
        })
        visibility = VISIBLE
        listPage.requestFocus()
        scroll.scrollTo(0, 0)
        render()
        if (pending?.edit != null) editTopic(input = pending.edit, pendingHours = pending.hours)
        else pending?.hours?.let { editListedHours(it.topic, it.value) }
    }

    private fun snapshot() = TopicDraft(draft, readEditor?.invoke(), readHours?.invoke(), managing)

    fun interrupt() {
        val key = account ?: return
        // Never apply or send unfinished text. Resume only for this account.
        interrupted.keep(key, saved, snapshot())
        close()
    }

    fun back() {
        if (!snapshot().confirmBack(saved)) return discardTop()
        dialog = AlertDialog.Builder(context).showTopicDiscardDialog(::discardTop)
    }

    private fun discardTop() {
        when {
            hoursPanel != null -> dismissHours()
            editor != null -> dismissEditor()
            else -> close()
        }
    }

    private fun dismissHours() {
        val sheet = hoursPanel ?: return
        removeView(sheet)
        hoursPanel = null
        readHours = null
        (editor ?: listPage).apply { visibility = VISIBLE; requestFocus() }
    }

    private fun dismissEditor() {
        editor?.let {
            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
            removeView(it)
            editor = null
            readEditor = null
            listPage.visibility = VISIBLE
            listPage.requestFocus()
        }
    }

    private fun close() {
        dialog?.dismiss()
        dialog = null
        dismissHours()
        dismissEditor()
        account = null
        onSave = null
        visibility = GONE
    }

    private fun button(
        name: String,
        role: SettingsButton = SettingsButton.ACTION,
        tap: () -> Unit,
    ) = context.label(name, 19, true).apply {
        styleButton(role)
        setOnClickListener { tap() }
    }

    // Keep decoration out of saved topic names and chat requests.
    private fun topicLabel(topic: String) = when (topic) {
        "おいしい話" -> "$topic 🍴"
        "恋の話" -> "$topic 💕"
        "映画や音楽" -> "$topic 🎬"
        OpeningTopics.NIGHT_TOPIC -> "$topic 🌙"
        else -> topic
    }

    private fun render() {
        title.text = if (managing) "話題の管理" else "開始時の話題"
        switchPage.text = if (managing) "開始時の話題" else "話題の管理"
        add.visibility = if (managing) VISIBLE else GONE
        instructions.visibility = add.visibility
        instructions.text = if (draft.valid) "追加した話題は「開始時の話題」で選べます。時間帯はカスタム抽選にだけ使います。"
            else "「開始時の話題」で別の話題か「Museにおまかせ」を選ぶと保存できます。"
        hint.visibility = if (managing) GONE else VISIBLE
        modes.forEach { (mode, view) ->
            view.visibility = hint.visibility
            view.selectSetting(draft.mode == mode)
        }
        save.isEnabled = draft.valid
        save.alpha = if (save.isEnabled) 1f else .45f
        hint.text = when (draft.mode) {
            OpeningMode.FREE -> "Muse が自由に話題を決めます。\n下から選ぶとカスタム抽選に切り替わります。"
            OpeningMode.RANDOM -> "選んだ候補のうち、今の時間に合うものから\n毎回1つ抽選します。（${draft.pool.size}件選択中）"
            OpeningMode.FIXED -> "毎回、選んだ1つの話題で始めます。\n時間帯の指定は適用されません。"
        }
        grid.removeAllViews()
        draft.choices.forEachIndexed { i, topic ->
            val chosen = !managing && draft.selected(topic)
            val tile = FrameLayout(context).apply {
                background = if (chosen) roundedBg(0x309AF4E3, 15f, mint, 2)
                    else roundedBg(0x12FFFFFF, 15f, 0x26FFFFFF, 1)
                val fixed = !managing && draft.mode == OpeningMode.FIXED
                val custom = managing && topic in draft.custom
                val choice = context.label(topicLabel(topic), 19, true).apply {
                    contentDescription = topic
                    isSelected = chosen
                    setTextColor(if (chosen) mint else Color.WHITE)
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPadding(15, 0, 6, 0)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setOnClickListener {
                        when {
                            custom -> editTopic(topic)
                            managing -> editListedHours(topic, draft.hoursFor(topic))
                            else -> {
                                draft = draft.toggle(topic)
                                render()
                            }
                        }
                    }
                }
                val right = if (fixed) 432 else 288
                place(choice, 0, 0, if (custom) right - 66 else right, 57)
                if (custom) {
                    place(context.label("編集", 17, true).apply {
                        setTextColor(SettingsColors.navigation)
                        contentDescription = "$topic を編集"
                        setOnClickListener { editTopic(topic) }
                    }, right - 66, 0, 66, 57)
                }
                if (!fixed) {
                    val hours = draft.hoursFor(topic)
                    val action = context.label(hours.label, 17, true).apply {
                        contentDescription = "$topic の時間帯　${hours.label}"
                        if (managing) {
                            setTextColor(SettingsColors.navigation)
                            background = roundedBg(0x5511172E, 12f)
                            setOnClickListener { editListedHours(topic, hours) }
                        } else {
                            setTextColor(SettingsColors.muted)
                            setOnClickListener { choice.performClick() }
                        }
                    }
                    place(action, 288, 6, 138, 45)
                }
            }
            grid.place(tile, i % 2 * 448, i / 2 * 68, 432, 57)
        }
    }

    private fun field(hintText: String, value: String) = EditText(context).apply {
        hint = hintText
        setText(value)
        setTextColor(Color.WHITE)
        setHintTextColor(0xFFA2B1CC.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 21f)
        setPadding(18, 8, 18, 8)
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        background = roundedBg(0xFF1C2942.toInt(), 14f, SettingsColors.navigationBorder, 1)
        setOnFocusChangeListener { _, focused ->
            background = roundedBg(0xFF1C2942.toInt(), 14f, if (focused) mint else SettingsColors.navigationBorder, 2)
        }
    }

    private fun editTopic(original: String? = null) = editTopic(TopicEdit(draft, original), null)

    private fun editTopic(input: TopicEdit, pendingHours: HoursEdit?) {
        val original = input.original
        val sheet = FrameLayout(context).apply {
            isClickable = true
            isFocusableInTouchMode = true
            setBackgroundColor(0xFF11172E.toInt())
        }
        listPage.visibility = INVISIBLE
        editor = sheet
        place(sheet, 0, 0, 960, 480)
        sheet.requestFocus()
        val name = field("例　旅の思い出（32文字まで）", input.name).apply {
            contentDescription = "表示名"
            filters = arrayOf(InputFilter.LengthFilter(OpeningTopics.MAX_LENGTH))
            setSingleLine()
            imeOptions = imeOptions or EditorInfo.IME_ACTION_NEXT
        }
        val message = field("空欄なら表示名を使った定型文を送ります", input.message).apply {
            contentDescription = "送信文（任意）"
            setSingleLine(false)
            gravity = Gravity.TOP or Gravity.START
            maxLines = 4
            isVerticalScrollBarEnabled = true
        }
        name.setOnEditorActionListener { _, action, _ ->
            action == EditorInfo.IME_ACTION_NEXT && message.requestFocus()
        }
        var window = input.hours
        readEditor = { TopicEdit(original, name.text.toString(), message.text.toString(), window) }
        sheet.place(button("話題", SettingsButton.BACK) { back() }, 40, 19, 114, 52)
        sheet.place(context.label("「${input.action}」を押してから、一覧で「保存」", 16).apply {
            setTextColor(SettingsColors.muted)
        }, 322, 19, 299, 52)
        sheet.place(context.label(if (original == null) "話題を追加" else "話題を編集", 27, true), 154, 19, 160, 52)
        if (original != null) {
            sheet.place(button("削除") { confirmRemoval(original) }.apply {
                setTextColor(0xFFFFA997.toInt())
            }, 638, 19, 124, 52)
        }
        sheet.place(button(input.action, SettingsButton.PRIMARY) {
            val topic = name.text.toString().trim()
            when {
                topic.isBlank() -> name.error = "表示名を入力してください"
                !OpeningTopics.fitsMessage(message.text.toString().trim()) ->
                    message.error = context.getString(R.string.opening_message_too_long)
                topic != original && topic in draft.choices ->
                    name.error = "この表示名は使用中です"
                else -> {
                    draft = draft.editCustom(original, topic, message.text.toString(), window)
                    dismissEditor()
                    render()
                    if (original == null) scroll.post { scroll.fullScroll(FOCUS_DOWN) }
                }
            }
        }, 784, 19, 136, 52)
        fun caption(text: String, y: Int) {
            sheet.place(context.label(text, 20, true).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL },
                40, y, 140, 54)
        }
        caption("表示名", 93)
        sheet.place(name, 186, 93, 512, 54)
        // Keep this action above the landscape IME, including while adjustPan
        // scrolls the last line of the message into view.
        sheet.place(button(context.getString(R.string.opening_hide_keyboard)) {
            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
            sheet.requestFocus()
        }, 712, 93, 208, 54)
        caption("送信文", 164)
        sheet.place(context.label("任意", 17).apply {
            setTextColor(SettingsColors.muted)
            gravity = Gravity.START
        }, 40, 205, 130, 32)
        sheet.place(message, 186, 164, 734, 116)
        sheet.place(context.label("この話題で始めると入力した文をそのまま送信し、履歴に残します。", 18).apply {
            setTextColor(SettingsColors.muted)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }, 186, 284, 734, 36)
        caption("抽選の時間帯", 340)
        val presets = listOf(TopicHours.ALL, TopicHours.MORNING, TopicHours.DAY, TopicHours.NIGHT)
        val choices = presets.map { context.label(it.label, 19, true) }
        val custom = context.label("", 19, true)
        fun refresh() {
            choices.forEachIndexed { i, view -> view.selectSetting(window == presets[i]) }
            custom.text = if (window in presets) "時刻を指定" else window.label
            custom.selectSetting(window !in presets)
        }
        choices.forEachIndexed { i, choice ->
            choice.setOnClickListener { window = presets[i]; refresh() }
            sheet.place(choice, 186 + i * 136, 340, 124, 54)
        }
        fun chooseHours(initial: TopicHours) {
            editHours(name.text.toString().trim().ifBlank { "新しい話題" }, initial) {
                window = it
                refresh()
            }
        }
        custom.setOnClickListener {
            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
            chooseHours(window)
        }
        sheet.place(custom, 730, 340, 190, 54)
        sheet.place(context.label("時間帯はカスタム抽選だけに適用されます。固定ではいつでも使えます。", 18).apply {
            setTextColor(SettingsColors.muted)
        }, 40, 413, 880, 48)
        refresh()
        pendingHours?.let { chooseHours(it.value) }
    }

    private fun confirmRemoval(topic: String) {
        dialog = AlertDialog.Builder(context).setTitle("「$topic」を削除しますか？")
            .setNegativeButton("キャンセル", null).setPositiveButton("削除") { _, _ ->
                draft = draft.remove(topic)
                if (!draft.valid) managing = false
                dismissEditor()
                render()
            }.showWithTouchSounds()
    }

    private fun editListedHours(topic: String, initial: TopicHours) {
        editHours(topic, initial) { window ->
            draft = draft.copy(hours = draft.hours + (topic to window))
            render()
        }
    }

    private fun editHours(topic: String, initial: TopicHours, applyHours: (TopicHours) -> Unit) {
        var value = initial
        readHours = { HoursEdit(topic, value) }
        val sheet = FrameLayout(context).apply {
            isClickable = true
            setBackgroundColor(0xFF11172E.toInt())
        }
        (editor ?: listPage).visibility = INVISIBLE
        hoursPanel = sheet
        sheet.isFocusableInTouchMode = true
        place(sheet, 0, 0, 960, 480)
        sheet.requestFocus()
        sheet.place(button("話題", SettingsButton.BACK) { back() }, 40, 22, 126, 52)
        sheet.place(context.label("「${topicLabel(topic)}」の時間帯", 25, true).apply {
            contentDescription = "「$topic」の時間帯"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, 174, 22, 590, 52)
        sheet.place(button("決定", SettingsButton.PRIMARY) {
            dismissHours()
            applyHours(value)
        }, 786, 22, 134, 52)
        val presets = listOf(TopicHours.ALL, TopicHours.MORNING, TopicHours.DAY, TopicHours.NIGHT)
        val choices = presets.map { context.label(it.label, 20, true) }
        val start = context.label("", 31, true)
        val end = context.label("", 31, true)
        val detail = context.label("", 19).apply { setTextColor(0xFFC2CEE5.toInt()) }
        fun refresh() {
            choices.forEachIndexed { i, view -> view.selectSetting(value == presets[i]) }
            start.text = value.start.toString()
            end.text = value.end.toString()
            detail.text = when {
                value.start == value.end -> "開始と終了が同じ場合は、終日候補に入ります。"
                value.start > value.end -> "翌日の ${value.end} まで候補に入ります。"
                else -> "${value.start} から ${value.end} まで候補に入ります。"
            }
        }
        choices.forEachIndexed { i, choice ->
            choice.setOnClickListener { value = presets[i]; refresh() }
            sheet.place(choice, 40 + i * 224, 110, 208, 56)
        }
        listOf(start, end).forEachIndexed { i, view ->
            val x = 171 + i * 350
            sheet.place(context.label(if (i == 0) "開始" else "終了", 19), x, 192, 268, 36)
            view.styleButton(SettingsButton.ACTION)
            view.setOnClickListener {
                val time = if (i == 0) value.start else value.end
                dialog = TimePickerDialog(context, { _, h, m ->
                    val updated = LocalTime.of(h, m)
                    value = if (i == 0) value.copy(start = updated) else value.copy(end = updated)
                    refresh()
                }, time.hour, time.minute, true).showWithTouchSounds()
            }
            sheet.place(view, x, 236, 268, 72)
        }
        sheet.place(context.label("〜", 25), 440, 236, 80, 72)
        sheet.place(detail, 40, 327, 880, 40)
        sheet.place(context.label("時間帯はカスタム抽選のときだけ使います。候補がない時間は話しかけません。", 19),
            40, 385, 880, 58)
        refresh()
    }
}
