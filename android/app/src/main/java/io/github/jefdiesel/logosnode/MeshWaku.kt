package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject

/** This Waku node's own peer id and multiaddresses. */
data class WakuIdentity(
    val peerId: String,
    val multiaddrs: List<String> = emptyList(),
)

/**
 * Local mesh calls to the Waku runner's Unix-socket API.
 * All route paths live as constants at the top of this class because runner routes are added in parallel.
 * 404 is treated like the blockchain node case (build doesn't support peer limiting; never crashes).
 */
class MeshWaku(
    private val get: (path: String) -> Pair<Int, String>?,
    private val post: (path: String, body: String) -> Pair<Int, String>?,
    private val fallbackIdentity: () -> WakuIdentity? = { null },
) {
    companion object {
        const val PATH_PEER_GATE = "/admin/v1/peer-gate"
        const val PATH_PEERS = "/admin/v1/peers"
        // TODO: The Waku runner's Unix socket (messaging/runner/api_socket.h) does not expose an HTTP
        // identity route yet. Once one is added, point PATH_INFO at it; until then selfIdentity() falls
        // back to the runner's "[runner] info MyPeerId:" and "MyMultiaddresses:" lines parsed in Messaging.kt.
        const val PATH_INFO = "/admin/v1/info"

        const val UNSUPPORTED_MESSAGE = "This messaging build can't limit peers"

        /** Parses connected peer ids from GET /admin/v1/peers (array of strings/multiaddrs, array of objects, or object). */
        internal fun parsePeers(body: String): Set<String>? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return emptySet()
            return try {
                when {
                    trimmed.startsWith("[") -> parsePeerArray(JSONArray(trimmed))
                    trimmed.startsWith("{") -> {
                        val o = JSONObject(trimmed)
                        val arr = (o.opt("peers") as? JSONArray)
                            ?: (o.opt("connected_peers") as? JSONArray)
                            ?: return emptySet()
                        parsePeerArray(arr)
                    }
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun parsePeerArray(arr: JSONArray): Set<String> {
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                when (val item = arr.opt(i)) {
                    is String -> MeshConnectionCheck.extractPeerId(item)?.let { out += it }
                    is JSONObject -> {
                        val raw = (item.opt("peerId") as? String)
                            ?: (item.opt("peer_id") as? String)
                            ?: (item.opt("id") as? String)
                            ?: (item.opt("multiaddr") as? String)
                        if (raw != null) MeshConnectionCheck.extractPeerId(raw)?.let { out += it }
                    }
                }
            }
            return out
        }

        internal fun parseIdentity(body: String): WakuIdentity? = try {
            val o = JSONObject(body)
            val id = ((o.opt("peerId") as? String) ?: (o.opt("peer_id") as? String))
                ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val arr = (o.opt("multiaddrs") as? JSONArray)
                ?: (o.opt("listenAddresses") as? JSONArray)
                ?: (o.opt("addresses") as? JSONArray)
            val addrs = ArrayList<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = (arr.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    if (s != null) addrs += s
                }
            }
            WakuIdentity(peerId = id, multiaddrs = addrs)
        } catch (_: Exception) {
            null
        }
    }

    constructor(
        files: MessagingFiles,
        timeoutMs: Int = 5000,
        fallbackIdentity: () -> WakuIdentity? = { null },
    ) : this(
        get = { path -> NodeApi.getUnix(files.apiSocket, path, timeoutMs) },
        post = { path, body -> NodeApi.postUnix(files.apiSocket, path, body, timeoutMs) },
        fallbackIdentity = fallbackIdentity,
    )

    /** POST /admin/v1/peer-gate with {"mode":"off|all|local","peers":[...]}. */
    fun setGate(mode: MeshMode, peers: List<String>): GateResult {
        val clean = peers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val resp = post(PATH_PEER_GATE, MeshGate.body(mode, clean))
            ?: return GateResult.Offline("Messaging node is not answering.")
        val (code, body) = resp
        if (code == 404) return GateResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) {
            return GateResult.Failed(code, "Messaging node refused the peer gate (HTTP $code).")
        }
        return MeshNode.parseGateReply(body, mode.gateMode, clean)
    }

    /** POST /admin/v1/peers with ["<multiaddr>"]. */
    fun connect(multiaddr: String): DialResult {
        val body = JSONArray(listOf(multiaddr)).toString()
        val resp = post(PATH_PEERS, body) ?: return DialResult.Offline
        val (code, _) = resp
        if (code == 404) return DialResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) {
            return DialResult.Failed(code, "Messaging node couldn't dial peer (HTTP $code).")
        }
        return DialResult.Sent
    }

    /** GET /admin/v1/peers -> connected peer ids. */
    fun connectedPeers(): PeerListResult {
        val resp = get(PATH_PEERS) ?: return PeerListResult.Offline
        val (code, body) = resp
        if (code == 404) return PeerListResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) {
            return PeerListResult.Failed(code, "Couldn't read messaging peers (HTTP $code).")
        }
        val peers = parsePeers(body) ?: return PeerListResult.Failed(code, "Messaging peers reply didn't parse.")
        return PeerListResult.Ok(peers)
    }

    /**
     * Reads this Waku node's own peer id and multiaddrs.
     * Tries [PATH_INFO] first; on 404 or offline, falls back to [fallbackIdentity] (runner startup logs).
     */
    fun selfIdentity(): WakuIdentity? {
        val resp = get(PATH_INFO)
        if (resp != null && resp.first in 200..299) {
            parseIdentity(resp.second)?.let { return it }
        }
        return fallbackIdentity()
    }
}
