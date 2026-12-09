package io.github.jefdiesel.logosnode

/**
 * Local mesh connection modes, peer-gate request bodies, name-check stub, and pure connection rules.
 * Plain Kotlin only, so everything here runs in JVM unit tests.
 */
enum class MeshMode(
    val key: String,
    val gateMode: String,
    val label: String,
    val summary: String,
) {
    ONLINE(
        key = "online",
        gateMode = "off",
        label = "Online",
        summary = "Normal mode. Connects to public peers over the internet.",
    ),
    MESH_ONLY(
        key = "mesh",
        gateMode = "all",
        label = "Mesh only",
        summary = "Local Wi-Fi only. Connects only to paired devices.",
    ),
    BRIDGE(
        key = "bridge",
        gateMode = "local",
        label = "Bridge",
        summary = "Online and local Wi-Fi. Local connections are paired devices only.",
    );

    val dialsMesh: Boolean get() = this == MESH_ONLY || this == BRIDGE

    companion object {
        val DEFAULT = ONLINE

        fun parse(text: String?): MeshMode? = when (text?.trim()?.lowercase()) {
            "online", "off" -> ONLINE
            "mesh", "mesh_only", "all" -> MESH_ONLY
            "bridge", "local" -> BRIDGE
            else -> null
        }

        /**
         * Changing to or from [MESH_ONLY] changes initial_peers in user_config.yaml,
         * so a running blockchain node must restart to read the new config.
         */
        fun requiresNodeRestart(from: MeshMode, to: MeshMode): Boolean =
            from != to && (from == MESH_ONLY || to == MESH_ONLY)
    }
}

/** Builds the JSON body sent to both the blockchain node and the Waku runner peer-gate endpoints. */
object MeshGate {
    /**
     * Produces {"mode":"off|all|local","peers":[...]} built directly without org.json escaping,
     * so no backslash escapes are ever emitted (the Waku runner refuses backslashes).
     * In Mesh only ("all"), an empty list refuses every peer.
     */
    fun body(mode: MeshMode, peers: List<String>): String {
        val clean = peers
            .map { it.trim() }
            .filter { isSafePeerId(it) }
            .distinct()
        val peersJson = clean.joinToString(separator = ",", prefix = "[", postfix = "]") { "\"$it\"" }
        return "{\"mode\":\"${mode.gateMode}\",\"peers\":$peersJson}"
    }

    private fun isSafePeerId(id: String): Boolean {
        if (id.isEmpty()) return false
        return id.all { c -> c.code in 0x21..0x7E && c != '"' && c != '\\' && c != '/' && c != ',' }
    }
}

/**
 * Online check that a claimed LNS name's on-chain records (node.chain / node.waku) match the device's peer ids.
 * Not implemented yet: always returns [Status.NOT_CHECKED], so claimed names stay marked "(not checked yet)".
 */
object NameCheck {
    enum class Status(val key: String) {
        NOT_CHECKED("not_checked"),
        VERIFIED("verified"),
        MISMATCH("mismatch"),
        NONE("none");

        companion object {
            fun parse(key: String?): Status = entries.firstOrNull { it.key == key } ?: NOT_CHECKED
        }
    }

    /** Stub: online verification of LNS node.chain / node.waku records is not available yet. */
    fun check(name: String, nodeId: String, wakuId: String?): Status {
        // TODO: look up LNS records node.chain and node.waku online and compare them to nodeId and wakuId.
        return Status.NOT_CHECKED
    }
}

/**
 * Pure rules for deciding when a paired or scanned device counts as connected.
 * A dial reply never proves a connection: the scanned peer ids must appear in the connected-peer lists.
 */
object MeshConnectionCheck {
    fun shortId(peerId: String): String =
        if (peerId.length <= 12) peerId else "${peerId.take(6)}…${peerId.takeLast(4)}"

    /** Banner shown once the scanned ids show up connected. */
    fun connectedBanner(name: String?, nodeId: String): String =
        if (!name.isNullOrBlank()) "Connected to $name" else "Connected to device ${shortId(nodeId)}"

    /**
     * True only when [nodeId] is in [connectedNodePeers], and (when [requireWaku] is true and [wakuId] is present)
     * [wakuId] is also in [connectedWakuPeers].
     */
    fun isConnected(
        nodeId: String,
        wakuId: String?,
        connectedNodePeers: Set<String>,
        connectedWakuPeers: Set<String>,
        requireWaku: Boolean,
    ): Boolean {
        if (nodeId.isBlank() || nodeId !in connectedNodePeers) return false
        if (requireWaku && !wakuId.isNullOrBlank() && wakuId !in connectedWakuPeers) return false
        return true
    }

    /** Appends /p2p/<peerId> to [addr] when it does not already carry a /p2p/ segment. */
    fun withPeerId(addr: String, peerId: String): String {
        val trimmed = addr.trim()
        if (trimmed.contains("/p2p/") || peerId.isBlank()) return trimmed
        return "${trimmed.trimEnd('/')}/p2p/$peerId"
    }

    /** Extracts the peer id after /p2p/ if [entry] is a multiaddr, or returns [entry] as a bare peer id. */
    fun extractPeerId(entry: String): String? {
        val s = entry.trim()
        if (s.isEmpty()) return null
        val idx = s.lastIndexOf("/p2p/")
        val id = if (idx >= 0) s.substring(idx + 5).substringBefore('/') else s
        return id.takeIf { it.isNotEmpty() }
    }
}

