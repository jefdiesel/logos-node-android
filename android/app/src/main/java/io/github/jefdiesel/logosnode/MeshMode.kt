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

/**
 * Child-process environment additions for binding the blockchain node and messaging runner to a
 * joined peer hotspot via libmeshbind.so (LD_PRELOAD + LOGOS_BIND_NETWORK).
 * Returns an empty map when no handle is set or libmeshbind.so is absent (byte-identical Online env).
 */
object MeshBindEnv {
    const val LIB_NAME = "libmeshbind.so"
    const val ENV_LD_PRELOAD = "LD_PRELOAD"
    const val ENV_BIND_NETWORK = "LOGOS_BIND_NETWORK"

    fun build(networkHandle: Long?, libDir: String, libExists: Boolean): Map<String, String> {
        if (networkHandle == null || networkHandle == 0L || !libExists || libDir.isBlank()) {
            return emptyMap()
        }
        val cleanDir = libDir.trimEnd('/', '\\')
        return linkedMapOf(
            ENV_LD_PRELOAD to "$cleanDir/$LIB_NAME",
            ENV_BIND_NETWORK to java.lang.Long.toUnsignedString(networkHandle),
        )
    }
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

    /** Whether the hosted ([hosted] true) or the joined network is kept now. */
    fun isKept(hosted: Boolean): Boolean = synchronized(lock) { if (hosted) keptHosted else keptJoined }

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

/**
 * Tracks blockchain-node restarts required when mesh mode changes to or from [MeshMode.MESH_ONLY]
 * or when the joined peer hotspot network binding changes:
 * - Remembers the [MeshMode] written into user_config.yaml and the mode + bind handle the running process uses.
 * - Flags restarts requested while the node is starting (process not up yet) so they run once it is up.
 * - Defers restarts while the wallet is busy (retrying every [RETRY_INTERVAL_MS]) until the wallet
 *   is free, the node stops, or the saved mode and binding return to match the running process.
 */
class MeshNodeRestartTracker {
    sealed class Action {
        data class RestartNow(val reason: String) : Action()
        data class DeferredUntilStarted(val reason: String) : Action()
        data class DeferredWalletBusy(val reason: String, val busyReason: String, val message: String) : Action()
        data class Skip(val why: String) : Action()
    }

    private val lock = Object()
    private var configWrittenMode: MeshMode? = null
    private var runningMode: MeshMode? = null
    private var runningBindHandle: Long? = null
    private var pendingWhileStarting: String? = null
    private var retryReason: String? = null
    private var statusMessage: String? = null

    val writtenMode: MeshMode? get() = synchronized(lock) { configWrittenMode }
    val activeRunningMode: MeshMode? get() = synchronized(lock) { runningMode }
    val activeBindHandle: Long? get() = synchronized(lock) { runningBindHandle }
    val message: String? get() = synchronized(lock) { statusMessage }
    val pendingBusyReason: String? get() = synchronized(lock) { retryReason }
    val hasPendingStartRestart: Boolean get() = synchronized(lock) { pendingWhileStarting != null }
    val hasPendingBusyRetry: Boolean get() = synchronized(lock) { retryReason != null }

    fun onConfigWritten(mode: MeshMode) = synchronized(lock) {
        configWrittenMode = mode
    }

    /** True right after prepare() if [currentMode] now differs in MESH_ONLY-ness from the written config. */
    fun needsReprepareBeforeStart(currentMode: MeshMode): Boolean = synchronized(lock) {
        val written = configWrittenMode ?: return false
        MeshMode.requiresNodeRestart(written, currentMode)
    }

    fun onProcessStarted(mode: MeshMode, bindHandle: Long? = null) = synchronized(lock) {
        runningMode = mode
        runningBindHandle = bindHandle
    }

    fun onProcessStopped() = synchronized(lock) {
        runningMode = null
        runningBindHandle = null
        retryReason = null
        statusMessage = null
    }

    fun onSupervisorStopped() = synchronized(lock) {
        runningMode = null
        runningBindHandle = null
        configWrittenMode = null
        pendingWhileStarting = null
        retryReason = null
        statusMessage = null
    }

    /**
     * Called once the node process has started. Consumes any restart flag recorded while starting
     * and checks whether [currentMode] differs in MESH_ONLY-ness or [currentBindHandle] differs
     * from what this process started with.
     * Returns the restart reason to pass to [requestRestart], or null if no restart is needed.
     */
    fun consumePostStartReason(currentMode: MeshMode, currentBindHandle: Long? = null): String? = synchronized(lock) {
        val pending = pendingWhileStarting
        pendingWhileStarting = null
        if (retryReason != null) return null
        val runMode = runningMode ?: configWrittenMode ?: return null
        val modeDiffers = MeshMode.requiresNodeRestart(runMode, currentMode)
        val bindDiffers = runningMode != null && runningBindHandle != currentBindHandle
        if (!modeDiffers && !bindDiffers) return null
        when {
            pending != null -> pending
            bindDiffers -> REASON_NETWORK_BINDING_CHANGED
            else -> "mode changed during startup (${runMode.key} -> ${currentMode.key})"
        }
    }

    /**
     * Decides whether to restart the running node now, defer until started, defer while the wallet
     * is busy, or skip. [walletBusyReason] is invoked only when a restart would actually happen.
     */
    fun requestRestart(
        reason: String,
        processRunning: Boolean,
        nodeStarting: Boolean,
        blockedByLifecycle: Boolean,
        currentMode: MeshMode,
        walletBusyReason: () -> String?,
        currentBindHandle: Long? = null,
    ): Action {
        val runningSnapshot: MeshMode?
        synchronized(lock) {
            if (blockedByLifecycle) {
                pendingWhileStarting = null
                retryReason = null
                statusMessage = null
                return Action.Skip("node is stopping, held, or importing")
            }
            if (!processRunning) {
                retryReason = null
                statusMessage = null
                if (nodeStarting) {
                    pendingWhileStarting = reason
                    return Action.DeferredUntilStarted(reason)
                }
                pendingWhileStarting = null
                return Action.Skip("node is not running")
            }
            runningSnapshot = runningMode
            val modeDiffers = runningSnapshot == null || MeshMode.requiresNodeRestart(runningSnapshot, currentMode)
            val bindDiffers = runningSnapshot != null && runningBindHandle != currentBindHandle
            if (!modeDiffers && !bindDiffers) {
                pendingWhileStarting = null
                retryReason = null
                statusMessage = null
                return Action.Skip("mode and network binding already match running process (${runningSnapshot?.key})")
            }
        }

        val busy = walletBusyReason()
        synchronized(lock) {
            if (runningSnapshot != null && runningMode == null) {
                retryReason = null
                statusMessage = null
                return Action.Skip("node stopped")
            }
            pendingWhileStarting = null
            if (busy != null) {
                val msg = busyMessage(busy)
                retryReason = reason
                statusMessage = msg
                return Action.DeferredWalletBusy(reason, busy, msg)
            }
            retryReason = null
            statusMessage = null
            return Action.RestartNow(reason)
        }
    }

    companion object {
        const val RETRY_INTERVAL_MS = 30_000L
        const val REASON_NETWORK_BINDING_CHANGED = "network binding changed"

        fun busyMessage(reason: String): String =
            "Not restarting now: $reason. It restarts when the wallet is done."
    }
}
