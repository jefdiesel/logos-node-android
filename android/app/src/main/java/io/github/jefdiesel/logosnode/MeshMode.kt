package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject

/**
 * Local mesh connection modes, peer-gate request bodies, name-check stub, and pure connection rules.
 * Plain Kotlin + org.json only, so everything here runs in JVM unit tests.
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
    }
}

/** Builds the JSON body sent to both the blockchain node and the Waku runner peer-gate endpoints. */
object MeshGate {
    /**
     * Produces {"mode":"off|all|local","peers":[...]}.
     * In Mesh only ("all"), an empty list refuses every peer.
     */
    fun body(mode: MeshMode, peers: List<String>): String {
        val clean = peers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return JSONObject()
            .put("mode", mode.gateMode)
            .put("peers", JSONArray(clean))
            .toString()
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
}
