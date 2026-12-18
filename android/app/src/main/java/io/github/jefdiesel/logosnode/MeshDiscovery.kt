package io.github.jefdiesel.logosnode

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure local-network discovery, gateway IP-swap, dial-order, and slow-retry rules.
 * Plain Kotlin only (no Android types), so every rule runs in JVM unit tests.
 */
object MeshDiscoveryLogic {
    const val SERVICE_TYPE = "_logosmesh._udp"
    const val PROTOCOL_VERSION = 1
    const val MAX_TXT_BYTES = 1024
    const val DEFAULT_NODE_UDP_PORT = 3000
    const val CURRENT_ADDR_TTL_MS = 10L * 60_000L
    const val RETRY_INTERVAL_MS = 60_000L
    const val FOUND_NOTE_TTL_MS = 2L * 60_000L

    data class Announcement(
        val version: Int = PROTOCOL_VERSION,
        val nodeId: String,
        val wakuId: String? = null,
        val nodePort: Int = DEFAULT_NODE_UDP_PORT,
        val wakuPort: Int? = null,
    )

    data class ResolvedAddrs(
        val nodeAddrs: List<String>,
        val wakuAddrs: List<String>,
    )

    /**
     * Discovery and announcement run ONLY while a dialing/accepting mesh mode (Mesh only or Bridge)
     * is active AND the current network is allowed for private mesh (hosted hotspot, joined hotspot,
     * or a Wi-Fi explicitly marked private). Never runs in Online mode or on unmarked Wi-Fi.
     */
    fun shouldRun(mode: MeshMode, privateMeshAllowed: Boolean): Boolean =
        mode.dialsMesh && privateMeshAllowed

    fun shouldRun(
        mode: MeshMode,
        hostingHotspot: Boolean,
        joinedHotspot: Boolean,
        onWifi: Boolean,
        wifiMarkedPrivate: Boolean,
    ): Boolean = mode.dialsMesh && MeshNetworkPolicy.isPrivateMeshAllowed(
        hostingHotspot = hostingHotspot,
        joinedHotspot = joinedHotspot,
        onWifi = onWifi,
        wifiMarkedPrivate = wifiMarkedPrivate,
    )

    /** Random, non-identifying service instance name (e.g. "lm-a1b2c3d4e5f6"). */
    fun randomServiceName(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(6)
        random.nextBytes(bytes)
        return "lm-" + bytes.joinToString("") { "%02x".format(it) }
    }

    /** True if [serviceType] matches [_logosmesh._udp] regardless of leading/trailing dots or case. */
    fun isMatchingServiceType(serviceType: String?): Boolean {
        if (serviceType.isNullOrBlank()) return false
        return serviceType.trim().trim('.').equals(SERVICE_TYPE, ignoreCase = true)
    }

    /** Extracts the first valid port (1..65535) for [transport] ("udp"/"tcp") from listen multiaddrs, else [defaultPort]. */
    fun extractPort(listenAddrs: List<String>, transport: String, defaultPort: Int): Int {
        val marker = "/$transport/"
        for (a in listenAddrs) {
            val idx = a.indexOf(marker)
            if (idx < 0) continue
            val p = a.substring(idx + marker.length).substringBefore('/').toIntOrNull()
            if (p != null && p in 1..65535) return p
        }
        return defaultPort
    }

    /** Strict port parser: digits only, no leading zero, 1..65535. */
    fun parsePort(raw: String?): Int? {
        if (raw == null || raw.isEmpty() || raw.length > 5) return null
        if (raw.startsWith("0")) return null
        if (!raw.all(Char::isDigit)) return null
        val port = raw.toIntOrNull() ?: return null
        return port.takeIf { it in 1..65535 }
    }

