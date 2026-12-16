package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Collections

/**
 * LEZ 0.4 LNS name & on-chain page resolver.
 *
 * Reads the same LEZ 0.4 configuration as app/lez04.py (`lez04.json`, overridden by
 * `wallet-net04-config.json` in the wallet data directory), derives the name's ID and decryption
 * key on-device (the name itself never leaves the phone), queries `getAccountView`, and decrypts
 * the sealed record/page locally with AES-256-GCM.
 */
class LnsNameResolver(
    private val registry: String,
    val rpcHost: String,
    private val fetcher: AccountStateFetcher,
    private val deriveFn: (String) -> LnsCrypto.DerivedName = LnsCrypto::deriveName,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    interface AccountStateFetcher {
        /** Returns raw program state bytes for [accountId] under [programId], or null/empty if absent. */
        @Throws(IOException::class)
        fun fetchAccountState(accountId: String, programId: String): ByteArray?
    }

    data class Lez04Config(
        val rpcUrl: String,
        val lnsRegistry: String,
        val chainId: String? = null,
        /** A pinned zone id (LEZ versions with zones): reads stop unless the RPC's `getZoneId` matches. */
        val zoneId: String? = null,
        /**
         * The ChunkTech (`lez-chunk`) program ids this network accepts (`lez_chunk` in lez04.json: a list, or one id
         * as text in older profiles). A manifest sent to any of them is read; empty means not pinned.
         */
        val lezChunkPrograms: List<String> = emptyList(),
        /**
         * The Logos chain channel id where LEZ blocks are inscribed (`lez_channel_id`, 64 hex chars),
         * for the local LEZ reader. Null when the profile omits it or gives an invalid value.
         */
        val lezChannelId: String? = null,
        val nativeProgram: String = DEFAULT_NATIVE_PROGRAM,
        val deedNftProgram: String? = null,
        val bridgeProgram: String? = null,
        val configAccount: String? = null,
        val tokenProgram: String? = null,
        val symbols: Map<String, String> = emptyMap(),
    ) {
        val rpcHost: String
            get() = try {
                URI(rpcUrl).host ?: rpcUrl
            } catch (_: Exception) {
                rpcUrl
            }
    }

    data class RawNameRecord(
        val version: Int,
        val ownerTag: ByteArray,
        val expiresMs: Long,
        val sealed: ByteArray,
    )

    data class DecodedProfile(
        val name: String,
        val account: String?,
        val npk: String?,
        val vpk: String?,
        val texts: Map<String, String>,
    )

    data class OnChainPage(
        val contentType: String,
        val body: ByteArray,
    )

    sealed class Resolution {
        data class Found(
            val name: String,
            val texts: Map<String, String>,
            val rpcHost: String,
            val fetchOnChainPage: () -> OnChainPage?,
            val account: String? = null,
        ) : Resolution()

        data class NotFound(val name: String) : Resolution()

        data class RpcError(val message: String) : Resolution()
    }

    private val deriveCache: MutableMap<String, LnsCrypto.DerivedName> =
        Collections.synchronizedMap(object : LinkedHashMap<String, LnsCrypto.DerivedName>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LnsCrypto.DerivedName>): Boolean =
                size > MAX_DERIVE_CACHE
        })

    private fun derived(name: String): LnsCrypto.DerivedName =
        deriveCache[name] ?: deriveFn(name).also { deriveCache[name] = it }

    fun resolve(name: String): Resolution {
        if (!LnsUrl.isValidName(name)) return Resolution.NotFound(name)
        val d = try {
            derived(name)
        } catch (e: Exception) {
            return Resolution.RpcError("Could not derive name address: ${e.message ?: "error"}")
        }
        // LNS v7/v8 (the official testnet's registry): the record and page live at the name's tiered slot. A registry
        // from before tiers keeps them at the bare id (and its version-7 records carry a deed): read there if the slot is empty.
        val slotId = LnsCrypto.tieredId(d.id, LnsCrypto.priceTierForLen(name.length))
        val (recAddr, legacyAddr) = try {
            LnsCrypto.recordAddress(registry, slotId) to LnsCrypto.recordAddress(registry, d.id)
        } catch (e: Exception) {
            return Resolution.RpcError("Invalid registry configuration.")
        }

        var legacy = false
        val rawRecord = try {
            fetcher.fetchAccountState(recAddr, registry)?.takeIf { it.isNotEmpty() }
                ?: fetcher.fetchAccountState(legacyAddr, registry).also { legacy = true }
        } catch (e: IOException) {
            return Resolution.RpcError(e.message ?: "Can't reach the LEZ RPC ($rpcHost).")
        }
        if (rawRecord == null || rawRecord.isEmpty()) {
            return Resolution.NotFound(name)
        }
        val pageId = if (legacy) d.id else slotId

        val rec = try {
            decodeNameRecord(rawRecord, legacy)
        } catch (_: IllegalArgumentException) {
            return Resolution.NotFound(name)
        }
        if (isExpiredPastGrace(rec.expiresMs, clockMs())) {
            return Resolution.NotFound(name)
        }

        val profile = if (rec.sealed.isEmpty()) {
            null
        } else {
            val plaintext = LnsCrypto.openSealed(d.key, rec.sealed, "record")
            if (plaintext == null) {
                null
            } else {
                val decoded = try {
                    decodeProfile(plaintext)
                } catch (_: IllegalArgumentException) {
                    null
                }
                // Bind profile strictly to the requested name (never trust another name's sealed profile)
                if (decoded != null && decoded.name == name) decoded else null
            }
        }
        val texts = profile?.texts ?: emptyMap()
        val account = profile?.account

        val fetchPage: () -> OnChainPage? = {
            val pageAddr = LnsCrypto.pageAddress(registry, pageId)
            val rawPage = fetcher.fetchAccountState(pageAddr, registry)
            if (rawPage == null || rawPage.isEmpty()) {
                null
            } else {
                val outer = try {
                    decodePageOuter(rawPage)
                } catch (_: IllegalArgumentException) {
                    null
                }
                val sealed = outer?.takeIf { it.isNotEmpty() }
                val plain = sealed?.let { LnsCrypto.openSealed(d.key, it, "page") }
                plain?.let {
                    try {
                        decodePageContent(it)
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                }
            }
        }

        return Resolution.Found(
            name = name,
            texts = texts,
            rpcHost = rpcHost,
            fetchOnChainPage = fetchPage,
            account = account,
        )
    }

    companion object {
        const val DEFAULT_NATIVE_PROGRAM = "11111111111111111111111111111111"
        const val GRACE_MS = 2_592_000_000L // 30 days
        const val MAX_RECORD_SEALED = 12 * 1024
        const val MAX_VPK_BYTES = 4096
        const val MAX_PAGE_SEALED = 81_920 + 256
        const val MAX_STATE_BYTES = 128 * 1024
        // The RPC sends state as a JSON array of numbers (up to 4 characters a byte), so the reply cap is
        // 4x the largest state plus room for the envelope: an 80 KiB on-chain page is about 320 KiB of JSON.
        const val MAX_RPC_REPLY_BYTES = 4 * MAX_STATE_BYTES + 64 * 1024
        private const val MAX_DERIVE_CACHE = 64

        /**
         * The network profile, as app/lez04.py reads it: the shipped `lez04.json` (in [webAppDir], or
         * [shippedJson] when the web app isn't unpacked yet), with the `wallet-net04-config.json`
         * override from Settings → Network over it. Nothing is built in: with no profile the RPC URL is
         * empty and lookups say the network isn't set (the profile is the only place a chain lives).
         */
        /**
         * `lez_chunk` of one profile layer: a JSON array of program ids (lez04.json), or one id as text (profiles from
         * before the list). Invalid entries are dropped; null when the key is absent, null or has no valid id, so
         * that layer leaves the list it sits on as it is.
         */
        internal fun chunkProgramIds(obj: JSONObject): List<String>? {
            if (!obj.has("lez_chunk") || obj.isNull("lez_chunk")) return null
            val raw: List<String> = when (val v = obj.opt("lez_chunk")) {
                is JSONArray -> (0 until v.length()).mapNotNull { i -> if (v.isNull(i)) null else (v.opt(i) as? String) }
                is String -> listOf(v)
                else -> emptyList()
            }
            val ids = raw.map { it.trim() }.filter { LezChunk.decodeProgramId(it) != null }.distinct()
            return ids.ifEmpty { null }
        }

        private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

        /** Exactly 64 hex characters (32-byte LEZ channel id). */
        fun isValidLezChannelId(value: String?): Boolean = value != null && HEX_64.matches(value)

        fun loadConfig(webAppDir: File?, walletDataDir: File?, shippedJson: String? = null): Lez04Config {
            var rpcUrl = ""
            var registry = ""
            var chainId: String? = null
            var zoneId: String? = null
            var lezChunkPrograms: List<String> = emptyList()
            var lezChannelId: String? = null
            var nativeProgram = DEFAULT_NATIVE_PROGRAM
            var deedNftProgram: String? = null
            var bridgeProgram: String? = null
            var configAccount: String? = null
            var tokenProgram: String? = null
            var symbols: Map<String, String> = emptyMap()

            // a JSON null is "not set" (org.json's optString would give the text "null" on Android)
            fun JSONObject.text(key: String): String? =
                if (!has(key) || isNull(key)) null else optString(key, "").trim().takeIf { it.isNotEmpty() }

            fun applyJson(text: String?) {
                if (text == null) return
                try {
                    val obj = JSONObject(text)
                    // another RPC than the one so far: that chain's pins say nothing about it (as lez04.config)
                    obj.text("rpc_url")?.let {
                        if (it != rpcUrl) {
                            chainId = null
                            zoneId = null
                            lezChunkPrograms = emptyList()
                            lezChannelId = null
                        }
                    }
                    obj.text("rpc_url")?.let { rpcUrl = it }
                    obj.text("lns_registry")?.let { registry = it }
                    obj.text("chain_id")?.let { chainId = it }
                    obj.text("zone_id")?.let { zoneId = it }
                    chunkProgramIds(obj)?.let { lezChunkPrograms = it }
                    if (obj.has("lez_channel_id")) {
                        val raw = obj.text("lez_channel_id")
                        lezChannelId = raw?.takeIf { isValidLezChannelId(it) }
                    }
                    obj.text("native_program")?.let { nativeProgram = it }
                    if (obj.has("deed_nft_program")) deedNftProgram = obj.text("deed_nft_program")
                    if (obj.has("bridge_program")) bridgeProgram = obj.text("bridge_program")
                    if (obj.has("config_account")) configAccount = obj.text("config_account")
                    if (obj.has("token_program")) tokenProgram = obj.text("token_program")
                    if (obj.has("symbols") && !obj.isNull("symbols")) {
                        val symObj = obj.optJSONObject("symbols")
                        if (symObj != null) {
                            val map = LinkedHashMap<String, String>()
                            val keys = symObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                val v = symObj.opt(k)
                                if (v is String && v.trim().isNotEmpty()) {
                                    map[k] = v.trim()
                                }
                            }
                            symbols = map
                        }
                    }
                } catch (_: Exception) {
                }
            }

            fun read(file: File?): String? =
                if (file != null && file.isFile) file.readText(StandardCharsets.UTF_8) else null

            applyJson(read(webAppDir?.let { File(it, "lez04.json") }) ?: shippedJson)
            applyJson(read(walletDataDir?.let { File(it, "wallet-net04-config.json") }))
            return Lez04Config(
                rpcUrl = rpcUrl,
                lnsRegistry = registry,
                chainId = chainId,
                zoneId = zoneId,
                lezChunkPrograms = lezChunkPrograms,
                lezChannelId = lezChannelId,
                nativeProgram = nativeProgram,
                deedNftProgram = deedNftProgram,
                bridgeProgram = bridgeProgram,
                configAccount = configAccount,
                tokenProgram = tokenProgram,
                symbols = symbols,
            )
        }

        /**
         * Expiry check matching names.js: deposit-mode names have `expires == u64::MAX` (`-1L` signed)
         * and never expire; fee-mode names resolve until `expires + 30 days`.
         */
        fun isExpiredPastGrace(expiresMsUnsigned: Long, nowMs: Long): Boolean {
            if (expiresMsUnsigned == -1L) return false // u64::MAX (deposit mode)
            val expU = expiresMsUnsigned.toULong()
            val graceU = GRACE_MS.toULong()
            val deadlineU = if (expU > ULong.MAX_VALUE - graceU) ULong.MAX_VALUE else expU + graceU
            return nowMs.coerceAtLeast(0L).toULong() >= deadlineU
        }

        /**
         * Decodes a Borsh LNS NameRecord, versions 3..8. [legacy]: read at the bare id (a registry from before tiers), where
         * version 7 carries a deed (app/lez04.py decode_record); otherwise the names project's layout (app/names/names.js
         * decodeNameRecord): v7 adds the price tier, generation and subname sale, v8 the NFT token id, shielded flag,
         * listing, listing nonce and site listing.
         */
        fun decodeNameRecord(bytes: ByteArray, legacy: Boolean = true): RawNameRecord {
            val r = BorshReader(bytes)
            val version = r.u8()
            if (version < 3) throw IllegalArgumentException("Record version $version is unsupported.")
            val ownerTag = r.take(32)
            val expires = r.u64()
            val sealed = r.byteVec(MAX_RECORD_SEALED)
            if (version >= 6) {
                val claimed = r.u8()
                if (claimed > 1) throw IllegalArgumentException("Invalid claimed flag.")
            }
            if (version >= 7 && !legacy) {
                r.u8()                               // price tier
                r.take(32)                           // generation
                r.option { r.take(16); r.take(32) }  // subname sale: price (u128), payout
                if (version >= 8) {
                    r.take(32)                       // NFT token id
                    if (r.u8() > 1) throw IllegalArgumentException("Invalid shielded flag.")
                    r.option { r.take(16); r.take(32); r.option { r.u64() }; r.u64(); r.u8() }   // listing
                    r.u64()                          // listing nonce
                    r.option { r.take(2) }           // site listed (u16)
                }
            } else if (version >= 7) {
                when (r.u8()) {
                    0 -> Unit
                    1 -> {
                        r.take(32) // definition
                        r.take(32) // nonce
                    }
                    else -> throw IllegalArgumentException("Invalid deed option tag.")
                }
            }
            r.done()
            return RawNameRecord(version, ownerTag, expires, sealed)
        }

        /** Decodes the decrypted Borsh profile; trailing zero-block padding is ignored. */
        fun decodeProfile(bytes: ByteArray): DecodedProfile {
            val r = BorshReader(bytes)
            val name = r.string(64)
            val account = r.option { LnsCrypto.base58Encode(r.take(32)) }
            val npk = r.option { LnsCrypto.toHex(r.take(32)) }
            // LEZ 0.4 viewing public keys are ML-KEM-768 encapsulation keys (1184 bytes); the whole sealed record is
            // already capped at MAX_RECORD_SEALED, so this only bounds a single field (was 1024: every name with a
            // 0.4 viewing key decoded as "no records", e.g. lns://roykeane showed "no site").
            val vpkBytes = r.byteVec(MAX_VPK_BYTES)
            val vpk = if (vpkBytes.isEmpty()) null else LnsCrypto.toHex(vpkBytes)
            val count = r.count(256)
            val texts = LinkedHashMap<String, String>(count)
            for (i in 0 until count) {
                val k = r.string(128)
                val v = r.string(4096)
                texts[k] = v
            }
            return DecodedProfile(name, account, npk, vpk, texts)
        }

        /** Decodes outer Borsh Page (`version: u8`, `sealed: Vec<u8>`). */
        fun decodePageOuter(bytes: ByteArray): ByteArray {
            val r = BorshReader(bytes)
            val version = r.u8()
            if (version < 1) throw IllegalArgumentException("Unsupported page version.")
            return r.byteVec(MAX_PAGE_SEALED)
        }

        /** Decodes decrypted inner Borsh PageContent (`contentType: String`, `body: Vec<u8>`). */
        fun decodePageContent(bytes: ByteArray): OnChainPage {
            val r = BorshReader(bytes)
            val ct = r.string(64)
            if (ct.isEmpty()) throw IllegalArgumentException("Empty page content-type.")
            val body = r.byteVec(LnsLinks.MAX_ONCHAIN_PAGE_BYTES)
            return OnChainPage(ct, body)
        }
    }
}

