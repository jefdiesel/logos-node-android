package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject

/**
 * Versioned compact JSON pairing QR payload and strict parser.
 *
 * Format (v1):
 * {"v":1,"node":"<peer id>","waku":"<peer id>",
 *  "addrs":{"node":["/ip4/.../udp/3000/quic-v1"],"waku":["/ip4/.../tcp/..."]},
 *  "wifi":{"ssid":"...","pass":"..."},
 *  "name":"alice"}
 *
 * `wifi` is included only when hosting a private hotspot; `name` and `waku` are optional.
 * Enforces strict size limits, version checks, peer-id format checks, and multiaddr format checks.
 */
object MeshQr {
    const val VERSION = 1
    const val MAX_BYTES = 2048
    const val MAX_ADDRS_PER_NODE = 8
    const val MAX_MULTIADDR_LEN = 256
    const val MAX_NAME_LEN = 32
    const val MAX_SSID_LEN = 64
    const val MAX_PASS_LEN = 64

    private val TOP_KEYS = setOf("v", "node", "waku", "addrs", "wifi", "name")
    private val ADDRS_KEYS = setOf("node", "waku")
    private val WIFI_KEYS = setOf("ssid", "pass")

    // Standard libp2p peer ids: Ed25519 (12D3KooW...), secp256k1 (16Uiu2H...), RSA/SHA2 (Qm...), CIDv1 (bafz.../k51...)
    private val BASE58_PEER_ID = Regex("^(12D3KooW|16Uiu2H|Qm)[1-9A-HJ-NP-Za-km-z]{30,120}$")
    private val CIDV1_PEER_ID = Regex("^(bafz|k51)[a-z0-9]{32,120}$")
    private val LNS_NAME = Regex("^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$")
    private val DNS_HOST = Regex("^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$")
    private val IPV6_CHARS = Regex("^[0-9a-fA-F:]{2,45}$")
    private val FLAG_PROTOCOLS = setOf("quic", "quic-v1", "ws", "wss", "tls", "noise", "yamux")

    data class WifiInfo(val ssid: String, val pass: String)

    data class Payload(
        val version: Int = VERSION,
        val nodeId: String,
        val wakuId: String? = null,
        val nodeAddrs: List<String>,
        val wakuAddrs: List<String> = emptyList(),
        val wifi: WifiInfo? = null,
        val name: String? = null,
    )

    sealed class ParseResult {
        data class Ok(val payload: Payload) : ParseResult()
        data class Error(val reason: String) : ParseResult()
    }

