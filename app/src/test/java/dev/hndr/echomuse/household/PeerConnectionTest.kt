package dev.hndr.echomuse.household

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.net.Inet4Address
import java.net.InetAddress
import java.security.KeyStore
import java.net.ServerSocket
import java.net.Socket

class PeerConnectionTest {
    @get:Rule val dir = TemporaryFolder()

    // Generate disposable self-signed device identities, never use an installation key in tests.
    private fun identity(alias: String): PeerIdentity {
        val path = File(dir.root, "$alias.p12")
        val tool = File(System.getProperty("java.home"), "bin/keytool")
        val process = ProcessBuilder(tool.path, "-genkeypair", "-alias", alias, "-keyalg", "EC",
            "-groupname", "secp256r1", "-dname", "CN=$alias", "-storetype", "PKCS12", "-keystore",
            path.path, "-storepass", "testing", "-validity", "2").redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
        val pwd = "testing".toCharArray()
        val store = KeyStore.getInstance("PKCS12")
        path.inputStream().use { store.load(it, pwd) }
        return PeerIdentity(store, alias, pwd)
    }

    @Test fun mutuallyConfirmedPairReconnectsAndRejectsAnUnknownCertificate() = runBlocking {
        val a = identity("inviter")
        val b = identity("room")
        val wrong = identity("other")
        val address = InetAddress.getLoopbackAddress()
        val codes = Array(2) { "" }
        suspend fun exchange(peer: PeerIdentity, pins: List<String?>, accept: Boolean) = coroutineScope {
            ServerSocket(0, 1, address).use { listener ->
                listener.soTimeout = 6000
                val server = async(Dispatchers.IO) {
                    runCatching {
                        listener.accept().use {
                            a.authenticate(it, true, pins[0]) { code -> codes[0] = code; accept }.first
                        }
                    }.getOrNull()
                }
                val client = async(Dispatchers.IO) {
                    runCatching {
                        Socket(address, listener.localPort).use {
                            peer.authenticate(it, false, pins[1]) { code -> codes[1] = code; true }.first
                        }
                    }.getOrNull()
                }
                listOf(server.await(), client.await())
            }
        }
        val unknown = listOf(null, null)
        val pins = exchange(b, unknown, true)
        assertTrue(pins.none { it == null })
        assertEquals(19, codes[0].length)
        assertEquals(codes[0], codes[1])
        val firstCode = codes[0]
        assertEquals(pins, exchange(b, unknown, true))
        assertEquals(codes[0], codes[1])
        assertNotEquals("Each pairing attempt needs fresh challenges", firstCode, codes[0])
        assertEquals(pins, exchange(b, pins, false))
        assertEquals(unknown, exchange(wrong, pins, true))
        assertEquals(unknown, exchange(b, unknown, false))
    }

    @Test fun pairingChecksTheCommittedKeyRoleAndNonceBeforeDisplayingACode() {
        val a = PairingChallenge(true, "a".repeat(64))
        val b = PairingChallenge(false, "b".repeat(64))
        val code = a.code("b".repeat(64), b.nonce, b.commitment)
        assertEquals(code, b.code("a".repeat(64), a.nonce, a.commitment))
        assertTrue(Regex("[0-9A-F]{4}( [0-9A-F]{4}){3}").matches(code))
        assertThrows(IllegalStateException::class.java) { a.code("c".repeat(64), b.nonce, b.commitment) }
        assertThrows(IllegalStateException::class.java) { a.code("b".repeat(64), a.nonce, b.commitment) }
        assertThrows(IllegalStateException::class.java) { a.code("a".repeat(64), a.nonce, a.commitment) }
    }

    @Test fun firstPairingRejectsIncompatiblePrefacesBeforeTlsOrConfirmation() = runBlocking {
        val a = identity("new")
        val address = InetAddress.getLoopbackAddress()
        var prompted = false
        ServerSocket(0, 1, address).use { listener ->
            val result = async(Dispatchers.IO) {
                listener.accept().use { tcp ->
                    runCatching { a.authenticate(tcp, true, null) { prompted = true; false } }.exceptionOrNull()
                }
            }
            Socket(address, listener.localPort).use { tcp ->
                tcp.soTimeout = 5000
                val input = DataInputStream(tcp.getInputStream())
                val tag = "EchoMuse/pair-2".toByteArray()
                assertArrayEquals(tag, ByteArray(tag.size).also(input::readFully))
                input.readFully(ByteArray(32))
                tcp.getOutputStream().write("EchoMuse/pair-1".toByteArray())
                assertTrue(result.await() is IllegalStateException)
                assertFalse(prompted)
            }
        }
    }

    @Test fun encryptedConnectionDeliversCaptionsAndBinaryInOrder() = runBlocking {
        val a = identity("first")
        val b = identity("second")
        val local = InetAddress.getLoopbackAddress()
        val data = ByteArray(80_000) { it.toByte() }
        val result = CompletableDeferred<List<String>>()
        ServerSocket(0, 1, local).use { listener ->
            listener.soTimeout = 6000
            val pair = (0..1).map { i -> launch(Dispatchers.IO) {
                val socket = if (i == 0) listener.accept() else Socket(local, listener.localPort)
                socket.use {
                    val (_, link) = (if (i == 0) a else b).authenticate(it, i == 0, null) { true }
                    val received = mutableListOf<String>()
                    if (i == 0) {
                        link.send(Packet("line").set("text", "おはよう"))
                        link.send(Packet("play").binary(data))
                    }
                    try {
                        link.run { p ->
                            if (i == 0) result.complete(listOf(p.type, p.json.getString("text")))
                            else if (p.type == "line") received.add(p.json.getString("text"))
                            else {
                                assertArrayEquals(data, p.bytes)
                                link.send(Packet("ack").set("text", received.single()))
                            }
                        }
                    } catch (e: IOException) {
                        if (!result.isCompleted) throw e
                    }
                }
            } }
            try {
                assertEquals(listOf("ack", "おはよう"), withTimeout(8000) { result.await() })
            } finally {
                pair.forEach { it.cancel() }
            }
        }
    }

    @Test fun discoveryChecksTheWifiPrefixOnAndroidEleven() {
        val local = InetAddress.getByName("192.168.1.23") as Inet4Address
        fun accepts(ip: String, prefix: Int = 24) = sameWifiSubnet(local, prefix, InetAddress.getByName(ip))
        assertTrue(accepts("192.168.1.212"))
        assertTrue(accepts("192.168.0.40", 23))
        assertFalse(accepts("192.168.1.212", 25))
        assertFalse(accepts("192.168.2.40"))
        assertFalse(accepts("192.168.1.23"))
        assertFalse(accepts("127.0.0.1"))
        assertFalse(accepts("::1"))
        assertFalse(accepts("192.168.1.88", 0))
    }

    @Test fun packetRejectsMalformedSizeBeforeAllocation() {
        for (length in listOf(-1, Int.MAX_VALUE)) {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { it.writeInt(4); it.writeInt(length) }
            assertThrows(IllegalArgumentException::class.java) {
                Packet.read(DataInputStream(out.toByteArray().inputStream()))
            }
        }
    }
}
