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
 *  "name":"alice","dev":"Pixel 8"}
 *
 * `wifi` is included only while this phone lets nearby phones connect (it hosts a LocalOnlyHotspot); `name` (an LNS
 * claim), `waku` and `dev` (this phone's name: the one chosen on Connections, else its model; since 0.5.57) are optional.
 * Enforces strict size limits, version checks, peer-id format checks, and multiaddr format checks.
 */
object MeshQr {
    const val VERSION = 1
    const val MAX_BYTES = 2048
    const val MAX_ADDRS_PER_NODE = 8
    const val MAX_DEVICE_CHARS = 40
    const val MAX_MULTIADDR_LEN = 256
    const val MAX_NAME_LEN = 32
    const val MAX_SSID_BYTES = 32
    const val MIN_PASS_LEN = 8
    const val MAX_PASS_LEN = 63

    private val TOP_KEYS = setOf("v", "node", "waku", "addrs", "wifi", "name", "dev")
    private val ADDRS_KEYS = setOf("node", "waku")
    private val WIFI_KEYS = setOf("ssid", "pass")

    // Standard libp2p peer ids: Ed25519 (12D3KooW...), secp256k1 (16Uiu2H...), RSA/SHA2 (Qm...), CIDv1 (bafz.../k51...)
    private val BASE58_PEER_ID = Regex("^(12D3KooW|16Uiu2H|Qm)[1-9A-HJ-NP-Za-km-z]{30,120}$")
    private val CIDV1_PEER_ID = Regex("^(bafz|k51)[a-z0-9]{32,120}$")
    private val LNS_NAME = Regex("^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$")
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
        /**
         * This phone's name: the one chosen on Connections, else its model ("Pixel 8"). The paired device's name until
         * it is given a nickname. Since 0.5.57 (the model only, until the name setting came; same field, same rules).
         */
        val device: String? = null,
    )

    sealed class ParseResult {
        data class Ok(val payload: Payload) : ParseResult()
        data class Error(val reason: String) : ParseResult()
    }

    /** Encodes a validated [Payload] into compact JSON. Throws IllegalArgumentException on invalid fields. */
    fun encode(payload: Payload): String {
        require(payload.version == VERSION) { "Unsupported pairing version" }
        require(isValidPeerId(payload.nodeId)) { "Invalid blockchain peer id" }
        if (payload.wakuId != null) require(isValidBase58PeerId(payload.wakuId)) { "Invalid messaging peer id" }
        require(payload.nodeAddrs.isNotEmpty() && payload.nodeAddrs.size <= MAX_ADDRS_PER_NODE) {
            "Need 1..$MAX_ADDRS_PER_NODE node addresses"
        }
        require(payload.nodeAddrs.all { isValidMultiaddr(it) }) { "Invalid node address" }
        require(payload.wakuAddrs.size <= MAX_ADDRS_PER_NODE) { "Too many messaging addresses" }
        require(payload.wakuAddrs.all { isValidMultiaddr(it) }) { "Invalid messaging address" }
        payload.wifi?.let { w ->
            require(isValidSsid(w.ssid)) { "Invalid Wi-Fi name" }
            require(isValidWifiPass(w.pass)) { "Invalid Wi-Fi password" }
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
        payload.device?.let { d -> cleanDevice(d)?.let { root.put("dev", it) } }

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
            if (!isValidBase58PeerId(w)) return ParseResult.Error("Messaging peer id has an invalid format.")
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
            if (!isValidSsid(ssid)) return ParseResult.Error("Wi-Fi name is invalid.")
            if (!isValidWifiPass(pass)) return ParseResult.Error("Wi-Fi password is invalid.")
            WifiInfo(ssid, pass)
        } else null

        val name: String? = if (obj.has("name")) {
            val n = obj.opt("name") as? String
                ?: return ParseResult.Error("Name must be a string.")
            if (!isValidName(n)) return ParseResult.Error("Name has an invalid format.")
            n
        } else null

        val device: String? = if (obj.has("dev")) {
            val d = obj.opt("dev") as? String
                ?: return ParseResult.Error("Device name must be a string.")
            if (!isValidDevice(d)) return ParseResult.Error("Device name has an invalid format.")
            d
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
                device = device,
            )
        )
    }

    /** A phone's name for the code: letters, digits, spaces and - _ . ( ) + only, 1..40 characters. */
    fun isValidDevice(d: String): Boolean =
        d.length in 1..MAX_DEVICE_CHARS && d.trim() == d && d.all { it.isLetterOrDigit() || it in " -_.()+" } &&
            d.none { it.isISOControl() } && d.any { it.isLetterOrDigit() }

    /** A phone name (chosen, or Build.MODEL) made fit for the code (other characters dropped, cut to 40), or null if nothing is left. */
    fun cleanDevice(raw: String?): String? {
        val kept = raw.orEmpty().filter { it.isLetterOrDigit() || it in " -_.()+" }.replace(Regex(" {2,}"), " ").trim().take(MAX_DEVICE_CHARS).trim()
        return kept.takeIf { isValidDevice(it) }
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

    /** Strict base58 libp2p peer-id check (12D3KooW..., 16Uiu2H..., Qm...), required for Waku allowed-peers. */
    fun isValidBase58PeerId(id: String): Boolean {
        if (id.length !in 32..128) return false
        return BASE58_PEER_ID.matches(id)
    }

    fun isValidName(name: String): Boolean =
        name.length in 1..MAX_NAME_LEN && LNS_NAME.matches(name)

    /** Wi-Fi SSID: 1..32 UTF-8 bytes, no control or BiDi characters. */
    fun isValidSsid(ssid: String): Boolean {
        if (ssid.isEmpty() || LnsUrl.hasControlOrBidi(ssid)) return false
        val bytes = ssid.toByteArray(Charsets.UTF_8).size
        return bytes in 1..MAX_SSID_BYTES
    }

    /** WPA2 Wi-Fi passphrase: 8..63 printable ASCII characters (0x20..0x7E). */
    fun isValidWifiPass(pass: String): Boolean =
        pass.length in MIN_PASS_LEN..MAX_PASS_LEN && pass.all { it.code in 0x20..0x7E }

    /**
     * Strict validation for local mesh libp2p multiaddrs, e.g.
     * /ip4/192.168.43.1/udp/3000/quic-v1 or /ip6/fe80::1/tcp/60000/p2p/16Uiu2HAm...
     * Accepts ONLY private or link-local ip4/ip6 (10/8, 172.16/12, 192.168/16, 169.254/16, fc00::/7, fe80::/10);
     * refuses DNS protocols, loopback, and public IPs.
     */
    fun isValidMultiaddr(addr: String): Boolean {
        if (addr.length !in 4..MAX_MULTIADDR_LEN) return false
        if (!addr.startsWith("/") || addr.endsWith("/")) return false
        if (addr.any { it.isWhitespace() || LnsUrl.isBidiOrControl(it) || it == '"' || it == '\\' || it == ',' }) {
            return false
        }
        val parts = addr.substring(1).split('/')
        if (parts.any { it.isEmpty() || it == ".." }) return false

        var i = 0
        // Must start with a local ip4 or ip6 address (never dns or public IPs)
        val firstProto = parts[i++]
        if (i >= parts.size) return false
        val firstVal = parts[i++]
        val hostOk = when (firstProto) {
            "ip4" -> isPrivateOrLinkLocalIpv4(firstVal)
            "ip6" -> isPrivateOrLinkLocalIpv6(firstVal)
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

    /** True only for valid IPv4 in 10/8, 172.16/12, 192.168/16, or 169.254/16. */
    fun isPrivateOrLinkLocalIpv4(ip: String): Boolean {
        val octets = ip.split('.')
        if (octets.size != 4) return false
        val nums = IntArray(4)
        for (idx in 0..3) {
            val part = octets[idx]
            if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return false
            if (part.length > 1 && part.startsWith("0")) return false
            val v = part.toInt()
            if (v !in 0..255) return false
            nums[idx] = v
        }
        val a = nums[0]
        val b = nums[1]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
    }

    /** True only for valid IPv6 in fc00::/7 (unique local) or fe80::/10 (link-local). */
    fun isPrivateOrLinkLocalIpv6(ip: String): Boolean {
        val bytes = parseIpv6Bytes(ip) ?: return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val isUniqueLocal = (b0 and 0xFE) == 0xFC
        val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80
        return isUniqueLocal || isLinkLocal
    }

    private fun parseIpv6Bytes(ip: String): ByteArray? {
        if (!IPV6_CHARS.matches(ip) || !ip.contains(':') || ip.contains(":::")) return null
        val halves = ip.split("::")
        if (halves.size > 2) return null

        fun parseGroups(segment: String): List<Int>? {
            if (segment.isEmpty()) return emptyList()
            val tokens = segment.split(':')
            val out = ArrayList<Int>(tokens.size)
            for (t in tokens) {
                if (t.isEmpty() || t.length > 4) return null
                val v = t.toIntOrNull(16) ?: return null
                out += v
            }
            return out
        }

        val groups: List<Int> = if (halves.size == 1) {
            val g = parseGroups(halves[0]) ?: return null
            if (g.size != 8) return null
            g
        } else {
            val left = parseGroups(halves[0]) ?: return null
            val right = parseGroups(halves[1]) ?: return null
            val missing = 8 - left.size - right.size
            if (missing < 1) return null
            ArrayList<Int>(8).apply {
                addAll(left)
                repeat(missing) { add(0) }
                addAll(right)
            }
        }

        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return out
    }
}
