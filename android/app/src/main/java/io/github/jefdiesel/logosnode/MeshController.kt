package io.github.jefdiesel.logosnode

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Snapshot of the last mesh gate + dial pass, shown on the Connections screen. */
data class MeshSyncState(
    val mode: MeshMode = MeshMode.DEFAULT,
    val nodeGateSupported: Boolean = true,
    val wakuGateSupported: Boolean = true,
    val nodeGateApplied: Boolean = false,
    val wakuGateApplied: Boolean = false,
    val nodeGateFailed: Boolean = false,
    val wakuGateFailed: Boolean = false,
    val wakuRunning: Boolean = false,
    val nodeMessage: String? = null,
    val wakuMessage: String? = null,
    val dialMessage: String? = null,
    val connectedNodePeers: Set<String> = emptySet(),
    val connectedWakuPeers: Set<String> = emptySet(),
    val updatedAtMs: Long = 0L,
) {
    val meshModesAllowed: Boolean
        get() = MeshNetworkPolicy.meshModesAllowed(nodeGateSupported, wakuGateSupported, wakuRunning)
}

/** Result of dialing and verifying a scanned pairing QR. */
sealed class PairConnectResult {
    data class Connected(val device: PairedDevice, val banner: String) : PairConnectResult()
    object Cancelled : PairConnectResult()
    data class Failed(val message: String) : PairConnectResult()
}

/** Result of waiting for the node (and messaging runner, if running) to restart bound to a joined hotspot. */
enum class RestartWaitStatus {
    READY,
    CANCELLED,
    TIMED_OUT,
    HOTSPOT_LOST,
}

/**
 * Single-flight coalescing scheduler for mesh syncs: at most one sync runs at a time,
 * and a newer request submitted while one is running replaces any queued older request
 * (notifying all waiting callbacks with the newer sync's result).
 */
class MeshSyncCoalescer(
    private val executor: Executor,
    private val runSync: (reason: String) -> MeshSyncState,
    private val onNewRequestWhileRunning: () -> Unit = {},
    private val lastState: () -> MeshSyncState = { MeshSyncState() },
) {
    private val lock = Object()
    private var running = false
    private var queuedReason: String? = null
    private var queuedCallbacks = mutableListOf<(MeshSyncState) -> Unit>()
    private var shutdown = false
    @Volatile private var lastResult: MeshSyncState? = null

    private fun fallbackState(error: String): MeshSyncState {
        val base = lastResult ?: try { lastState() } catch (_: Exception) { MeshSyncState() }
        return base.copy(nodeMessage = error)
    }

    fun request(reason: String, onDone: ((MeshSyncState) -> Unit)? = null) {
        var startNow = false
        synchronized(lock) {
            if (shutdown) {
                val fallback = fallbackState("Sync cancelled.")
                onDone?.let { cb -> try { cb(fallback) } catch (_: Exception) {} }
                return
            }
            queuedReason = reason
            if (onDone != null) queuedCallbacks += onDone
            if (!running) {
                running = true
                startNow = true
            }
        }
        if (!startNow) {
            onNewRequestWhileRunning()
            return
        }
        try {
            executor.execute { drain() }
        } catch (_: Exception) {
            val cbs: List<(MeshSyncState) -> Unit>
            synchronized(lock) {
                running = false
                queuedReason = null
                cbs = queuedCallbacks
                queuedCallbacks = mutableListOf()
            }
            val fallback = fallbackState("Sync could not be started.")
            cbs.forEach { try { it(fallback) } catch (_: Exception) {} }
        }
    }

    private fun drain() {
        while (true) {
            val reason: String
            val cbs: List<(MeshSyncState) -> Unit>
            synchronized(lock) {
                val r = queuedReason
                if (r == null || shutdown) {
                    running = false
                    val leftover = queuedCallbacks
                    queuedCallbacks = mutableListOf()
                    if (leftover.isNotEmpty()) {
                        val fallback = fallbackState("Sync cancelled.")
                        leftover.forEach { try { it(fallback) } catch (_: Exception) {} }
                    }
                    return
                }
                reason = r
                queuedReason = null
                cbs = queuedCallbacks
                queuedCallbacks = mutableListOf()
            }
            val result = try {
                runSync(reason).also { lastResult = it }
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                fallbackState("Sync failed: ${e.message ?: e.javaClass.simpleName}.")
            }
            cbs.forEach { try { it(result) } catch (_: Exception) {} }
        }
    }

    fun shutdown() {
        val leftover: List<(MeshSyncState) -> Unit>
        synchronized(lock) {
            shutdown = true
            queuedReason = null
            leftover = queuedCallbacks
            queuedCallbacks = mutableListOf()
        }
        if (leftover.isNotEmpty()) {
            val fallback = fallbackState("Sync cancelled.")
            leftover.forEach { try { it(fallback) } catch (_: Exception) {} }
        }
    }
}

