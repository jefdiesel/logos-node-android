package io.github.jefdiesel.logosnode

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Arrays
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * LNS Gate v1 ("the NFT is the ticket") browser-side config parsing, ring/file crypto,
 * RAM-only epoch key cache, decrypt-only wallet bridge, and UI state formatting.
 *
 * Matches the LNS gate v1 design and browser contract (android/GATE.md) byte-for-byte:
 * - Never holds or logs holder private keys, wallet seeds, or plaintext of members pages.
 * - Decrypted epoch keys K(epoch) and decrypted lns-gate.map entries live strictly in RAM
 *   and are zeroized on wallet lock, background/trim, or activity destroy.
 * - Every fetched ring, shard, folder list, map, and ciphertext blob is SHA-256 verified
 *   against its pinned on-chain hash BEFORE parsing or decrypting.
 */
object LnsGate {

    private val RING_MAGIC = "LNSR1".toByteArray(StandardCharsets.US_ASCII)
    private val LNSG1_MAGIC = "LNSG1".toByteArray(StandardCharsets.US_ASCII)
    private val PREV_DOMAIN = "lns-gate/v1/prev".toByteArray(StandardCharsets.US_ASCII)
    private val HEAD_DOMAIN = "lns-gate/v1/head".toByteArray(StandardCharsets.US_ASCII)
    private val FILE_KEY_DOMAIN = "lns-gate/v1/file-key".toByteArray(StandardCharsets.US_ASCII)
    private val FILE_AAD_DOMAIN = "lns-gate/v1/file\u0000".toByteArray(StandardCharsets.US_ASCII)
    private val MAP_KEY_DOMAIN = "lns-gate/v1/map-key".toByteArray(StandardCharsets.US_ASCII)
    private val MAP_AAD_DOMAIN = "lns-gate/v1/map\u0000".toByteArray(StandardCharsets.US_ASCII)

    const val WRAP_VERSION: Byte = 0x01
    const val RING_VERSION: Byte = 0x01
    const val KEM_CT_LEN = 1088
    const val WRAPPED_KEY_LEN = 48
    const val SEALED_WRAP_LEN = 1141
    const val RING_HEADER_LEN = 78
    const val RING_ENTRY_LEN = 1168
    const val LNSG1_HEADER_LEN = 21
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val MAX_RING_BYTES = 4 * 1024 * 1024        // 4 MiB asset cap
    const val MAX_RING_ENTRIES = 10_000
    const val MAX_MAP_BYTES = 2 * 1024 * 1024         // 2 MiB cap
    const val MAX_EPOCH_STEPS = 4096

    const val UNLOCKING_MESSAGE = "Unlocking members-only page…"
    // The same words as the desktop Names Browser (lns-browser gate-unlock), so both clients read alike.
    fun walletLockedTitle(siteName: String) = "Unlock your wallet to open members-only pages on lns://$siteName."
    const val MEMBERS_ONLY_TITLE = "Members only"
    fun ticketEndedTitle(date: String) = "Your ticket ended on $date. Renew to read new pages."

    // ---- Gate configuration from LNS profile texts ----

    data class GateConfig(
        val collectionId: String,       // 64 lowercase hex chars
        val paths: List<String>,        // normalized prefixes like "/members/", "/vip/"
        val listingUrl: String? = null, // optional validated lns:// or https:// ticket listing URL
    )

    sealed class GateConfigResult {
        data class Configured(val config: GateConfig) : GateConfigResult()
        data class Misconfigured(val reason: String) : GateConfigResult()
    }

    /**
     * Extracts gate configuration from decrypted LNS Profile text entries.
     * Returns null when the site does not declare `gate=nft`.
     * Returns [GateConfigResult.Misconfigured] when `gate=nft` is set but `gate.collection` or
     * `gate.paths` is missing or invalid (caller must never render raw ciphertext).
     */
    fun parseGateConfig(texts: Map<String, String>): GateConfigResult? {
        val rawGate = texts["gate"]?.trim() ?: return null
        if (!rawGate.equals("nft", ignoreCase = true)) return null

        val rawCollection = texts["gate.collection"]?.trim().orEmpty()
        if (!LnsUrl.isValidSha256(rawCollection)) {
            return GateConfigResult.Misconfigured(
                "This site's members gate is misconfigured (missing or invalid collection ID)."
            )
        }
        val collectionId = rawCollection.lowercase()

        val rawPaths = texts["gate.paths"]?.trim().orEmpty()
        if (rawPaths.isEmpty()) {
            return GateConfigResult.Misconfigured(
                "This site's members gate is misconfigured (no gated paths listed)."
            )
        }
        val normalized = LinkedHashSet<String>()
        for (part in rawPaths.split(',')) {
            val trimmed = part.trim().trim('/')
            if (trimmed.isEmpty()) {
                return GateConfigResult.Misconfigured(
                    "This site's members gate is misconfigured (empty gated path)."
                )
            }
            val segments = trimmed.split('/')
            for (seg in segments) {
                if (seg.isEmpty() || seg.startsWith(".") || !LnsLinks.isValidSegmentName(seg)) {
                    return GateConfigResult.Misconfigured(
                        "This site's members gate is misconfigured (invalid gated folder '$seg')."
                    )
                }
            }
            normalized.add("/${segments.joinToString("/")}/")
        }
        if (normalized.isEmpty()) {
            return GateConfigResult.Misconfigured(
                "This site's members gate is misconfigured (no valid gated paths)."
            )
        }

        val rawListing = texts["gate.listing"]
            ?: texts["gate.ticket_url"]
            ?: texts["gate.url"]
        val listingUrl = validateListingUrl(rawListing)

        return GateConfigResult.Configured(
            GateConfig(
                collectionId = collectionId,
                paths = normalized.toList(),
                listingUrl = listingUrl,
            )
        )
    }

