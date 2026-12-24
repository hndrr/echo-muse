package dev.hndr.echomuse.ui

import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Color
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.hndr.echomuse.service.OpeningMode
import dev.hndr.echomuse.service.OpeningTopics
import dev.hndr.echomuse.service.TopicHours
import java.time.LocalTime

/** Edits a draft for one account and destination. Saving never turns automatic posts on. */
internal class OpeningTopicsPanel(context: Context) : FrameLayout(context) {
    private var draft = OpeningTopics()
    private var onSave: ((OpeningTopics) -> Unit)? = null
    private var dialog: android.app.Dialog? = null
    private var hoursPanel: View? = null
    private val grid = FrameLayout(context)
    private val scroll = ScrollView(context).apply { addView(grid) }
    private val hint = context.label("", 18).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        setTextColor(0xFFC2CEE5.toInt())
    }
    private val note = context.label("", 17).apply { setTextColor(0xFFC2CEE5.toInt()) }
    private val save: TextView = button("保存") {
        if (draft.valid) {
            onSave?.invoke(draft)
            close()
        }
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
        place(button("‹  通話設定") { close() }, 40, 19, 146, 52)
        place(context.label("開始時の話題", 27, true), 200, 19, 176, 52)
        place(button("＋ 話題を追加") { editTopic() }, 602, 19, 177, 52)
        save.selectedStyle(true)
        place(save, 795, 19, 125, 52)
        place(modes.getValue(OpeningMode.FREE), 40, 91, 180, 46)
        place(modes.getValue(OpeningMode.RANDOM), 232, 91, 152, 46)
        place(modes.getValue(OpeningMode.FIXED), 396, 91, 90, 46)
        place(hint, 496, 81, 424, 66)
        place(scroll, 40, 154, 880, 262)
        place(note, 40, 424, 880, 46)
    }

    fun show(topics: OpeningTopics, enabled: Boolean, saveTopics: (OpeningTopics) -> Unit) {
        draft = topics
        onSave = saveTopics
        note.text = if (enabled) "開始時の話しかけはオンです。選ばれた話題の依頼文がチャット履歴に残ります。"
            else "開始時の話しかけはオフです。保存後、通話設定でオンにすると使えます。"
        visibility = VISIBLE
        scroll.scrollTo(0, 0)
        render()
    }

    fun back() {
        val panel = hoursPanel
        if (panel == null) close() else {
            removeView(panel)
            hoursPanel = null
        }
    }

    fun close() {
        dialog?.dismiss()
        dialog = null
        hoursPanel?.let { removeView(it) }
        hoursPanel = null
        onSave = null
        visibility = GONE
    }

    private fun button(name: String, tap: () -> Unit) = context.label(name, 19, true).apply {
        selectedStyle(false)
        setOnClickListener { tap() }
    }

    private fun TextView.selectedStyle(active: Boolean) {
        isSelected = active
        setTextColor(if (active) ink else mint)
        background = if (active) roundedBg(mint, 26f) else roundedBg(0x149AF4E3, 26f, 0x409AF4E3, 1)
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
        modes.forEach { (mode, view) -> view.selectedStyle(draft.mode == mode) }
        save.isEnabled = draft.valid
        save.alpha = if (save.isEnabled) 1f else .45f
        hint.text = when (draft.mode) {
            OpeningMode.FREE -> "Muse が自由に話題を決めます。\n下から選ぶとカスタム抽選に切り替わります。"
            OpeningMode.RANDOM -> "選んだ候補のうち、今の時間に合うものから\n毎回1つ抽選します。（${draft.pool.size}件選択中）"
            OpeningMode.FIXED -> "毎回、選んだ1つの話題で始めます。\n時間帯の指定は適用されません。"
        }
        grid.removeAllViews()
        (OpeningTopics.presets + draft.custom).forEachIndexed { i, topic ->
            val chosen = draft.selected(topic)
            val tile = FrameLayout(context).apply {
                background = if (chosen) roundedBg(0x309AF4E3, 15f, mint, 2)
                    else roundedBg(0x12FFFFFF, 15f, 0x26FFFFFF, 1)
                val fixed = draft.mode == OpeningMode.FIXED
                val choice = context.label(topicLabel(topic), 19, true).apply {
                    contentDescription = topic
                    isSelected = chosen
                    setTextColor(if (chosen) mint else Color.WHITE)
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPadding(15, 0, 6, 0)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setOnClickListener {
                        draft = draft.toggle(topic)
                        render()
                    }
                    if (topic in draft.custom) setOnLongClickListener {
                        editTopic(topic)
                        true
                    }
                }
                place(choice, 0, 0, if (fixed) 432 else 288, 57)
                if (!fixed) {
                    val hours = draft.hoursFor(topic)
                    val action = context.label("${hours.label}  ›", 17, true).apply {
                        setTextColor(if (hours == TopicHours.ALL) 0xFFCED9F1.toInt() else mint)
                        background = roundedBg(0x5511172E, 12f)
                        contentDescription = "$topic の時間帯　${hours.label}"
                        setOnClickListener { editHours(topic) }
                    }
                    place(action, 288, 6, 138, 45)
                }
            }
            grid.place(tile, i % 2 * 448, i / 2 * 68, 432, 57)
        }
    }

    private fun editTopic(original: String? = null) {
        val input = EditText(context).apply {
            hint = "話題を入力（32文字まで）"
            filters = arrayOf(InputFilter.LengthFilter(OpeningTopics.MAX_LENGTH))
            setSingleLine()
            if (original != null) {
                setText(original)
                setSelection(length())
            }
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val editor = AlertDialog.Builder(context)
            .setTitle(if (original == null) "話題を追加" else "話題を編集")
            .apply {
                if (original == null) setMessage("追加した話題は長押しで編集・削除できます。")
                else setNeutralButton("削除") { _, _ -> confirmRemoval(original) }
            }
            .setView(input).setNegativeButton("キャンセル", null)
            .setPositiveButton(if (original == null) "追加" else "変更", null).show()
        dialog = editor
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val topic = input.text.toString().trim()
            when {
                topic.isBlank() -> input.error = "話題を入力してください"
                topic == original -> editor.dismiss()
                topic in OpeningTopics.presets || topic in draft.custom -> input.error = "追加済みの話題です"
                else -> {
                    draft = if (original == null) draft.copy(custom = draft.custom + topic).toggle(topic)
                        else draft.rename(original, topic)
                    editor.dismiss()
                    render()
                    if (original == null) scroll.post { scroll.fullScroll(FOCUS_DOWN) }
                }
            }
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick() else false
        }
    }

    private fun confirmRemoval(topic: String) {
        dialog = AlertDialog.Builder(context).setTitle("「$topic」を削除しますか？")
            .setNegativeButton("キャンセル", null).setPositiveButton("削除") { _, _ ->
                draft = draft.remove(topic)
                render()
            }.show()
    }

    private fun editHours(topic: String) {
        var value = draft.hoursFor(topic)
        val sheet = FrameLayout(context).apply {
            isClickable = true
            setBackgroundColor(0xFF11172E.toInt())
        }
        hoursPanel = sheet
        place(sheet, 0, 0, 960, 480)
        sheet.place(button("‹  話題") { back() }, 40, 22, 126, 52)
        sheet.place(context.label("「${topicLabel(topic)}」の時間帯", 25, true).apply {
            contentDescription = "「$topic」の時間帯"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, 174, 22, 590, 52)
        sheet.place(button("決定") {
            draft = draft.copy(hours = draft.hours + (topic to value))
            back()
            render()
        }.apply { selectedStyle(true) }, 786, 22, 134, 52)
        val presets = listOf(TopicHours.ALL, TopicHours.MORNING, TopicHours.DAY, TopicHours.NIGHT)
        val choices = presets.map { context.label(it.label, 20, true) }
        val start = context.label("", 31, true)
        val end = context.label("", 31, true)
        val detail = context.label("", 19).apply { setTextColor(0xFFC2CEE5.toInt()) }
        fun refresh() {
            choices.forEachIndexed { i, view -> view.selectedStyle(value == presets[i]) }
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
            view.selectedStyle(false)
            view.setOnClickListener {
                val time = if (i == 0) value.start else value.end
                dialog = TimePickerDialog(context, { _, h, m ->
                    val updated = LocalTime.of(h, m)
                    value = if (i == 0) value.copy(start = updated) else value.copy(end = updated)
                    refresh()
                }, time.hour, time.minute, true).apply { show() }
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