    /** Encodes a validated [Payload] into compact JSON. Throws IllegalArgumentException on invalid fields. */
    fun encode(payload: Payload): String {
        require(payload.version == VERSION) { "Unsupported pairing version" }
        require(isValidPeerId(payload.nodeId)) { "Invalid blockchain peer id" }
        if (payload.wakuId != null) require(isValidPeerId(payload.wakuId)) { "Invalid messaging peer id" }
        require(payload.nodeAddrs.isNotEmpty() && payload.nodeAddrs.size <= MAX_ADDRS_PER_NODE) {
            "Need 1..$MAX_ADDRS_PER_NODE node addresses"
        }
        require(payload.nodeAddrs.all { isValidMultiaddr(it) }) { "Invalid node address" }
        require(payload.wakuAddrs.size <= MAX_ADDRS_PER_NODE) { "Too many messaging addresses" }
        require(payload.wakuAddrs.all { isValidMultiaddr(it) }) { "Invalid messaging address" }
        payload.wifi?.let { w ->
            require(isValidWifiText(w.ssid, MAX_SSID_LEN)) { "Invalid Wi-Fi name" }
            require(isValidWifiText(w.pass, MAX_PASS_LEN)) { "Invalid Wi-Fi password" }
        }
        payload.name?.let { n ->
            require(isValidName(n)) { "Invalid LNS name" }
        }

        val addrs = JSONObject().put("node", JSONArray(payload.nodeAddrs))
        if (payload.wakuAddrs.isNotEmpty()) addrs.put("waku", JSONArray(payload.wakuAddrs))

        val root = JSONObject()
            .put("v", payload.version)
            .put("node", payload.nodeId)
        if (payload.wakuId != null) root.put("waku", payload.wakuId)
        root.put("addrs", addrs)
        payload.wifi?.let { w ->
            root.put("wifi", JSONObject().put("ssid", w.ssid).put("pass", w.pass))
        }
        payload.name?.let { root.put("name", it) }

        val json = root.toString()
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "Pairing code is too large" }
        return json
    }

    /** Strictly decodes and validates a QR code payload. Never throws. */
    fun decode(raw: String): ParseResult {
        if (raw.isEmpty()) return ParseResult.Error("Pairing code is empty.")
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return ParseResult.Error("Pairing code is too large.")
        }
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return ParseResult.Error("Not a pairing QR code.")
        }
        val obj = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return ParseResult.Error("Pairing code is not valid JSON.")
        }

        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k !in TOP_KEYS) return ParseResult.Error("Pairing code has an unknown field: $k.")
        }

        val rawV = obj.opt("v")
        val version = when (rawV) {
            is Int -> rawV
            is Long -> if (rawV in Int.MIN_VALUE..Int.MAX_VALUE) rawV.toInt() else -1
            else -> return ParseResult.Error("Pairing code is missing a valid version.")
        }
        if (version != VERSION) return ParseResult.Error("Unsupported pairing code version ($version).")

        val nodeId = obj.opt("node") as? String
            ?: return ParseResult.Error("Pairing code is missing the blockchain peer id.")
        if (!isValidPeerId(nodeId)) return ParseResult.Error("Blockchain peer id has an invalid format.")

        val wakuId: String? = if (obj.has("waku")) {
            val w = obj.opt("waku") as? String
                ?: return ParseResult.Error("Messaging peer id must be a string.")
            if (!isValidPeerId(w)) return ParseResult.Error("Messaging peer id has an invalid format.")
            w
        } else null

        val addrsObj = obj.opt("addrs") as? JSONObject
            ?: return ParseResult.Error("Pairing code is missing addresses.")
        val addrKeys = addrsObj.keys()
        while (addrKeys.hasNext()) {
            val k = addrKeys.next()
            if (k !in ADDRS_KEYS) return ParseResult.Error("Addresses contain an unknown field: $k.")
        }

        val nodeAddrs = parseAddrList(addrsObj.opt("node"), required = true)
            ?: return ParseResult.Error("Node addresses are missing or invalid.")
        val wakuAddrs = if (addrsObj.has("waku")) {
            parseAddrList(addrsObj.opt("waku"), required = false)
                ?: return ParseResult.Error("Messaging addresses are invalid.")
        } else emptyList()

        val wifi: WifiInfo? = if (obj.has("wifi")) {
            val wObj = obj.opt("wifi") as? JSONObject
                ?: return ParseResult.Error("Wi-Fi details must be an object.")
            val wKeys = wObj.keys()
            while (wKeys.hasNext()) {
                val k = wKeys.next()
                if (k !in WIFI_KEYS) return ParseResult.Error("Wi-Fi details have an unknown field: $k.")
            }
            val ssid = wObj.opt("ssid") as? String
                ?: return ParseResult.Error("Wi-Fi name is missing.")
            val pass = wObj.opt("pass") as? String
                ?: return ParseResult.Error("Wi-Fi password is missing.")
            if (!isValidWifiText(ssid, MAX_SSID_LEN)) return ParseResult.Error("Wi-Fi name is invalid.")
            if (!isValidWifiText(pass, MAX_PASS_LEN)) return ParseResult.Error("Wi-Fi password is invalid.")
            WifiInfo(ssid, pass)
        } else null

        val name: String? = if (obj.has("name")) {
            val n = obj.opt("name") as? String
                ?: return ParseResult.Error("Name must be a string.")
            if (!isValidName(n)) return ParseResult.Error("Name has an invalid format.")
            n
        } else null

        return ParseResult.Ok(
            Payload(
                version = version,
                nodeId = nodeId,
                wakuId = wakuId,
                nodeAddrs = nodeAddrs,
                wakuAddrs = wakuAddrs,
                wifi = wifi,
                name = name,
            )
        )
    }

    private fun parseAddrList(raw: Any?, required: Boolean): List<String>? {
        val arr = raw as? JSONArray ?: return null
        if (arr.length() > MAX_ADDRS_PER_NODE) return null
        if (required && arr.length() == 0) return null
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.opt(i) as? String ?: return null
            if (!isValidMultiaddr(item)) return null
            out += item
        }
        return out
    }

    fun isValidPeerId(id: String): Boolean {
        if (id.length !in 32..128) return false
        return BASE58_PEER_ID.matches(id) || CIDV1_PEER_ID.matches(id)
    }

    fun isValidName(name: String): Boolean =
        name.length in 1..MAX_NAME_LEN && LNS_NAME.matches(name)

    private fun isValidWifiText(text: String, maxLen: Int): Boolean =
        text.isNotEmpty() && text.length <= maxLen && !LnsUrl.hasControlOrBidi(text)

    /**
     * Format-only validation for libp2p multiaddrs, e.g.
     * /ip4/192.168.43.1/udp/3000/quic-v1 or /ip4/192.168.43.1/tcp/60000/p2p/16Uiu2HAm...
     */
    fun isValidMultiaddr(addr: String): Boolean {
        if (addr.length !in 4..MAX_MULTIADDR_LEN) return false
        if (!addr.startsWith("/") || addr.endsWith("/")) return false
        if (addr.any { it.isWhitespace() || LnsUrl.isBidiOrControl(it) }) return false
        val parts = addr.substring(1).split('/')
        if (parts.any { it.isEmpty() || it == ".." }) return false

        var i = 0
        // Must start with an address protocol (ip4, ip6, dns, dns4, dns6, dnsaddr)
        val firstProto = parts[i++]
        if (i >= parts.size) return false
        val firstVal = parts[i++]
        val hostOk = when (firstProto) {
            "ip4" -> isValidIpv4(firstVal)
            "ip6" -> isValidIpv6(firstVal)
            "dns", "dns4", "dns6", "dnsaddr" -> DNS_HOST.matches(firstVal)
            else -> false
        }
        if (!hostOk) return false

        var hasTransport = false
        while (i < parts.size) {
            val proto = parts[i++]
            when (proto) {
                "tcp", "udp" -> {
                    if (i >= parts.size) return false
                    val port = parts[i++].toIntOrNull() ?: return false
                    if (port !in 1..65535) return false
                    hasTransport = true
                }
                "p2p", "ipfs" -> {
                    if (i >= parts.size) return false
                    if (!isValidPeerId(parts[i++])) return false
                }
                in FLAG_PROTOCOLS -> {
                    // flag protocol with no value segment
                }
                else -> return false
            }
        }
        return hasTransport
    }

    private fun isValidIpv4(ip: String): Boolean {
        val octets = ip.split('.')
        if (octets.size != 4) return false
        return octets.all { part ->
            if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return false
            if (part.length > 1 && part.startsWith("0")) return false
            part.toInt() in 0..255
        }
    }

    private fun isValidIpv6(ip: String): Boolean =
        IPV6_CHARS.matches(ip) && ip.contains(':') && !ip.contains(":::")
}
