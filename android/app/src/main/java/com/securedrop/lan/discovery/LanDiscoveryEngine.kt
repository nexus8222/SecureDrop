package com.securedrop.lan.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.securedrop.lan.model.DiscoveredHost
import com.securedrop.lan.security.SecureCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 4-Layer Native LAN Host Discovery Engine matching `securedrop/discovery.py`:
 * 1. UDP Multicast (`239.255.45.67:45678`) with safe WifiManager.MulticastLock lifecycle.
 * 2. Subnet-directed UDP Broadcast probe (`255.255.255.255` + NIC broadcast).
 * 3. Android NSD / mDNS (`_securedrop._tcp.`).
 * 4. Bounded parallel `/24` HTTP subnet scanner (16 workers on 1.5 GB TV, 40 on phones).
 */
class LanDiscoveryEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val maxScanConcurrency: Int = 20,
) {
    private val hostMap = ConcurrentHashMap<String, DiscoveredHost>()
    private val _hosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val hosts: StateFlow<List<DiscoveredHost>> = _hosts.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private var listenerJob: Job? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null
    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(450, TimeUnit.MILLISECONDS)
        .readTimeout(650, TimeUnit.MILLISECONDS)
        .callTimeout(900, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    fun startPassiveDiscovery() {
        if (listenerJob?.isActive == true) return
        startNsdDiscovery()
        listenerJob = scope.launch(Dispatchers.IO) {
            val multicastLock = acquireMulticastLock()
            var sock: MulticastSocket? = null
            try {
                sock = MulticastSocket(DISCOVERY_PORT).apply {
                    reuseAddress = true
                    soTimeout = 1500
                    try {
                        @Suppress("DEPRECATION")
                        joinGroup(InetAddress.getByName(MULTICAST_GROUP))
                    } catch (_: Throwable) {
                    }
                }
                sendUdpProbes()
                val buf = ByteArray(4096)
                while (isActive) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                        val senderIp = packet.address?.hostAddress ?: continue
                        parseUdpBeacon(text, senderIp)
                    } catch (_: SocketTimeoutException) {
                        // Keep loop responsive to cancellation
                    } catch (_: Throwable) {
                        delay(500)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    sock?.close()
                } catch (_: Throwable) {
                }
                releaseMulticastLock(multicastLock)
            }
        }
    }

    fun stopPassiveDiscovery() {
        listenerJob?.cancel()
        listenerJob = null
        stopNsdDiscovery()
    }

    suspend fun runFullScan(ports: List<Int> = listOf(8000, 8443)): List<DiscoveredHost> = withContext(Dispatchers.IO) {
        if (_scanning.value) return@withContext _hosts.value
        _scanning.value = true
        val multicastLock = acquireMulticastLock()
        try {
            // 1. Fire UDP Multicast + Broadcast probes immediately
            sendUdpProbes()

            // 2. Active bounded /24 subnet scan on all physical private IPv4 NICs
            val localIps = getLocalLanIpv4s()
            val candidates = mutableListOf<Pair<String, Int>>()
            for (myIp in localIps.take(2)) {
                val prefix = myIp.substringBeforeLast('.')
                for (octet in 1..254) {
                    val target = "$prefix.$octet"
                    if (target == myIp) continue
                    for (p in ports) candidates.add(target to p)
                }
            }
            val sem = Semaphore(maxScanConcurrency.coerceIn(8, 48))
            coroutineScope {
                candidates.map { (ip, port) ->
                    async {
                        sem.withPermit {
                            probeHttpHost(ip, port, tls = port == 8443)
                        }
                    }
                }.awaitAll()
            }
        } finally {
            releaseMulticastLock(multicastLock)
            _scanning.value = false
        }
        _hosts.value
    }

    fun sendUdpProbes() {
        scope.launch(Dispatchers.IO) {
            val probeJson = JSONObject().apply {
                put("type", "securedrop_v2")
                put("kind", "probe")
                put("app", "SecureDrop Android")
                put("version", "3.1.0")
                put("ts", System.currentTimeMillis() / 1000L)
            }.toString().toByteArray(StandardCharsets.UTF_8)

            val targets = mutableSetOf(MULTICAST_GROUP, "255.255.255.255")
            for (ip in getLocalLanIpv4s()) {
                targets.add(ip.substringBeforeLast('.') + ".255")
            }
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket().apply { broadcast = true }
                for (t in targets) {
                    try {
                        val pkt = DatagramPacket(probeJson, probeJson.size, InetAddress.getByName(t), DISCOVERY_PORT)
                        ds.send(pkt)
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            } finally {
                ds?.close()
            }
        }
    }

    private fun parseUdpBeacon(jsonText: String, senderIp: String) {
        if (!SecureCrypto.isPrivateLanAddress(senderIp)) return
        try {
            val obj = JSONObject(jsonText)
            if (obj.optString("type") != "securedrop_v2") return
            if (obj.optString("kind") == "probe") return
            val ipsArr = obj.optJSONArray("ips")
            val primaryIp = (ipsArr?.optString(0)?.takeIf { it.isNotBlank() && SecureCrypto.isPrivateLanAddress(it) })
                ?: senderIp
            val host = DiscoveredHost(
                deviceId = obj.optString("device_id", primaryIp),
                name = obj.optString("name", "SecureDrop Host"),
                ip = primaryIp,
                webPort = obj.optInt("web_port", 8000),
                tcpPort = obj.optInt("tcp_port", 9001),
                tls = obj.optBoolean("tls", false),
                version = obj.optString("version", "3.0.0"),
                fingerprint = obj.optString("fingerprint", ""),
                discoveryMethod = obj.optString("discovery_method", "udp"),
            )
            upsertHost(host)
        } catch (_: Throwable) {
        }
    }

    private fun probeHttpHost(ip: String, port: Int, tls: Boolean) {
        if (!SecureCrypto.isPrivateLanAddress(ip)) return
        val scheme = if (tls) "https" else "http"
        val healthReq = Request.Builder().url("$scheme://$ip:$port/api/health").get().build()
        try {
            probeClient.newCall(healthReq).execute().use { resp ->
                if (!resp.isSuccessful) return
                val body = resp.body.string()
                val obj = JSONObject(body)
                if (!obj.optString("app").contains("SecureDrop", ignoreCase = true)) return
                val version = obj.optString("version", "3.0.0")
                var name = "SecureDrop ($ip)"
                var deviceId = "$ip:$port"
                var tcpPort = 9001
                try {
                    val infoReq = Request.Builder().url("$scheme://$ip:$port/api/info").get().build()
                    probeClient.newCall(infoReq).execute().use { ir ->
                        if (ir.isSuccessful) {
                            val io = JSONObject(ir.body.string().ifBlank { "{}" })
                            name = io.optString("device_name", name).ifBlank { name }
                            deviceId = io.optString("device_id", deviceId).ifBlank { deviceId }
                            tcpPort = io.optInt("tcp_port", 9001)
                        }
                    }
                } catch (_: Throwable) {
                }
                upsertHost(
                    DiscoveredHost(
                        deviceId = deviceId,
                        name = name,
                        ip = ip,
                        webPort = port,
                        tcpPort = tcpPort,
                        tls = tls,
                        version = version,
                        discoveryMethod = "subnet_scan",
                    )
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun startNsdDiscovery() {
        val mgr = nsdManager ?: return
        stopNsdDiscovery()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopNsdDiscovery()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                try {
                    @Suppress("DEPRECATION")
                    mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(si: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val ip = si.host?.hostAddress ?: return
                            if (!SecureCrypto.isPrivateLanAddress(ip)) return
                            val attrs = si.attributes
                            val name = attrs["name"]?.toString(StandardCharsets.UTF_8) ?: si.serviceName
                            val devId = attrs["id"]?.toString(StandardCharsets.UTF_8) ?: si.serviceName
                            val wp = attrs["wp"]?.toString(StandardCharsets.UTF_8)?.toIntOrNull() ?: si.port
                            val tp = attrs["tp"]?.toString(StandardCharsets.UTF_8)?.toIntOrNull() ?: 9001
                            val fp = attrs["fp"]?.toString(StandardCharsets.UTF_8) ?: ""
                            val ver = attrs["v"]?.toString(StandardCharsets.UTF_8) ?: "3.0.0"
                            upsertHost(
                                DiscoveredHost(
                                    deviceId = devId,
                                    name = name,
                                    ip = ip,
                                    webPort = if (wp > 0) wp else 8000,
                                    tcpPort = tp,
                                    version = ver,
                                    fingerprint = fp,
                                    discoveryMethod = "mdns",
                                )
                            )
                        }
                    })
                } catch (_: Throwable) {
                }
            }
        }
        nsdListener = listener
        try {
            mgr.discoverServices(MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Throwable) {
        }
    }

    private fun stopNsdDiscovery() {
        val mgr = nsdManager ?: return
        val listener = nsdListener ?: return
        nsdListener = null
        try {
            mgr.stopServiceDiscovery(listener)
        } catch (_: Throwable) {
        }
    }

    private fun upsertHost(host: DiscoveredHost) {
        val key = if (host.deviceId.isNotBlank() && host.deviceId != "node") host.deviceId else "${host.ip}:${host.webPort}"
        hostMap[key] = host
        _hosts.value = hostMap.values.sortedByDescending { it.lastSeenMs }
    }

    fun getLocalLanIpv4s(): List<String> {
        val ips = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val n = ni.name.lowercase()
                if (n.startsWith("tun") || n.startsWith("wg") || n.startsWith("docker") || n.startsWith("rmnet")) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val s = addr.hostAddress ?: continue
                        if (SecureCrypto.isPrivateLanAddress(s)) ips.add(s)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return ips.distinct()
    }

    private fun acquireMulticastLock(): WifiManager.MulticastLock? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock("securedrop_lan_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseMulticastLock(lock: WifiManager.MulticastLock?) {
        try {
            if (lock?.isHeld == true) lock.release()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val MULTICAST_GROUP = "239.255.45.67"
        const val DISCOVERY_PORT = 45678
        const val MDNS_SERVICE_TYPE = "_securedrop._tcp."
    }
}