    /** Builds validated TXT record key/value pairs for announcing this phone, or null if invalid or > 1 KB. */
    fun buildTxt(announcement: Announcement): Map<String, String>? {
        if (announcement.version != PROTOCOL_VERSION) return null
        if (!MeshQr.isValidPeerId(announcement.nodeId)) return null
        if (announcement.nodePort !in 1..65535) return null
        if (announcement.wakuId != null && !MeshQr.isValidBase58PeerId(announcement.wakuId)) return null
        if (announcement.wakuPort != null && announcement.wakuPort !in 1..65535) return null

        val out = linkedMapOf(
            "v" to announcement.version.toString(),
            "n" to announcement.nodeId,
            "np" to announcement.nodePort.toString(),
        )
        if (announcement.wakuId != null) out["w"] = announcement.wakuId
        if (announcement.wakuPort != null) out["wp"] = announcement.wakuPort.toString()

        var totalBytes = 0
        for ((k, v) in out) {
            totalBytes += 1 + k.toByteArray(Charsets.UTF_8).size + 1 + v.toByteArray(Charsets.UTF_8).size
            if (totalBytes > MAX_TXT_BYTES) return null
        }
        return out
    }

    /**
     * Strictly parses and validates TXT attributes from a discovered service.
     * Enforces total TXT size <= [MAX_TXT_BYTES] (1 KB), `v=1`, valid `n` (MeshQr.isValidPeerId),
     * valid `np` (1..65535), optional `w` (MeshQr.isValidBase58PeerId), optional `wp` (1..65535).
     * Bad, incomplete, oversized, or foreign TXT returns null and never throws.
     */
    fun parseTxt(attributes: Map<String, ByteArray?>?): Announcement? = try {
        if (attributes == null || attributes.isEmpty()) {
            null
        } else {
            var totalBytes = 0
            var oversized = false
            for ((k, v) in attributes) {
                val keyLen = k.toByteArray(Charsets.UTF_8).size
                val valLen = v?.size ?: 0
                totalBytes += 1 + keyLen + (if (v != null) 1 + valLen else 0)
                if (totalBytes > MAX_TXT_BYTES) {
                    oversized = true
                    break
                }
            }
            if (oversized) {
                null
            } else {
                fun str(key: String): String? {
                    val bytes = attributes[key] ?: return null
                    return String(bytes, Charsets.UTF_8)
                }

                val versionStr = str("v")
                val nodeId = str("n")
                val nodePort = parsePort(str("np"))
                val hasWaku = attributes.containsKey("w")
                val wakuId = if (hasWaku) str("w") else null
                val hasWakuPort = attributes.containsKey("wp")
                val wakuPort = if (hasWakuPort) parsePort(str("wp")) else null

                when {
                    versionStr != PROTOCOL_VERSION.toString() -> null
                    nodeId == null || !MeshQr.isValidPeerId(nodeId) -> null
                    nodePort == null -> null
                    hasWaku && (wakuId == null || !MeshQr.isValidBase58PeerId(wakuId)) -> null
                    hasWakuPort && wakuPort == null -> null
                    else -> Announcement(
                        version = PROTOCOL_VERSION,
                        nodeId = nodeId,
                        wakuId = wakuId,
                        nodePort = nodePort,
                        wakuPort = wakuPort,
                    )
                }
            }
        }
    } catch (_: Exception) {
        null
    }

    /** Picks the first private or link-local IPv4 address from [addresses]; ignores IPv6, loopback, and public IPs. */
    fun pickPrivateIpv4(addresses: List<String>): String? {
        for (raw in addresses) {
            val ip = raw.trim()
            if (MeshQr.isPrivateOrLinkLocalIpv4(ip)) return ip
        }
        return null
    }

    /**
     * Matches [announcement] against [pairedDevices] by node peer id (`n`) or Waku peer id (`w`).
     * Always ignores this phone's own announcement ([ownNodeId] / [ownWakuId]) and any unpaired device.
     */
    fun matchPairedDevice(
        announcement: Announcement,
        pairedDevices: List<PairedDevice>,
        ownNodeId: String?,
        ownWakuId: String?,
    ): PairedDevice? {
        if (!ownNodeId.isNullOrBlank() && announcement.nodeId == ownNodeId) return null
        if (!ownWakuId.isNullOrBlank() && announcement.wakuId != null && announcement.wakuId == ownWakuId) return null
        pairedDevices.firstOrNull { it.nodeId == announcement.nodeId }?.let { return it }
        val w = announcement.wakuId
        if (w != null) {
            pairedDevices.firstOrNull { it.allowedWakuId == w }?.let { return it }
        }
        return null
    }

