package dev.hndr.echomuse.household

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.*
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.SecureRandom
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

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
private fun fingerprint(cert: X509Certificate) =
    MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).hex()

// The only pre-TLS bytes are a fixed version tag and a commitment to a fresh
// nonce, role and key. Reveal the nonces only after mutual TLS fixes both keys.
internal class PairingChallenge(private val host: Boolean, private val pin: String) {
    val nonce = ByteArray(32).also(SecureRandom()::nextBytes)
    val commitment = commit(host, pin, nonce)

    private fun commit(inviter: Boolean, key: String, random: ByteArray): ByteArray {
        val role = if (inviter) "host" else "guest"
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update("EchoMuse/pair-2/commit/$role/$key/".toByteArray())
        return hash.digest(random)
    }

    fun exchange(socket: Socket): ByteArray {
        val tag = "EchoMuse/pair-2".toByteArray()
        socket.getOutputStream().apply { write(tag); write(commitment); flush() }
        val input = DataInputStream(socket.getInputStream())
        check(tag.contentEquals(ByteArray(tag.size).also(input::readFully)))
        return ByteArray(32).also(input::readFully)
    }

    fun code(peer: String, peerNonce: ByteArray, expected: ByteArray): String {
        require(peerNonce.size == 32)
        check(MessageDigest.isEqual(expected, commit(!host, peer, peerNonce)))
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update("EchoMuse/pair-2/code/".toByteArray())
        fun add(key: String, random: ByteArray) {
            hash.update(key.toByteArray())
            hash.update(random)
        }
        if (host) {
            add(pin, nonce)
            add(peer, peerNonce)
        } else {
            add(peer, peerNonce)
            add(pin, nonce)
        }
        return hash.digest().hex().take(16).uppercase().chunked(4).joinToString(" ")
    }
}

/** Mutual TLS. Only the comparison screen can accept a new certificate. Subsequent
 * connections must prove possession of exactly the key confirmed on both displays. */
internal class PeerIdentity(store: KeyStore, private val alias: String, password: CharArray? = null) {
    private val certificate = store.getCertificate(alias) as X509Certificate
    private val privateKey = store.getKey(alias, password) as java.security.PrivateKey

    private fun context(pin: String?): SSLContext {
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
        tcp: Socket, host: Boolean, pin: String?, confirm: suspend (String) -> Boolean,
    ): Pair<String, PeerConnection> {
        tcp.soTimeout = 12_000
        val challenge = if (pin == null) PairingChallenge(host, fingerprint(certificate)) else null
        val commitment = challenge?.exchange(tcp)
        val socket = context(pin).socketFactory.createSocket(tcp, tcp.inetAddress.hostAddress, tcp.port, true) as SSLSocket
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
        val version = if (challenge == null) "home-1" else "pair-2"
        output.writeUTF(version)
        output.flush()
        check(input.readUTF() == version)
        if (challenge != null) {
            output.write(challenge.nonce)
            output.flush()
            val nonce = ByteArray(32).also(input::readFully)
            val code = challenge.code(peer, nonce, checkNotNull(commitment))
            socket.soTimeout = 95_000
            val accepted = withTimeoutOrNull(90_000) { confirm(code) } == true
            output.writeBoolean(accepted)
            output.flush()
            check(accepted && input.readBoolean())
        }
        socket.soTimeout = 17_000
        return peer to PeerConnection(socket)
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
