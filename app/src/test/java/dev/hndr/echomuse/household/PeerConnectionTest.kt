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
import javax.net.ssl.SSLSocket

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
            a.context(pins[0]).serverSocketFactory.createServerSocket(0, 1, address).use { listener ->
                listener.soTimeout = 6000
                val server = async(Dispatchers.IO) {
                    runCatching {
                        (listener.accept() as SSLSocket).use {
                            a.authenticate(it, true, pins[0]) { code -> codes[0] = code; accept }
                        }
                    }.getOrNull()
                }
                val client = async(Dispatchers.IO) {
                    runCatching {
                        (peer.context(pins[1]).socketFactory.createSocket(address, listener.localPort) as SSLSocket).use {
                            peer.authenticate(it, false, pins[1]) { code -> codes[1] = code; true }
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
        assertEquals(pins, exchange(b, pins, false))
        assertEquals(unknown, exchange(wrong, pins, true))
        assertEquals(unknown, exchange(b, unknown, false))
    }

    @Test fun encryptedConnectionDeliversCaptionsAndBinaryInOrder() = runBlocking {
        val a = identity("first")
        val b = identity("second")
        val local = InetAddress.getLoopbackAddress()
        val data = ByteArray(80_000) { it.toByte() }
        val result = CompletableDeferred<List<String>>()
        a.context(null).serverSocketFactory.createServerSocket(0, 1, local).use { listener ->
            listener.soTimeout = 6000
            val pair = (0..1).map { i -> launch(Dispatchers.IO) {
                val socket = if (i == 0) listener.accept() else b.context(null).socketFactory.createSocket(local, listener.localPort)
                (socket as SSLSocket).use {
                    (if (i == 0) a else b).authenticate(it, i == 0, null) { true }
                    val link = PeerConnection(it)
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
