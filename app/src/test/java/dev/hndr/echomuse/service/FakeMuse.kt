package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseFraming
import jp.nuits.muse.protocol.NoiseProto
import jp.nuits.muse.protocol.NoiseXX
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** A local stand-in for a Muse VM that speaks the real encrypted link protocol. */
internal class FakeMuse : Closeable {
    /** HTTP status and body for a request, or null to never answer it. */
    @Volatile var answer: (body: String) -> Pair<Int, String>? = { 200 to ENDED }
    @Volatile var online = true
    @Volatile var holdChatOpen = false
    @Volatile var voiceEvents: ((callId: String) -> String)? = null
    @Volatile var finishChat: ((String) -> Unit)? = null
        private set

    /** "path body" of every request, in the order received. */
    val requests = CopyOnWriteArrayList<String>()

    private val server = MockWebServer()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (online) MockResponse().withWebSocketUpgrade(Peer()) else MockResponse().setResponseCode(502)
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    fun session(vm: String = VM, isCurrentOwner: () -> Boolean) = LinkSession(
        noiseHost = "127.0.0.1",
        vmId = vm,
        vmAuthToken = "token",
        device = EchoMuseRuntime.buildDeviceDescription("gadget-112233"),
        registerDevice = false,
        ownerGuard = isCurrentOwner,
        httpClient = client,
        noiseUrlOverride = "ws://127.0.0.1:${server.port}/v1/noise?vm_id=$vm",
    )

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        server.shutdown()
    }

    private inner class Peer : WebSocketListener() {
        private val handshake = NoiseXX.Responder().apply { initialize() }
        private val decoder = NoiseFraming.Decoder()
        private val uploads = mutableMapOf<Long, Pair<String, ByteArrayOutputStream>>()
        private var messages = 0
        private lateinit var sending: NoiseXX.CipherState
        private lateinit var receiving: NoiseXX.CipherState

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            when (messages++) {
                0 -> webSocket.send(handshake.readMessage1AndWriteMessage2(bytes.toByteArray()).toByteString())
                1 -> {
                    handshake.readMessage3(bytes.toByteArray())
                    val (send, receive) = handshake.split()
                    sending = send
                    receiving = receive
                }
                else -> decoder.decode(receiving.decryptWithAd(ByteArray(0), bytes.toByteArray()))
                    ?.let { reply(webSocket, it) }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }

        private var finishVoice: (() -> Unit)? = null

        private fun reply(webSocket: WebSocket, message: ByteArray) {
            val frame = fields(fields(message).getValue(2) as ByteArray)
            val streamId = frame.getValue(1) as Long
            val request = (frame[2] as? ByteArray)?.let(::fields)
            val path: String
            val body: String
            if (request != null) {
                path = text(request[2])
                // Subscriptions and large voice notes send the body in separate frames.
                if (path in setOf("/chat/subscribe", "/chat/stream") && request[5] != 1L) {
                    uploads[streamId] = path to ByteArrayOutputStream()
                    return
                }
                body = text(request[4])
            } else {
                val (route, bytes) = uploads[streamId] ?: return
                val chunk = fields(frame[4] as? ByteArray ?: return)
                (chunk[1] as? ByteArray)?.let { bytes.write(it) }
                if (chunk[2] != 1L) return
                uploads.remove(streamId)
                path = route
                body = bytes.toString("UTF-8")
            }
            requests += "$path $body"
            val voice = voiceEvents?.takeIf { path.startsWith("/voice/realtime?call_id=") }
            val (status, json) = if (voice != null) 200 to voice(path.substringAfter("call_id=")) else answer(body) ?: return
            val end = voice == null && (!holdChatOpen || path != "/chat/subscribe")
            val response = NoiseProto.int32Field(1, status) +
                NoiseProto.bytesField(3, json.toByteArray()) + NoiseProto.boolField(4, end)
            val id = NoiseProto.int64Field(1, streamId)
            send(webSocket, id + NoiseProto.delimitedField(3, response))
            if (path == "/voice/end-call") finishVoice?.invoke()
            if (voice != null) finishVoice = {
                send(webSocket, id + NoiseProto.delimitedField(4, NoiseProto.boolField(2, true)))
            } else if (!end) finishChat = { events ->
                val bodyChunk = NoiseProto.bytesField(1, events.toByteArray()) + NoiseProto.boolField(2, true)
                send(webSocket, id + NoiseProto.delimitedField(4, bodyChunk))
            }
        }

        @Synchronized
        private fun send(webSocket: WebSocket, reply: ByteArray) {
            for (part in NoiseFraming.encodeNoiseFrames(NoiseProto.bytesField(1, reply))) {
                webSocket.send(sending.encryptWithAd(ByteArray(0), part).toByteString())
            }
        }

        private fun text(field: Any?) = String(field as? ByteArray ?: ByteArray(0))

        private fun fields(message: ByteArray): Map<Int, Any> = buildMap {
            var offset = 0
            while (offset < message.size) {
                val (number, type, start) = NoiseProto.readKey(message, offset)
                offset = when (type) {
                    NoiseProto.WIRE_VARINT -> NoiseProto.readVarint(message, start).let { put(number, it.first); it.second }
                    NoiseProto.WIRE_DELIMITED -> NoiseProto.readDelimited(message, start).let { put(number, it.first); it.second }
                    else -> NoiseProto.skipField(message, start, type)
                }
            }
        }
    }

    companion object {
        const val VM = "vm-1"
        const val ENDED = """{"ok":true,"result":{"ok":true}}"""
    }
}
