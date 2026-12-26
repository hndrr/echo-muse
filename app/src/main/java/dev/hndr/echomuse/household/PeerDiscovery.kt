package dev.hndr.echomuse.household

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.*
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.UUID

// IpPrefix(InetAddress, Int) is not public on Android 11.
internal fun sameWifiSubnet(local: Inet4Address, prefix: Int, address: InetAddress): Boolean {
    if (prefix !in 1..32 || address !is Inet4Address || address == local ||
        address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress) return false
    val a = local.address
    val b = address.address
    return a.indices.all { i ->
        val bits = (prefix - 8 * i).coerceIn(0, 8)
        val mask = (0xff shl (8 - bits)) and 0xff
        (a[i].toInt() and mask) == (b[i].toInt() and mask)
    }
}

/** Advertise only an opaque rendezvous ID. No account or room names on multicast. */
@Suppress("DEPRECATION") // Android 11 NSD callbacks
internal class PeerDiscovery(context: Context, private val aliasIsCurrent: () -> Boolean) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val type = "_echomuse._tcp."
    private fun prefix(paired: Boolean) = if (paired) "MuseHome-" else "MusePair2-"
    @Volatile private var pending: Closeable? = null
    @Volatile private var stopped = false

    fun stop() {
        stopped = true
        runCatching { pending?.close() }
    }

    private fun watch(socket: Closeable) {
        pending = socket
        if (stopped) {
            socket.close()
            throw CancellationException()
        }
    }

    private suspend fun advertise(name: String, listener: ServerSocket): Socket {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = type
            port = listener.localPort
        }
        val registered = CompletableDeferred<Unit>()
        val callbacks = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(service: NsdServiceInfo) { registered.complete(Unit) }
            override fun onRegistrationFailed(service: NsdServiceInfo, code: Int) { registered.completeExceptionally(IllegalStateException()) }
            override fun onServiceUnregistered(service: NsdServiceInfo) {}
            override fun onUnregistrationFailed(service: NsdServiceInfo, code: Int) {}
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, callbacks)
        try {
            withTimeout(10_000) { registered.await() }
            listener.soTimeout = 60_000
            return listener.accept()
        } finally {
            runCatching { nsd.unregisterService(callbacks) }
        }
    }

    private suspend fun discover(expected: String?): NsdServiceInfo {
        val found = CompletableDeferred<NsdServiceInfo>()
        val callbacks = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) { found.completeExceptionally(IllegalStateException()) }
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceName.startsWith(prefix(expected != null) + (expected ?: ""))) found.complete(service)
            }
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, callbacks)
        try {
            val resolved = CompletableDeferred<NsdServiceInfo>()
            nsd.resolveService(found.await(), object : NsdManager.ResolveListener {
                override fun onServiceResolved(service: NsdServiceInfo) { resolved.complete(service) }
                override fun onResolveFailed(service: NsdServiceInfo, code: Int) { resolved.completeExceptionally(IllegalStateException()) }
            })
            return resolved.await()
        } finally { runCatching { nsd.stopServiceDiscovery(callbacks) } }
    }

    /** Caller runs on IO. Unpaired discovery is active only during a user-initiated pairing. */
    suspend fun connect(
        host: Boolean, rendezvous: String?, alias: String, pin: String?,
        confirm: suspend (String) -> Boolean,
        connected: suspend (String, String, PeerConnection) -> Unit,
    ) {
        val network = checkNotNull(cm.activeNetwork)
        check(cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
        val addresses = checkNotNull(cm.getLinkProperties(network)).linkAddresses
        val binding = addresses.first { it.address is Inet4Address }
        val local = binding.address as Inet4Address
        val prefix = prefix(rendezvous != null)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            check(pin == null)
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512, KeyProperties.DIGEST_NONE)
                    .build())
                generateKeyPair()
            }
        }
        // Revocation may have deleted the key while generation was in flight.
        if (!aliasIsCurrent()) {
            store.deleteEntry(alias)
            throw CancellationException()
        }
        val identity = PeerIdentity(store, alias)
        var id = rendezvous ?: UUID.randomUUID().toString().take(12)
        val socket = if (host) {
            ServerSocket(0, 1, local).use {
                watch(it)
                advertise(prefix + id, it)
            }
        } else {
            val target = withTimeout(16_000) { discover(rendezvous) }
            id = target.serviceName.removePrefix(prefix).take(12)
            val address = checkNotNull(target.host)
            require(sameWifiSubnet(local, binding.prefixLength, address))
            val tcp = Socket()
            watch(tcp)
            try {
                network.bindSocket(tcp)
                tcp.connect(InetSocketAddress(address, target.port), 6_000)
                tcp
            } catch (e: Exception) { tcp.close(); throw e }
        }
        socket.use {
            watch(it)
            require(sameWifiSubnet(local, binding.prefixLength, it.inetAddress))
            val (key, link) = identity.authenticate(it, host, pin, confirm)
            link.use { connected(key, id, it) }
        }
    }
}
