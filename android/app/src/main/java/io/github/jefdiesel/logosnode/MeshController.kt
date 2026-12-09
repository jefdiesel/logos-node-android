package io.github.jefdiesel.logosnode

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Snapshot of the last mesh gate + dial pass, shown on the Connections screen. */
data class MeshSyncState(
    val mode: MeshMode = MeshMode.DEFAULT,
    val nodeGateSupported: Boolean = true,
    val wakuGateSupported: Boolean = true,
    val nodeGateApplied: Boolean = false,
    val wakuGateApplied: Boolean = false,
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
    data class Failed(val message: String) : PairConnectResult()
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
) {
    private val lock = Object()
    private var running = false
    private var queuedReason: String? = null
    private var queuedCallbacks = mutableListOf<(MeshSyncState) -> Unit>()
    private var shutdown = false

    fun request(reason: String, onDone: ((MeshSyncState) -> Unit)? = null) {
        var startNow = false
        synchronized(lock) {
            if (shutdown) {
                onDone?.let { cb -> try { cb(MeshSyncState()) } catch (_: Exception) {} }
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
            val fallback = MeshSyncState()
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
                        val fallback = MeshSyncState()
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
                runSync(reason)
            } catch (_: Exception) {
                MeshSyncState()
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
            val fallback = MeshSyncState()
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
) {
    private data class PendingPair(val nodeId: String, val wakuId: String?)

    private val syncGen = AtomicLong(0)
    private val pendingLock = Object()
    private val pendingPairs = ArrayList<PendingPair>()
    /** Per-peer in-flight dial keys ("node:<id>" / "waku:<id>"): at most one in-flight dial per peer. */
    private val inFlightDials = ConcurrentHashMap.newKeySet<String>()

    @Volatile var state: MeshSyncState = MeshSyncState(mode = modeStore.readMode())
        private set

    /** Interrupts any in-progress dial backoff wait so a newer coalesced sync can run promptly. */
    fun interruptBackoff() {
        syncGen.incrementAndGet()
    }

    private fun effectiveAllowedNodeIds(devices: List<PairedDevice>): List<String> {
        val pending = synchronized(pendingLock) { pendingPairs.map { it.nodeId } }
        return (devices.map { it.nodeId } + pending).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun effectiveAllowedWakuIds(devices: List<PairedDevice>): List<String> {
        val pending = synchronized(pendingLock) { pendingPairs.mapNotNull { it.wakuId } }
        return (devices.mapNotNull { it.wakuId } + pending).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    /**
     * Launches [block] only if no dial for [key] is already in flight.
     * Returns true if a new dial was started, false if one was already in flight or submission failed.
     */
    private fun launchDial(key: String, block: () -> Unit): Boolean {
        if (!inFlightDials.add(key)) return false
        return try {
            dialRunner {
                try {
                    block()
                } finally {
                    inFlightDials.remove(key)
                }
            }
            true
        } catch (_: Exception) {
            inFlightDials.remove(key)
            false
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
    ): MeshSyncState {
        val gen = syncGen.incrementAndGet()
        val savedMode = modeStore.readMode()
        val devices = pairedStore.list()
        val nodeIds = effectiveAllowedNodeIds(devices)
        val wakuIds = effectiveAllowedWakuIds(devices)

        var nodeSupported = state.nodeGateSupported
        var nodeApplied = false
        var nodeMsg: String? = null
        when (val r = node.setAllowedPeers(savedMode, nodeIds)) {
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
                nodeMsg = r.message
                log("mesh ($reason): ${r.message}")
            }
        }

        var wakuSupported = if (wakuRunning) state.wakuGateSupported else true
        var wakuApplied = false
        var wakuMsg: String? = null
        if (wakuRunning) {
            when (val r = waku.setGate(savedMode, wakuIds)) {
                is GateResult.Applied -> {
                    wakuSupported = true
                    wakuApplied = true
                    log("mesh ($reason): waku gate ${r.mode} (${r.peers.size} peer(s))")
                }
                is GateResult.Unsupported -> {
                    wakuSupported = false
                    wakuMsg = r.message
                    log("mesh ($reason): ${r.message}")
                }
                is GateResult.Offline -> {
                    wakuMsg = r.message
                }
                is GateResult.Failed -> {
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
                nodeApplied = node.setAllowedPeers(MeshMode.ONLINE, nodeIds) is GateResult.Applied
            }
            if (wakuRunning && wakuSupported) {
                wakuApplied = waku.setGate(MeshMode.ONLINE, wakuIds) is GateResult.Applied
            }
        }

        var dialMsg: String? = null
        if (effectiveMode.dialsMesh && meshAllowed && devices.isNotEmpty()) {
            if (!privateWifiAllowed) {
                dialMsg = "Mesh dialing paused: use a private hotspot or mark this Wi-Fi as private."
            } else {
                dialMsg = dialPairedWithBackoff(
                    devices = devices,
                    wakuRunning = wakuRunning && wakuSupported,
                    gen = gen,
                    backoffMs = backoffMs,
                    sleep = sleep,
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
        val connectedNode = readNodePeers()
        val connectedWaku = if (wakuRunning) readWakuPeers() else emptySet()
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
        val pending = PendingPair(payload.nodeId, payload.wakuId)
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
            val mode = modeStore.readMode()
            val existing = pairedStore.list()
            val tempNodeIds = effectiveAllowedNodeIds(existing)
            val tempWakuIds = effectiveAllowedWakuIds(existing)

            // Allow the scanned peer through the gate during pairing so Mesh only / Bridge can complete the handshake.
            val nodeGate = node.setAllowedPeers(mode, tempNodeIds)
            if (nodeGate is GateResult.Unsupported) {
                removePending()
                if (mode != MeshMode.ONLINE) {
                    modeStore.writeMode(MeshMode.ONLINE)
                    if (wakuRunning) waku.setGate(MeshMode.ONLINE, effectiveAllowedWakuIds(pairedStore.list()))
                }
                state = state.copy(mode = modeStore.readMode(), nodeGateSupported = false, nodeMessage = nodeGate.message)
                return PairConnectResult.Failed(nodeGate.message)
            }
            if (nodeGate is GateResult.Offline) {
                return PairConnectResult.Failed("Blockchain node is not running. Start the node first.")
            }
            if (nodeGate is GateResult.Failed) {
                return PairConnectResult.Failed(nodeGate.message)
            }

            var requireWaku = false
            if (wakuRunning && !payload.wakuId.isNullOrBlank()) {
                when (val wg = waku.setGate(mode, tempWakuIds)) {
                    is GateResult.Applied -> requireWaku = true
                    is GateResult.Unsupported -> {
                        removePending()
                        if (mode != MeshMode.ONLINE) {
                            modeStore.writeMode(MeshMode.ONLINE)
                            node.setAllowedPeers(MeshMode.ONLINE, effectiveAllowedNodeIds(pairedStore.list()))
                        } else {
                            restoreSavedGate(mode, wakuRunning)
                        }
                        state = state.copy(mode = modeStore.readMode(), wakuGateSupported = false, wakuMessage = wg.message)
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

            val targetLabel = payload.name ?: "device ${MeshConnectionCheck.shortId(payload.nodeId)}"
            onProgress("Connecting to $targetLabel…")

            val deadline = nowMs() + timeoutMs
            var attempt = 0
            val lastDialError = AtomicReference<String?>(null)
            while (true) {
                if (cancelled()) {
                    removePending()
                    restoreSavedGate(modeStore.readMode(), wakuRunning)
                    return PairConnectResult.Failed("Pairing cancelled.")
                }

                // Launch at most ONE in-flight dial per peer; skip if a previous dial is still running.
                if (attempt == 0 || attempt % 2 == 0) {
                    val nodeAddrs = payload.nodeAddrs.map { MeshConnectionCheck.withPeerId(it, payload.nodeId) }
                    if (nodeAddrs.isNotEmpty()) {
                        launchDial("node:${payload.nodeId}") {
                            for (addr in nodeAddrs) {
                                val r = node.dialPeer(addr)
                                if (r is DialResult.Failed) lastDialError.set(r.message)
                            }
                        }
                    }
                    if (requireWaku && !payload.wakuId.isNullOrBlank()) {
                        val wakuAddrs = payload.wakuAddrs.map { MeshConnectionCheck.withPeerId(it, payload.wakuId) }
                        if (wakuAddrs.isNotEmpty()) {
                            launchDial("waku:${payload.wakuId}") {
                                val r = waku.connect(wakuAddrs)
                                if (r is DialResult.Failed) lastDialError.set(r.message)
                            }
                        }
                    }
                }

                val connectedNode = readNodePeers()
                val connectedWaku = if (requireWaku) readWakuPeers() else emptySet()
                if (MeshConnectionCheck.isConnected(payload.nodeId, payload.wakuId, connectedNode, connectedWaku, requireWaku)) {
                    val now = nowMs()
                    val status = if (payload.name != null) {
                        NameCheck.check(payload.name, payload.nodeId, payload.wakuId)
                    } else {
                        NameCheck.Status.NONE
                    }
                    val device = PairedDevice(
                        nodeId = payload.nodeId,
                        wakuId = payload.wakuId,
                        label = payload.name ?: "",
                        claimedName = payload.name,
                        nodeAddrs = payload.nodeAddrs,
                        wakuAddrs = payload.wakuAddrs,
                        pairedAtMs = now,
                        lastSeenMs = now,
                        nameStatus = status,
                    )
                    // Save before removing from pending so a concurrent sync never sees a gap.
                    pairedStore.addOrUpdate(device)
                    removePending()
                    state = state.copy(
                        connectedNodePeers = connectedNode,
                        connectedWakuPeers = connectedWaku,
                        updatedAtMs = now,
                    )
                    return PairConnectResult.Connected(device, MeshConnectionCheck.connectedBanner(payload.name, payload.nodeId))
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
                "Could not connect to $targetLabel$detail. Make sure both devices are on the same private Wi-Fi and both have scanned each other's QR codes."
            )
        } finally {
            removePending()
        }
    }

    private fun restoreSavedGate(mode: MeshMode, wakuRunning: Boolean) {
        val saved = pairedStore.list()
        node.setAllowedPeers(mode, effectiveAllowedNodeIds(saved))
        if (wakuRunning) waku.setGate(mode, effectiveAllowedWakuIds(saved))
    }

    private fun dialPairedWithBackoff(
        devices: List<PairedDevice>,
        wakuRunning: Boolean,
        gen: Long,
        backoffMs: List<Long>,
        sleep: ((Long) -> Unit)?,
    ): String? {
        val lastError = AtomicReference<String?>(null)
        val unsupportedError = AtomicReference<String?>(null)
        for (delay in backoffMs) {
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
            var needMore = false

            for (d in devices) {
                if (d.nodeId !in connectedNode) {
                    needMore = true
                    val addrs = d.nodeAddrs.map { MeshConnectionCheck.withPeerId(it, d.nodeId) }
                    if (addrs.isNotEmpty()) {
                        launchDial("node:${d.nodeId}") {
                            for (addr in addrs) {
                                when (val r = node.dialPeer(addr)) {
                                    is DialResult.Failed -> lastError.set(r.message)
                                    is DialResult.Unsupported -> {
                                        unsupportedError.set(r.message)
                                        return@launchDial
                                    }
                                    else -> {}
                                }
                            }
                        }
                    }
                }
                if (wakuRunning && !d.wakuId.isNullOrBlank() && d.wakuId !in connectedWaku) {
                    needMore = true
                    val addrs = d.wakuAddrs.map { MeshConnectionCheck.withPeerId(it, d.wakuId) }
                    if (addrs.isNotEmpty()) {
                        launchDial("waku:${d.wakuId}") {
                            when (val r = waku.connect(addrs)) {
                                is DialResult.Failed -> lastError.set(r.message)
                                is DialResult.Unsupported -> lastError.set(r.message)
                                else -> {}
                            }
                        }
                    }
                }
            }
            unsupportedError.get()?.let { return it }
            if (!needMore) return null
        }
        return lastError.get()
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
        const val DEFAULT_PAIR_TIMEOUT_MS = 90_000L
        val DEFAULT_BACKOFF_MS = listOf(0L, 2_000L, 5_000L)

        private val DIAL_EXECUTOR = Executors.newCachedThreadPool { r ->
            Thread(r, "mesh-dial").apply { isDaemon = true }
        }
        val DEFAULT_DIAL_RUNNER: (() -> Unit) -> Unit = { task -> DIAL_EXECUTOR.execute(task) }
    }
}
