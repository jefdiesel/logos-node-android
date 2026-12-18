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
        /** Waku admin calls can take up to 30 s worst case; allow 35 s on the socket. */
        const val DEFAULT_TIMEOUT_MS = 35_000
        /** Maximum multiaddrs per POST /admin/v1/peers accepted by the runner. */
        const val MAX_DIAL_ADDRS = 16

        const val UNSUPPORTED_MESSAGE = "This messaging build can't limit peers"

        /**
         * Builds the JSON array body for POST /admin/v1/peers by hand from validated multiaddrs,
         * capping at [MAX_DIAL_ADDRS] (16). Never uses org.json.JSONArray.toString(), because
         * Android's org.json escapes "/" as "\/" and the Waku runner refuses backslash escapes.
         * Returns null when no valid multiaddrs remain.
         */
        fun buildDialBody(multiaddrs: List<String>): String? {
            val clean = multiaddrs
                .map { it.trim() }
                .filter { isSafeDialMultiaddr(it) }
                .distinct()
                .take(MAX_DIAL_ADDRS)
            if (clean.isEmpty()) return null
            return clean.joinToString(separator = ",", prefix = "[", postfix = "]") { "\"$it\"" }
        }

        private fun isSafeDialMultiaddr(addr: String): Boolean {
            if (!MeshQr.isValidMultiaddr(addr)) return false
            return addr.all { c -> c.code in 0x21..0x7E && c != '"' && c != '\\' && c != ',' }
        }

        /**
         * Parses connected peer ids from GET /admin/v1/peers.
         * Only objects carrying "connected":"Connected" are treated as connected.
         */
        internal fun parsePeers(body: String): Set<String>? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return emptySet()
            return try {
                val arr = when {
                    trimmed.startsWith("[") -> JSONArray(trimmed)
                    trimmed.startsWith("{") -> {
                        val o = JSONObject(trimmed)
                        (o.opt("peers") as? JSONArray)
                            ?: (o.opt("connected_peers") as? JSONArray)
                            ?: return emptySet()
                    }
                    else -> return null
                }
                parsePeerArray(arr)
            } catch (_: Exception) {
                null
            }
        }

        private fun parsePeerArray(arr: JSONArray): Set<String> {
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val item = arr.opt(i) as? JSONObject ?: continue
                val conn = item.opt("connected") as? String
                if (conn != "Connected") continue
                val raw = (item.opt("peerId") as? String)
                    ?: (item.opt("peer_id") as? String)
                    ?: (item.opt("id") as? String)
                    ?: (item.opt("multiaddr") as? String)
                if (raw != null) MeshConnectionCheck.extractPeerId(raw)?.let { out += it }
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
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        fallbackIdentity: () -> WakuIdentity? = { null },
    ) : this(
        get = { path -> NodeApi.getUnix(files.apiSocket, path, timeoutMs) },
        post = { path, body -> NodeApi.postUnix(files.apiSocket, path, body, timeoutMs) },
        fallbackIdentity = fallbackIdentity,
    )

    /** POST /admin/v1/peer-gate with {"mode":"off|all|local","peers":[...]}; drops ids failing base58 check. */
    fun setGate(mode: MeshMode, peers: List<String>): GateResult {
        val clean = peers.map { it.trim() }.filter { MeshQr.isValidBase58PeerId(it) }.distinct()
        val resp = post(PATH_PEER_GATE, MeshGate.body(mode, clean))
            ?: return GateResult.Offline("Messaging node is not answering.")
        val (code, body) = resp
        if (code == 404) return GateResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) {
            return GateResult.Failed(code, "Messaging node refused the peer gate (HTTP $code).")
        }
        return MeshNode.parseGateReply(body, mode.gateMode, clean)
    }

    /**
     * POST /admin/v1/peers with all validated addresses of a peer in ONE request (<= 16 multiaddrs).
     * 200 empty means dials were ATTEMPTED only — never treated as proof of connection.
     */
    fun connect(multiaddrs: List<String>): DialResult {
        val body = buildDialBody(multiaddrs)
            ?: return DialResult.Failed(0, "No valid local messaging addresses to dial.")
        val resp = post(PATH_PEERS, body) ?: return DialResult.Offline
        val (code, _) = resp
        if (code == 404) return DialResult.Unsupported(UNSUPPORTED_MESSAGE)
        if (code !in 200..299) {
            return DialResult.Failed(code, "Messaging node couldn't dial peer (HTTP $code).")
        }
        return DialResult.Sent
    }

    /** Convenience overload for dialing a single multiaddr. */
    fun connect(multiaddr: String): DialResult = connect(listOf(multiaddr))

    /** GET /admin/v1/peers -> connected peer ids (only entries with "connected":"Connected"). */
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
     * Reads this Waku node's own peer id and multiaddrs from the runner's startup log lines
     * ("MyPeerId:" / "MyMultiaddresses:"); the runner has no /admin/v1/info HTTP route.
     */
    fun selfIdentity(): WakuIdentity? = fallbackIdentity()
}
