package dev.hndr.echomuse.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.hndr.echomuse.R
import dev.hndr.echomuse.service.EchoMuseUiState
import dev.hndr.echomuse.service.ScreenStage
import dev.hndr.echomuse.youtube.Playback
import dev.hndr.echomuse.youtube.Selection
import dev.hndr.echomuse.youtube.YouTubeLibrary
import dev.hndr.echomuse.youtube.aliasKey
import dev.hndr.echomuse.youtube.resolveSelection
import dev.hndr.echomuse.youtube.youtubeLink
import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class YouTubePanel(
    context: Context,
    private val canvasHeight: Int,
    private val changed: () -> Unit,
) : FrameLayout(context) {
    private var owner = ""
    private var generation = 0
    private var playing: Playback? = null
    private var screen: YouTubeScreen? = null
    private var dialog: AlertDialog? = null
    private var status: TextView? = null
    private val library get() = YouTubeLibrary(context, owner)
    val active get() = owner.isNotEmpty()
    val hasPlayer get() = playing != null

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(0xFF0D1323.toInt())
    }

    private fun clearScreen() {
        dialog?.dismiss()
        dialog = null
        screen?.release()
        screen = null
        status = null
        removeAllViews()
        setPadding(0, 0, 0, 0)
        visibility = GONE
    }

    fun close() {
        generation++
        clearScreen()
        owner = ""
        playing = null
    }

    fun back() {
        close()
        changed()
    }

    fun clock(value: String) { screen?.tick(value) }

    fun bind(st: EchoMuseUiState, createVideo: () -> TextureView): YouTubeScreen? {
        if (!active) return null
        if (!st.isPaired || owner != st.pairedOwnerKey || st.effectiveStage == ScreenStage.SETUP ||
            st.suspendedVmId != null || st.wakePauseId != null || st.webChat?.household == true) {
            close()
            return null
        }
        if (st.effectiveStage.isConversation) {
            if (playing == null) close() else if (screen != null) clearScreen()
            return null
        }
        val item = playing ?: return null
        return screen ?: YouTubeScreen(context, item, createVideo(), canvasHeight, ::back).also { view ->
            visibility = VISIBLE
            screen = view
            place(view, 0, 0, 960, canvasHeight)
            view.start()
        }
    }

    /** Called on the main dispatcher. Recheck the pairing, foreground and request after network I/O. */
    suspend fun command(name: String, params: JSONObject, key: String, valid: () -> Boolean): JSONObject? {
        if (name == "youtube.close") {
            close()
            changed()
            return JSONObject().put("result", "closed")
        }
        if (name == "youtube.play") {
            val ticket = ++generation
            val store = YouTubeLibrary(context, key)
            val saved = store.saved()
            val apiKey = store.apiKey
            val item = withContext(Dispatchers.IO) {
                resolveSelection(params, saved) { query, kind -> store.search(apiKey).find(query, kind) }
            }
            if (generation != ticket || !valid()) throw CommandFailure("cancelled", "Playback request superseded")
            select(key, item)
        } else {
            val item = playing ?: return null
            if (owner != key) throw CommandFailure("unpaired", "Pairing changed")
            when (name) {
                "media.now_playing" -> return JSONObject().put("package", context.packageName)
                    .put("state", item.state).put("title", item.title).put("artist", item.selection.channel)
                "media.play" -> item.play = true
                "media.pause" -> item.play = false
                "media.next" -> item.skip(1)
                "media.previous" -> item.skip(-1)
                else -> return null
            }
            generation++
            screen?.control(name)
        }
        return JSONObject().put("result", "queued").put("player", "YouTube")
    }

    private fun select(key: String, item: Selection) {
        generation++
        clearScreen()
        owner = key
        playing = Playback(item)
        changed()
    }

    // Registration and API setup live in Settings. Playback has only transport, volume and exit.
    fun showLibrary(key: String) {
        close()
        owner = key
        visibility = VISIBLE
        val margin = (canvasHeight - 480) / 2
        setPadding(0, margin, 0, margin)
        val ready = library.apiKey.isNotEmpty()
        place(ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, 0, 0, 960, 480)
        place(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xDB0D1323.toInt(), 0x050D1323))
        }, 0, 0, 960, 480)
        place(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x000D1323, 0x150D1323, 0xE90D1323.toInt(), 0xFF0D1323.toInt()))
        }, 0, 0, 960, 480)
        fun heading(title: String, size: Int) = context.label(title, size, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        place(heading("YouTube", 32), 40, 22, 300, 52)
        place(context.mediaIcon(R.drawable.ic_close, "閉じる", 10, 0x45041223, ::back), 872, 22, 52, 52)
        place(heading("「Hey Muse、朝のジャズをかけて」", 27), 28, 102, 680, 50)
        status = context.label(if (ready) "曲名や公開プレイリスト名で検索できます" else
            "検索キーを設定するか、リンクに呼び名を付けて登録します", 18).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(0xFFD3DFED.toInt())
            place(this, 40, 147, 670, 54)
        }
        place(context.label("リンクを登録", 20, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, 30f)
            setOnClickListener { addLink() }
        }, 40, 216, 184, 56)
        place(context.label(if (ready) "検索キーを変更" else "検索キーを設定", 19, true).apply {
            background = roundedBg(0x570B1427, 30f, 0x65FFFFFF, 1)
            setOnClickListener { editKey() }
        }, 240, 216, 194, 56)

        val saved = library.saved()
        place(heading("保存した名前", 21), 40, 308, 315, 42)
        if (saved.isEmpty()) {
            place(context.label("登録した動画やプレイリストがここに表示されます", 18).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(0xFFB5C7DD.toInt())
            }, 40, 361, 710, 50)
        } else {
            val list = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            saved.forEach { item ->
                val row = FrameLayout(context).apply {
                    background = roundedBg(0xFF1D2A40.toInt(), 16f)
                    setOnClickListener { select(owner, item) }
                }
                row.place(ImageView(context).apply {
                    setImageResource(R.drawable.ic_player_play)
                    setColorFilter(mint)
                }, 16, 22, 24, 24)
                row.place(heading(item.title, 19).apply {
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }, 54, 7, 172, 30)
                row.place(heading(item.kind.label, 14).apply { setTextColor(0xFFB5C7DD.toInt()) }, 54, 35, 172, 27)
                row.place(context.mediaIcon(R.drawable.ic_more, "登録を管理", 14) {
                    dialog = AlertDialog.Builder(context).setMessage("「" + item.title + "」を一覧から削除しますか？")
                        .setPositiveButton("削除") { _, _ -> library.remove(item.title); showLibrary(owner) }
                        .setNegativeButton("キャンセル", null).showWithTouchSounds()
                }, 228, 7, 54, 54)
                list.addView(row, LinearLayout.LayoutParams(282, 68).apply { marginEnd = 16 })
            }
            place(HorizontalScrollView(context).apply { addView(list) }, 40, 355, 890, 74)
        }
        place(context.label("YouTube 利用規約", 15).apply {
            setOnClickListener { link("https://www.youtube.com/t/terms") }
        }, 571, 430, 157, 48)
        place(context.label("Google プライバシー", 15).apply {
            setOnClickListener { link("https://policies.google.com/privacy") }
        }, 735, 430, 180, 48)
    }

    private fun link(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            status?.text = url
        }
    }

    private fun field(hint: String, limit: Int, secret: Boolean = false) = EditText(context).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            (if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else 0)
        isSingleLine = true
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        filters = arrayOf(InputFilter.LengthFilter(limit))
    }

    private fun form(vararg fields: EditText) = LinearLayout(context).apply {
        setPadding(24, 8, 24, 8)
        orientation = LinearLayout.VERTICAL
        fields.forEach { addView(it, LayoutParams.MATCH_PARENT, 60) }
    }

    private fun editKey() {
        val key = field("API キー", 160, true)
        val builder = AlertDialog.Builder(context).setTitle("YouTube 検索")
            .setMessage("YouTube Data API v3 のキーを端末に保存します。検索語は Google に送られます。")
            .setView(form(key))
            .setPositiveButton("保存", null).setNegativeButton("キャンセル", null)
        if (library.apiKey.isNotEmpty()) builder.setNeutralButton("キーを削除") { _, _ ->
            library.apiKey = ""
            showLibrary(owner)
        }
        val modal = builder.showWithTouchSounds()
        dialog = modal
        modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = key.text.toString().trim()
            if (!value.matches(Regex("[a-zA-Z0-9_-]{20,160}"))) {
                key.error = "API キーの形式を確認してください"
            } else {
                library.apiKey = value
                showLibrary(owner)
            }
        }
    }

    private fun addLink() {
        val url = field("YouTube の動画・プレイリストの URL", 2000)
        val name = field("声で呼び出す名前（例　朝のジャズ）", 60)
        val modal = AlertDialog.Builder(context).setTitle("リンクを登録")
            .setView(form(url, name)).setPositiveButton("登録", null)
            .setNegativeButton("キャンセル", null).showWithTouchSounds()
        dialog = modal
        modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val item = try {
                youtubeLink(url.text.toString().trim(), null)
            } catch (_: CommandFailure) { null }
            val alias = name.text.toString().trim()
            when {
                item == null -> url.error = "YouTube の共有リンクを確認してください"
                alias.isEmpty() || alias.contains("://") -> name.error = "呼び名を入力してください"
                library.saved().any { aliasKey(it.title) == aliasKey(alias) } -> name.error = "登録済みの名前です"
                else -> {
                    library.save(item, alias)
                    showLibrary(owner)
                }
            }
        }
    }
}