/** Strict fail-closed little-endian Borsh reader. */
internal class BorshReader(private val data: ByteArray) {
    private var offset = 0

    fun take(n: Int): ByteArray {
        if (n < 0 || offset + n > data.size) throw IllegalArgumentException("Truncated Borsh input.")
        val slice = data.copyOfRange(offset, offset + n)
        offset += n
        return slice
    }

    fun u8(): Int = take(1)[0].toInt() and 0xFF

    fun u32(): Long {
        val b = take(4)
        return (b[0].toLong() and 0xFFL) or
            ((b[1].toLong() and 0xFFL) shl 8) or
            ((b[2].toLong() and 0xFFL) shl 16) or
            ((b[3].toLong() and 0xFFL) shl 24)
    }

    fun u64(): Long {
        val b = take(8)
        return (b[0].toLong() and 0xFFL) or
            ((b[1].toLong() and 0xFFL) shl 8) or
            ((b[2].toLong() and 0xFFL) shl 16) or
            ((b[3].toLong() and 0xFFL) shl 24) or
            ((b[4].toLong() and 0xFFL) shl 32) or
            ((b[5].toLong() and 0xFFL) shl 40) or
            ((b[6].toLong() and 0xFFL) shl 48) or
            ((b[7].toLong() and 0xFFL) shl 56)
    }

