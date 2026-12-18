package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject

/** Result of sending a peer gate update to either the blockchain node or the Waku runner. */
sealed class GateResult {
    data class Applied(val mode: String, val peers: List<String>, val disconnected: List<String>) : GateResult()
    data class Unsupported(val message: String) : GateResult()
    data class Offline(val message: String) : GateResult()
    data class Failed(val code: Int, val message: String) : GateResult()
}

/** Result of asking either node to dial a peer address (never treated as proof of connection). */
sealed class DialResult {
    object Sent : DialResult()
    data class Unsupported(val message: String) : DialResult()
    object Offline : DialResult()
    data class Failed(val code: Int, val message: String) : DialResult()
}

/** Result of reading currently connected peer ids from either node. */
sealed class PeerListResult {
    data class Ok(val peers: Set<String>) : PeerListResult()
    data class Unsupported(val message: String) : PeerListResult()
    object Offline : PeerListResult()
    data class Failed(val code: Int, val message: String) : PeerListResult()
}

/** This blockchain node's own identity, addresses, and connected peers from GET /network/info. */
data class NodeNetworkInfo(
    val peerId: String?,
    val listenAddresses: List<String>,
    val connectedPeers: Set<String>,
)

/**
 * Mesh peer-gate and dial calls to the Logos blockchain node's local Unix-socket HTTP API.
 * Plain Kotlin + org.json with injectable transport so JVM unit tests can exercise every path and 404 case.
 */
class MeshNode(
    private val get: (path: String) -> Pair<Int, String>?,
    private val post: (path: String, body: String) -> Pair<Int, String>?,
) {
    constructor(files: NodeFiles, timeoutMs: Int = 5000) : this(
        get = { path -> NodeApi.get(files, path, timeoutMs) },
        post = { path, body -> NodeApi.post(files, path, body, timeoutMs) },
    )

    /**
     * POST /network/allowed_peers with {"mode":"off|all|local","peers":[...]}.
     * The node does not save this setting across restarts; call again after every node start.
     */
    fun setAllowedPeers(mode: MeshMode, peers: List<String>): GateResult {
        val clean = peers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val resp = post(PATH_ALLOWED_PEERS, MeshGate.body(mode, clean))
            ?: return GateResult.Offline("Blockchain node is not answering.")
        val (code, body) = resp
        if (code == 404) return GateResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) {
            return GateResult.Failed(code, "Blockchain node refused the peer gate (HTTP $code).")
        }
        return parseGateReply(body, mode.gateMode, clean)
    }

    /**
     * POST /network/dial_peer with {"addr":"<multiaddr>"}.
     * A refused dial can still answer with the peer id after the handshake, so never treat this as "connected":
     * always read GET /network/info (connected_peers) to check who is really connected.
     */
    fun dialPeer(multiaddr: String): DialResult {
        val body = JSONObject().put("addr", multiaddr).toString()
        val resp = post(PATH_DIAL_PEER, body) ?: return DialResult.Offline
        val (code, _) = resp
        if (code == 404) return DialResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) {
            return DialResult.Failed(code, "Blockchain node couldn't dial peer (HTTP $code).")
        }
        return DialResult.Sent
    }

    /** Reads GET /network/info: own peer id, listen addresses, and connected_peers. */
    fun networkInfo(): NodeNetworkInfo? {
        val (code, body) = get(PATH_NETWORK_INFO) ?: return null
        if (code != 200) return null
        return parseNetworkInfo(body)
    }

    /** Reads connected_peers from GET /network/info. */
    fun connectedPeers(): PeerListResult {
        val resp = get(PATH_NETWORK_INFO) ?: return PeerListResult.Offline
        val (code, body) = resp
        if (code == 404) return PeerListResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) return PeerListResult.Failed(code, "Couldn't read node peers (HTTP $code).")
        val info = parseNetworkInfo(body) ?: return PeerListResult.Failed(code, "Node network info didn't parse.")
        return PeerListResult.Ok(info.connectedPeers)
    }

    companion object {
        const val PATH_ALLOWED_PEERS = "/network/allowed_peers"
        const val PATH_DIAL_PEER = "/network/dial_peer"
        const val PATH_NETWORK_INFO = "/network/info"
        const val UNSUPPORTED_MESSAGE = "This node build can't limit peers"

        internal fun parseGateReply(body: String, fallbackMode: String, fallbackPeers: List<String>): GateResult.Applied {
            return try {
                val o = JSONObject(body)
                val m = (o.opt("mode") as? String)?.takeIf { it.isNotEmpty() } ?: fallbackMode
                val p = stringList(o.opt("peers")) ?: fallbackPeers
                val d = stringList(o.opt("disconnected")) ?: emptyList()
                GateResult.Applied(m, p, d)
            } catch (_: Exception) {
                GateResult.Applied(fallbackMode, fallbackPeers, emptyList())
            }
        }

        internal fun parseNetworkInfo(body: String): NodeNetworkInfo? = try {
            val o = JSONObject(body)
            val peerId = ((o.opt("peer_id") as? String) ?: (o.opt("peerId") as? String))
                ?.trim()?.takeIf { it.isNotEmpty() }
            val listen = stringList(o.opt("listen_addresses"))
                ?: stringList(o.opt("listenAddresses"))
                ?: stringList(o.opt("addresses"))
                ?: emptyList()
            val rawConnected = stringList(o.opt("connected_peers"))
                ?: stringList(o.opt("connectedPeers"))
                ?: emptyList()
            val connected = rawConnected.mapNotNull { MeshConnectionCheck.extractPeerId(it) }.toSet()
            NodeNetworkInfo(peerId = peerId, listenAddresses = listen, connectedPeers = connected)
        } catch (_: Exception) {
            null
        }

        private fun stringList(raw: Any?): List<String>? {
            val arr = raw as? JSONArray ?: return null
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = (arr.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                if (s != null) out += s
            }
            return out
        }
    }
}
