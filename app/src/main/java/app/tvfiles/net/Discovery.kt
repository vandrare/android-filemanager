package app.tvfiles.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import app.tvfiles.data.Proto
import app.tvfiles.util.localIPv4s
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.resume

data class FoundHost(val address: String, val name: String?, val services: Map<Proto, Int>)

/** Finds file servers on the LAN via mDNS/Bonjour and a quick port scan of the local /24 subnet. */
class Discovery(ctx: Context) {
    private val app = ctx.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = ArrayList<NsdManager.DiscoveryListener>()
    private var lock: WifiManager.MulticastLock? = null

    val hosts = MutableStateFlow<Map<String, FoundHost>>(emptyMap())
    val scanning = MutableStateFlow(false)

    private fun add(address: String, name: String?, proto: Proto, port: Int) {
        hosts.update { m ->
            val old = m[address]
            val merged = FoundHost(
                address,
                old?.name ?: name,
                (old?.services ?: emptyMap()) + (proto to port),
            )
            m + (address to merged)
        }
    }

    private fun setName(address: String, name: String) = hosts.update { m ->
        val old = m[address] ?: return@update m
        if (old.name != null) m else m + (address to old.copy(name = name))
    }

    fun start() {
        stop()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        hosts.value = emptyMap()
        lock = runCatching {
            wifi?.createMulticastLock("tvfiles-discovery")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()

        val queue = Channel<Pair<NsdServiceInfo, Proto>>(Channel.UNLIMITED)
        for ((type, proto) in TYPES) {
            val l = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) { queue.trySend(info to proto) }
                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            runCatching {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l)
                listeners += l
            }
        }
        // NSD can only resolve one service at a time on older Android versions.
        scope.launch {
            for ((info, proto) in queue) {
                val r = resolve(info) ?: continue
                @Suppress("DEPRECATION")
                val addr = r.host?.hostAddress ?: continue
                if (addr.contains(':')) continue // skip IPv6
                add(addr, r.serviceName, proto, r.port)
            }
        }
        scope.launch {
            scanning.value = true
            try { subnetScan() } finally { scanning.value = false }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(info: NsdServiceInfo): NsdServiceInfo? = withTimeoutOrNull(6000) {
        suspendCancellableCoroutine { cont ->
            try {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onServiceResolved(si: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(si)
                    }
                })
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private suspend fun subnetScan() = coroutineScope {
        val sem = Semaphore(64)
        for (ip in localIPv4s()) {
            val prefix = ip.substringBeforeLast('.')
            for (i in 1..254) {
                val host = "$prefix.$i"
                if (host == ip) continue
                for ((port, proto) in PORTS) launch {
                    sem.withPermit {
                        if (probe(host, port)) {
                            add(host, null, proto, port)
                            launch {
                                runCatching { InetAddress.getByName(host).canonicalHostName }
                                    .getOrNull()?.takeIf { it != host }?.let { setName(host, it.substringBefore('.')) }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun probe(host: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 400); true }
    } catch (e: Exception) {
        false
    }

    fun stop() {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        listeners.clear()
        runCatching { lock?.release() }
        lock = null
        scope.cancel()
        scanning.value = false
    }

    companion object {
        private val TYPES = listOf(
            "_smb._tcp" to Proto.SMB,
            "_sftp-ssh._tcp" to Proto.SFTP,
            "_ssh._tcp" to Proto.SFTP,
            "_ftp._tcp" to Proto.FTP,
            "_webdav._tcp" to Proto.WEBDAV,
            "_webdavs._tcp" to Proto.WEBDAVS,
        )
        private val PORTS = listOf(445 to Proto.SMB, 21 to Proto.FTP, 22 to Proto.SFTP)
    }
}