    /**
     * Builds fresh multiaddrs from a resolved private/link-local IPv4 and TXT ports in the exact QR format:
     * `/ip4/<ip>/udp/<np>/quic-v1` for the node and `/ip4/<ip>/tcp/<wp>` for Waku (when [wakuPort] is present).
     */
    fun buildMultiaddrs(ipv4: String, nodePort: Int, wakuPort: Int?): ResolvedAddrs? {
        val ip = ipv4.trim()
        if (!MeshQr.isPrivateOrLinkLocalIpv4(ip)) return null
        if (nodePort !in 1..65535) return null
        if (wakuPort != null && wakuPort !in 1..65535) return null
        val nodeAddr = "/ip4/$ip/udp/$nodePort/quic-v1"
        if (!MeshQr.isValidMultiaddr(nodeAddr)) return null
        val wakuAddrs = if (wakuPort != null) {
            val wakuAddr = "/ip4/$ip/tcp/$wakuPort"
            if (!MeshQr.isValidMultiaddr(wakuAddr)) return null
            listOf(wakuAddr)
        } else {
            emptyList()
        }
        return ResolvedAddrs(nodeAddrs = listOf(nodeAddr), wakuAddrs = wakuAddrs)
    }

    /**
     * Replaces the IPv4 host in each `/ip4/<ip>/...` multiaddr with [gatewayIpv4], keeping ports and suffixes.
     * IPv6, non-`/ip4/`, invalid multiaddrs, and duplicates are dropped.
     */
    fun swapIpv4(addrs: List<String>, gatewayIpv4: String?): List<String> {
        val gw = gatewayIpv4?.trim()?.takeIf { MeshQr.isPrivateOrLinkLocalIpv4(it) } ?: return emptyList()
        val out = ArrayList<String>(addrs.size)
        for (raw in addrs) {
            val addr = raw.trim()
            if (!addr.startsWith("/ip4/")) continue
            if (!MeshQr.isValidMultiaddr(addr)) continue
            val restIdx = addr.indexOf('/', startIndex = 5)
            if (restIdx <= 5) continue
            val candidate = "/ip4/$gw" + addr.substring(restIdx)
            if (MeshQr.isValidMultiaddr(candidate) && candidate !in out) {
                out += candidate
            }
        }
        return out
    }

    /**
     * Returns trimmed, deduplicated [currentAddrs] when [currentSeenMs] is within the last [ttlMs]
     * (10 minutes) of [nowMs], or an empty list when stale or absent.
     */
    fun freshCurrentAddrs(
        currentAddrs: List<String>,
        currentSeenMs: Long?,
        nowMs: Long,
        ttlMs: Long = CURRENT_ADDR_TTL_MS,
    ): List<String> {
        val fresh = currentSeenMs != null &&
            currentSeenMs > 0L &&
            nowMs >= currentSeenMs &&
            nowMs - currentSeenMs <= ttlMs
        if (!fresh) return emptyList()
        val out = LinkedHashSet<String>()
        for (a in currentAddrs) {
            val t = a.trim()
            if (t.isNotEmpty()) out += t
        }
        return out.toList()
    }

    /**
     * Builds the ordered, deduplicated multiaddrs to dial:
     * 1. [currentAddrs] when [currentSeenMs] is within the last [ttlMs] (10 minutes) of [nowMs],
     * 2. gateway candidates ([qrAddrs] with their IPv4 swapped for [gatewayIpv4]) if joined to a hotspot,
     * 3. [qrAddrs].
     */
    fun dialOrder(
        qrAddrs: List<String>,
        currentAddrs: List<String>,
        currentSeenMs: Long?,
        nowMs: Long,
        gatewayIpv4: String? = null,
        ttlMs: Long = CURRENT_ADDR_TTL_MS,
    ): List<String> {
        val out = LinkedHashSet<String>()
        for (a in freshCurrentAddrs(currentAddrs, currentSeenMs, nowMs, ttlMs)) {
            out += a
        }
        if (!gatewayIpv4.isNullOrBlank()) {
            for (a in swapIpv4(qrAddrs, gatewayIpv4)) {
                out += a
            }
        }
        for (a in qrAddrs) {
            val t = a.trim()
            if (t.isNotEmpty()) out += t
        }
        return out.toList()
    }

