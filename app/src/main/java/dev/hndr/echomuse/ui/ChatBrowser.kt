package dev.hndr.echomuse.ui

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** Only the packaged UI can open the message port. No network, mic or file access. */
@SuppressLint("SetJavaScriptEnabled")
internal class ChatBrowser(
    context: Context,
    private val receive: (JSONObject) -> Unit,
    private val failed: () -> Unit,
) {
    private val origin = Uri.parse("https://appassets.androidplatform.net")
    private val index = "$origin/?device"
    private var port: WebMessagePort? = null
    private var closed = false
    private val assets = context.assets

    val view = WebView(context).apply {
        setBackgroundColor(0xFF101E2B.toInt())
        settings.javaScriptEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.allowContentAccess = false
        settings.allowFileAccess = false
        settings.setGeolocationEnabled(false)
        settings.blockNetworkLoads = true
        settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) =
                request.url.toString() != index

            override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse {
                if (request.isForMainFrame && request.method == "GET" && request.url.toString() == index) {
                    val input = runCatching { assets.open("chat/device.html") }.getOrNull()
                    if (input != null) return WebResourceResponse("text/html", "UTF-8", 200, "OK",
                        mapOf("Content-Security-Policy" to
                            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; frame-ancestors 'none'"),
                        input)
                }
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(),
                    ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageStarted(v: WebView, url: String, icon: android.graphics.Bitmap?) {
                // A full navigation loses the controls. Stop capture until the user opens a fresh session.
                if (port != null && !closed) v.post { if (!closed) failed() }
            }

            override fun onReceivedError(v: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame) v.post { if (!closed) failed() }
            }

            override fun onReceivedHttpError(v: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.isForMainFrame) v.post { if (!closed) failed() }
            }

            override fun onPageFinished(v: WebView, url: String) {
                if (closed || port != null || v.url != index || url != index) return
                val channels = v.createWebMessageChannel()
                port = channels[0]
                channels[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(p: WebMessagePort, message: WebMessage) {
                        if (closed || port !== channels[0]) return
                        val json = runCatching { JSONObject(message.data ?: "") }.getOrNull() ?: return
                        receive(json)
                    }
                })
                v.postWebMessage(WebMessage("connect", arrayOf(channels[1])), origin)
            }

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (!closed) failed()
                return true
            }
        }
        loadUrl(index)
    }

    fun state(json: JSONObject) = post(json.toString())

    private fun post(value: String) {
        if (!closed && runCatching { port?.postMessage(WebMessage(value)) }.isFailure) failed()
    }

    fun destroy() {
        closed = true
        runCatching { port?.close() }
        port = null
        view.destroy()
    }
}