/**
 * Coordinates applying the peer gate to both nodes, dialing paired devices with backoff,
 * and verifying scanned devices before saving them. Pure Kotlin only for JVM unit tests.
 *
 * One instance per process (held by [NodeService.mesh]) so every sync shares pending pairing ids
 * and per-peer in-flight dial tracking.
 */
class MeshController(
    private val modeStore: MeshFiles,
    private val pairedStore: PairedDeviceStore,
    private val node: MeshNode,
    private val waku: MeshWaku,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = {},
    private val dialRunner: (() -> Unit) -> Unit = DEFAULT_DIAL_RUNNER,
    private val onNodeRestartRequired: (String) -> Unit = {},
    private val gatewayIpv4: () -> String? = { null },
) {
    private data class PendingPair(val nodeId: String, val wakuId: String?)

    private val syncGen = AtomicLong(0)
    private val pendingLock = Object()
    private val pendingPairs = ArrayList<PendingPair>()
    /** Serialises node and Waku gate POSTs so every POST reads the current paired + pending sets at send time. */
    private val nodeGateLock = Object()
    private val wakuGateLock = Object()
    /** Per-(peer, target-addrs) in-flight dial keys so duplicate ticks dedupe while fresh addresses never wait behind stale dials. */
    private val inFlightDials = ConcurrentHashMap.newKeySet<String>()
    /** Devices whose current local addresses were just saved by discovery: dial those fresh addresses alone on the next tick. */
    private val freshlyDiscoveredNode = ConcurrentHashMap.newKeySet<String>()
    private val freshlyDiscoveredWaku = ConcurrentHashMap.newKeySet<String>()

    @Volatile var state: MeshSyncState = MeshSyncState(mode = modeStore.readMode())
        private set

    /** Runtime-detected Waku peer-gate support: null until a running Waku answers Applied or Unsupported. */
    @Volatile var wakuGateDetected: Boolean? = null
        private set

    /** Interrupts any in-progress dial backoff wait so a newer coalesced sync can run promptly. */
    fun interruptBackoff() {
        syncGen.incrementAndGet()
    }

    /** Marks [nodeId] as freshly discovered so the next dial tick tries its fresh current addresses alone first. */
    fun noteDiscovered(nodeId: String) {
        val id = nodeId.trim()
        if (id.isNotEmpty()) {
            freshlyDiscoveredNode.add(id)
            freshlyDiscoveredWaku.add(id)
        }
    }

    private fun dialKey(prefix: String, peerId: String, addrs: List<String>): String =
        "$prefix:$peerId|${addrs.joinToString(",")}"

    private fun effectiveAllowedNodeIds(devices: List<PairedDevice>): List<String> {
        val pending = synchronized(pendingLock) { pendingPairs.map { it.nodeId } }
        return (devices.map { it.nodeId } + pending).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun effectiveAllowedWakuIds(devices: List<PairedDevice>): List<String> {
        val pending = synchronized(pendingLock) { pendingPairs.mapNotNull { it.wakuId } }
        return (devices.mapNotNull { it.allowedWakuId } + pending)
            .map { it.trim() }
            .filter { MeshQr.isValidBase58PeerId(it) }
            .distinct()
    }

    private fun applyNodeGateLocked(mode: MeshMode): GateResult = synchronized(nodeGateLock) {
        val ids = effectiveAllowedNodeIds(pairedStore.list())
        node.setAllowedPeers(mode, ids)
    }

    private fun applyWakuGateLocked(mode: MeshMode): GateResult = synchronized(wakuGateLock) {
        val ids = effectiveAllowedWakuIds(pairedStore.list())
        waku.setGate(mode, ids)
    }

    /**
     * Launches [block] only if no dial for [key] is already in flight.
     * Returns the completion latch if a new dial was started, or null if one was already in flight or submission failed.
     */
    private fun launchDial(key: String, block: () -> Unit): CountDownLatch? {
        if (!inFlightDials.add(key)) return null
        val done = CountDownLatch(1)
        return try {
            dialRunner {
                try {
                    block()
                } finally {
                    inFlightDials.remove(key)
                    done.countDown()
                }
            }
            done
        } catch (_: Exception) {
            inFlightDials.remove(key)
            done.countDown()
            null
        }
    }

    /**
     * Applies the current mode's peer gate to the blockchain node (and Waku when running),
     * always including any in-progress pairing peer ids, then in Mesh only / Bridge dials
     * not-yet-connected paired devices with backoff.
     *
     * If either node (or a running Waku node) reports the peer gate unsupported (404),
     * saves [MeshMode.ONLINE] and sends gate "off" to whichever node(s) support the gate,
     * so saved mode and running gates never disagree with the Online UI.
     */
    fun sync(
        reason: String,
        privateWifiAllowed: Boolean,
        wakuRunning: Boolean,
        backoffMs: List<Long> = DEFAULT_BACKOFF_MS,
        sleep: ((Long) -> Unit)? = null,
        dialWaitMs: Long = DEFAULT_DIAL_WAIT_MS,
    ): MeshSyncState {
        val gen = syncGen.incrementAndGet()
        val savedMode = modeStore.readMode()

        var nodeSupported = state.nodeGateSupported
        var nodeApplied = false
        var nodeFailed = false
        var nodeMsg: String? = null
        when (val r = applyNodeGateLocked(savedMode)) {
            is GateResult.Applied -> {
                nodeSupported = true
                nodeApplied = true
                log("mesh ($reason): node gate ${r.mode} (${r.peers.size} peer(s), disconnected ${r.disconnected.size})")
            }
            is GateResult.Unsupported -> {
                nodeSupported = false
                nodeMsg = r.message
                log("mesh ($reason): ${r.message}")
            }
            is GateResult.Offline -> {
                nodeMsg = r.message
            }
            is GateResult.Failed -> {
                nodeFailed = true
                nodeMsg = r.message
                log("mesh ($reason): ${r.message}")
            }
        }

        var wakuSupported = if (wakuRunning) state.wakuGateSupported else true
        var wakuApplied = false
        var wakuFailed = false
        var wakuMsg: String? = null
        if (wakuRunning) {
            when (val r = applyWakuGateLocked(savedMode)) {
                is GateResult.Applied -> {
                    wakuSupported = true
                    wakuGateDetected = true
                    wakuApplied = true
                    log("mesh ($reason): waku gate ${r.mode} (${r.peers.size} peer(s))")
                }
                is GateResult.Unsupported -> {
                    wakuSupported = false
                    wakuGateDetected = false
                    wakuMsg = r.message
                    log("mesh ($reason): ${r.message}")
                }
                is GateResult.Offline -> {
                    wakuMsg = r.message
                }
                is GateResult.Failed -> {
                    wakuFailed = true
                    wakuMsg = r.message
                    log("mesh ($reason): ${r.message}")
                }
            }
        }

        val meshAllowed = MeshNetworkPolicy.meshModesAllowed(nodeSupported, wakuSupported, wakuRunning)
        var effectiveMode = savedMode
        if (!meshAllowed && savedMode != MeshMode.ONLINE) {
            modeStore.writeMode(MeshMode.ONLINE)
            effectiveMode = MeshMode.ONLINE
            log("mesh ($reason): peer gate unsupported; saving Online and turning gate off")
            if (nodeSupported) {
                nodeApplied = applyNodeGateLocked(MeshMode.ONLINE) is GateResult.Applied
            }
            if (wakuRunning && wakuSupported) {
                wakuApplied = applyWakuGateLocked(MeshMode.ONLINE) is GateResult.Applied
            }
            if (MeshMode.requiresNodeRestart(savedMode, MeshMode.ONLINE)) {
                onNodeRestartRequired("peer gate unsupported ($reason)")
            }
        }

        val devices = pairedStore.list()
        var dialMsg: String? = null
        if (effectiveMode.dialsMesh && meshAllowed && devices.isNotEmpty()) {
            if (!privateWifiAllowed) {
                dialMsg = "Mesh dialing paused: connect to a phone's network, or mark this Wi-Fi as private."
            } else {
                dialMsg = dialPairedWithBackoff(
                    devices = devices,
                    wakuRunning = wakuRunning && wakuSupported,
                    gen = gen,
                    backoffMs = backoffMs,
                    sleep = sleep,
                    dialWaitMs = dialWaitMs,
                )
            }
        }

        val connectedNode = readNodePeers()
        val connectedWaku = if (wakuRunning) readWakuPeers() else emptySet()
        pairedStore.markSeen(connectedNode, connectedWaku, nowMs())

        val next = MeshSyncState(
            mode = effectiveMode,
            nodeGateSupported = nodeSupported,
            wakuGateSupported = wakuSupported,
            nodeGateApplied = nodeApplied,
            wakuGateApplied = wakuApplied,
            nodeGateFailed = nodeFailed,
            wakuGateFailed = wakuFailed,
            wakuRunning = wakuRunning,
            nodeMessage = nodeMsg,
            wakuMessage = wakuMsg,
            dialMessage = dialMsg,
            connectedNodePeers = connectedNode,
            connectedWakuPeers = connectedWaku,
            updatedAtMs = nowMs(),
        )
        state = next
        return next
    }

    /** Refreshes live connected peer lists without re-sending gates or dialing. */
    fun refreshConnected(wakuRunning: Boolean): MeshSyncState {
        // the screen's refresh: a read that fails (the node busy catching up after a restart) keeps the last answer
        // instead of showing every paired phone as "not connected"
        val connectedNode = (node.connectedPeers() as? PeerListResult.Ok)?.peers ?: state.connectedNodePeers
        val connectedWaku = if (wakuRunning) (waku.connectedPeers() as? PeerListResult.Ok)?.peers ?: state.connectedWakuPeers else emptySet()
        pairedStore.markSeen(connectedNode, connectedWaku, nowMs())
        val next = state.copy(
            mode = modeStore.readMode(),
            wakuRunning = wakuRunning,
            connectedNodePeers = connectedNode,
            connectedWakuPeers = connectedWaku,
            updatedAtMs = nowMs(),
        )
        state = next
        return next
    }

    /**
     * Waits up to [timeoutMs] (default 60 s) after joining a peer hotspot until the blockchain node
     * (and messaging runner, when [waitWaku] is true) has restarted with [targetHandle] and answers
     * its local API, before the 90 s pairing connect window starts.
     */
    fun waitForHotspotRestart(
        targetHandle: Long,
        currentHandle: () -> Long?,
        nodeBoundHandle: () -> Long?,
        nodeReady: () -> Boolean,
        waitWaku: Boolean,
        wakuBoundHandle: () -> Long?,
        wakuReady: () -> Boolean,
        timeoutMs: Long = DEFAULT_RESTART_WAIT_MS,
        pollIntervalMs: Long = 500L,
        onProgress: (String) -> Unit = {},
        cancelled: () -> Boolean = { false },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): RestartWaitStatus {
        onProgress(RESTART_PROGRESS_MESSAGE)
        val deadline = nowMs() + timeoutMs
        while (true) {
            if (cancelled() || Thread.currentThread().isInterrupted) {
                return RestartWaitStatus.CANCELLED
            }
            if (currentHandle() != targetHandle) {
                return RestartWaitStatus.HOTSPOT_LOST
            }
            val nodeOk = nodeBoundHandle() == targetHandle && nodeReady()
            val wakuOk = !waitWaku || (wakuBoundHandle() == targetHandle && wakuReady())
            if (nodeOk && wakuOk) {
                return RestartWaitStatus.READY
            }
            if (nowMs() >= deadline) {
                return RestartWaitStatus.TIMED_OUT
            }
            try {
                sleep(pollIntervalMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return RestartWaitStatus.CANCELLED
            }
        }
    }

    /**
     * Dials a scanned device on both nodes and waits up to [timeoutMs] (default 90 s) until its
     * peer id(s) appear in the connected-peer lists.
     * Registers the scanned peer ids as pending so any concurrent [sync] keeps them in the gate.
     * Never starts a second dial for a peer while one is already in flight.
     * Saves the paired device ONLY once connected; otherwise restores the gate and returns Failed.
     */
    fun pairAndVerify(
        payload: MeshQr.Payload,
        wakuRunning: Boolean,
        timeoutMs: Long = DEFAULT_PAIR_TIMEOUT_MS,
        pollIntervalMs: Long = 1_500L,
        onProgress: (String) -> Unit = {},
        cancelled: () -> Boolean = { false },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): PairConnectResult {
        val validWakuId = payload.wakuId?.trim()?.takeIf { MeshQr.isValidBase58PeerId(it) }
        val pending = PendingPair(payload.nodeId, validWakuId)
        synchronized(pendingLock) { pendingPairs += pending }
        var pendingRemoved = false
        fun removePending() {
            synchronized(pendingLock) {
                if (!pendingRemoved) {
                    pendingPairs.remove(pending)
                    pendingRemoved = true
                }
            }
        }

        try {
            if (cancelled() || Thread.currentThread().isInterrupted) {
                val wasInterrupted = Thread.interrupted()
                removePending()
                restoreSavedGate(modeStore.readMode(), wakuRunning)
                if (wasInterrupted) Thread.currentThread().interrupt()
                return PairConnectResult.Cancelled
            }

            val mode = modeStore.readMode()

            // Allow the scanned peer through the gate during pairing so Mesh only / Bridge can complete the handshake.
            val nodeGate = applyNodeGateLocked(mode)
            if (nodeGate is GateResult.Unsupported) {
                removePending()
                val switchedFromMeshOnly = MeshMode.requiresNodeRestart(mode, MeshMode.ONLINE)
                if (mode != MeshMode.ONLINE) {
                    modeStore.writeMode(MeshMode.ONLINE)
                    if (wakuRunning) applyWakuGateLocked(MeshMode.ONLINE)
                }
                state = state.copy(mode = modeStore.readMode(), nodeGateSupported = false, nodeMessage = nodeGate.message)
                if (switchedFromMeshOnly) {
                    onNodeRestartRequired("node peer gate unsupported")
                }
                return PairConnectResult.Failed(nodeGate.message)
            }
            if (nodeGate is GateResult.Offline) {
                return PairConnectResult.Failed("Blockchain node is not running. Start the node first.")
            }
            if (nodeGate is GateResult.Failed) {
                return PairConnectResult.Failed(nodeGate.message)
            }

            var requireWaku = false
            if (wakuRunning && validWakuId != null) {
                when (val wg = applyWakuGateLocked(mode)) {
                    is GateResult.Applied -> {
                        wakuGateDetected = true
                        requireWaku = true
                    }
                    is GateResult.Unsupported -> {
                        wakuGateDetected = false
                        removePending()
                        val switchedFromMeshOnly = MeshMode.requiresNodeRestart(mode, MeshMode.ONLINE)
                        if (mode != MeshMode.ONLINE) {
                            modeStore.writeMode(MeshMode.ONLINE)
                            applyNodeGateLocked(MeshMode.ONLINE)
                        } else {
                            restoreSavedGate(mode, wakuRunning)
                        }
                        state = state.copy(mode = modeStore.readMode(), wakuGateSupported = false, wakuMessage = wg.message)
                        if (switchedFromMeshOnly) {
                            onNodeRestartRequired("messaging peer gate unsupported")
                        }
                        return PairConnectResult.Failed(wg.message)
                    }
                    is GateResult.Offline -> requireWaku = false
                    is GateResult.Failed -> {
                        removePending()
                        restoreSavedGate(mode, wakuRunning)
                        return PairConnectResult.Failed(wg.message)
                    }
                }
            }

            // its name as everywhere (nickname here, else the name in its code), never a peer id
            val targetLabel = PhoneName.forCode(payload, pairedStore.list())
            onProgress("Connecting to $targetLabel…")

            val deadline = nowMs() + timeoutMs
            var attempt = 0
            val lastDialError = AtomicReference<String?>(null)
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) {
                    val wasInterrupted = Thread.interrupted()
                    removePending()
                    restoreSavedGate(modeStore.readMode(), wakuRunning)
                    if (wasInterrupted) Thread.currentThread().interrupt()
                    return PairConnectResult.Cancelled
                }

                // Launch at most ONE in-flight dial per (peer, target-addrs); fresh addresses never wait behind stale dials.
                if (attempt == 0 || attempt % 2 == 0) {
                    val now = nowMs()
                    val gw = gatewayIpv4()
                    val existing = pairedStore.list().firstOrNull { it.nodeId == payload.nodeId }
                    val nodeAddrs = MeshDiscoveryLogic.dialOrder(
                        qrAddrs = payload.nodeAddrs,
                        currentAddrs = existing?.currentNodeAddrs ?: emptyList(),
                        currentSeenMs = existing?.currentSeenMs,
                        nowMs = now,
                        gatewayIpv4 = gw,
                    ).map { MeshConnectionCheck.withPeerId(it, payload.nodeId) }.distinct()
                    if (nodeAddrs.isNotEmpty()) {
                        launchDial(dialKey("node", payload.nodeId, nodeAddrs)) {
                            for (addr in nodeAddrs) {
                                val r = node.dialPeer(addr)
                                if (r is DialResult.Failed) lastDialError.set(r.message)
                            }
                        }
                    }
                    if (requireWaku && validWakuId != null) {
                        val wakuAddrs = MeshDiscoveryLogic.dialOrder(
                            qrAddrs = payload.wakuAddrs,
                            currentAddrs = existing?.currentWakuAddrs ?: emptyList(),
                            currentSeenMs = existing?.currentSeenMs,
                            nowMs = now,
                            gatewayIpv4 = gw,
                        ).map { MeshConnectionCheck.withPeerId(it, validWakuId) }.distinct()
                        if (wakuAddrs.isNotEmpty()) {
                            launchDial(dialKey("waku", validWakuId, wakuAddrs)) {
                                val r = waku.connect(wakuAddrs)
                                if (r is DialResult.Failed) lastDialError.set(r.message)
                            }
                        }
                    }
                }

                val connectedNode = readNodePeers()
                val connectedWaku = if (requireWaku) readWakuPeers() else emptySet()
                if (MeshConnectionCheck.isConnected(payload.nodeId, validWakuId, connectedNode, connectedWaku, requireWaku)) {
                    val now = nowMs()
                    val status = if (payload.name != null) {
                        NameCheck.check(payload.name, payload.nodeId, validWakuId)
                    } else {
                        NameCheck.Status.NONE
                    }
                    val wakuSeenConnected = validWakuId != null && validWakuId in connectedWaku
                    val device = PairedDevice.fromQr(
                        payload = payload,
                        pairedAtMs = now,
                        lastSeenMs = now,
                        nameStatus = status,
                    ).copy(wakuVerified = wakuSeenConnected)
                    // Save before removing from pending so a concurrent sync never sees a gap.
                    pairedStore.addOrUpdate(device)
                    removePending()
                    state = state.copy(
                        connectedNodePeers = connectedNode,
                        connectedWakuPeers = connectedWaku,
                        updatedAtMs = now,
                    )
                    // named as everywhere else: its nickname (kept from an earlier pair), its LNS name, its phone model
                    val saved = pairedStore.list().firstOrNull { it.nodeId == device.nodeId } ?: device
                    return PairConnectResult.Connected(saved, MeshConnectionCheck.connectedBanner(saved.shortName(), payload.nodeId))
                }

                if (nowMs() >= deadline) break
                attempt++
                sleep(pollIntervalMs)
            }

            // Did not connect: never save the pair, remove pending, and restore the saved allowed list on both nodes.
            removePending()
            restoreSavedGate(modeStore.readMode(), wakuRunning)
            val detail = lastDialError.get()?.let { " ($it)" } ?: ""
            return PairConnectResult.Failed(
                "Could not connect to $targetLabel$detail. Make sure both phones are on the same network and each has scanned the other's code."
            )
        } catch (_: InterruptedException) {
            removePending()
            restoreSavedGate(modeStore.readMode(), wakuRunning)
            Thread.currentThread().interrupt()
            return PairConnectResult.Cancelled
        } finally {
            removePending()
        }
    }

    private fun restoreSavedGate(mode: MeshMode, wakuRunning: Boolean) {
        applyNodeGateLocked(mode)
        if (wakuRunning) applyWakuGateLocked(mode)
    }

    private fun dialPairedWithBackoff(
        devices: List<PairedDevice>,
        wakuRunning: Boolean,
        gen: Long,
        backoffMs: List<Long>,
        sleep: ((Long) -> Unit)?,
        dialWaitMs: Long,
    ): String? {
        val unsupportedError = AtomicReference<String?>(null)
        var finalMessage: String? = null
        for ((tick, delay) in backoffMs.withIndex()) {
            if (syncGen.get() != gen) return null
            if (delay > 0L) {
                if (sleep != null) {
                    sleep(delay)
                } else {
                    sleepInterruptible(delay, gen)
                }
            }
            if (syncGen.get() != gen) return null

            val connectedNode = readNodePeers()
            val connectedWaku = if (wakuRunning) readWakuPeers() else emptySet()
            val currentDevices = if (tick == 0) devices else pairedStore.list()
            val now = nowMs()
            val gw = gatewayIpv4()
            var needMore = false
            val tickError = AtomicReference<String?>(null)
            val launched = ArrayList<CountDownLatch>()
            var anyInFlight = false

            for (d in currentDevices) {
                if (d.nodeId in connectedNode) {
                    freshlyDiscoveredNode.remove(d.nodeId)
                } else {
                    needMore = true
                    val rawNodeAddrs = if (freshlyDiscoveredNode.remove(d.nodeId)) {
                        MeshDiscoveryLogic.freshCurrentAddrs(d.currentNodeAddrs, d.currentSeenMs, now)
                            .ifEmpty { MeshDiscoveryLogic.nodeDialAddrs(d, now, gw) }
                    } else {
                        MeshDiscoveryLogic.nodeDialAddrs(d, now, gw)
                    }
                    val addrs = rawNodeAddrs
                        .map { MeshConnectionCheck.withPeerId(it, d.nodeId) }
                        .distinct()
                    if (addrs.isNotEmpty()) {
                        val key = dialKey("node", d.nodeId, addrs)
                        val latch = launchDial(key) {
                            for (addr in addrs) {
                                when (val r = node.dialPeer(addr)) {
                                    is DialResult.Failed -> tickError.set(r.message)
                                    is DialResult.Unsupported -> {
                                        unsupportedError.set(r.message)
                                        return@launchDial
                                    }
                                    else -> {}
                                }
                            }
                        }
                        if (latch != null) {
                            launched += latch
                            anyInFlight = true
                        } else if (key in inFlightDials) {
                            anyInFlight = true
                        }
                    }
                }
                val allowedWaku = d.allowedWakuId
                if (wakuRunning && allowedWaku != null) {
                    if (allowedWaku in connectedWaku) {
                        freshlyDiscoveredWaku.remove(d.nodeId)
                    } else {
                        needMore = true
                        val rawWakuAddrs = if (freshlyDiscoveredWaku.remove(d.nodeId)) {
                            MeshDiscoveryLogic.freshCurrentAddrs(d.currentWakuAddrs, d.currentSeenMs, now)
                                .ifEmpty { MeshDiscoveryLogic.wakuDialAddrs(d, now, gw) }
                        } else {
                            MeshDiscoveryLogic.wakuDialAddrs(d, now, gw)
                        }
                        val addrs = rawWakuAddrs
                            .map { MeshConnectionCheck.withPeerId(it, allowedWaku) }
                            .distinct()
                        if (addrs.isNotEmpty()) {
                            val key = dialKey("waku", allowedWaku, addrs)
                            val latch = launchDial(key) {
                                when (val r = waku.connect(addrs)) {
                                    is DialResult.Failed -> tickError.set(r.message)
                                    is DialResult.Unsupported -> tickError.set(r.message)
                                    else -> {}
                                }
                            }
                            if (latch != null) {
                                launched += latch
                                anyInFlight = true
                            } else if (key in inFlightDials) {
                                anyInFlight = true
                            }
                        }
                    }
                }
            }
            val allDone = awaitDials(launched, dialWaitMs, gen)
            if (syncGen.get() != gen) return null
            unsupportedError.get()?.let { return it }
            if (!needMore) return null
            finalMessage = tickError.get() ?: if (!allDone || (anyInFlight && launched.isEmpty())) {
                "Connecting to paired devices…"
            } else {
                null
            }
        }
        return finalMessage
    }

    private fun awaitDials(latches: List<CountDownLatch>, maxWaitMs: Long, gen: Long): Boolean {
        if (latches.isEmpty() || latches.all { it.count == 0L }) return true
        if (maxWaitMs <= 0L) return false
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        for (latch in latches) {
            while (latch.count > 0L) {
                if (syncGen.get() != gen) return false
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) return false
                val step = minOf(remainingMs, 100L)
                try {
                    latch.await(step, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return true
    }

    private fun sleepInterruptible(delayMs: Long, gen: Long) {
        var remaining = delayMs
        while (remaining > 0L && syncGen.get() == gen) {
            val step = minOf(remaining, 250L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            remaining -= step
        }
    }

    private fun readNodePeers(): Set<String> = when (val r = node.connectedPeers()) {
        is PeerListResult.Ok -> r.peers
        else -> emptySet()
    }

    private fun readWakuPeers(): Set<String> = when (val r = waku.connectedPeers()) {
        is PeerListResult.Ok -> r.peers
        else -> emptySet()
    }

    companion object {
        const val DEFAULT_RESTART_WAIT_MS = 60_000L
        const val RESTART_PROGRESS_MESSAGE = "Restarting the node on the other phone's network…"
        const val DEFAULT_PAIR_TIMEOUT_MS = 90_000L
        const val DEFAULT_DIAL_WAIT_MS = 2_000L
        val DEFAULT_BACKOFF_MS = listOf(0L, 2_000L, 5_000L)

        private val DIAL_EXECUTOR = Executors.newCachedThreadPool { r ->
            Thread(r, "mesh-dial").apply { isDaemon = true }
        }
        val DEFAULT_DIAL_RUNNER: (() -> Unit) -> Unit = { task -> DIAL_EXECUTOR.execute(task) }
    }
}
