package dev.hndr.echomuse.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import dev.hndr.echomuse.BuildConfig

/** Prompts are only opened by a tap. An incoming call or alarm cancels the prompt. */
internal class UpdatePanel(
    private val host: Activity,
    private val source: UpdateSource,
    private val canPrompt: () -> Boolean,
) {
    private val check = UpdateCheck(source, BuildConfig.VERSION_CODE.toLong())
    private var dialog: AlertDialog? = null
    private var busy = false
    private var pendingLogin = false
    private var request = 0

    val badge = host.label("更新あり", 19, true).apply {
        setTextColor(ink)
        background = roundedBg(mint, 24f)
        visibility = View.GONE
        setOnClickListener { open() }
    }

    fun tick(standby: Boolean) {
        val active = standby && !busy && dialog == null
        if (active) check.check(SystemClock.elapsedRealtime())
        badge.visibility = if (active && check.available != null) View.VISIBLE else View.GONE
    }

    fun interrupt() {
        request++
        pendingLogin = false
        check.cancelPrompt()
        dialog?.dismiss()
        badge.visibility = View.GONE
    }

    fun resume() {
        if (pendingLogin && canPrompt()) {
            pendingLogin = false
            open()
        }
    }

    fun open() {
        if (busy || !canPrompt()) return
        val ticket = ++request
        prompt("更新を確認しています…")
        check.check(SystemClock.elapsedRealtime()) { result ->
            if (ticket != request || !canPrompt()) return@check
            when (result) {
                UpdateResult.SignIn -> prompt("更新を確認するには、招待を受けた Google アカウントでログインしてください。", "ログイン") {
                    busy = true
                    source.signIn { ok ->
                        busy = false
                        if (!host.isDestroyed && !host.isFinishing && ticket == request) {
                            if (ok) {
                                pendingLogin = true
                                host.window.decorView.post { resume() }
                            }
                            else notice("ログインできませんでした。設定からもう一度お試しください。")
                        }
                    }
                }
                UpdateResult.Unavailable -> prompt("更新を確認できませんでした。通信状態と配布設定を確認してください。")
                UpdateResult.Current -> prompt("最新のバージョンを使用しています。")
                is UpdateResult.Available -> prompt(
                    "新しいバージョン ${result.version}（${result.code}）を利用できます。\n更新後に待機画面に戻らない場合は「開く」を押してください。",
                    "更新する",
                ) {
                    busy = true
                    notice("更新をダウンロードしています")
                    source.install { ok ->
                        busy = false
                        if (!ok) notice("更新を完了できませんでした。設定から再確認できます。")
                    }
                }
            }
        }
    }

    private fun notice(message: String) {
        if (!host.isDestroyed && !host.isFinishing) Toast.makeText(host, message, Toast.LENGTH_LONG).show()
    }

    private fun prompt(message: String, action: String? = null, onAction: () -> Unit = {}) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(host, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Echo Muse の更新")
            .setMessage("$message\n\n現在のバージョン  ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
            .setNegativeButton(if (action == null) "閉じる" else "あとで", null)
            .apply {
                if (action != null) setPositiveButton(action) { _, _ -> if (canPrompt()) onAction() }
            }
            .setOnDismissListener {
                if (dialog === it) {
                    dialog = null
                    check.cancelPrompt()
                }
            }.showWithTouchSounds()
    }
}