    fun nodeDialAddrs(device: PairedDevice, nowMs: Long, gatewayIpv4: String? = null): List<String> =
        dialOrder(device.nodeAddrs, device.currentNodeAddrs, device.currentSeenMs, nowMs, gatewayIpv4)

    fun wakuDialAddrs(device: PairedDevice, nowMs: Long, gatewayIpv4: String? = null): List<String> =
        dialOrder(device.wakuAddrs, device.currentWakuAddrs, device.currentSeenMs, nowMs, gatewayIpv4)

    /**
     * Whether the slow 60 s retry should trigger a sync: only while a dialing mesh mode is on,
     * private mesh is allowed, and at least one paired device is not yet connected.
     */
    fun shouldSlowRetry(
        mode: MeshMode,
        privateMeshAllowed: Boolean,
        devices: List<PairedDevice>,
        connectedNodePeers: Set<String>,
        connectedWakuPeers: Set<String>,
        wakuRunning: Boolean,
    ): Boolean {
        if (!mode.dialsMesh || !privateMeshAllowed || devices.isEmpty()) return false
        return devices.any { d ->
            !MeshConnectionCheck.isConnected(
                nodeId = d.nodeId,
                wakuId = d.allowedWakuId,
                connectedNodePeers = connectedNodePeers,
                connectedWakuPeers = connectedWakuPeers,
                requireWaku = wakuRunning,
            )
        }
    }

    /** Plain one-line status shown on Connections while linking up with a newly found paired phone, or null. */
    fun foundLine(
        foundNodeId: String?,
        foundAtMs: Long,
        nowMs: Long,
        devices: List<PairedDevice>,
        st: MeshSyncState,
        ttlMs: Long = FOUND_NOTE_TTL_MS,
    ): String? {
        if (foundNodeId == null || !st.mode.dialsMesh) return null
        if (nowMs < foundAtMs || nowMs - foundAtMs > ttlMs) return null
        val d = devices.firstOrNull { it.nodeId == foundNodeId } ?: return null
        if (MeshConnectionCheck.isConnected(d.nodeId, d.allowedWakuId, st.connectedNodePeers, st.connectedWakuPeers, st.wakuRunning)) {
            return null
        }
        return "Found ${d.shortName()} on this network"
    }
}

/**
 * Local-network peer discovery and announcement via Android [NsdManager].
 * Owned by [NodeService.MeshRuntime]. Only runs when [MeshDiscoveryLogic.shouldRun] is true
 * and the service is active; stops immediately when leaving a private network, switching to Online,
 * or stopping the service. Serializes resolves one at a time for older Android compatibility.
 */