/** Where local mesh dialing is permitted, and whether Mesh modes can be enabled. */
object MeshNetworkPolicy {
    /** Mesh is offered only on this phone's private hotspot, a joined peer hotspot, or a Wi-Fi marked private. */
    fun isPrivateMeshAllowed(
        hostingHotspot: Boolean,
        joinedHotspot: Boolean,
        onWifi: Boolean,
        wifiMarkedPrivate: Boolean,
    ): Boolean = hostingHotspot || joinedHotspot || (onWifi && wifiMarkedPrivate)

    /** Mesh modes stay disabled when the blockchain node (or a running Waku node) returns 404 on its peer gate. */
    fun meshModesAllowed(
        nodeGateSupported: Boolean,
        wakuGateSupported: Boolean,
        wakuRunning: Boolean,
    ): Boolean = nodeGateSupported && (!wakuRunning || wakuGateSupported)

    /**
     * Whether to write Waku peer-gate keys (peer-gate-mode / allowed-peers) into config.json.
     * Uses the detected runner support when known; if unknown at config time, writes them only for
     * NODE_VARIANT "gate", which ships the gated runner.
     */
    fun writeWakuGateKeys(detectedSupport: Boolean?, nodeVariant: String): Boolean =
        detectedSupport ?: (nodeVariant == "gate")
}

/** Backoff schedule for runtime gate retries after blockchain node or Waku startup. */
object MeshGateRetry {
    val FAILED_BACKOFF_MS = listOf(5_000L, 10_000L, 30_000L, 60_000L)

    /**
     * Sleep duration before the next retry.
     * While still waiting for startup / Offline ([failedAttempts] == 0), polls every 2 s (5 s after 60 s).
     * After persistent HTTP / gate failures ([failedAttempts] >= 1), backs off 5 s, 10 s, 30 s, then every 60 s.
     */
    fun nextDelayMs(elapsedMs: Long, failedAttempts: Int): Long {
        if (failedAttempts <= 0) {
            return if (elapsedMs > 60_000L) 5_000L else 2_000L
        }
        val idx = minOf(failedAttempts - 1, FAILED_BACKOFF_MS.lastIndex)
        return FAILED_BACKOFF_MS[idx]
    }
}

/**
 * Tracks a pairing hotspot / joined peer hotspot kept alive after a successful pair under MeshRuntime.
 * Released when the node stops or after [idleTimeoutMs] (default 30 min) with no paired peer connected.
 */
class KeptHotspotTracker(
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
) {
    data class ReleaseAction(
        val stopHotspot: Boolean = false,
        val leaveHotspot: Boolean = false,
    ) {
        val any: Boolean get() = stopHotspot || leaveHotspot
    }

    private val lock = Object()
    private var keptHosted = false
    private var keptJoined = false
    private var idleSinceMs: Long? = null

    val hasKeptNetwork: Boolean get() = synchronized(lock) { keptHosted || keptJoined }

    fun adopt(hosted: Boolean, joined: Boolean) = synchronized(lock) {
        if (hosted) keptHosted = true
        if (joined) keptJoined = true
        if (hosted || joined) idleSinceMs = null
    }

    fun clear(hosted: Boolean = true, joined: Boolean = true) = synchronized(lock) {
        if (hosted) keptHosted = false
        if (joined) keptJoined = false
        if (!keptHosted && !keptJoined) idleSinceMs = null
    }

    fun releaseAll(): ReleaseAction = synchronized(lock) {
        val action = ReleaseAction(stopHotspot = keptHosted, leaveHotspot = keptJoined)
        keptHosted = false
        keptJoined = false
        idleSinceMs = null
        action
    }

    fun checkIdle(hasConnectedPairedPeer: Boolean, nowMs: Long): ReleaseAction = synchronized(lock) {
        if (!keptHosted && !keptJoined) return ReleaseAction()
        if (hasConnectedPairedPeer) {
            idleSinceMs = null
            return ReleaseAction()
        }
        val since = idleSinceMs
        if (since == null) {
            idleSinceMs = nowMs
            return ReleaseAction()
        }
        if (nowMs - since >= idleTimeoutMs) {
            val action = ReleaseAction(stopHotspot = keptHosted, leaveHotspot = keptJoined)
            keptHosted = false
            keptJoined = false
            idleSinceMs = null
            return action
        }
        return ReleaseAction()
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 30L * 60_000L
    }
}

/**
 * Tracks which specific active Wi-Fi network token (Android [android.net.Network]) the user marked as private.
 * Cleared on any change or loss of the default network so switching Wi-Fi networks never carries the mark over.
 */
class PrivateWifiMark<T : Any> {
    private val lock = Object()
    private var marked: T? = null
    private var lastDefault: T? = null

    fun mark(activeWifiNetwork: T?, isPrivate: Boolean) = synchronized(lock) {
        marked = if (isPrivate) activeWifiNetwork else null
        if (activeWifiNetwork != null) lastDefault = activeWifiNetwork
    }

    fun isMarked(activeWifiNetwork: T?): Boolean = synchronized(lock) {
        activeWifiNetwork != null && marked != null && marked == activeWifiNetwork
    }

    fun onDefaultAvailable(network: T) = synchronized(lock) {
        if ((lastDefault != null && lastDefault != network) || (marked != null && marked != network)) {
            marked = null
        }
        lastDefault = network
    }

    fun onDefaultLost(network: T?) = synchronized(lock) {
        if (network == null || lastDefault == network) {
            lastDefault = null
        }
        marked = null
    }

    fun onDefaultCapabilitiesChanged(network: T, isWifi: Boolean) = synchronized(lock) {
        if (!isWifi || (lastDefault != null && lastDefault != network) || (marked != null && marked != network)) {
            marked = null
        }
        lastDefault = network
    }

    fun clear() = synchronized(lock) {
        marked = null
    }
}
