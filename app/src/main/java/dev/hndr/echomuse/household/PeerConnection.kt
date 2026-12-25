package dev.hndr.echomuse.household

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.*
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.net.Socket
import javax.net.ssl.*

/** No paths or remote URLs in the binary channel. A packet carries at most one VM clip. */
internal class Packet(val json: JSONObject, val bytes: ByteArray? = null) {
    constructor(type: String) : this(JSONObject().put("type", type))
    val type get() = json.getString("type")
    fun set(key: String, value: Any?) = apply { json.put(key, value) }
    fun binary(data: ByteArray?) = Packet(json, data)

    fun write(out: DataOutputStream) {
        val text = json.toString().toByteArray()
        require(text.size in 1..MAX_TEXT && (bytes?.size ?: 0) <= MAX_BINARY)
        out.writeInt(text.size)
        out.writeInt(bytes?.size ?: 0)
        out.write(text)
        if (bytes != null) out.write(bytes)
        out.flush()
    }

    companion object {
        private const val MAX_TEXT = 256 * 1024
        private const val MAX_BINARY = 6 * 1024 * 1024
        fun read(input: DataInputStream): Packet {
            val length = input.readInt()
            val size = input.readInt()
            require(length in 1..MAX_TEXT && size in 0..MAX_BINARY)
            val header = JSONObject(String(ByteArray(length).also(input::readFully), Charsets.UTF_8))
            val bytes = if (size == 0) null else ByteArray(size).also(input::readFully)
            return Packet(header, bytes)
        }
    }
}

private fun fingerprint(vararg certs: X509Certificate): String {
    val hash = MessageDigest.getInstance("SHA-256")
    certs.forEach { hash.update(it.publicKey.encoded) }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

/** Mutual TLS. Only the comparison screen can accept a new certificate. Subsequent
 * connections must prove possession of exactly the key confirmed on both displays. */
internal class PeerIdentity(store: KeyStore, private val alias: String, password: CharArray? = null) {
    private val certificate = store.getCertificate(alias) as X509Certificate
    private val privateKey = store.getKey(alias, password) as java.security.PrivateKey

    fun context(pin: String?): SSLContext {
        val keys = object : X509ExtendedKeyManager() {
            override fun getPrivateKey(name: String) = privateKey
            override fun getCertificateChain(name: String) = arrayOf(certificate)
            override fun getClientAliases(type: String, issuers: Array<out Principal>?) = arrayOf(alias)
            override fun getServerAliases(type: String, issuers: Array<out Principal>?) = arrayOf(alias)
            override fun chooseClientAlias(types: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) =
                alias.takeIf { "EC" in types }
            override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?) =
                alias.takeIf { type.startsWith("EC") }
            override fun chooseEngineClientAlias(types: Array<out String>, issuers: Array<out Principal>?, engine: SSLEngine?) =
                chooseClientAlias(types, issuers, null)
            override fun chooseEngineServerAlias(type: String, issuers: Array<out Principal>?, engine: SSLEngine?) =
                chooseServerAlias(type, issuers, null)
        }
        val peers = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = validate(chain)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = validate(chain)
            private fun validate(chain: Array<X509Certificate>) {
                val peer = chain.singleOrNull() ?: throw CertificateException("Expected a device certificate")
                if (peer.publicKey.algorithm != "EC" || peer.publicKey == certificate.publicKey ||
                    (pin != null && pin != fingerprint(peer))) throw CertificateException("Unknown device")
                peer.checkValidity()
                peer.verify(peer.publicKey)
            }
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(peers), null) }
    }

    suspend fun authenticate(
        socket: SSLSocket, host: Boolean, pin: String?, confirm: suspend (String) -> Boolean,
    ): String {
        socket.useClientMode = !host
        if (host) socket.needClientAuth = true
        socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        socket.soTimeout = 12_000
        socket.startHandshake()
        val remote = socket.session.peerCertificates.single() as X509Certificate
        val peer = fingerprint(remote)
        check(pin == null || peer == pin)
        val output = DataOutputStream(socket.outputStream)
        val input = DataInputStream(socket.inputStream)
        // Reject stale pairing attempts and incompatible versions before sending profile data.
        output.writeUTF(if (pin == null) "pair-1" else "home-1")
        output.flush()
        check(input.readUTF() == if (pin == null) "pair-1" else "home-1")
        if (pin == null) {
            val digest = if (host) fingerprint(certificate, remote) else fingerprint(remote, certificate)
            socket.soTimeout = 95_000
            val accepted = withTimeoutOrNull(90_000) { confirm(digest.take(16).uppercase().chunked(4).joinToString(" ")) } == true
            output.writeBoolean(accepted)
            output.flush()
            check(accepted && input.readBoolean())
        }
        socket.soTimeout = 17_000
        return peer
    }
}

/** One ordered writer. A stalled peer loses the session instead of accumulating unbounded media. */
internal class PeerConnection(private val socket: SSLSocket) : Closeable {
    private val outgoing = Channel<Packet>(16)
    fun send(packet: Packet): Boolean {
        if (outgoing.trySend(packet).isSuccess) return true
        close()
        return false
    }
    suspend fun run(receive: suspend (Packet) -> Unit) = coroutineScope {
        val output = DataOutputStream(BufferedOutputStream(socket.outputStream))
        val input = DataInputStream(BufferedInputStream(socket.inputStream))
        val writer = launch(Dispatchers.IO) {
            try { for (packet in outgoing) packet.write(output) }
            finally { close() }
        }
        val ping = launch { while (isActive) { delay(4_000); send(Packet("ping")) } }
        try {
            while (isActive) {
                val packet = Packet.read(input)
                if (packet.type != "ping") receive(packet)
            }
        } finally {
            close()
            writer.cancel()
            ping.cancel()
        }
    }

    override fun close() {
        outgoing.cancel()
        runCatching { socket.close() }
    }
}