class MeshDiscovery(
    private val context: Context,
    private val modeStore: MeshFiles,
    private val pairedStore: PairedDeviceStore,
    private val node: MeshNode,
    private val waku: MeshWaku,
    private val isWakuRunning: () -> Boolean,
    private val isDeviceConnected: (PairedDevice) -> Boolean = { false },
    private val onPeerFound: (device: PairedDevice, reason: String) -> Unit,
    private val log: (String) -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val stateLock = Object()
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mesh-discovery").apply { isDaemon = true }
    }
    private val updateQueued = AtomicBoolean(false)

    @Volatile private var serviceActive = false
    @Volatile private var lastOwnNodeId: String? = null
    @Volatile private var lastOwnWakuId: String? = null
    @Volatile private var lastFoundNodeId: String? = null
    @Volatile private var lastFoundAtMs: Long = 0L

    private var running = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var registeredServiceName: String? = null
    private var announced: MeshDiscoveryLogic.Announcement? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var resolveGeneration = 0L
    private val lastSyncTriggeredMs = ConcurrentHashMap<String, Long>()

    fun setServiceActive(active: Boolean, reason: String) {
        serviceActive = active
        if (!active) {
            stop(reason)
        } else {
            update(reason)
        }
    }

    /** Re-evaluates whether discovery/announcement should run and refreshes TXT if ids or ports changed. */
    fun update(reason: String) {
        if (!serviceActive) {
            stop(reason)
            return
        }
        if (!updateQueued.compareAndSet(false, true)) return
        try {
            worker.execute {
                updateQueued.set(false)
                doUpdate(reason)
            }
        } catch (e: Exception) {
            updateQueued.set(false)
            log("mesh discovery: update failed (${e.javaClass.simpleName})")
        }
    }

    /** Stops announcing and discovering immediately. Safe to call repeatedly from any thread. */
    fun stop(reason: String) {
        val reg: NsdManager.RegistrationListener?
        val disc: NsdManager.DiscoveryListener?
        val wasRunning: Boolean
        synchronized(stateLock) {
            wasRunning = running || discoveryListener != null || registrationListener != null
            running = false
            resolveGeneration++
            reg = registrationListener
            disc = discoveryListener
            registrationListener = null
            discoveryListener = null
            registeredServiceName = null
            announced = null
            resolveQueue.clear()
            resolving = false
        }
        lastFoundNodeId = null
        lastFoundAtMs = 0L
        lastSyncTriggeredMs.clear()

        if (!wasRunning) return
        val nsd = nsdManager() ?: return
        if (reg != null) {
            try {
                nsd.unregisterService(reg)
            } catch (e: Exception) {
                log("mesh discovery: stop announce failed (${e.javaClass.simpleName})")
            }
        }
        if (disc != null) {
            try {
                nsd.stopServiceDiscovery(disc)
            } catch (e: Exception) {
                log("mesh discovery: stop browse failed (${e.javaClass.simpleName})")
            }
        }
        log("mesh discovery: stopped ($reason)")
    }

    /** Plain one-line note for Connections when a paired phone was just found on this network. */
    fun foundLine(devices: List<PairedDevice>, st: MeshSyncState): String? =
        MeshDiscoveryLogic.foundLine(
            foundNodeId = lastFoundNodeId,
            foundAtMs = lastFoundAtMs,
            nowMs = nowMs(),
            devices = devices,
            st = st,
        )

    private fun nsdManager(): NsdManager? = try {
        context.applicationContext.getSystemService(NsdManager::class.java)
    } catch (e: Exception) {
        log("mesh discovery: service unavailable (${e.javaClass.simpleName})")
        null
    }

    private fun isAllowedNow(): Boolean {
        if (!serviceActive) return false
        val mode = modeStore.readMode()
        return MeshDiscoveryLogic.shouldRun(mode, MeshWifi.isPrivateMeshAllowed(context))
    }

    private fun doUpdate(reason: String) {
        if (!isAllowedNow()) {
            stop(reason)
            return
        }
        val nsd = nsdManager() ?: return

        startDiscoveryIfNeeded(nsd)

        val info = try { node.networkInfo() } catch (_: Exception) { null }
        val ownNodeId = info?.peerId?.takeIf { MeshQr.isValidPeerId(it) }
        val wakuUp = isWakuRunning()
        val wakuInfo = if (wakuUp) try { waku.selfIdentity() } catch (_: Exception) { null } else null
        val ownWakuId = wakuInfo?.peerId?.takeIf { MeshQr.isValidBase58PeerId(it) }
        lastOwnNodeId = ownNodeId
        lastOwnWakuId = ownWakuId

        val want = if (ownNodeId != null) {
            val nodePort = MeshDiscoveryLogic.extractPort(
                info?.listenAddresses.orEmpty(),
                "udp",
                MeshDiscoveryLogic.DEFAULT_NODE_UDP_PORT,
            )
            val wakuPort = if (ownWakuId != null) {
                MeshDiscoveryLogic.extractPort(
                    wakuInfo?.multiaddrs.orEmpty(),
                    "tcp",
                    MessagingSettings.TCP_PORT,
                )
            } else {
                null
            }
            MeshDiscoveryLogic.Announcement(
                nodeId = ownNodeId,
                wakuId = ownWakuId,
                nodePort = nodePort,
                wakuPort = wakuPort,
            )
        } else {
            null
        }

        // Re-check gate after socket reads so a sudden network change never registers on public Wi-Fi.
        if (!isAllowedNow()) {
            stop("network changed before announce")
            return
        }
        updateRegistration(nsd, want)
    }

    private fun startDiscoveryIfNeeded(nsd: NsdManager) {
        if (!isAllowedNow()) return
        val gen: Long
        val listener: NsdManager.DiscoveryListener
        synchronized(stateLock) {
            if (!serviceActive || discoveryListener != null) return
            running = true
            gen = resolveGeneration
            listener = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    synchronized(stateLock) {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            running = false
                        }
                    }
                    log("mesh discovery: browse start failed (error $errorCode)")
                    try {
                        nsd.stopServiceDiscovery(this)
                    } catch (_: Exception) {
                    }
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    log("mesh discovery: browse stop failed (error $errorCode)")
                }

                override fun onDiscoveryStarted(regType: String) {
                    val stale = synchronized(stateLock) {
                        resolveGeneration != gen || discoveryListener !== this
                    }
                    if (stale) {
                        try {
                            nsd.stopServiceDiscovery(this)
                        } catch (_: Exception) {
                        }
                    }
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    synchronized(stateLock) {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            running = false
                        }
                    }
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!MeshDiscoveryLogic.isMatchingServiceType(serviceInfo.serviceType)) return
                    enqueueResolve(nsd, serviceInfo, gen)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    val lostName = serviceInfo.serviceName ?: return
                    synchronized(stateLock) {
                        resolveQueue.removeAll { it.serviceName == lostName }
                    }
                }
            }
            discoveryListener = listener
        }
        try {
            nsd.discoverServices(MeshDiscoveryLogic.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            synchronized(stateLock) {
                if (discoveryListener === listener) {
                    discoveryListener = null
                    running = false
                }
            }
            log("mesh discovery: browse start failed (${e.javaClass.simpleName})")
        }
    }

    private fun updateRegistration(nsd: NsdManager, want: MeshDiscoveryLogic.Announcement?) {
        val oldReg: NsdManager.RegistrationListener?
        synchronized(stateLock) {
            if (want == announced && (want == null || registrationListener != null)) return
            oldReg = registrationListener
            registrationListener = null
            announced = null
            registeredServiceName = null
        }
        if (oldReg != null) {
            try {
                nsd.unregisterService(oldReg)
            } catch (e: Exception) {
                log("mesh discovery: stop announce failed (${e.javaClass.simpleName})")
            }
        }
        if (want == null || !isAllowedNow()) return

        val txt = MeshDiscoveryLogic.buildTxt(want) ?: return
        val name = MeshDiscoveryLogic.randomServiceName()
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = MeshDiscoveryLogic.SERVICE_TYPE
            port = want.nodePort
            for ((k, v) in txt) {
                setAttribute(k, v)
            }
        }
        val gen: Long
        val listener: NsdManager.RegistrationListener
        if (!isAllowedNow()) return
        synchronized(stateLock) {
            if (!serviceActive) return
            gen = resolveGeneration
            listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    val stale = synchronized(stateLock) {
                        if (resolveGeneration != gen || registrationListener !== this) {
                            true
                        } else {
                            registeredServiceName = serviceInfo.serviceName
                            false
                        }
                    }
                    if (stale) {
                        try {
                            nsd.unregisterService(this)
                        } catch (_: Exception) {
                        }
                    }
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(stateLock) {
                        if (registrationListener === this) {
                            registrationListener = null
                            announced = null
                            registeredServiceName = null
                        }
                    }
                    log("mesh discovery: announce failed (error $errorCode)")
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    synchronized(stateLock) {
                        if (registrationListener === this) {
                            registrationListener = null
                            announced = null
                            registeredServiceName = null
                        }
                    }
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    log("mesh discovery: stop announce failed (error $errorCode)")
                }
            }
            registrationListener = listener
            announced = want
            registeredServiceName = name
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            synchronized(stateLock) {
                if (registrationListener === listener) {
                    registrationListener = null
                    announced = null
                    registeredServiceName = null
                }
            }
            log("mesh discovery: announce failed (${e.javaClass.simpleName})")
        }
    }

    private fun enqueueResolve(nsd: NsdManager, serviceInfo: NsdServiceInfo, gen: Long) {
        val toStart: NsdServiceInfo?
        synchronized(stateLock) {
            if (!running || resolveGeneration != gen) return
            val ownName = registeredServiceName
            val svcName = serviceInfo.serviceName
            if (ownName != null && svcName == ownName) return
            if (svcName != null && resolveQueue.any { it.serviceName == svcName }) return
            if (resolveQueue.size >= MAX_RESOLVE_QUEUE) return
            if (resolving) {
                resolveQueue.addLast(serviceInfo)
                toStart = null
            } else {
                resolving = true
                toStart = serviceInfo
            }
        }
        if (toStart != null) {
            startResolve(nsd, toStart, gen)
        }
    }

    private fun startResolve(nsd: NsdManager, serviceInfo: NsdServiceInfo, gen: Long) {
        val settled = AtomicBoolean(false)
        val timeout = try {
            worker.schedule(
                {
                    if (settled.compareAndSet(false, true)) {
                        log("mesh discovery: resolve timed out")
                        drainNextResolve(nsd, gen)
                    }
                },
                RESOLVE_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: Exception) {
            null
        }
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                if (settled.compareAndSet(false, true)) {
                    timeout?.cancel(false)
                    log("mesh discovery: resolve failed (error $errorCode)")
                    drainNextResolve(nsd, gen)
                }
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                if (settled.compareAndSet(false, true)) {
                    timeout?.cancel(false)
                    drainNextResolve(nsd, gen)
                    try {
                        worker.execute { handleResolved(info, gen) }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(serviceInfo, listener)
        } catch (e: Exception) {
            if (settled.compareAndSet(false, true)) {
                timeout?.cancel(false)
                log("mesh discovery: resolve failed (${e.javaClass.simpleName})")
                drainNextResolve(nsd, gen)
            }
        }
    }

    private fun drainNextResolve(nsd: NsdManager, gen: Long) {
        val next: NsdServiceInfo?
        synchronized(stateLock) {
            if (!running || resolveGeneration != gen) {
                resolving = false
                resolveQueue.clear()
                return
            }
            next = if (resolveQueue.isEmpty()) {
                resolving = false
                null
            } else {
                resolveQueue.removeFirst()
            }
        }
        if (next != null) {
            startResolve(nsd, next, gen)
        }
    }

    private fun handleResolved(resolved: NsdServiceInfo, gen: Long) {
        val stillActive = synchronized(stateLock) { running && resolveGeneration == gen }
        if (!stillActive || !isAllowedNow()) return

        val ann = MeshDiscoveryLogic.parseTxt(resolved.attributes) ?: return
        val hosts: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            resolved.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(resolved.host)
        }
        val ipv4 = MeshDiscoveryLogic.pickPrivateIpv4(
            hosts.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
        ) ?: return

        val paired = pairedStore.list()
        val match = MeshDiscoveryLogic.matchPairedDevice(ann, paired, lastOwnNodeId, lastOwnWakuId) ?: return
        val addrs = MeshDiscoveryLogic.buildMultiaddrs(ipv4, ann.nodePort, ann.wakuPort) ?: return
        val now = nowMs()
        val update = pairedStore.updateCurrentAddrs(
            nodeId = match.nodeId,
            wakuId = match.allowedWakuId,
            currentNodeAddrs = addrs.nodeAddrs,
            currentWakuAddrs = addrs.wakuAddrs,
            seenMs = now,
        ) ?: return

        val device = update.device
        val alreadyConnected = isDeviceConnected(device)
        val prevSync = lastSyncTriggeredMs[device.nodeId] ?: 0L
        if (update.changed || !alreadyConnected) {
            lastFoundNodeId = device.nodeId
            lastFoundAtMs = now
        }
        if (update.changed || (!alreadyConnected && now - prevSync >= SYNC_COOLDOWN_MS)) {
            lastSyncTriggeredMs[device.nodeId] = now
            onPeerFound(device, "found ${device.shortName()} on this network")
        }
    }

    companion object {
        private const val MAX_RESOLVE_QUEUE = 32
        private const val RESOLVE_TIMEOUT_MS = 15_000L
        private const val SYNC_COOLDOWN_MS = 30_000L
    }
}
