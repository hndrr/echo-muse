package dev.hndr.echomuse.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import dev.hndr.echomuse.youtube.Playback
import org.json.JSONObject

/** The WebView has no native JS bridge. Its only input is a validated playback configuration. */
internal class YouTubeFrame(context: Context) : FrameLayout(context) {
    private var browser: WebView? = null
    var ready = false
        private set
    private var poll: Runnable? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun open(item: Playback, changed: (Int) -> Unit) {
        close()
        val view = try {
            WebView(context)
        } catch (_: RuntimeException) {
            changed(-2)
            return
        }
        browser = view
        view.setBackgroundColor(Color.BLACK)
        with(view.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                if (request.hasGesture() && request.url.scheme == "https") {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    } catch (_: ActivityNotFoundException) {
                        // A browser is optional on LineageOS.
                    }
                }
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (browser === view) {
                    close()
                    changed(-2)
                }
                return true
            }
        }
        addView(view, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        val page = context.assets.open("youtube.html").bufferedReader().use { it.readText() }
            .replace("__SELECTION__", item.config().toString())
        // A real, app-specific HTTPS origin supplies the Referer required by YouTube.
        view.loadDataWithBaseURL("https://" + context.packageName + "/", page, "text/html", "utf-8", null)
        val tick = object : Runnable {
            var waiting = 0
            override fun run() {
                if (browser !== view) return
                view.evaluateJavascript("window.snapshot && snapshot()") { raw ->
                    if (browser !== view) return@evaluateJavascript
                    val data = runCatching { JSONObject(raw) }.getOrNull()
                    val error = data?.optInt("error", 0) ?: 0
                    val ready = data?.optBoolean("ready") == true
                    if (data != null && ready) {
                        this@YouTubeFrame.ready = true
                        item.snapshot(data)
                        if (error == 0) changed(0)
                    }
                    waiting = if (!ready || item.state == "buffering") waiting + 1 else 0
                    if (error != 0 || waiting >= 40) {
                        close()
                        changed(if (error == 0) -1 else error)
                        return@evaluateJavascript
                    }
                    if (browser === view) postDelayed(this, 500)
                }
            }
        }
        poll = tick
        postDelayed(tick, 350)
    }

    fun toggle(play: Boolean) {
        browser?.evaluateJavascript(if (play) "player.playVideo()" else "player.pauseVideo()", null)
    }

    fun seek(seconds: Int) {
        browser?.evaluateJavascript("player.seekTo($seconds, true)", null)
    }

    fun skip(delta: Int) {
        browser?.evaluateJavascript(if (delta > 0) "player.nextVideo()" else "player.previousVideo()", null)
    }

    fun close() {
        ready = false
        poll?.let { removeCallbacks(it) }
        poll = null
        val view = browser ?: return
        browser = null
        removeView(view)
        view.destroy()
    }
}
