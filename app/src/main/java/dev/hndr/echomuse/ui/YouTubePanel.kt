package dev.hndr.echomuse.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.SystemClock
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
import dev.hndr.echomuse.service.ConversationFailure
import dev.hndr.echomuse.service.EchoMuseRuntime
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
    private val uptimeMs: () -> Long = SystemClock::uptimeMillis,
    private val changed: () -> Unit,
) : FrameLayout(context) {
    private var owner = ""
    private var generation = 0
    private var playing: Playback? = null
    private var screen: YouTubeScreen? = null

    // A seen event survives iframe recreation. Its display deadline belongs to this screen only.
    private class Notice<T : Any>(private val text: (T, Boolean) -> String) {
        var seen: T? = null
        var expiresAt = 0L

        fun update(event: T?, now: Long) {
            if (event == seen) return
            seen = event
            expiresAt = if (event == null) 0L else now + 5_000L
        }

        fun message(short: Boolean) = if (expiresAt == 0L) null else seen?.let { text(it, short) }
    }

    private val pending = Notice<Long> { _, short ->
        context.getString(if (short) R.string.youtube_end_pending else R.string.error_end_call_pending)
    }
    private val suspension = Notice<String> { _, _ -> context.getString(R.string.suspended_title) }
    private val failure = Notice<ConversationFailure> { event, short ->
        val title = context.getString(if (event.webChat) R.string.youtube_chat_failed else R.string.youtube_call_failed)
        if (short) title else "$title\n${event.message}"
    }
    private val notices = listOf(pending, suspension, failure)
    private val expireNotices = Runnable { renderNotices(uptimeMs()) }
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
        removeCallbacks(expireNotices)
        notices.forEach { it.expiresAt = 0L }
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
        playing?.let(EchoMuseRuntime::closeYouTube)
        playing = null
        notices.forEach { it.seen = null }
    }

    fun detachPlayer() {
        val item = playing ?: return close()
        if (screen != null) {
            clearScreen()
            item.detached()
        }
    }

    fun dismiss() {
        close()
        changed()
    }

    fun clock(value: String) { screen?.tick(value) }

    fun bind(st: EchoMuseUiState, resumed: Boolean, createVideo: () -> TextureView): YouTubeScreen? {
        if (!active) return null
        if (!st.isPaired || owner != st.pairedOwnerKey || st.effectiveStage == ScreenStage.SETUP ||
            st.webChat?.household == true || (!hasPlayer && (st.suspendedVmId != null || st.wakePauseId != null))) {
            close()
            return null
        }
        if (!resumed || st.effectiveStage.isConversation) {
            detachPlayer()
            return null
        }
        val item = playing ?: return null
        val player = screen ?: YouTubeScreen(context, item, createVideo(), canvasHeight, ::dismiss).also { view ->
            visibility = VISIBLE
            screen = view
            place(view, 0, 0, 960, canvasHeight)
            view.start()
        }
        showNotices(st)
        return player
    }

    private fun showNotices(st: EchoMuseUiState) {
        val now = uptimeMs()
        if (st.wakePauseId == pending.seen && st.suspendedVmId == suspension.seen &&
            st.conversationFailure === failure.seen && notices.none { it.expiresAt in 1..now }) return
        pending.update(st.wakePauseId, now)
        suspension.update(st.suspendedVmId, now)
        failure.update(st.conversationFailure, now)
        renderNotices(now)
    }

    private fun renderNotices(now: Long) {
        removeCallbacks(expireNotices)
        notices.forEach { if (it.expiresAt <= now) it.expiresAt = 0L }
        val full = notices.mapNotNull { it.message(short = false) }
        val visible = if (full.size > 1) notices.mapNotNull { it.message(short = true) } else full
        screen?.showNotice(visible, full)
        val next = notices.filter { it.expiresAt > now }.minOfOrNull { it.expiresAt } ?: return
        postDelayed(expireNotices, next - now)
    }

    /** Called on the main dispatcher. Recheck the pairing, foreground and request after network I/O. */
    suspend fun command(name: String, params: JSONObject, key: String, valid: () -> Boolean): JSONObject? {
        if (name == "youtube.close") {
            dismiss()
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
            if (name == "media.now_playing") return JSONObject().put("package", context.packageName)
                .put("state", item.state).put("title", item.title).put("artist", item.selection.channel)
            val action = item.control(name, attached = screen != null) ?: return null
            generation++
            screen?.control(action)
        }
        return JSONObject().put("result", "queued").put("player", "YouTube")
    }

    private fun select(key: String, item: Selection) {
        val title = item.title.ifBlank {
            context.getString(R.string.youtube_link_title, context.getString(item.kind.label), item.id)
        }
        val playback = Playback(item.copy(title = title))
        EchoMuseRuntime.openYouTube(playback) // Recheck after search, including selections from Settings.
        generation++
        clearScreen()
        owner = key
        if (!hasPlayer) failure.seen = EchoMuseRuntime.state.value.conversationFailure
        playing = playback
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
        place(heading(context.getString(R.string.youtube_title), 32), 40, 22, 300, 52)
        place(context.mediaIcon(R.drawable.ic_close, context.getString(R.string.cd_close), 10, 0x45041223, ::dismiss), 872, 22, 52, 52)
        place(heading(context.getString(R.string.youtube_example), 27), 28, 102, 680, 50)
        status = context.label(if (ready) context.getString(R.string.youtube_ready) else
            context.getString(R.string.youtube_setup), 18).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(0xFFD3DFED.toInt())
            place(this, 40, 147, 670, 54)
        }
        place(context.label(context.getString(R.string.youtube_add_link), 20, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, 30f)
            setOnClickListener { addLink() }
        }, 40, 216, 184, 56)
        place(context.label(if (ready) context.getString(R.string.youtube_change_key) else context.getString(R.string.youtube_set_key), 19, true).apply {
            background = roundedBg(0x570B1427, 30f, 0x65FFFFFF, 1)
            setOnClickListener { editKey() }
        }, 240, 216, 194, 56)

        val saved = library.saved()
        place(heading(context.getString(R.string.youtube_saved), 21), 40, 308, 315, 42)
        if (saved.isEmpty()) {
            place(context.label(context.getString(R.string.youtube_empty), 18).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(0xFFB5C7DD.toInt())
            }, 40, 361, 710, 50)
        } else {
            val list = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            saved.forEach { item ->
                val row = FrameLayout(context).apply {
                    background = roundedBg(0xFF1D2A40.toInt(), 16f)
                    setOnClickListener {
                        try {
                            select(owner, item)
                        } catch (e: CommandFailure) {
                            if (e.code != "busy") throw e
                            status?.setText(R.string.youtube_maintenance)
                        }
                    }
                }
                row.place(ImageView(context).apply {
                    setImageResource(R.drawable.ic_player_play)
                    setColorFilter(mint)
                }, 16, 22, 24, 24)
                row.place(heading(item.title, 19).apply {
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }, 54, 7, 172, 30)
                row.place(heading(context.getString(item.kind.label), 14).apply { setTextColor(0xFFB5C7DD.toInt()) }, 54, 35, 172, 27)
                row.place(context.mediaIcon(R.drawable.ic_more, context.getString(R.string.youtube_manage), 14) {
                    dialog = AlertDialog.Builder(context).setMessage(context.getString(R.string.youtube_remove, item.title))
                        .setPositiveButton(R.string.youtube_delete) { _, _ -> library.remove(item.title); showLibrary(owner) }
                        .setNegativeButton(R.string.dialog_cancel, null).showWithTouchSounds()
                }, 228, 7, 54, 54)
                list.addView(row, LinearLayout.LayoutParams(282, 68).apply { marginEnd = 16 })
            }
            place(HorizontalScrollView(context).apply { addView(list) }, 40, 355, 890, 74)
        }
        place(context.label(context.getString(R.string.youtube_terms), 15).apply {
            setOnClickListener { link("https://www.youtube.com/t/terms") }
        }, 571, 430, 157, 48)
        place(context.label(context.getString(R.string.youtube_privacy), 15).apply {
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
        val key = field(context.getString(R.string.youtube_key), 160, true)
        val builder = AlertDialog.Builder(context).setTitle(R.string.youtube_search)
            .setMessage(R.string.youtube_key_info)
            .setView(form(key))
            .setPositiveButton(R.string.dialog_save, null).setNegativeButton(R.string.dialog_cancel, null)
        if (library.apiKey.isNotEmpty()) builder.setNeutralButton(R.string.youtube_delete_key) { _, _ ->
            library.apiKey = ""
            showLibrary(owner)
        }
        val modal = builder.showWithTouchSounds()
        dialog = modal
        modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = key.text.toString().trim()
            if (!value.matches(Regex("[a-zA-Z0-9_-]{20,160}"))) {
                key.error = context.getString(R.string.youtube_invalid_key)
            } else {
                library.apiKey = value
                showLibrary(owner)
            }
        }
    }

    private fun addLink() {
        val url = field(context.getString(R.string.youtube_url), 2000)
        val name = field(context.getString(R.string.youtube_name), 60)
        val modal = AlertDialog.Builder(context).setTitle(R.string.youtube_add_link)
            .setView(form(url, name)).setPositiveButton(R.string.youtube_save_link, null)
            .setNegativeButton(R.string.dialog_cancel, null).showWithTouchSounds()
        dialog = modal
        modal.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val item = try {
                youtubeLink(url.text.toString().trim(), null)
            } catch (_: CommandFailure) { null }
            val alias = name.text.toString().trim()
            when {
                item == null -> url.error = context.getString(R.string.youtube_invalid_url)
                alias.isEmpty() || alias.contains("://") -> name.error = context.getString(R.string.youtube_invalid_name)
                library.saved().any { aliasKey(it.title) == aliasKey(alias) } -> name.error = context.getString(R.string.youtube_duplicate)
                else -> {
                    library.save(item, alias)
                    showLibrary(owner)
                }
            }
        }
    }
}
