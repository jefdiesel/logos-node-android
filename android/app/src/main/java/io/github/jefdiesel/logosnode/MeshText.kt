package io.github.jefdiesel.logosnode

/**
 * The words of the Connections and Pair a device screens, apart from the views, so a JVM test can check them
 * (MeshTextTest). Plain words from the peer ids the two nodes report (MeshSyncState), never gate modes or raw counts
 * with "(s)" (Jef 2026-12-09: "Blockchain node: 116 nodes (1 nearby)", "Messages: 7 nodes").
 */
object MeshStatusText {

    /** One paired device's row: its name, then whether it is connected now, then each node on its own line. */
    data class DeviceRow(
        val name: String,
        val connection: String,
        val node: String,
        val messaging: String,
        val connectedNow: Boolean,
    ) {
        val lines: List<String> get() = listOf(name, connection, node, messaging)
    }

    fun nodeConnected(d: PairedDevice, st: MeshSyncState): Boolean = d.nodeId in st.connectedNodePeers

    fun messagingConnected(d: PairedDevice, st: MeshSyncState): Boolean {
        val w = d.wakuId
        return st.wakuRunning && !w.isNullOrBlank() && w in st.connectedWakuPeers
    }

    fun deviceRow(d: PairedDevice, st: MeshSyncState): DeviceRow {
        val node = nodeConnected(d, st)
        val msg = messagingConnected(d, st)
        val messaging = when {
            d.wakuId.isNullOrBlank() -> "Messaging: not paired"
            msg -> "Messaging: connected"
            !st.wakuRunning -> "Messaging: not connected (off on this phone)"
            else -> "Messaging: not connected"
        }
        return DeviceRow(
            name = d.displayLabel(),
            connection = if (node || msg) "Connected now" else "Paired, not connected",
            node = if (node) "Node: connected" else "Node: not connected",
            messaging = messaging,
            connectedNow = node || msg,
        )
    }

    /** Paired devices whose blockchain node is connected now. */
    fun nearbyNodes(devices: List<PairedDevice>, st: MeshSyncState): Int = devices.count { nodeConnected(it, st) }

    /** Paired devices whose messaging node is connected now. */
    fun nearbyMessaging(devices: List<PairedDevice>, st: MeshSyncState): Int = devices.count { messagingConnected(it, st) }

    private fun nodes(n: Int): String = when (n) {
        0 -> "no nodes yet"
        1 -> "1 node"
        else -> "${String.format(java.util.Locale.US, "%,d", n)} nodes"
    }

    /**
     * "(1 nearby: Pixel8)" when paired devices are connected (by their nicknames); "(none nearby)" in a mesh mode
     * with none; nothing Online.
     */
    private fun nearby(names: List<String>, mode: MeshMode): String = when {
        names.isNotEmpty() -> " (${names.size} nearby: ${names(names)})"
        mode.dialsMesh -> " (none nearby)"
        else -> ""
    }

    /** "Pixel8", "Pixel8 and Pixel4a", "Pixel8, Pixel4a and 2 more". */
    fun names(names: List<String>): String = when (names.size) {
        0 -> ""
        1 -> names[0]
        2 -> "${names[0]} and ${names[1]}"
        else -> "${names[0]}, ${names[1]} and ${names.size - 2} more"
    }

    /** "Blockchain node: 116 nodes (1 nearby: Pixel8)". */
    fun nodeLine(st: MeshSyncState, devices: List<PairedDevice>): String =
        "Blockchain node: " + nodes(st.connectedNodePeers.size) +
            nearby(devices.filter { nodeConnected(it, st) }.map { it.shortName() }, st.mode)

    /** "Messages: 7 nodes", or "Messages: off" when the messaging node isn't running. */
    fun messagesLine(st: MeshSyncState, devices: List<PairedDevice>): String =
        if (!st.wakuRunning) "Messages: off (turn it on in Settings > Node)"
        else "Messages: " + nodes(st.connectedWakuPeers.size) +
            nearby(devices.filter { messagingConnected(it, st) }.map { it.shortName() }, st.mode)

    /**
     * Settings > Connections' line in the wallet: "Mesh only · Pixel8 connected", "Bridge · 2 paired, none connected",
     * "Online · no paired devices"; "Bridge · 2 paired devices" when the node's process hasn't said lately ([live] null).
     */
    fun summary(mode: MeshMode, devices: List<PairedDevice>, live: MeshLive.Snapshot?): String {
        val n = devices.size
        if (n == 0) return "${mode.label} · no paired devices"
        if (live == null) return "${mode.label} · $n paired device" + (if (n == 1) "" else "s")
        val on = devices.filter { d -> d.nodeId in live.nodeIds || (d.allowedWakuId?.let { it in live.wakuIds } == true) }
        return when {
            on.isNotEmpty() -> "${mode.label} · ${names(on.map { it.shortName() })} connected"
            n == 1 -> "${mode.label} · ${devices[0].shortName()} not connected"
            else -> "${mode.label} · $n paired, none connected"
        }
    }

    /**
     * The status card's lines: the two counts, then anything that went wrong or is waiting (gate errors, dial
     * notes, a deferred restart, a store error), each on its own line so no problem is hidden by the counts.
     */
    fun statusLines(
        st: MeshSyncState,
        devices: List<PairedDevice>,
        restartMessage: String? = null,
        storeError: String? = null,
        resumeLine: String? = null,
    ): List<String> {
        val out = mutableListOf(nodeLine(st, devices), messagesLine(st, devices))
        listOfNotNull(resumeLine, st.nodeMessage, if (st.wakuRunning) st.wakuMessage else null, st.dialMessage, restartMessage, storeError)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { out += it }
        return out
    }
}

/**
 * The step line at the top of Pair a device: "1 Show your code ✓ · 2 Scan theirs · 3 Connect", updated as each step
 * completes, and one plain sentence of what is left.
 */
object PairSteps {
    data class State(
        /** This phone's QR code is ready to show (its node's peer id and a local address are known). */
        val codeReady: Boolean,
        /** The other phone's code was scanned and read. */
        val scanned: Boolean,
        /** Connecting to it now. */
        val connecting: Boolean = false,
        /** Connected and saved. */
        val connected: Boolean = false,
    )

    private const val DONE = " ✓"

    fun line(s: State): String {
        val one = "1 Show your code" + if (s.codeReady) DONE else ""
        val two = "2 Scan theirs" + if (s.scanned || s.connected) DONE else ""
        val three = when {
            s.connected -> "3 Connected$DONE"
            s.connecting -> "3 Connecting…"
            else -> "3 Connect"
        }
        return "$one · $two · $three"
    }

    /** What is left, in one sentence (also what TalkBack reads for the step line). */
    fun next(s: State): String = when {
        s.connected -> "Done. If the other phone hasn't scanned your code yet, let it scan now."
        s.connecting -> "Connecting to the other phone…"
        !s.codeReady -> "Waiting for this phone's code: the node needs to be running and on Wi-Fi or a hotspot."
        !s.scanned -> "Let the other phone scan your code, then scan theirs."
        else -> "Connect to the other phone."
    }
}