    /** Validates an optional ticket listing link (accepts canonical `lns://...` or safe `https://...` only). */
    fun validateListingUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || LnsUrl.hasControlOrBidi(trimmed)) return null
        val lower = LnsUrl.lowercaseAscii(trimmed)
        if (lower.startsWith("lns://") || lower.startsWith("lns:")) {
            val parsed = LnsUrl.parseUrl(trimmed)
            return if (parsed is LnsUrl.ParsedUrl.Lns) parsed.canonical else null
        }
        if (lower.startsWith("https://")) {
            return if (LnsUrl.isSafeExternalHttpsUrl(trimmed)) trimmed else null
        }
        return null
    }

    /**
     * Returns the normalized gated folder prefix (e.g. `"/members/"`) if [sitePath] falls inside
     * [config.paths], or null if [sitePath] is public.
     */
    fun matchGatedPath(sitePath: String, config: GateConfig): String? {
        val norm = try {
            LnsUrl.normalizeSitePath(sitePath).path
        } catch (_: IllegalArgumentException) {
            return null
        }
        for (prefix in config.paths) {
            val bare = prefix.removeSuffix("/")
            if (norm == bare || norm.startsWith(prefix)) {
                return prefix
            }
        }
        return null
    }

    /**
     * True for internal gate metadata files (`/lns-gate.ring`, `/lns-gate.ring.*`, or `.../lns-gate.map`)
     * that must never be rendered directly as user pages (the browser contract, section 1).
     */
    fun isInternalGatePath(sitePath: String): Boolean {
        val norm = try {
            LnsUrl.normalizeSitePath(sitePath).path.trimEnd('/')
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (norm == "/lns-gate.ring" || norm.startsWith("/lns-gate.ring.")) return true
        val last = norm.substringAfterLast('/', "")
        return last == "lns-gate.map"
    }

    // ---- Ring (`LNSR1` binary & sharded JSON) ----

    data class RingEntry(
        val tokenId: ByteArray,
        val kem: ByteArray,
        val wrappedKey: ByteArray,
    ) {
        val tokenIdHex: String get() = bytesToHex(tokenId)
    }

    data class RingShardInfo(
        val shard: Int,
        val file: String,
        val minSerial: Long,
        val maxSerial: Long,
        val count: Int,
        val sha256: String,
    )

    sealed class ParsedRing {
        data class Binary(
            val collectionId: String,
            val epoch: Long,
            val headCommit: ByteArray,
            val entries: List<RingEntry>,
        ) : ParsedRing() {
            val headCommitHex: String get() = bytesToHex(headCommit)

            /** Binary-searches sorted entries by unsigned 32-byte token_id. */
            fun findEntry(tokenId: ByteArray): RingEntry? {
                if (tokenId.size != 32) return null
                var lo = 0
                var hi = entries.size - 1
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    val cmp = compareUnsignedBytes(entries[mid].tokenId, tokenId)
                    when {
                        cmp == 0 -> return entries[mid]
                        cmp < 0 -> lo = mid + 1
                        else -> hi = mid - 1
                    }
                }
                return null
            }

            /** Reconstructs the 1,141-byte wrap (`0x01 || epoch_le4 || kem || wrapped_key`). */
            fun buildWrap(entry: RingEntry): ByteArray {
                val out = ByteArray(SEALED_WRAP_LEN)
                out[0] = WRAP_VERSION
                writeU32LE(out, 1, epoch)
                System.arraycopy(entry.kem, 0, out, 5, KEM_CT_LEN)
                System.arraycopy(entry.wrappedKey, 0, out, 5 + KEM_CT_LEN, WRAPPED_KEY_LEN)
                return out
            }
        }

        data class Sharded(
            val collectionId: String,
            val epoch: Long,
            val headCommitHex: String,
            val shardSize: Int,
            val shards: List<RingShardInfo>,
        ) : ParsedRing() {
            fun shardForSerial(serial: Long): RingShardInfo? {
                val idx = if (serial <= 0L) 0 else ((serial - 1L) / shardSize.toLong()).toInt()
                return shards.firstOrNull { it.shard == idx }
                    ?: shards.firstOrNull { serial in it.minSerial..it.maxSerial }
            }
        }
    }

    /** Parses `/lns-gate.ring` (either binary `LNSR1` or sharded JSON index) and validates collection_id. */
    fun parseRing(bytes: ByteArray, expectedCollectionId: String): ParsedRing {
        if (bytes.size > MAX_RING_BYTES) {
            throw IllegalArgumentException("Gate ring exceeds the 4 MiB limit.")
        }
        val firstNonWs = bytes.indexOfFirst { it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() && it != '\t'.code.toByte() }
        if (firstNonWs >= 0 && bytes[firstNonWs] == '{'.code.toByte()) {
            return parseShardedRingIndex(bytes, expectedCollectionId)
        }
        return parseBinaryRing(bytes, expectedCollectionId)
    }

    fun parseBinaryRing(bytes: ByteArray, expectedCollectionId: String): ParsedRing.Binary {
        if (bytes.size < RING_HEADER_LEN) {
            throw IllegalArgumentException("Gate ring is too short.")
        }
        for (i in RING_MAGIC.indices) {
            if (bytes[i] != RING_MAGIC[i]) throw IllegalArgumentException("Gate ring has bad magic.")
        }
        if (bytes[5] != RING_VERSION) {
            throw IllegalArgumentException("Unsupported gate ring version.")
        }
        val colHex = bytesToHex(bytes.copyOfRange(6, 38))
        if (!colHex.equals(expectedCollectionId, ignoreCase = true)) {
            throw IllegalArgumentException("Gate ring collection does not match the site record.")
        }
        val epoch = readU32LE(bytes, 38)
        if (epoch < 1L) throw IllegalArgumentException("Gate ring has invalid epoch.")
        val headCommit = bytes.copyOfRange(42, 74)
        val countLong = readU32LE(bytes, 74)
        if (countLong > MAX_RING_ENTRIES.toLong()) {
            throw IllegalArgumentException("Gate ring has too many entries.")
        }
        val count = countLong.toInt()
        val expectedLen = RING_HEADER_LEN.toLong() + count.toLong() * RING_ENTRY_LEN.toLong()
        if (bytes.size.toLong() != expectedLen) {
            throw IllegalArgumentException("Gate ring length does not match entry count.")
        }
        val entries = ArrayList<RingEntry>(count)
        var prev: ByteArray? = null
        var off = RING_HEADER_LEN
        for (i in 0 until count) {
            val tid = bytes.copyOfRange(off, off + 32)
            if (prev != null && compareUnsignedBytes(tid, prev) <= 0) {
                throw IllegalArgumentException("Gate ring entries are not strictly sorted.")
            }
            prev = tid
            val kem = bytes.copyOfRange(off + 32, off + 32 + KEM_CT_LEN)
            val wrapped = bytes.copyOfRange(off + 32 + KEM_CT_LEN, off + RING_ENTRY_LEN)
            entries.add(RingEntry(tid, kem, wrapped))
            off += RING_ENTRY_LEN
        }
        return ParsedRing.Binary(colHex, epoch, headCommit, entries)
    }

    private fun parseShardedRingIndex(bytes: ByteArray, expectedCollectionId: String): ParsedRing.Sharded {
        val text = LnsLinks.decodeStrictUtf8(bytes).trim()
        val obj = try {
            JSONObject(text)
        } catch (_: Exception) {
            throw IllegalArgumentException("Sharded gate ring index is not valid JSON.")
        }
        if (obj.optInt("version", -1) != 1 || !obj.optBoolean("sharded", false)) {
            throw IllegalArgumentException("Unsupported sharded gate ring format.")
        }
        val col = obj.optString("collection", "").trim().lowercase()
        if (!col.equals(expectedCollectionId, ignoreCase = true)) {
            throw IllegalArgumentException("Sharded gate ring collection does not match the site record.")
        }
        val epoch = obj.optLong("epoch", 0L)
        if (epoch < 1L) throw IllegalArgumentException("Sharded gate ring has invalid epoch.")
        val headCommit = obj.optString("headCommit", "").trim().lowercase()
        if (!LnsUrl.isValidSha256(headCommit)) {
            throw IllegalArgumentException("Sharded gate ring has invalid headCommit.")
        }
        val shardSize = obj.optInt("shardSize", 3500)
        if (shardSize <= 0) throw IllegalArgumentException("Invalid ring shardSize.")
        val arr = obj.optJSONArray("shards")
            ?: throw IllegalArgumentException("Sharded gate ring is missing shards array.")
        val shards = ArrayList<RingShardInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: throw IllegalArgumentException("Malformed ring shard entry.")
            val file = s.optString("file", "").trim().removePrefix("/")
            if (!LnsLinks.isValidSegmentName(file) || !file.startsWith("lns-gate.ring.")) {
                throw IllegalArgumentException("Invalid ring shard filename '$file'.")
            }
            val sha = s.optString("sha256", "").trim().lowercase()
            if (!LnsUrl.isValidSha256(sha)) {
                throw IllegalArgumentException("Ring shard '$file' has invalid SHA-256.")
            }
            shards.add(
                RingShardInfo(
                    shard = s.optInt("shard", i),
                    file = file,
                    minSerial = s.optLong("minSerial", 0L),
                    maxSerial = s.optLong("maxSerial", 0L),
                    count = s.optInt("count", 0),
                    sha256 = sha,
                )
            )
        }
        return ParsedRing.Sharded(col, epoch, headCommit, shardSize, shards)
    }

    // ---- Encrypted file & map (`LNSG1`) + `lns-gate.map` JSON ----

    data class Lnsg1Blob(
        val epoch: Long,
        val nonce: ByteArray,
        val ciphertextWithTag: ByteArray,
    )

    data class GateMapEntry(
        val opaque: String,
        val epoch: Long,
        val contentType: String?,
        val size: Long?,
        val plaintextSha256: String?,
        val ciphertextSha256: String?,
    )

    data class GateMap(
        val collectionId: String,
        val epoch: Long,
        val folder: String,
        val index: String,
        val files: Map<String, GateMapEntry>,
    )

    fun parseLnsg1(bytes: ByteArray): Lnsg1Blob? {
        if (bytes.size < LNSG1_HEADER_LEN + GCM_TAG_BYTES) return null
        for (i in LNSG1_MAGIC.indices) {
            if (bytes[i] != LNSG1_MAGIC[i]) return null
        }
        val epoch = readU32LE(bytes, 5)
        if (epoch < 1L) return null
        val nonce = bytes.copyOfRange(9, 21)
        val ct = bytes.copyOfRange(21, bytes.size)
        return Lnsg1Blob(epoch, nonce, ct)
    }

    fun parseGateMap(plaintext: ByteArray, expectedCollectionId: String, expectedFolder: String): GateMap {
        if (plaintext.size > MAX_MAP_BYTES) {
            throw IllegalArgumentException("Decrypted gate map exceeds size limit.")
        }
        val text = LnsLinks.decodeStrictUtf8(plaintext)
        val obj = try {
            JSONObject(text)
        } catch (_: Exception) {
            throw IllegalArgumentException("Decrypted gate map is not valid JSON.")
        }
        if (obj.optInt("version", -1) != 1) {
            throw IllegalArgumentException("Unsupported gate map version.")
        }
        val col = obj.optString("collection", "").trim().lowercase()
        if (!col.equals(expectedCollectionId, ignoreCase = true)) {
            throw IllegalArgumentException("Gate map collection does not match the site record.")
        }
        val epoch = obj.optLong("epoch", 0L)
        if (epoch < 1L) throw IllegalArgumentException("Gate map has invalid epoch.")
        val rawFolder = obj.optString("folder", expectedFolder).trim()
        val normFolder = "/" + rawFolder.trim('/') + "/"
        if (normFolder != expectedFolder) {
            throw IllegalArgumentException("Gate map folder does not match requested gated folder.")
        }
        val index = obj.optString("index", "index.html").trim().removePrefix("/")
        if (index.isEmpty() || index.contains("..")) {
            throw IllegalArgumentException("Gate map has invalid index path.")
        }
        val filesObj = obj.optJSONObject("files")
            ?: throw IllegalArgumentException("Gate map is missing its files table.")
        val files = LinkedHashMap<String, GateMapEntry>()
        val keys = filesObj.keys()
        var count = 0
        while (keys.hasNext()) {
            count++
            if (count > LnsLinks.MAX_LINKS_ENTRIES) {
                throw IllegalArgumentException("Gate map has too many entries.")
            }
            val rawRel = keys.next()
            val rel = normalizeRelativeMapPath(rawRel)
                ?: throw IllegalArgumentException("Gate map has invalid relative path.")
            val item = filesObj.optJSONObject(rawRel)
                ?: throw IllegalArgumentException("Gate map entry is not an object.")
            val opaque = item.optString("opaque", "").trim()
            if (!LnsLinks.isValidSegmentName(opaque)) {
                throw IllegalArgumentException("Gate map entry has invalid opaque filename.")
            }
            val fileEpoch = item.optLong("epoch", epoch)
            if (fileEpoch < 1L) throw IllegalArgumentException("Gate map entry has invalid epoch.")
            val ct = item.optString("contentType", "").trim().ifEmpty { null }
            val size = if (item.has("size") && !item.isNull("size")) {
                val s = item.optLong("size", -1L)
                if (s < 0L || s > LnsLinks.MAX_FILE_BYTES.toLong()) {
                    throw IllegalArgumentException("Gate map entry has invalid size.")
                }
                s
            } else {
                null
            }
            val pSha = item.optString("plaintextSha256", "").trim().ifEmpty { null }?.also {
                if (!LnsUrl.isValidSha256(it)) throw IllegalArgumentException("Invalid plaintextSha256 in gate map.")
            }?.lowercase()
            val cSha = item.optString("ciphertextSha256", "").trim().ifEmpty { null }?.also {
                if (!LnsUrl.isValidSha256(it)) throw IllegalArgumentException("Invalid ciphertextSha256 in gate map.")
            }?.lowercase()
            files[rel] = GateMapEntry(opaque, fileEpoch, ct, size, pSha, cSha)
        }
        return GateMap(col, epoch, expectedFolder, index, files)
    }

    private fun normalizeRelativeMapPath(raw: String): String? {
        val trimmed = raw.trim().removePrefix("/")
        if (trimmed.isEmpty() || LnsUrl.hasControlOrBidi(trimmed)) return null
        val segs = trimmed.split('/')
        for (seg in segs) {
            if (!LnsLinks.isValidSegmentName(seg)) return null
        }
        return segs.joinToString("/")
    }

    // ---- Cryptographic primitives (the browser contract, section 2) ----

    fun prevEpochKey(epochKey: ByteArray): ByteArray {
        require(epochKey.size == 32) { "Epoch key must be 32 bytes." }
        return sha256(PREV_DOMAIN, epochKey)
    }

    /**
     * Derives `K(targetEpoch)` from `K(fromEpoch)` along the backward hash chain.
     * Returns null when `targetEpoch > fromEpoch` (a key never opens a newer epoch) or step limit exceeded.
     */
    fun deriveOlderEpochKey(epochKey: ByteArray, fromEpoch: Long, targetEpoch: Long): ByteArray? {
        if (epochKey.size != 32 || targetEpoch < 1L || targetEpoch > fromEpoch) return null
        val steps = fromEpoch - targetEpoch
        if (steps > MAX_EPOCH_STEPS.toLong()) return null
        var cur = epochKey.copyOf()
        for (i in 0 until steps.toInt()) {
            val next = prevEpochKey(cur)
            zeroize(cur)
            cur = next
        }
        return cur
    }

    fun computeHeadCommit(epochKey: ByteArray): ByteArray {
        require(epochKey.size == 32) { "Epoch key must be 32 bytes." }
        return sha256(HEAD_DOMAIN, epochKey)
    }

    fun deriveMapKey(mapEpochKey: ByteArray, canonicalFolderPath: String): ByteArray {
        require(mapEpochKey.size == 32) { "Map epoch key must be 32 bytes." }
        return sha256(MAP_KEY_DOMAIN, mapEpochKey, canonicalFolderPath.toByteArray(StandardCharsets.UTF_8))
    }

    fun buildMapAad(canonicalFolderPath: String, mapEpoch: Long): ByteArray {
        val pathBytes = canonicalFolderPath.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(MAP_AAD_DOMAIN.size + pathBytes.size + 4)
        System.arraycopy(MAP_AAD_DOMAIN, 0, out, 0, MAP_AAD_DOMAIN.size)
        System.arraycopy(pathBytes, 0, out, MAP_AAD_DOMAIN.size, pathBytes.size)
        writeU32LE(out, MAP_AAD_DOMAIN.size + pathBytes.size, mapEpoch)
        return out
    }

    fun deriveFileKey(fileEpochKey: ByteArray, canonicalSitePath: String): ByteArray {
        require(fileEpochKey.size == 32) { "File epoch key must be 32 bytes." }
        return sha256(FILE_KEY_DOMAIN, fileEpochKey, canonicalSitePath.toByteArray(StandardCharsets.UTF_8))
    }

    fun buildFileAad(canonicalSitePath: String, fileEpoch: Long): ByteArray {
        val pathBytes = canonicalSitePath.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(FILE_AAD_DOMAIN.size + pathBytes.size + 4)
        System.arraycopy(FILE_AAD_DOMAIN, 0, out, 0, FILE_AAD_DOMAIN.size)
        System.arraycopy(pathBytes, 0, out, FILE_AAD_DOMAIN.size, pathBytes.size)
        writeU32LE(out, FILE_AAD_DOMAIN.size + pathBytes.size, fileEpoch)
        return out
    }

    fun decryptLnsg1(blob: Lnsg1Blob, key: ByteArray, aad: ByteArray): ByteArray? {
        if (key.size != 32 || blob.nonce.size != 12 || blob.ciphertextWithTag.size < GCM_TAG_BYTES) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, blob.nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(blob.ciphertextWithTag)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    /** Encrypts plaintext into an `LNSG1` blob (used by unit tests & fixture builders). */
    fun encryptLnsg1(epoch: Long, key: ByteArray, aad: ByteArray, plaintext: ByteArray, nonce: ByteArray): ByteArray {
        require(epoch >= 1L && key.size == 32 && nonce.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(plaintext)
        val out = ByteArray(LNSG1_HEADER_LEN + sealed.size)
        System.arraycopy(LNSG1_MAGIC, 0, out, 0, LNSG1_MAGIC.size)
        writeU32LE(out, 5, epoch)
        System.arraycopy(nonce, 0, out, 9, 12)
        System.arraycopy(sealed, 0, out, LNSG1_HEADER_LEN, sealed.size)
        return out
    }

    sealed class MapDecryptResult {
        data class Ok(val map: GateMap) : MapDecryptResult()
        data class EpochTooNew(val requiredEpoch: Long, val heldEpoch: Long) : MapDecryptResult()
        data class Corrupt(val reason: String) : MapDecryptResult()
    }

    fun decryptMap(
        cipherBytes: ByteArray,
        openedEpoch: Long,
        openedKey: ByteArray,
        canonicalFolderPath: String,
        expectedCollectionId: String,
    ): MapDecryptResult {
        val blob = parseLnsg1(cipherBytes)
            ?: return MapDecryptResult.Corrupt("Encrypted members map has an invalid header.")
        if (blob.epoch > openedEpoch) {
            return MapDecryptResult.EpochTooNew(blob.epoch, openedEpoch)
        }
        val mapEpochKey = deriveOlderEpochKey(openedKey, openedEpoch, blob.epoch)
            ?: return MapDecryptResult.Corrupt("Could not derive epoch key for members map.")
        val mapKey = deriveMapKey(mapEpochKey, canonicalFolderPath)
        val aad = buildMapAad(canonicalFolderPath, blob.epoch)
        val plain = try {
            decryptLnsg1(blob, mapKey, aad)
        } finally {
            zeroize(mapEpochKey)
            zeroize(mapKey)
        } ?: return MapDecryptResult.Corrupt("Members map failed decryption (wrong key or tampered ciphertext).")
        return try {
            MapDecryptResult.Ok(parseGateMap(plain, expectedCollectionId, canonicalFolderPath))
        } catch (e: IllegalArgumentException) {
            MapDecryptResult.Corrupt(e.message ?: "Invalid members map.")
        }
    }

    sealed class FileDecryptResult {
        data class Ok(val plaintext: ByteArray) : FileDecryptResult()
        data class EpochTooNew(val requiredEpoch: Long, val heldEpoch: Long) : FileDecryptResult()
        data class Corrupt(val reason: String) : FileDecryptResult()
    }

    fun decryptFile(
        cipherBytes: ByteArray,
        openedEpoch: Long,
        openedKey: ByteArray,
        canonicalSitePath: String,
        expectedPlaintextSha256: String?,
    ): FileDecryptResult {
        val blob = parseLnsg1(cipherBytes)
            ?: return FileDecryptResult.Corrupt("Encrypted members file has an invalid header.")
        if (blob.epoch > openedEpoch) {
            return FileDecryptResult.EpochTooNew(blob.epoch, openedEpoch)
        }
        val fileEpochKey = deriveOlderEpochKey(openedKey, openedEpoch, blob.epoch)
            ?: return FileDecryptResult.Corrupt("Could not derive epoch key for members file.")
        val fileKey = deriveFileKey(fileEpochKey, canonicalSitePath)
        val aad = buildFileAad(canonicalSitePath, blob.epoch)
        val plain = try {
            decryptLnsg1(blob, fileKey, aad)
        } finally {
            zeroize(fileEpochKey)
            zeroize(fileKey)
        } ?: return FileDecryptResult.Corrupt("Members file failed decryption (wrong key or tampered ciphertext).")
        if (expectedPlaintextSha256 != null) {
            val actual = bytesToHex(sha256(plain))
            val ok = MessageDigest.isEqual(
                expectedPlaintextSha256.lowercase().toByteArray(StandardCharsets.US_ASCII),
                actual.toByteArray(StandardCharsets.US_ASCII),
            )
            if (!ok) {
                zeroize(plain)
                return FileDecryptResult.Corrupt("Decrypted members file hash does not match the gate map.")
            }
        }
        return FileDecryptResult.Ok(plain)
    }

    // ---- RAM-only per-site per-publish key & map cache (never written to disk; zeroized on clear) ----

    class GateSessionCache {
        data class CacheKey(val siteName: String, val rootSha256: String, val collectionId: String)

        class CachedUnlock(
            val epoch: Long,
            private val keyBytes: ByteArray,
            val tokenIdHex: String,
            val expiresMs: Long?,
            val maps: MutableMap<String, GateMap> = Collections.synchronizedMap(HashMap()),
        ) {
            fun copyKey(): ByteArray = keyBytes.copyOf()
            fun zeroizeKey() = zeroize(keyBytes)
        }

        private val lock = Any()
        private val entries = LinkedHashMap<CacheKey, CachedUnlock>(8, 0.75f, true)

        fun get(siteName: String, rootSha256: String, collectionId: String): CachedUnlock? = synchronized(lock) {
            entries[CacheKey(siteName, rootSha256, collectionId)]
        }

        fun put(
            siteName: String,
            rootSha256: String,
            collectionId: String,
            epoch: Long,
            keyBytes: ByteArray,
            tokenIdHex: String,
            expiresMs: Long?,
        ): CachedUnlock = synchronized(lock) {
            val k = CacheKey(siteName, rootSha256, collectionId)
            entries.remove(k)?.zeroizeKey()
            while (entries.size >= MAX_CACHE_SITES) {
                val eldest = entries.entries.iterator().next()
                eldest.value.zeroizeKey()
                entries.remove(eldest.key)
            }
            val item = CachedUnlock(epoch, keyBytes.copyOf(), tokenIdHex, expiresMs)
            entries[k] = item
            item
        }

        fun clear() = synchronized(lock) {
            for (v in entries.values) {
                v.zeroizeKey()
                v.maps.clear()
            }
            entries.clear()
        }

        fun size(): Int = synchronized(lock) { entries.size }

        companion object {
            private const val MAX_CACHE_SITES = 16
        }
    }

    // ---- Decrypt-only wallet client contract + Android ContentProvider implementation ----

    data class TicketSummary(
        val tokenIdHex: String,
        val serial: Long,
        val expiresMs: Long?,
        val hasSealed: Boolean,
    )

    data class TicketTerm(
        val durationMs: Long,
        val price: String,
    )

    sealed class TicketsResponse {
        data class Ok(
            val tickets: List<TicketSummary>,
            val listingUrl: String? = null,
            val collectionTitle: String? = null,
            val terms: List<TicketTerm> = emptyList(),
        ) : TicketsResponse()

        object Locked : TicketsResponse()
        data class Error(val message: String) : TicketsResponse()
    }

    data class RingWrapCandidate(
        val tokenIdHex: String,
        val wrapBytes: ByteArray,
    )

    data class UnwrapRequest(
        val siteName: String,
        val rootSha256: String,
        val collectionId: String,
        val ringEpoch: Long?,
        val ringHeadCommitHex: String?,
        val ringWraps: List<RingWrapCandidate>,
    )

    sealed class UnwrapResponse {
        data class Ok(
            val epoch: Long,
            val key: ByteArray,
            val tokenIdHex: String,
            val expiresMs: Long?,
            val cached: Boolean = false,
        ) : UnwrapResponse()

        object Locked : UnwrapResponse()
        data class NoTicket(val listingUrl: String? = null) : UnwrapResponse()
        data class Expired(val expiresMs: Long, val listingUrl: String? = null) : UnwrapResponse()
        object HeadCommitMismatch : UnwrapResponse()
        data class NotInRing(val expiresMs: Long? = null) : UnwrapResponse()
        data class Error(val message: String) : UnwrapResponse()
    }

    interface GateWalletClient {
        fun listTickets(collectionIdHex: String): TicketsResponse
        fun unwrapKey(request: UnwrapRequest): UnwrapResponse
    }

    fun buildUnwrapRequestJson(req: UnwrapRequest): String {
        val wrapsArr = JSONArray()
        for (w in req.ringWraps) {
            wrapsArr.put(
                JSONObject()
                    .put("token_id", w.tokenIdHex)
                    .put("wrap_b64", Base64.getEncoder().encodeToString(w.wrapBytes))
            )
        }
        val obj = JSONObject()
            .put("site_name", req.siteName)
            .put("root_sha256", req.rootSha256)
            .put("collection_id", req.collectionId)
            .put("ring_wraps", wrapsArr)
        req.ringEpoch?.let { obj.put("ring_epoch", it) }
        req.ringHeadCommitHex?.let { obj.put("ring_head_commit", it) }
        return obj.toString()
    }

    fun parseTicketsResponseJson(rawJson: String): TicketsResponse {
        val obj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return TicketsResponse.Locked
        }
        return when (obj.optString("status", "locked")) {
            "locked" -> TicketsResponse.Locked
            "ok" -> {
                val arr = obj.optJSONArray("tickets") ?: JSONArray()
                val tickets = ArrayList<TicketSummary>(arr.length())
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    val tid = t.optString("token_id", "").trim().lowercase()
                    if (!LnsUrl.isValidSha256(tid)) continue
                    val exp = if (t.has("expires_ms") && !t.isNull("expires_ms")) t.optLong("expires_ms") else null
                    tickets.add(
                        TicketSummary(
                            tokenIdHex = tid,
                            serial = t.optLong("serial", 0L),
                            expiresMs = exp,
                            hasSealed = t.optBoolean("has_sealed", false),
                        )
                    )
                }
                val col = obj.optJSONObject("collection")
                val listing = validateListingUrl(col?.optString("listing_url", ""))
                val title = col?.optString("title", "")?.let { LnsUrl.cleanDisplayText(it, 120) }?.ifEmpty { null }
                val terms = ArrayList<TicketTerm>()
                val tArr = col?.optJSONArray("terms")
                if (tArr != null) {
                    for (i in 0 until tArr.length()) {
                        val tm = tArr.optJSONObject(i) ?: continue
                        val dur = tm.optLong("duration_ms", 0L)
                        val price = tm.optString("price", "").trim()
                        if (dur > 0L && price.isNotEmpty()) terms.add(TicketTerm(dur, price))
                    }
                }
                TicketsResponse.Ok(tickets, listing, title, terms)
            }
            else -> TicketsResponse.Error(obj.optString("error", "Could not read wallet tickets."))
        }
    }

    fun parseUnwrapResponseJson(rawJson: String): UnwrapResponse {
        val obj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return UnwrapResponse.Locked
        }
        return when (obj.optString("status", "locked")) {
            "locked" -> UnwrapResponse.Locked
            "no_ticket" -> UnwrapResponse.NoTicket(validateListingUrl(obj.optString("listing_url", "")))
            "expired" -> UnwrapResponse.Expired(
                expiresMs = obj.optLong("expires_ms", 0L),
                listingUrl = validateListingUrl(obj.optString("listing_url", "")),
            )
            "head_commit_mismatch" -> UnwrapResponse.HeadCommitMismatch
            "not_in_ring" -> UnwrapResponse.NotInRing(
                expiresMs = if (obj.has("expires_ms") && !obj.isNull("expires_ms")) obj.optLong("expires_ms") else null
            )
            "ok" -> {
                val epoch = obj.optLong("epoch", 0L)
                val b64 = obj.optString("key_b64", "")
                val tid = obj.optString("token_id", "").trim().lowercase()
                val key = try {
                    Base64.getDecoder().decode(b64)
                } catch (_: Exception) {
                    ByteArray(0)
                }
                if (epoch < 1L || key.size != 32 || !LnsUrl.isValidSha256(tid)) {
                    zeroize(key)
                    UnwrapResponse.Error("Wallet returned an invalid epoch key.")
                } else {
                    val exp = if (obj.has("expires_ms") && !obj.isNull("expires_ms")) obj.optLong("expires_ms") else null
                    UnwrapResponse.Ok(epoch, key, tid, exp, obj.optBoolean("cached", false))
                }
            }
            else -> UnwrapResponse.Error(obj.optString("error", "Could not unlock members page."))
        }
    }

    /** Android IPC implementation talking to `:wallet` via the non-exported `WalletLock.Provider`. */
    class AndroidGateWalletClient(context: Context) : GateWalletClient {
        private val appContext = context.applicationContext

        override fun listTickets(collectionIdHex: String): TicketsResponse =
            parseTicketsResponseJson(WalletLock.gateTickets(appContext, collectionIdHex))

        override fun unwrapKey(request: UnwrapRequest): UnwrapResponse =
            parseUnwrapResponseJson(WalletLock.gateUnwrap(appContext, buildUnwrapRequestJson(request)))
    }

    // ---- Browser Gate UI states (plain text, accessible, tested in JVM unit tests) ----

    sealed class GateBlockState {
        data class WalletLocked(val siteName: String) : GateBlockState()

        data class MembersOnly(
            val siteName: String,
            val listingUrl: String? = null,
            val collectionTitle: String? = null,
            val terms: List<TicketTerm> = emptyList(),
        ) : GateBlockState()

        data class Expired(
            val siteName: String,
            val expiresMs: Long,
            val listingUrl: String? = null,
            val terms: List<TicketTerm> = emptyList(),
        ) : GateBlockState()

        data class HeadCommitMismatch(val siteName: String) : GateBlockState()

        data class WaitingForNextPublish(val siteName: String) : GateBlockState()
    }

    enum class GateActionKind {
        OPEN_WALLET,
        OPEN_LISTING,
        OPEN_PUBLIC_ROOT,
        RETRY,
    }

    data class GateAction(
        val label: String,
        val contentDescription: String,
        val kind: GateActionKind,
        val targetUrl: String? = null,
    )

    data class GatePanelUi(
        val title: String,
        val body: String,
        val primaryAction: GateAction?,
        val secondaryAction: GateAction?,
        val announcement: String,
    )

    fun formatExpiryDate(
        expiresMs: Long,
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val fmt = DateFormat.getDateInstance(DateFormat.MEDIUM, locale)
        fmt.timeZone = timeZone
        return fmt.format(Date(expiresMs))
    }

    fun formatGatePanel(
        state: GateBlockState,
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): GatePanelUi = when (state) {
        is GateBlockState.WalletLocked -> GatePanelUi(
            title = walletLockedTitle(state.siteName),
            body = "Open the wallet and unlock with your PIN or fingerprint, then come back to lns://${state.siteName}. " +
                "Holding a ticket opens members pages with no signing prompt.",
            primaryAction = GateAction(
                label = "Unlock wallet",
                contentDescription = "Open wallet to unlock",
                kind = GateActionKind.OPEN_WALLET,
            ),
            secondaryAction = GateAction(
                label = "Try again",
                contentDescription = "Try opening this members page again",
                kind = GateActionKind.RETRY,
            ),
            announcement = walletLockedTitle(state.siteName),
        )

        is GateBlockState.MembersOnly -> {
            val parts = ArrayList<String>()
            state.collectionTitle?.let { parts.add(it) }
            parts.add("You need a ticket for lns://${state.siteName} to open its members-only pages.")
            if (state.terms.isNotEmpty()) {
                val formatted = state.terms.joinToString(" · ") { formatTerm(it) }
                parts.add("Terms: $formatted")
            }
            if (state.listingUrl == null) {
                parts.add("Buying tickets requires the desktop Names Browser right now. Buy on desktop and send the ticket to this phone.")
            }
            val primary = state.listingUrl?.let { url ->
                GateAction(
                    label = "Get a ticket",
                    contentDescription = "Open ticket listing for lns://${state.siteName}",
                    kind = GateActionKind.OPEN_LISTING,
                    targetUrl = url,
                )
            }
            val secondary = GateAction(
                label = "Back to lns://${state.siteName}",
                contentDescription = "Open public home page of lns://${state.siteName}",
                kind = GateActionKind.OPEN_PUBLIC_ROOT,
                targetUrl = "lns://${state.siteName}",
            )
            GatePanelUi(
                title = MEMBERS_ONLY_TITLE,
                body = parts.joinToString("\n\n"),
                primaryAction = primary,
                secondaryAction = secondary,
                announcement = "$MEMBERS_ONLY_TITLE for lns://${state.siteName}",
            )
        }

        is GateBlockState.Expired -> {
            val dateStr = formatExpiryDate(state.expiresMs, locale, timeZone)
            val title = ticketEndedTitle(dateStr)
            val parts = ArrayList<String>()
            parts.add("Pages published after your ticket ended are locked. Renewing reopens them, and everything published " +
                "while it was lapsed, as soon as the renewal settles.")
            if (state.terms.isNotEmpty()) {
                val formatted = state.terms.joinToString(" · ") { formatTerm(it) }
                parts.add("Renewal terms: $formatted")
            }
            val primary = state.listingUrl?.let { url ->
                GateAction(
                    label = "Renew ticket",
                    contentDescription = "Open ticket listing to renew for lns://${state.siteName}",
                    kind = GateActionKind.OPEN_LISTING,
                    targetUrl = url,
                )
            }
            val secondary = GateAction(
                label = "Back to lns://${state.siteName}",
                contentDescription = "Open public home page of lns://${state.siteName}",
                kind = GateActionKind.OPEN_PUBLIC_ROOT,
                targetUrl = "lns://${state.siteName}",
            )
            GatePanelUi(
                title = title,
                body = parts.joinToString("\n\n"),
                primaryAction = primary,
                secondaryAction = secondary,
                announcement = title,
            )
        }

        is GateBlockState.HeadCommitMismatch -> GatePanelUi(
            title = "Ticket key did not match",
            body = "This ticket's transferred key didn't match the site's current key. " +
                "Access will open automatically the next time the site owner publishes.",
            primaryAction = GateAction(
                label = "Try again",
                contentDescription = "Check lns://${state.siteName} again",
                kind = GateActionKind.RETRY,
            ),
            secondaryAction = GateAction(
                label = "Back to lns://${state.siteName}",
                contentDescription = "Open public home page of lns://${state.siteName}",
                kind = GateActionKind.OPEN_PUBLIC_ROOT,
                targetUrl = "lns://${state.siteName}",
            ),
            announcement = "Ticket key did not match. Waiting for the next site publish.",
        )

        is GateBlockState.WaitingForNextPublish -> GatePanelUi(
            title = "Waiting for next publish",
            body = "Your ticket is active. Access to new members pages will open automatically on the site's next publish.",
            primaryAction = GateAction(
                label = "Try again",
                contentDescription = "Check lns://${state.siteName} again",
                kind = GateActionKind.RETRY,
            ),
            secondaryAction = GateAction(
                label = "Back to lns://${state.siteName}",
                contentDescription = "Open public home page of lns://${state.siteName}",
                kind = GateActionKind.OPEN_PUBLIC_ROOT,
                targetUrl = "lns://${state.siteName}",
            ),
            announcement = "Your ticket is active. Waiting for the site's next publish.",
        )
    }

    private fun formatTerm(term: TicketTerm): String {
        val days = term.durationMs / 86_400_000L
        val dur = when {
            days >= 365L && days % 365L == 0L -> {
                val y = days / 365L
                if (y == 1L) "1 year" else "$y years"
            }
            days >= 1L -> if (days == 1L) "1 day" else "$days days"
            else -> "${(term.durationMs / 3_600_000L).coerceAtLeast(1L)} hours"
        }
        return "$dur — ${term.price} LEZ"
    }

    // ---- Byte & hash helpers ----

    fun zeroize(bytes: ByteArray?) {
        if (bytes != null) Arrays.fill(bytes, 0.toByte())
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd hex length." }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character." }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun readU32LE(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    fun writeU32LE(b: ByteArray, off: Int, value: Long) {
        b[off] = (value and 0xFFL).toByte()
        b[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        b[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        b[off + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val av = a[i].toInt() and 0xFF
            val bv = b[i].toInt() and 0xFF
            if (av != bv) return av - bv
        }
        return a.size - b.size
    }
}
