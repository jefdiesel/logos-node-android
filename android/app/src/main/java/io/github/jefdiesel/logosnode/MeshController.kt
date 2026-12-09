package io.github.jefdiesel.logosnode

import java.util.concurrent.atomic.AtomicLong

/** Snapshot of the last mesh gate + dial pass, shown on the Connections screen. */
data class MeshSyncState(
    val mode: MeshMode = MeshMode.DEFAULT,
    val nodeGateSupported: Boolean = true,
    val wakuGateSupported: Boolean = true,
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
 * Coordinates applying the peer gate to both nodes, dialing paired devices with backoff,
 * and verifying scanned devices before saving them. Pure Kotlin + org.json for JVM unit tests.
 */
class MeshController(
    private val modeStore: MeshFiles,
    private val pairedStore: PairedDeviceStore,
    private val node: MeshNode,
    private val waku: MeshWaku,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = {},
) {
    private val syncGen = AtomicLong(0)

    @Volatile var state: MeshSyncState = MeshSyncState(mode = modeStore.readMode())
        private set

    /**
     * Applies the current mode's peer gate to the blockchain node (and Waku when running),
     * then in Mesh only / Bridge dials unpaired-not-yet-connected devices' last addresses with backoff.
     */
    fun sync(
        reason: String,
        privateWifiAllowed: Boolean,
        wakuRunning: Boolean,
        backoffMs: List<Long> = DEFAULT_BACKOFF_MS,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): MeshSyncState {
        val gen = syncGen.incrementAndGet()
        val mode = modeStore.readMode()
        val devices = pairedStore.list()
        val nodeIds = devices.map { it.nodeId }.filter { it.isNotBlank() }.distinct()
        val wakuIds = devices.mapNotNull { it.wakuId }.filter { it.isNotBlank() }.distinct()

        var nodeSupported = state.nodeGateSupported
        var nodeMsg: String? = null
        when (val r = node.setAllowedPeers(mode, nodeIds)) {
            is GateResult.Applied -> {
                nodeSupported = true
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
        var wakuMsg: String? = null
        if (wakuRunning) {
            when (val r = waku.setGate(mode, wakuIds)) {
                is GateResult.Applied -> {
                    wakuSupported = true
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

        var dialMsg: String? = null
        val meshAllowed = MeshNetworkPolicy.meshModesAllowed(nodeSupported, wakuSupported, wakuRunning)
        if (mode.dialsMesh && meshAllowed && devices.isNotEmpty()) {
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
            mode = mode,
            nodeGateSupported = nodeSupported,
            wakuGateSupported = wakuSupported,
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
     * Dials a scanned device on both nodes and waits until its peer id(s) appear in the connected-peer lists.
     * Saves the paired device ONLY once connected; otherwise restores the previous gate and returns Failed.
     */
    fun pairAndVerify(
        payload: MeshQr.Payload,
        wakuRunning: Boolean,
        timeoutMs: Long = 30_000L,
        pollIntervalMs: Long = 1_500L,
        onProgress: (String) -> Unit = {},
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): PairConnectResult {
        val mode = modeStore.readMode()
        val existing = pairedStore.list()
        val tempNodeIds = (existing.map { it.nodeId } + payload.nodeId).distinct()
        val tempWakuIds = (existing.mapNotNull { it.wakuId } + listOfNotNull(payload.wakuId)).distinct()

        // Allow the scanned peer through the gate during pairing so Mesh only / Bridge can complete the handshake.
        val nodeGate = node.setAllowedPeers(mode, tempNodeIds)
        if (nodeGate is GateResult.Unsupported) {
            state = state.copy(nodeGateSupported = false, nodeMessage = nodeGate.message)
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
                    state = state.copy(wakuGateSupported = false, wakuMessage = wg.message)
                    restoreSavedGate(mode, existing, wakuRunning)
                    return PairConnectResult.Failed(wg.message)
                }
                is GateResult.Offline -> requireWaku = false
                is GateResult.Failed -> {
                    restoreSavedGate(mode, existing, wakuRunning)
                    return PairConnectResult.Failed(wg.message)
                }
            }
        }

        val targetLabel = payload.name ?: "device ${MeshConnectionCheck.shortId(payload.nodeId)}"
        onProgress("Connecting to $targetLabel…")

        val deadline = nowMs() + timeoutMs
        var attempt = 0
        var lastDialError: String? = null
        while (true) {
            // Dial on first pass and every 2nd poll while waiting for the other side to scan our QR.
            if (attempt == 0 || attempt % 2 == 0) {
                for (addr in payload.nodeAddrs) {
                    val r = node.dialPeer(MeshConnectionCheck.withPeerId(addr, payload.nodeId))
                    if (r is DialResult.Failed) lastDialError = r.message
                }
                if (requireWaku && !payload.wakuId.isNullOrBlank()) {
                    for (addr in payload.wakuAddrs) {
                        val r = waku.connect(MeshConnectionCheck.withPeerId(addr, payload.wakuId))
                        if (r is DialResult.Failed) lastDialError = r.message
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
                pairedStore.addOrUpdate(device)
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

        // Did not connect: never save the pair, and restore the saved allowed list on both nodes.
        restoreSavedGate(mode, existing, wakuRunning)
        val detail = lastDialError?.let { " ($it)" } ?: ""
        return PairConnectResult.Failed(
            "Could not connect to $targetLabel$detail. Make sure both devices are on the same private Wi-Fi and both have scanned each other's QR codes."
        )
    }

    private fun restoreSavedGate(mode: MeshMode, saved: List<PairedDevice>, wakuRunning: Boolean) {
        node.setAllowedPeers(mode, saved.map { it.nodeId }.distinct())
        if (wakuRunning) waku.setGate(mode, saved.mapNotNull { it.wakuId }.distinct())
    }

    private fun dialPairedWithBackoff(
        devices: List<PairedDevice>,
        wakuRunning: Boolean,
        gen: Long,
        backoffMs: List<Long>,
        sleep: (Long) -> Unit,
    ): String? {
        var lastError: String? = null
        for (delay in backoffMs) {
            if (syncGen.get() != gen) return null
            if (delay > 0L) sleep(delay)
            if (syncGen.get() != gen) return null

            val connectedNode = readNodePeers()
            val connectedWaku = if (wakuRunning) readWakuPeers() else emptySet()
            var needMore = false

            for (d in devices) {
                if (d.nodeId !in connectedNode) {
                    needMore = true
                    for (addr in d.nodeAddrs) {
                        when (val r = node.dialPeer(MeshConnectionCheck.withPeerId(addr, d.nodeId))) {
                            is DialResult.Failed -> lastError = r.message
                            is DialResult.Unsupported -> return r.message
                            else -> {}
                        }
                    }
                }
                if (wakuRunning && !d.wakuId.isNullOrBlank() && d.wakuId !in connectedWaku) {
                    needMore = true
                    for (addr in d.wakuAddrs) {
                        when (val r = waku.connect(MeshConnectionCheck.withPeerId(addr, d.wakuId))) {
                            is DialResult.Failed -> lastError = r.message
                            is DialResult.Unsupported -> lastError = r.message
                            else -> {}
                        }
                    }
                }
            }
            if (!needMore) return null
        }
        return lastError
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
        val DEFAULT_BACKOFF_MS = listOf(0L, 2_000L, 5_000L)
    }
}
