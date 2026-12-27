package dev.hndr.echomuse.ui

import android.app.Activity
import android.app.AlertDialog
import dev.hndr.echomuse.R
import dev.hndr.echomuse.service.CallPreferences
import dev.hndr.echomuse.service.CallPreferences.Companion.ENABLED
import dev.hndr.echomuse.service.ChatInput.Invitation
import dev.hndr.echomuse.service.EchoMuseRuntime
import dev.hndr.echomuse.service.OpeningMode
import dev.hndr.echomuse.service.SHORT_VOICE_HINT

internal enum class TalkMode(val title: Int) {
    VOICE(R.string.settings_mode_voice), VIDEO(R.string.settings_mode_video), WEB(R.string.settings_mode_web);

    companion object {
        fun selected(web: Boolean, video: Boolean) = when {
            web -> WEB
            video -> VIDEO
            else -> VOICE
        }
    }
}

internal class WebChatSettings(
    private val activity: Activity,
    private val notify: (String) -> Unit,
    private val calls: CallPreferences = CallPreferences(activity),
    private val changed: () -> Unit,
) {
    private companion object {
        const val VOICE_NOTE_INFO = "発話ごとに音声メモを Muse に送り、録音が履歴に残ります。周囲の声も入ることがあります。途中の字幕は出ません。"
    }

    private val preferences = calls.prefs
    val available = calls.available
    val enabled get() = calls.webSelected

    fun usesSideChat(owner: String) = calls.usesSideChat(owner)
    fun newSideChat(owner: String) = calls.newSideChat(owner)
    fun selectNewSideChat(fresh: Boolean) {
        if (owner.isBlank() || !usesSideChat(owner)) return
        preferences.edit().putBoolean("newSideChat.$owner", fresh).apply()
        changed()
    }
    fun optionsFor(owner: String) = calls.optionsFor(owner)

    fun selectSideChat(side: Boolean) {
        val owner = EchoMuseRuntime.state.value.pairedOwnerKey
        if (owner.isBlank()) return
        calls.selectSideChat(owner, side)
        changed()
    }

    private val owner get() = EchoMuseRuntime.state.value.pairedOwnerKey

    private fun choose(title: String, explanation: String?, shared: Boolean = true, save: (String) -> Unit) {
        val key = owner
        if (key.isBlank()) return notify("先に Muse とペアリングしてください")
        fun confirm() {
            if (owner != key ||
                EchoMuseRuntime.state.value.webChat != null) return
            save(key)
            changed()
        }
        if (explanation == null) return confirm()
        val scope = if (shared) "メイン・サイド共通の設定です。\n\n" else ""
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage("$scope$explanation")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("使う") { _, _ -> confirm() }.showWithTouchSounds()
    }

    fun editTopics(panel: OpeningTopicsPanel, manage: Boolean) {
        val key = owner
        if (key.isBlank()) return notify("先に Muse とペアリングしてください")
        val options = optionsFor(key)
        panel.show(key, options.topics, options.greet, manage) { draft ->
            if (key == owner && EchoMuseRuntime.state.value.webChat == null) {
                calls.saveTopics(key, draft)
                changed()
                true
            } else {
                notify("話題を保存できませんでした。元のアカウントで開き直してください")
                false
            }
        }
    }

    fun greet(enabled: Boolean) {
        val options = optionsFor(owner)
        if (enabled && options.topics.requiresReview) return notify(activity.getString(R.string.opening_topic_review_first))
        // A paused greeting looks off, but an older version still reads the saved switch.
        if (enabled == options.greet && !options.greetConfirmationPending && !options.topics.requiresReview) return
        val details = when (options.topics.mode) {
            OpeningMode.FREE -> "「${Invitation.START.message}」"
            OpeningMode.FIXED -> "毎回「${options.topics.fixed}」を使います。時間帯の制限はありません。"
            OpeningMode.RANDOM -> "今の時間に合う話題から1つ選びます。候補がない時間は送信しません。"
        }
        choose("開始時に Muse から話しかける", if (!enabled) null else
            "Webチャットを開くと、話題の送信文か定型文を自動送信します。チャット履歴に残ります。\n\n$details") { key ->
            calls.setGreet(key, enabled)
        }
    }

    fun nudge(seconds: Int) {
        if (seconds == optionsFor(owner).nudgeSeconds) return
        choose("沈黙が続いたら Muse から話しかける", if (seconds == 0) null else
            "あなたへの返信後、${seconds}秒間発話がないと次の文を一度だけ自動送信します。履歴に残ります。\n\n「${Invitation.IDLE.message}」") { key ->
            preferences.edit().putInt("chat.$key.nudge", seconds).apply()
        }
    }

    fun sendPause(ms: Int) {
        if (owner.isBlank() || ms == optionsFor(owner).sendPauseMs) return
        calls.setSendPause(owner, ms)
        changed()
    }

    fun shortVoiceHint(enabled: Boolean) {
        if (enabled == optionsFor(owner).shortVoiceHint) return
        choose("短い日本語の聞き取りを補助する", if (!enabled) null else
            "1.5秒以内の発話に次の文を添えます。音声と一緒に Muse の履歴に残ります。\n\n$SHORT_VOICE_HINT") { key ->
            preferences.edit().putBoolean("chat.$key.shortVoiceHint", enabled).apply()
        }
    }

    fun testRecognition() {
        if (!EchoMuseRuntime.startWebChat(testOnly = true, optionsFor = ::optionsFor))
            notify("マイクの許可とミュートを確認してください")
    }

    fun select(web: Boolean) {
        if (web == preferences.getBoolean(ENABLED, false)) return
        if (web) {
            return choose("Webチャットを使いますか？", VOICE_NOTE_INFO, shared = false) {
                preferences.edit().putBoolean(ENABLED, true).apply()
            }
        }
        preferences.edit().putBoolean(ENABLED, false).apply()
        changed()
    }
}