    fun count(cap: Int): Int {
        val n = u32()
        if (n > cap.toLong()) throw IllegalArgumentException("Borsh length $n exceeds limit $cap.")
        return n.toInt()
    }

    fun byteVec(cap: Int): ByteArray = take(count(cap))

    fun string(cap: Int): String = LnsLinks.decodeStrictUtf8(byteVec(cap))

    fun <T> option(read: () -> T): T? = when (u8()) {
        0 -> null
        1 -> read()
        else -> throw IllegalArgumentException("Invalid Borsh option tag.")
    }

    fun done() {
        if (offset != data.size) throw IllegalArgumentException("Trailing bytes in Borsh input.")
    }
}

/**
 * HTTPS JSON-RPC account-state reader for LEZ 0.4 (`getAccountView`), matching app/lez04.py's
 * security constraints: HTTPS only (loopback allowed for tests), no redirects, capped reply,
 * and optional chain-id pinning.
 */
class HttpLez04AccountFetcher(
    private val rpcUrl: String,
    private val pinnedChainId: String? = null,
    private val pinnedZoneId: String? = null,
    private val connectTimeoutMs: Int = 6_000,
    private val readTimeoutMs: Int = 15_000,
) : LnsNameResolver.AccountStateFetcher {

    @Volatile private var chainVerified = false
    @Volatile private var zoneVerified = false

    override fun fetchAccountState(accountId: String, programId: String): ByteArray? {
        validateRpcUrl(rpcUrl)
        if (!pinnedChainId.isNullOrBlank() && !chainVerified) {
            val ch = rpcCall("getChannelId", JSONArray()) as? String
                ?: throw IOException("LEZ RPC did not return a valid chain id.")
            if (!ch.equals(pinnedChainId, ignoreCase = true)) {
                throw IOException("LEZ RPC reports a different chain id.")
            }
            chainVerified = true
        }
        if (!pinnedZoneId.isNullOrBlank() && !zoneVerified) {
            val zone = rpcCall("getZoneId", JSONArray()) as? String
                ?: throw IOException("LEZ RPC did not return a valid zone id.")
            if (!zone.equals(pinnedZoneId, ignoreCase = true)) {
                throw IOException("LEZ RPC reports a different zone id.")
            }
            zoneVerified = true
        }

        val params = JSONArray().put(
            JSONObject()
                .put("account_id", accountId)
                .put("program_account_id", programId)
        )
        val result = rpcCall("getAccountView", params) ?: return null
        val obj = result as? JSONObject ?: throw IOException("Unexpected LEZ RPC reply.")
        val data = obj.optJSONObject("data") ?: return null
        val states = data.optJSONObject("actor_states") ?: data.optJSONObject("shards") ?: return null
        val arr = states.optJSONArray(programId) ?: return null
        if (arr.length() > LnsNameResolver.MAX_STATE_BYTES) {
            throw IOException("LEZ account state exceeds size limit.")
        }
        val out = ByteArray(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optInt(i, -1)
            if (v !in 0..255) throw IOException("Malformed byte array in LEZ account state.")
            out[i] = v.toByte()
        }
        return out
    }

    private fun rpcCall(method: String, params: JSONArray): Any? {
        val reqBody = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .put("params", params)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        val conn = (URL(rpcUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "logos-node-app")
        }
        try {
            conn.outputStream.use { it.write(reqBody) }
            val code = conn.responseCode
            if (code == 429 || code == 503) {
                throw IOException("The LEZ RPC is busy right now. Try again in a moment.")
            }
            if (code != 200) {
                throw IOException("The LEZ RPC returned HTTP $code.")
            }
            val raw = readCapped(conn.inputStream, LnsNameResolver.MAX_RPC_REPLY_BYTES)
            val reply = try {
                JSONObject(String(raw, StandardCharsets.UTF_8))
            } catch (_: Exception) {
                throw IOException("The LEZ RPC did not return valid JSON.")
            }
            if (reply.has("error") && !reply.isNull("error")) {
                throw IOException("The LEZ RPC returned an error.")
            }
            if (!reply.has("result") || reply.isNull("result")) return null
            return reply.get("result")
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun validateRpcUrl(url: String) {
            val ok = url.startsWith("https://") ||
                url.startsWith("http://127.0.0.1:") ||
                url.startsWith("http://localhost:")
            if (!ok || url.any { it.isWhitespace() }) {
                throw IOException("LEZ RPC URL must use HTTPS.")
            }
        }

        fun readCapped(stream: java.io.InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            stream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IOException("Response exceeded the $maxBytes byte limit.")
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }
}
