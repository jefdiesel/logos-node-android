package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import com.github.luben.zstd.ZstdInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * ChunkTech (`lez-chunk` format versions 1 and 2) CID detection, Borsh codec, Merkle verification, and LEZ JSON-RPC reader.
 *
 * Implements `SPEC.md` and `lez-chunk/core/src/lib.rs` (version 2: zone-study/chunk-v2):
 * - CIDv1, multicodec `0x300c01`, sha2-256 (`0x12 0x20`) of the manifest transaction, base58btc with `z` prefix.
 * - Domain-separated SHA-256 Merkle leaves (`lez-chunk/leaf/v1`) and internal nodes (`lez-chunk/node/v1`),
 *   odd trailing node promoted unchanged, over the STORED bytes.
 * - Fetches the manifest and piece transactions directly from the configured LEZ RPC (`getTransaction`),
 *   checks every transaction's SHA-256, program ID, piece index/root/total, Merkle root, `total_size`,
 *   then (version 2, `encoding` 1) decompresses zstd capped at `original_size`, then checks `original_size`
 *   and whole-file `file_sha256`. Never touches or trusts the public gateway.
 */
object LezChunk {
    /** Manifest format version 1: the file stored raw, pieces of at most [MAX_PIECE_V1] bytes. */
    const val VERSION_1 = 1
    /** Manifest format version 2: adds `encoding` and `original_size`; pieces up to [MAX_PIECE]. */
    const val VERSION_2 = 2
    /** The version this code writes by default (tests build version 1 files unless they ask for 2). */
    const val FORMAT_VERSION = VERSION_1
    const val DEFAULT_PIECE_SIZE = 65_536
    /** Largest piece a version 1 manifest allows. */
    const val MAX_PIECE_V1 = 65_536
    /** Largest piece data the program accepts (448 KiB; version 2 manifests). */
    const val MAX_PIECE = 458_752
    /** `encoding` 0: the stored bytes are the file. */
    const val ENCODING_NONE = 0
    /** `encoding` 1: the stored bytes are one zstd stream of the whole file. */
    const val ENCODING_ZSTD = 1
    /** Largest `original_size` a version 2 manifest may declare (4 GiB). */
    const val MAX_ORIGINAL_SIZE = 1L shl 32
    const val MAX_PIECES = 4_096
    const val MAX_FILENAME = 256
    const val MAX_MIME = 128

    /** Browser caps matching the Basecamp LNS browser (files shown inside a page). */
    const val BROWSER_MAX_FILE_BYTES = 8 * 1024 * 1024 // 8 MiB
    const val BROWSER_MAX_PIECES = 128

    /** Higher cap for PDF documents opened in the native viewer (streamed to disk, never held in memory). */
    const val PDF_MAX_FILE_BYTES = 64L * 1024L * 1024L // 64 MiB
    const val PDF_MAX_PIECES = MAX_PIECES
    const val FETCH_PARALLELISM = 4

    /**
     * Max JSON-RPC reply size for one `getTransaction` call. The largest is a version 2 piece transaction: under
     * 500,000 bytes (SPEC.md: a 448 KiB piece transaction is about 459,100 bytes), about 666,700 characters of base64,
     * plus the JSON envelope. 1 MiB leaves room; a 4096-piece manifest is about 131 KB.
     */
    const val MAX_TX_RPC_REPLY_BYTES = 1024 * 1024

    /** Max Borsh root message size inside a `PublicTransaction` (a [MAX_PIECE] `Piece` is 458,752 + 45 bytes). */
    const val MAX_ROOT_MESSAGE_BYTES = 512 * 1024

    /**
     * zstd window limit (log2) for the decoder: 2^27, libzstd's own default and what the Rust reference (the `zstd`
     * crate) uses, so this reader opens every stream the others open (SPEC: any valid zstd stream). The output is
     * capped at `original_size` separately; the window bounds the decoder's own buffer to 128 MiB of native memory
     * for a crafted frame with no content size (frames with one, as the uploader writes, need only their size).
     */
    private const val ZSTD_WINDOW_LOG_MAX = 27

    private const val TAG_PUBLIC_TX: Byte = 0

    /** Upper bound on each public-context list in a transaction (a ChunkTech tx has one actor). */

    private const val MAX_CONTEXT_ITEMS = 256
    private const val TAG_PIECE = 0
    private const val TAG_MANIFEST = 1

    private const val B58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val PROGRAM_ID_REGEX = Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$")

    /** CIDv1 (0x01) + multicodec 0x300c01 (varint 81 98 c0 01) + sha2-256 (0x12) + 32 bytes (0x20). */
    val CID_PREFIX: ByteArray = byteArrayOf(
        0x01,
        0x81.toByte(),
        0x98.toByte(),
        0xC0.toByte(),
        0x01,
        0x12,
        0x20,
    )

    val LEAF_DOMAIN: ByteArray = "lez-chunk/leaf/v1".toByteArray(StandardCharsets.US_ASCII)
    val NODE_DOMAIN: ByteArray = "lez-chunk/node/v1".toByteArray(StandardCharsets.US_ASCII)

    internal val ALLOWED_MIMES: Set<String> = setOf(
        "text/html",
        "text/plain",
        "text/markdown",
        "text/css",
        "application/json",
        "application/xml",
        "text/xml",
        "application/pdf",
        "image/png",
        "image/jpeg",
        "image/gif",
        "image/webp",
        "image/svg+xml",
        "image/x-icon",
        "video/mp4",
        "video/webm",
        "video/ogg",
        "audio/mpeg",
        "audio/mp4",
        "audio/aac",
        "audio/ogg",
        "audio/wav",
        "audio/flac",
    )

    data class Manifest(
        val version: Int,
        val root: ByteArray,
        val totalSize: Long,
        val pieceSize: Int,
        val total: Int,
        val fileSha256: ByteArray,
        val filename: String,
        val mime: String,
        val pieceTxs: List<ByteArray>,
        /** Version 2: [ENCODING_NONE] or [ENCODING_ZSTD]. Version 1: always [ENCODING_NONE] (not on the wire). */
        val encoding: Int = ENCODING_NONE,
        /** Version 2: the original file's length. Version 1: equals [totalSize] (not on the wire). */
        val originalSize: Long = totalSize,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Manifest) return false
            return version == other.version &&
                encoding == other.encoding &&
                originalSize == other.originalSize &&
                root.contentEquals(other.root) &&
                totalSize == other.totalSize &&
                pieceSize == other.pieceSize &&
                total == other.total &&
                fileSha256.contentEquals(other.fileSha256) &&
                filename == other.filename &&
                mime == other.mime &&
                pieceTxs.size == other.pieceTxs.size &&
                pieceTxs.indices.all { pieceTxs[it].contentEquals(other.pieceTxs[it]) }
        }

        override fun hashCode(): Int {
            var res = version
            res = 31 * res + root.contentHashCode()
            res = 31 * res + totalSize.hashCode()
            res = 31 * res + pieceSize
            res = 31 * res + total
            res = 31 * res + fileSha256.contentHashCode()
            res = 31 * res + filename.hashCode()
            res = 31 * res + mime.hashCode()
            for (tx in pieceTxs) res = 31 * res + tx.contentHashCode()
            res = 31 * res + encoding
            res = 31 * res + originalSize.hashCode()
            return res
        }
    }

    data class PieceData(
        val root: ByteArray,
        val index: Int,
        val total: Int,
        val data: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PieceData) return false
            return root.contentEquals(other.root) &&
                index == other.index &&
                total == other.total &&
                data.contentEquals(other.data)
        }

        override fun hashCode(): Int {
            var res = root.contentHashCode()
            res = 31 * res + index
            res = 31 * res + total
            res = 31 * res + data.contentHashCode()
            return res
        }
    }

    sealed class Instruction {
        data class Piece(val piece: PieceData) : Instruction()
        data class ManifestIx(val manifest: Manifest) : Instruction()
    }

    data class ChunkBundle(
        val root: ByteArray,
        val fileSha256: ByteArray,
        val totalSize: Long,
        val pieceSize: Int,
        val total: Int,
        val pieces: List<ByteArray>,
        val leaves: List<ByteArray>,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ChunkBundle) return false
            return root.contentEquals(other.root) &&
                fileSha256.contentEquals(other.fileSha256) &&
                totalSize == other.totalSize &&
                pieceSize == other.pieceSize &&
                total == other.total &&
                pieces.size == other.pieces.size &&
                pieces.indices.all { pieces[it].contentEquals(other.pieces[it]) } &&
                leaves.size == other.leaves.size &&
                leaves.indices.all { leaves[it].contentEquals(other.leaves[it]) }
        }

        override fun hashCode(): Int {
            var res = root.contentHashCode()
            res = 31 * res + fileSha256.contentHashCode()
            res = 31 * res + totalSize.hashCode()
            res = 31 * res + pieceSize
            res = 31 * res + total
            return res
        }
    }

    data class DecodedPublicTx(
        val accountId: ByteArray,
        val programAccountId: ByteArray,
        val rootMessage: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedPublicTx) return false
            return accountId.contentEquals(other.accountId) &&
                programAccountId.contentEquals(other.programAccountId) &&
                rootMessage.contentEquals(other.rootMessage)
        }

        override fun hashCode(): Int {
            var res = accountId.contentHashCode()
            res = 31 * res + programAccountId.contentHashCode()
            res = 31 * res + rootMessage.contentHashCode()
            return res
        }
    }

    data class VerifiedChunkFile(
        val manifest: Manifest,
        val bytes: ByteArray,
        val programAccountId: ByteArray,
        val fromCache: Boolean,
    )

    sealed class FetchResult {
        data class Ok(val file: VerifiedChunkFile) : FetchResult()
        data class NotFound(val message: String) : FetchResult()
        data class Unverified(val message: String) : FetchResult()
        data class Error(val message: String) : FetchResult()
    }

    data class ManifestInfo(
        val manifest: Manifest,
        val programAccountId: ByteArray,
    )

    sealed class ManifestResult {
        data class Ok(val info: ManifestInfo) : ManifestResult()
        data class NotFound(val message: String) : ManifestResult()
        data class Unverified(val message: String) : ManifestResult()
        data class Error(val message: String) : ManifestResult()
    }

    data class VerifiedChunkDiskFile(
        val manifest: Manifest,
        val file: File,
        val programAccountId: ByteArray,
        val fromCache: Boolean,
    )

    sealed class FileFetchResult {
        data class Ok(val result: VerifiedChunkDiskFile) : FileFetchResult()
        data class NotFound(val message: String) : FileFetchResult()
        data class Unverified(val message: String) : FileFetchResult()
        data class Error(val message: String) : FileFetchResult()
        object Cancelled : FileFetchResult()
    }

    /** Abstraction over LEZ `getTransaction` RPC so fetching & verification are unit-testable without network I/O. */
    interface TransactionFetcher {
        /**
         * Returns the raw Borsh transaction bytes returned by `getTransaction` for [txHashHex]
         * (64 lowercase hex chars), or null if the transaction is not on chain.
         */
        @Throws(IOException::class)
        fun fetchTransaction(txHashHex: String): ByteArray?
    }

    // ---- CID detection & Base58 / Hex helpers --------------------------------------------------

    /**
     * Extracts the 64-character lowercase hex manifest transaction hash from a `lez-chunk` CID,
     * or returns null for any other CID or invalid string (exact match for Basecamp's `lezChunkHashFromCid`).
     */
    fun hashFromCid(cid: String): String? {
        if (cid.length < 2 || cid.length > 80 || cid[0] != 'z') return null
        val raw = base58Decode(cid.substring(1)) ?: return null
        if (raw.size != CID_PREFIX.size + 32) return null
        for (i in CID_PREFIX.indices) {
            if (raw[i] != CID_PREFIX[i]) return null
        }
        return hexEncode(raw.copyOfRange(CID_PREFIX.size, raw.size))
    }

    /** Encodes a 32-byte manifest transaction hash as a `z…` lez-chunk CID. */
    fun cidFromHash(hashBytes: ByteArray): String {
        require(hashBytes.size == 32) { "Manifest transaction hash must be 32 bytes." }
        val payload = ByteArray(CID_PREFIX.size + 32)
        System.arraycopy(CID_PREFIX, 0, payload, 0, CID_PREFIX.size)
        System.arraycopy(hashBytes, 0, payload, CID_PREFIX.size, 32)
        return "z" + base58Encode(payload)
    }

    /** Encodes a 64-hex manifest transaction hash as a `z…` lez-chunk CID. */
    fun cidFromHashHex(hashHex: String): String {
        val bytes = hexDecode32(hashHex) ?: throw IllegalArgumentException("Expected 64-char hex hash.")
        return cidFromHash(bytes)
    }

    fun isValidProgramId(programId: String): Boolean = PROGRAM_ID_REGEX.matches(programId)

    /** Decodes a base58btc LEZ program account ID into its 32 raw bytes, or null if invalid. */
    fun decodeProgramId(programId: String): ByteArray? {
        if (!isValidProgramId(programId)) return null
        val decoded = base58Decode(programId) ?: return null
        return decoded.takeIf { it.size == 32 }
    }

    fun base58Decode(text: String): ByteArray? {
        if (text.isEmpty()) return null
        val bytes = ArrayList<Int>()
        for (ch in text) {
            val v = B58_ALPHABET.indexOf(ch)
            if (v < 0) return null
            var carry = v
            for (j in bytes.indices) {
                carry += bytes[j] * 58
                bytes[j] = carry and 0xFF
                carry = carry ushr 8
            }
            while (carry > 0) {
                bytes.add(carry and 0xFF)
                carry = carry ushr 8
            }
        }
        var leadingZeros = 0
        while (leadingZeros < text.length && text[leadingZeros] == '1') {
            leadingZeros++
        }
        val out = ByteArray(leadingZeros + bytes.size)
        for (i in bytes.indices) {
            out[leadingZeros + bytes.size - 1 - i] = bytes[i].toByte()
        }
        return out
    }

    fun base58Encode(bytes: ByteArray): String {
        val digits = ArrayList<Int>()
        for (b in bytes) {
            var carry = b.toInt() and 0xFF
            for (j in digits.indices) {
                carry += digits[j] * 256
                digits[j] = carry % 58
                carry /= 58
            }
            while (carry > 0) {
                digits.add(carry % 58)
                carry /= 58
            }
        }
        val sb = StringBuilder(bytes.size * 2)
        var k = 0
        while (k < bytes.size && bytes[k] == 0.toByte()) {
            sb.append('1')
            k++
        }
        for (q in digits.indices.reversed()) {
            sb.append(B58_ALPHABET[digits[q]])
        }
        return sb.toString()
    }

    fun hexEncode(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun hexDecode(raw: String): ByteArray? {
        val s = raw.removePrefix("0x").removePrefix("0X")
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = hexNibble(s[i * 2]) ?: return null
            val lo = hexNibble(s[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun hexDecode32(raw: String): ByteArray? {
        val bytes = hexDecode(raw) ?: return null
        return bytes.takeIf { it.size == 32 }
    }

    private fun hexNibble(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> null
    }

    // ---- SHA-256, chunking, and Merkle tree ----------------------------------------------------

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /** `SHA-256("lez-chunk/leaf/v1" || u32_le(index) || data)`. */
    fun leafHash(index: Int, data: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(LEAF_DOMAIN)
        md.update(
            byteArrayOf(
                (index and 0xFF).toByte(),
                ((index ushr 8) and 0xFF).toByte(),
                ((index ushr 16) and 0xFF).toByte(),
                ((index ushr 24) and 0xFF).toByte(),
            )
        )
        md.update(data)
        return md.digest()
    }

    /** `SHA-256("lez-chunk/node/v1" || left || right)`. */
    fun nodeHash(left: ByteArray, right: ByteArray): ByteArray {
        require(left.size == 32 && right.size == 32) { "Merkle node hashes must be 32 bytes." }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(NODE_DOMAIN)
        md.update(left)
        md.update(right)
        return md.digest()
    }

    /** Binary Merkle root over [leaves]; odd trailing node at any level is promoted unchanged. */
    fun merkleRootFromLeaves(leaves: List<ByteArray>): ByteArray {
        if (leaves.isEmpty()) throw IllegalArgumentException("Cannot compute Merkle root of zero leaves.")
        var level: List<ByteArray> = leaves
        while (level.size > 1) {
            val next = ArrayList<ByteArray>((level.size + 1) / 2)
            var i = 0
            while (i + 1 < level.size) {
                next.add(nodeHash(level[i], level[i + 1]))
                i += 2
            }
            if (i < level.size) {
                next.add(level[i])
            }
            level = next
        }
        return level[0]
    }

    /** Splits [data] into raw pieces of size [pieceSize] (`1..=MAX_PIECE`). Refuses empty input. */
    fun chunkBytes(data: ByteArray, pieceSize: Int = DEFAULT_PIECE_SIZE): List<ByteArray> {
        if (data.isEmpty()) throw IllegalArgumentException("Empty file is refused.")
        if (pieceSize <= 0 || pieceSize > MAX_PIECE) {
            throw IllegalArgumentException("piece_size must be in 1..$MAX_PIECE, got $pieceSize.")
        }
        val total = ((data.size - 1) / pieceSize) + 1
        if (total > MAX_PIECES) {
            throw IllegalArgumentException("File needs $total pieces, exceeding MAX_PIECES ($MAX_PIECES).")
        }
        val out = ArrayList<ByteArray>(total)
        var off = 0
        while (off < data.size) {
            val end = minOf(off + pieceSize, data.size)
            out.add(data.copyOfRange(off, end))
            off = end
        }
        return out
    }

    /** Chunks [data], computes every leaf hash, the Merkle root, and the whole-file SHA-256. */
    fun buildBundle(data: ByteArray, pieceSize: Int = DEFAULT_PIECE_SIZE): ChunkBundle {
        val pieces = chunkBytes(data, pieceSize)
        val leaves = pieces.mapIndexed { idx, piece -> leafHash(idx, piece) }
        val root = merkleRootFromLeaves(leaves)
        val fileSha256 = sha256(data)
        return ChunkBundle(
            root = root,
            fileSha256 = fileSha256,
            totalSize = data.size.toLong(),
            pieceSize = pieceSize,
            total = pieces.size,
            pieces = pieces,
            leaves = leaves,
        )
    }

    // ---- Validation & verification -------------------------------------------------------------

    fun validatePiece(index: Int, total: Int, data: ByteArray) {
        if (total <= 0 || total > MAX_PIECES) {
            throw IllegalArgumentException("total must be in 1..$MAX_PIECES, got $total.")
        }
        if (index < 0 || index >= total) {
            throw IllegalArgumentException("piece index $index must be less than total $total.")
        }
        if (data.isEmpty()) {
            throw IllegalArgumentException("piece data must not be empty.")
        }
        if (data.size > MAX_PIECE) {
            throw IllegalArgumentException("piece data length ${data.size} exceeds MAX_PIECE ($MAX_PIECE).")
        }
    }

    /** The same rules as the Rust core's `validate_manifest` (versions 1 and 2). */
    fun validateManifest(m: Manifest) {
        val maxPiece = when (m.version) {
            VERSION_1 -> {
                // Not on the wire in version 1; the decoder sets them, a builder must too.
                if (m.encoding != ENCODING_NONE || m.originalSize != m.totalSize) {
                    throw IllegalArgumentException(
                        "A version 1 manifest has no encoding: encoding must be 0 and original_size == total_size."
                    )
                }
                MAX_PIECE_V1
            }
            VERSION_2 -> {
                when (m.encoding) {
                    ENCODING_NONE -> if (m.originalSize != m.totalSize) {
                        throw IllegalArgumentException(
                            "encoding 0 stores the file as is: original_size (${m.originalSize}) must equal " +
                                "total_size (${m.totalSize})."
                        )
                    }
                    ENCODING_ZSTD -> {}
                    else -> throw IllegalArgumentException("Unknown encoding ${m.encoding} (0 = none, 1 = zstd).")
                }
                if (m.originalSize <= 0L || m.originalSize > MAX_ORIGINAL_SIZE) {
                    throw IllegalArgumentException("original_size must be in 1..$MAX_ORIGINAL_SIZE, got ${m.originalSize}.")
                }
                MAX_PIECE
            }
            else -> throw IllegalArgumentException(
                "Unsupported manifest version ${m.version}, expected $VERSION_1 or $VERSION_2."
            )
        }
        if (m.root.size != 32) {
            throw IllegalArgumentException("Manifest root must be 32 bytes.")
        }
        if (m.fileSha256.size != 32) {
            throw IllegalArgumentException("Manifest file_sha256 must be 32 bytes.")
        }
        if (m.totalSize <= 0L) {
            throw IllegalArgumentException("Empty file is refused (total_size must be > 0).")
        }
        if (m.pieceSize <= 0 || m.pieceSize > maxPiece) {
            throw IllegalArgumentException("piece_size must be in 1..$maxPiece for version ${m.version}, got ${m.pieceSize}.")
        }
        if (m.total <= 0 || m.total > MAX_PIECES) {
            throw IllegalArgumentException("total must be in 1..$MAX_PIECES, got ${m.total}.")
        }
        val expectedTotal = ((m.totalSize - 1L) / m.pieceSize.toLong()) + 1L
        if (expectedTotal != m.total.toLong()) {
            throw IllegalArgumentException(
                "total (${m.total}) does not match ceil(${m.totalSize} / ${m.pieceSize}) = $expectedTotal."
            )
        }
        if (m.pieceTxs.size != m.total) {
            throw IllegalArgumentException("piece_txs length (${m.pieceTxs.size}) must equal total (${m.total}).")
        }
        for (tx in m.pieceTxs) {
            if (tx.size != 32) throw IllegalArgumentException("Every piece_txs entry must be 32 bytes.")
        }
        val nameBytes = m.filename.toByteArray(StandardCharsets.UTF_8)
        if (nameBytes.size > MAX_FILENAME) {
            throw IllegalArgumentException("filename length ${nameBytes.size} exceeds MAX_FILENAME ($MAX_FILENAME).")
        }
        if (m.filename.any { it.isISOControl() }) {
            throw IllegalArgumentException("filename must not contain control characters.")
        }
        val mimeBytes = m.mime.toByteArray(StandardCharsets.UTF_8)
        if (mimeBytes.size > MAX_MIME) {
            throw IllegalArgumentException("mime length ${mimeBytes.size} exceeds MAX_MIME ($MAX_MIME).")
        }
        if (m.mime.any { it.isISOControl() }) {
            throw IllegalArgumentException("mime must not contain control characters.")
        }
    }

    /**
     * Verifies raw piece slices in index order against [manifest]: every leaf, the Merkle root and the stored length
     * over the STORED bytes first, then decodes them ([decodeStored]: zstd capped at `original_size`, the length,
     * `file_sha256`). Returns the original file.
     */
    fun verifyRawPieces(manifest: Manifest, pieces: List<ByteArray>): ByteArray {
        validateManifest(manifest)
        if (pieces.size != manifest.total) {
            throw IllegalArgumentException("Expected ${manifest.total} pieces, got ${pieces.size}.")
        }
        if (manifest.totalSize > Int.MAX_VALUE.toLong()) {
            throw IllegalArgumentException("File size exceeds addressable buffer limit.")
        }
        val p = manifest.pieceSize
        val lastIdx = manifest.total - 1
        val expectedLastLen = (manifest.totalSize - lastIdx.toLong() * p.toLong()).toInt()

        val leaves = ArrayList<ByteArray>(pieces.size)
        val assembled = ByteArray(manifest.totalSize.toInt())
        var offset = 0

        for (i in pieces.indices) {
            val piece = pieces[i]
            val expectedLen = if (i == lastIdx) expectedLastLen else p
            if (piece.size != expectedLen) {
                throw IllegalArgumentException("Piece $i length is ${piece.size}, expected $expectedLen.")
            }
            leaves.add(leafHash(i, piece))
            System.arraycopy(piece, 0, assembled, offset, piece.size)
            offset += piece.size
        }

        val computedRoot = merkleRootFromLeaves(leaves)
        if (!MessageDigest.isEqual(computedRoot, manifest.root)) {
            throw IllegalArgumentException(
                "Merkle root mismatch: computed ${hexEncode(computedRoot)}, manifest has ${hexEncode(manifest.root)}."
            )
        }
        if (offset.toLong() != manifest.totalSize) {
            throw IllegalArgumentException("Reassembled size $offset does not match manifest total_size ${manifest.totalSize}.")
        }
        return decodeStored(manifest, assembled)
    }

    /**
     * Turns verified stored bytes back into the original file: decodes `encoding` (zstd output capped at
     * `original_size`), then checks the length and `file_sha256`. Every failure is an [IllegalArgumentException].
     */
    fun decodeStored(manifest: Manifest, stored: ByteArray): ByteArray {
        val original = when (manifest.encoding) {
            ENCODING_NONE -> stored
            ENCODING_ZSTD -> zstdDecompressCapped(stored, manifest.originalSize)
            else -> throw IllegalArgumentException("Unknown encoding ${manifest.encoding}.")
        }
        if (original.size.toLong() != manifest.originalSize) {
            throw IllegalArgumentException(
                "Decoded size ${original.size} does not match manifest original_size ${manifest.originalSize}."
            )
        }
        val computedSha = sha256(original)
        if (!MessageDigest.isEqual(computedSha, manifest.fileSha256)) {
            throw IllegalArgumentException(
                "File SHA-256 mismatch: computed ${hexEncode(computedSha)}, manifest has ${hexEncode(manifest.fileSha256)}."
            )
        }
        return original
    }

    /** A version 2 file whose zstd stream is refused (bad, truncated, over `original_size`, or no decoder). */
    class ZstdRefusedException(message: String) : IllegalArgumentException(message)

    /**
     * Decompresses a zstd stream, refusing as soon as the output would exceed [cap] bytes (zip-bomb guard). The
     * output buffer starts small and grows with what was really decoded: nothing is allocated up front from [cap].
     * Any decoder failure (bad or truncated stream, trailing garbage, window too large, the native library missing)
     * is an [IllegalArgumentException], so the file is refused rather than retried as a network error.
     */
    fun zstdDecompressCapped(stored: ByteArray, cap: Long): ByteArray {
        if (cap <= 0L || cap > Int.MAX_VALUE.toLong() - 8) {
            throw ZstdRefusedException("original_size $cap can't be decoded on this device.")
        }
        val out = ByteArrayOutputStream(minOf(cap, 64L * 1024L).toInt())
        val buf = ByteArray(64 * 1024)
        var produced = 0L
        try {
            ZstdInputStream(ByteArrayInputStream(stored)).use { zin ->
                zin.setLongMax(ZSTD_WINDOW_LOG_MAX)
                while (true) {
                    val n = zin.read(buf, 0, buf.size)
                    if (n < 0) break
                    produced += n
                    if (produced > cap) {
                        throw ZstdRefusedException(
                            "zstd stream decompresses to more than original_size ($cap bytes): refused."
                        )
                    }
                    out.write(buf, 0, n)
                }
            }
        } catch (e: ZstdRefusedException) {
            throw e
        } catch (e: IOException) {
            throw ZstdRefusedException("zstd decompression failed: ${e.message}")
        } catch (e: RuntimeException) {
            throw ZstdRefusedException("zstd decompression failed: ${e.message}")
        } catch (e: LinkageError) {
            throw ZstdRefusedException("zstd is not available on this device: ${e.message}")
        }
        return out.toByteArray()
    }

    /** Verifies decoded [PieceData] items in index order against [manifest] and returns the verified file bytes. */
    fun verifyAndReassemble(manifest: Manifest, pieces: List<PieceData>): ByteArray {
        validateManifest(manifest)
        if (pieces.size != manifest.total) {
            throw IllegalArgumentException("Expected ${manifest.total} pieces, got ${pieces.size}.")
        }
        val rawSlices = ArrayList<ByteArray>(pieces.size)
        for (i in pieces.indices) {
            val piece = pieces[i]
            if (!MessageDigest.isEqual(piece.root, manifest.root)) {
                throw IllegalArgumentException("Piece $i root mismatch.")
            }
            if (piece.index != i) {
                throw IllegalArgumentException("Piece out of order at slot $i: piece claims index ${piece.index}.")
            }
            if (piece.total != manifest.total) {
                throw IllegalArgumentException("Piece $i claims total ${piece.total}, manifest has ${manifest.total}.")
            }
            validatePiece(piece.index, piece.total, piece.data)
            rawSlices.add(piece.data)
        }
        return verifyRawPieces(manifest, rawSlices)
    }

    // ---- Borsh encoding & decoding (`Instruction` and LEZ `PublicTransaction`) -----------------

    fun encodeInstruction(ix: Instruction): ByteArray {
        val out = ByteArrayOutputStream()
        when (ix) {
            is Instruction.Piece -> {
                val p = ix.piece
                require(p.root.size == 32) { "Piece root must be 32 bytes." }
                validatePiece(p.index, p.total, p.data)
                out.write(TAG_PIECE)
                out.write(p.root)
                writeU32LE(out, p.index)
                writeU32LE(out, p.total)
                writeU32LE(out, p.data.size)
                out.write(p.data)
            }
            is Instruction.ManifestIx -> {
                out.write(TAG_MANIFEST)
                out.write(encodeManifest(ix.manifest))
            }
        }
        return out.toByteArray()
    }

    fun encodeManifest(m: Manifest): ByteArray {
        validateManifest(m)
        val out = ByteArrayOutputStream()
        out.write(m.version)
        out.write(m.root)
        writeU64LE(out, m.totalSize)
        writeU32LE(out, m.pieceSize)
        writeU32LE(out, m.total)
        out.write(m.fileSha256)
        writeString(out, m.filename)
        writeString(out, m.mime)
        writeU32LE(out, m.pieceTxs.size)
        for (tx in m.pieceTxs) out.write(tx)
        if (m.version == VERSION_2) {
            out.write(m.encoding)
            writeU64LE(out, m.originalSize)
        }
        return out.toByteArray()
    }

    fun decodeInstruction(bytes: ByteArray): Instruction {
        if (bytes.isEmpty()) throw IllegalArgumentException("Empty lez-chunk instruction.")
        val r = BorshReader(bytes)
        return when (val tag = r.u8()) {
            TAG_PIECE -> {
                val root = r.take(32)
                val indexLong = r.u32()
                val totalLong = r.u32()
                if (totalLong <= 0L || totalLong > MAX_PIECES.toLong()) {
                    throw IllegalArgumentException("total must be in 1..$MAX_PIECES, got $totalLong.")
                }
                if (indexLong >= totalLong) {
                    throw IllegalArgumentException("piece index $indexLong must be less than total $totalLong.")
                }
                val data = r.byteVec(MAX_PIECE)
                r.done()
                val piece = PieceData(root, indexLong.toInt(), totalLong.toInt(), data)
                validatePiece(piece.index, piece.total, piece.data)
                Instruction.Piece(piece)
            }
            TAG_MANIFEST -> {
                val manifest = readManifest(r)
                r.done()
                Instruction.ManifestIx(manifest)
            }
            else -> throw IllegalArgumentException("Unknown lez-chunk instruction tag: $tag.")
        }
    }

    fun decodeManifest(bytes: ByteArray): Manifest {
        val r = BorshReader(bytes)
        val manifest = readManifest(r)
        r.done()
        return manifest
    }

    private fun readManifest(r: BorshReader): Manifest {
        val version = r.u8()
        val root = r.take(32)
        val totalSize = r.u64()
        val pieceSizeLong = r.u32()
        val totalLong = r.u32()
        val fileSha256 = r.take(32)
        val filename = r.string(MAX_FILENAME)
        val mime = r.string(MAX_MIME)
        val txCount = r.count(MAX_PIECES)
        val pieceTxs = ArrayList<ByteArray>(txCount)
        for (i in 0 until txCount) {
            pieceTxs.add(r.take(32))
        }
        // The version byte picks the layout: 2 appends encoding (u8) and original_size (u64); any other version
        // decodes with the version 1 layout and is then refused by validateManifest (as the Rust core does).
        var encoding = ENCODING_NONE
        var originalSize = totalSize
        if (version == VERSION_2) {
            encoding = r.u8()
            originalSize = r.u64()
        }
        // Coarse range checks before the Int conversions; validateManifest applies the per-version piece cap.
        if (pieceSizeLong <= 0L || pieceSizeLong > MAX_PIECE.toLong()) {
            throw IllegalArgumentException("piece_size must be in 1..$MAX_PIECE, got $pieceSizeLong.")
        }
        if (totalLong <= 0L || totalLong > MAX_PIECES.toLong()) {
            throw IllegalArgumentException("total must be in 1..$MAX_PIECES, got $totalLong.")
        }
        val manifest = Manifest(
            version = version,
            root = root,
            totalSize = totalSize,
            pieceSize = pieceSizeLong.toInt(),
            total = totalLong.toInt(),
            fileSha256 = fileSha256,
            filename = filename,
            mime = mime,
            pieceTxs = pieceTxs,
            encoding = encoding,
            originalSize = originalSize,
        )
        validateManifest(manifest)
        return manifest
    }

    /**
     * Encodes a LEZ `LeeTransaction::Public(PublicTransaction)` prefix for tests:
     * `[0x00 (Public)] || account_id(32) || program_account_id(32) || root.message(u32le len + bytes) || trailing`.
     */
    fun encodePublicTransaction(
        accountId: ByteArray,
        programAccountId: ByteArray,
        rootMessage: ByteArray,
        trailing: ByteArray = ByteArray(0),
    ): ByteArray {
        require(accountId.size == 32 && programAccountId.size == 32) { "Actor IDs must be 32 bytes." }
        val out = ByteArrayOutputStream(1 + 64 + 4 + rootMessage.size + trailing.size)
        out.write(TAG_PUBLIC_TX.toInt())
        repeat(4) { writeU32LE(out, 0) } // empty public context (actors, authorized, promotions, private signers)
        out.write(accountId)
        out.write(programAccountId)
        writeU32LE(out, rootMessage.size)
        out.write(rootMessage)
        out.write(trailing)
        return out.toByteArray()
    }

    /**
     * Computes the LEZ transaction hash of a Borsh-encoded `LeeTransaction::Public`:
     * per SPEC.md, SHA-256 of the inner Borsh `PublicTransaction` (bytes after the `0x00` variant byte).
     */
    fun publicTxHash(leeTxBytes: ByteArray): ByteArray {
        if (leeTxBytes.size < 2 || leeTxBytes[0] != TAG_PUBLIC_TX) {
            throw IllegalArgumentException("Not a LEZ public transaction.")
        }
        return sha256(leeTxBytes.copyOfRange(1, leeTxBytes.size))
    }

    /**
     * Verifies that [leeTxBytes] is a `LeeTransaction::Public` whose transaction hash matches [expectedHash].
     * Checks SHA-256 of the inner Borsh `PublicTransaction` (bytes after the `0x00` variant tag, per SPEC.md),
     * and also accepts SHA-256 of the full `LeeTransaction` bytes (no security loss: SHA-256 preimage resistant).
     */
    fun txHashMatches(leeTxBytes: ByteArray, expectedHash: ByteArray): Boolean {
        if (leeTxBytes.size < 2 || leeTxBytes[0] != TAG_PUBLIC_TX || expectedHash.size != 32) return false
        // The LEZ transaction hash is SHA-256 of the Borsh PublicTransaction, i.e. the bytes after the variant
        // byte (checked live on 2026-12-05: sha256(bytes[1..]) == the manifest hash; sha256(all) is not).
        return MessageDigest.isEqual(sha256(leeTxBytes.copyOfRange(1, leeTxBytes.size)), expectedHash)
    }

    /**
     * Decodes the root call `(to: Actor, message: Vec<u8>)` from a Borsh-encoded `LeeTransaction::Public`.
     * Trailing fields (`public_actors`, `nonces`, `fee_params`, `witness_set`) are skipped because the full
     * transaction bytes are already authenticated by [txHashMatches].
     */
    fun decodePublicTransaction(leeTxBytes: ByteArray): DecodedPublicTx {
        if (leeTxBytes.size < 2 || leeTxBytes[0] != TAG_PUBLIC_TX) {
            throw IllegalArgumentException("Transaction is not a LEZ public transaction.")
        }
        val r = BorshReader(leeTxBytes.copyOfRange(1, leeTxBytes.size))
        // LEZ 0.4.1 public context before the root call: actors (65 bytes each), authorized accounts (32),
        // promotions (8), private signers (64). Same layout as the gateway's decodeRootCall (lns-gateway
        // lezchunk.mjs), checked live against lns://roykeane's manifest 4d0e28ec… on 2026-12-05.
        r.take(r.count(MAX_CONTEXT_ITEMS) * 65)
        r.take(r.count(MAX_CONTEXT_ITEMS) * 32)
        r.take(r.count(MAX_CONTEXT_ITEMS) * 8)
        r.take(r.count(MAX_CONTEXT_ITEMS) * 64)
        val accountId = r.take(32)
        val programAccountId = r.take(32)
        val rootMessage = r.byteVec(MAX_ROOT_MESSAGE_BYTES)
        return DecodedPublicTx(accountId, programAccountId, rootMessage)
    }

    // ---- MIME allowlist & magic-byte sniffing --------------------------------------------------

    /** Sniffs PNG, JPEG, GIF, or WebP from magic bytes; returns null for anything else. */
    fun sniffRasterImageMime(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() && (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) {
            return "image/gif"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        return null
    }

    /**
     * Resolves a safe display MIME type from the manifest's `mime`, `filename`, and verified bytes.
     * Enforces the browser's allowlist: scripts and disallowed types always downgrade to `application/octet-stream`.
     */
    fun resolveSafeMime(manifestMime: String, filename: String, bytes: ByteArray): String {
        val base = manifestMime.substringBefore(';').trim().lowercase(Locale.ROOT)
        val normalized = when (base) {
            "image/jpg" -> "image/jpeg"
            "audio/mp3" -> "audio/mpeg"
            else -> base
        }
        if (normalized in ALLOWED_MIMES) return normalized
        if (normalized.isNotEmpty() && normalized != "application/octet-stream") {
            return "application/octet-stream"
        }
        sniffRasterImageMime(bytes)?.let { return it }
        if (filename.isNotEmpty() && !LnsLinks.isBlockedScriptPath(filename)) {
            val fromExt = LnsLinks.mimeForPath(filename)
            if (fromExt in ALLOWED_MIMES) return fromExt
        }
        val head = try {
            LnsLinks.decodeStrictUtf8(bytes.copyOfRange(0, minOf(bytes.size, 256)))
                .removePrefix("\uFEFF")
                .trimStart()
                .lowercase(Locale.ROOT)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (head != null) {
            if (head.startsWith("<!doctype html") || head.startsWith("<html") ||
                head.startsWith("<head") || head.startsWith("<body")
            ) {
                return "text/html"
            }
            if (head.startsWith("<svg") || (head.startsWith("<?xml") && head.contains("<svg"))) {
                return "image/svg+xml"
            }
        }
        return "application/octet-stream"
    }

    // ---- End-to-end verified fetch from LEZ ----------------------------------------------------

    /**
     * Decodes the accepted lez-chunk program ids. Blank entries are skipped; an empty result means "not pinned"
     * (no network profile names a program: any program is accepted, as before). Any malformed id makes the whole
     * list null, so a bad setting refuses files instead of silently turning the check off.
     */
    internal fun decodeProgramIds(programIds: List<String>): List<ByteArray>? {
        val out = ArrayList<ByteArray>(programIds.size)
        for (raw in programIds) {
            val id = raw.trim()
            if (id.isEmpty()) continue
            out.add(decodeProgramId(id) ?: return null)
        }
        return out
    }

    private fun programAllowed(program: ByteArray, allowed: List<ByteArray>): Boolean =
        allowed.isEmpty() || allowed.any { MessageDigest.isEqual(it, program) }

    /**
     * Fetches and verifies ONLY the manifest transaction for [manifestHashHex] (tx hash, program ID, Borsh layout,
     * and manifest invariants), without fetching any piece transactions.
     */
    fun fetchManifest(
        manifestHashHex: String,
        fetcher: TransactionFetcher,
        allowedProgramIds: List<String> = emptyList(),
    ): ManifestResult {
        val manifestHash = hexDecode32(manifestHashHex)
            ?: return ManifestResult.Unverified("Invalid ChunkTech manifest hash.")
        val normalizedManifestHex = hexEncode(manifestHash)

        val allowedProgBytes = decodeProgramIds(allowedProgramIds)
            ?: return ManifestResult.Unverified("Invalid ChunkTech program ID.")

        val manifestTxBytes = try {
            fetcher.fetchTransaction(normalizedManifestHex)
        } catch (e: IOException) {
            return ManifestResult.Error(e.message ?: "Can't reach the LEZ RPC.")
        } ?: return ManifestResult.NotFound("This file isn't on LEZ.")

        if (!txHashMatches(manifestTxBytes, manifestHash)) {
            return ManifestResult.Unverified("This file's manifest doesn't match its CID hash.")
        }

        val decodedManifestTx = try {
            decodePublicTransaction(manifestTxBytes)
        } catch (_: IllegalArgumentException) {
            return ManifestResult.Unverified("This transaction on LEZ is not a valid ChunkTech manifest.")
        }

        if (!programAllowed(decodedManifestTx.programAccountId, allowedProgBytes)) {
            return ManifestResult.Unverified("This file's manifest was sent to a different LEZ program.")
        }

        val manifestIx = try {
            decodeInstruction(decodedManifestTx.rootMessage)
        } catch (_: IllegalArgumentException) {
            return ManifestResult.Unverified("This transaction on LEZ does not carry a valid ChunkTech manifest.")
        }
        val manifest = (manifestIx as? Instruction.ManifestIx)?.manifest
            ?: return ManifestResult.Unverified("This transaction on LEZ is a piece, not a manifest.")

        return ManifestResult.Ok(ManifestInfo(manifest, decodedManifestTx.programAccountId))
    }

    /**
     * Fetches the manifest transaction [manifestHashHex] and all its piece transactions from LEZ via [fetcher],
     * verifies every hash, program ID (the manifest's must be one of [allowedProgramIds]; every piece's must be the
     * manifest's), piece metadata, Merkle root, `total_size`, (version 2) the capped zstd decode and `original_size`,
     * and `file_sha256`, and returns the verified original file bytes.
     */
    fun fetchAndVerify(
        manifestHashHex: String,
        fetcher: TransactionFetcher,
        allowedProgramIds: List<String> = emptyList(),
        cache: LnsVerifier.VerifiedCache? = null,
        maxFileBytes: Long = BROWSER_MAX_FILE_BYTES.toLong(),
        maxPieces: Int = BROWSER_MAX_PIECES,
        parallelism: Int = FETCH_PARALLELISM,
    ): FetchResult {
        val manifestInfo = when (val mRes = fetchManifest(manifestHashHex, fetcher, allowedProgramIds)) {
            is ManifestResult.Ok -> mRes.info
            is ManifestResult.NotFound -> return FetchResult.NotFound(mRes.message)
            is ManifestResult.Unverified -> return FetchResult.Unverified(mRes.message)
            is ManifestResult.Error -> return FetchResult.Error(mRes.message)
        }
        val manifest = manifestInfo.manifest

        // The cap applies to the stored bytes AND the decoded file (version 2 may declare up to 4 GiB), before any
        // piece is fetched.
        if (manifest.totalSize > maxFileBytes || manifest.originalSize > maxFileBytes || manifest.total > maxPieces) {
            val limitText = if (maxFileBytes >= 1024L * 1024L) {
                "${maxFileBytes / (1024L * 1024L)} MiB"
            } else {
                "$maxFileBytes bytes"
            }
            return FetchResult.Unverified(
                "This file is too large to open in the browser (limit $limitText, $maxPieces pieces)."
            )
        }

        // The manifest is already cryptographically pinned by the CID; if the verified cache holds exact
        // bytes matching manifest.fileSha256 and the original file's size, skip fetching the pieces again.
        val fileShaHex = hexEncode(manifest.fileSha256)
        cache?.getVerified(fileShaHex)?.let { cached ->
            if (cached.size.toLong() == manifest.originalSize) {
                return FetchResult.Ok(
                    VerifiedChunkFile(
                        manifest = manifest,
                        bytes = cached,
                        programAccountId = manifestInfo.programAccountId,
                        fromCache = true,
                    )
                )
            }
        }

        val pieces = fetchAllPieces(
            manifest = manifest,
            manifestProgramId = manifestInfo.programAccountId,
            fetcher = fetcher,
            parallelism = parallelism,
        )
        val pieceList = when (pieces) {
            is PiecesOutcome.Ok -> pieces.pieces
            is PiecesOutcome.Failed -> return pieces.result
        }

        val assembled = try {
            verifyAndReassemble(manifest, pieceList)
        } catch (_: ZstdRefusedException) {
            return FetchResult.Unverified("This file's compressed data doesn't match its manifest.")
        } catch (_: IllegalArgumentException) {
            return FetchResult.Unverified("A piece of this file doesn't match its manifest.")
        }

        cache?.putVerified(fileShaHex, assembled)
        return FetchResult.Ok(
            VerifiedChunkFile(
                manifest = manifest,
                bytes = assembled,
                programAccountId = manifestInfo.programAccountId,
                fromCache = false,
            )
        )
    }

    /**
     * Fetches and verifies a ChunkTech file (versions 1 and 2, raw or zstd) directly to [destFile] on disk without
     * holding the whole file in memory. Each verified piece is written to its offset in a temporary file as it arrives,
     * its Merkle leaf is recorded, then the Merkle root is verified, and finally the whole-file SHA-256 (and capped
     * streaming zstd decode for version 2) is verified from disk before moving the file to [destFile].
     *
     * On any verification failure, error, or cancellation, temporary files are deleted and [destFile] is never written.
     */
    fun fetchAndVerifyToFile(
        manifestHashHex: String,
        fetcher: TransactionFetcher,
        destFile: File,
        allowedProgramIds: List<String> = emptyList(),
        maxFileBytes: Long = PDF_MAX_FILE_BYTES,
        maxPieces: Int = PDF_MAX_PIECES,
        parallelism: Int = FETCH_PARALLELISM,
        preVerifiedManifest: ManifestInfo? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): FileFetchResult {
        if (cancelled()) return FileFetchResult.Cancelled

        val manifestInfo = if (preVerifiedManifest != null) {
            try {
                validateManifest(preVerifiedManifest.manifest)
            } catch (_: IllegalArgumentException) {
                return FileFetchResult.Unverified("This file's record is not valid.")
            }
            preVerifiedManifest
        } else {
            when (val mRes = fetchManifest(manifestHashHex, fetcher, allowedProgramIds)) {
                is ManifestResult.Ok -> mRes.info
                is ManifestResult.NotFound -> return FileFetchResult.NotFound(mRes.message)
                is ManifestResult.Unverified -> return FileFetchResult.Unverified(mRes.message)
                is ManifestResult.Error -> return FileFetchResult.Error(mRes.message)
            }
        }
        val manifest = manifestInfo.manifest

        if (manifest.totalSize > maxFileBytes || manifest.originalSize > maxFileBytes || manifest.total > maxPieces) {
            val limitText = if (maxFileBytes >= 1024L * 1024L) {
                "${maxFileBytes / (1024L * 1024L)} MiB"
            } else {
                "$maxFileBytes bytes"
            }
            return FileFetchResult.Unverified("This file is too large to open (limit $limitText).")
        }

        if (cancelled()) return FileFetchResult.Cancelled

        val parentDir = destFile.parentFile ?: File(".")
        parentDir.mkdirs()
        val nonce = System.nanoTime()
        val storedPart = File(parentDir, "${destFile.name}.$nonce.stored.part")
        val decodedPart = File(parentDir, "${destFile.name}.$nonce.decoded.part")
        var succeeded = false
        try {
            val leaves = arrayOfNulls<ByteArray>(manifest.total)
            val streamErr = streamPiecesToFile(
                manifest = manifest,
                manifestProgramId = manifestInfo.programAccountId,
                fetcher = fetcher,
                storedPart = storedPart,
                leaves = leaves,
                parallelism = parallelism,
                onProgress = onProgress,
                cancelled = cancelled,
            )
            if (streamErr != null) return streamErr
            if (cancelled()) return FileFetchResult.Cancelled

            if (storedPart.length() != manifest.totalSize) {
                return FileFetchResult.Unverified("This file's size does not match its record.")
            }
            val leafList = ArrayList<ByteArray>(manifest.total)
            for (leaf in leaves) {
                if (leaf == null) return FileFetchResult.Unverified("A piece of this file is missing.")
                leafList.add(leaf)
            }
            val computedRoot = merkleRootFromLeaves(leafList)
            if (!MessageDigest.isEqual(computedRoot, manifest.root)) {
                return FileFetchResult.Unverified("A piece of this file doesn't match its record.")
            }

            val verifiedTemp = when (manifest.encoding) {
                ENCODING_NONE -> {
                    val checkErr = verifyFileSha256(storedPart, manifest.originalSize, manifest.fileSha256, cancelled)
                    if (checkErr != null) return checkErr
                    storedPart
                }
                ENCODING_ZSTD -> {
                    val decodeErr = decompressAndVerifyFile(
                        storedPart = storedPart,
                        decodedPart = decodedPart,
                        expectedSize = manifest.originalSize,
                        expectedSha256 = manifest.fileSha256,
                        cancelled = cancelled,
                    )
                    storedPart.delete()
                    if (decodeErr != null) return decodeErr
                    decodedPart
                }
                else -> return FileFetchResult.Unverified("This file uses an unsupported format.")
            }

            if (cancelled()) return FileFetchResult.Cancelled
            try {
                moveAtomically(verifiedTemp, destFile)
            } catch (e: IOException) {
                return FileFetchResult.Error(e.message ?: "Could not save the checked file.")
            }
            succeeded = true
            return FileFetchResult.Ok(
                VerifiedChunkDiskFile(
                    manifest = manifest,
                    file = destFile,
                    programAccountId = manifestInfo.programAccountId,
                    fromCache = false,
                )
            )
        } finally {
            if (!succeeded) {
                storedPart.delete()
                decodedPart.delete()
            } else {
                if (storedPart.exists()) storedPart.delete()
                if (decodedPart.exists()) decodedPart.delete()
            }
        }
    }

    private fun streamPiecesToFile(
        manifest: Manifest,
        manifestProgramId: ByteArray,
        fetcher: TransactionFetcher,
        storedPart: File,
        leaves: Array<ByteArray?>,
        parallelism: Int,
        onProgress: (Long, Long) -> Unit,
        cancelled: () -> Boolean,
    ): FileFetchResult? {
        val total = manifest.total
        val pieceSize = manifest.pieceSize
        val lastIdx = total - 1
        val expectedLastLen = (manifest.totalSize - lastIdx.toLong() * pieceSize.toLong()).toInt()
        val bytesDone = AtomicLong(0L)
        val writeLock = Any()

        fun processPiece(index: Int, raf: RandomAccessFile): FetchResult? {
            if (cancelled()) return CANCELLED
            val res = fetchOnePiece(index, manifest, manifestProgramId, fetcher)
            if (res is SinglePieceOutcome.Failed) return res.result
            val piece = (res as SinglePieceOutcome.Ok).piece
            val expectedLen = if (index == lastIdx) expectedLastLen else pieceSize
            if (piece.data.size != expectedLen) {
                return FetchResult.Unverified("A piece of this file has the wrong size.")
            }
            val leaf = leafHash(index, piece.data)
            val offset = index.toLong() * pieceSize.toLong()
            try {
                synchronized(writeLock) {
                    if (cancelled()) return CANCELLED
                    raf.seek(offset)
                    raf.write(piece.data)
                    leaves[index] = leaf
                }
            } catch (e: IOException) {
                return FetchResult.Error(e.message ?: "Could not write the file to cache.")
            }
            val done = bytesDone.addAndGet(piece.data.size.toLong())
            onProgress(done, manifest.totalSize)
            return null
        }

        fun mapFailure(r: FetchResult): FileFetchResult = when (r) {
            is FetchResult.NotFound -> FileFetchResult.NotFound(r.message)
            is FetchResult.Unverified -> FileFetchResult.Unverified(r.message)
            is FetchResult.Error -> FileFetchResult.Error(r.message)
            is FetchResult.Ok -> FileFetchResult.Error("Unexpected result.")
        }

        return try {
            RandomAccessFile(storedPart, "rw").use { raf ->
                if (total == 1 || parallelism <= 1) {
                    for (i in 0 until total) {
                        if (cancelled()) return FileFetchResult.Cancelled
                        val err = processPiece(i, raf)
                        if (err != null) {
                            return if (err === CANCELLED || cancelled()) FileFetchResult.Cancelled else mapFailure(err)
                        }
                    }
                    return null
                }

                val workers = minOf(parallelism.coerceAtLeast(1), total)
                val pool = Executors.newFixedThreadPool(workers)
                val aborted = AtomicBoolean(false)
                try {
                    val futures = (0 until total).map { i ->
                        pool.submit(Callable<FetchResult?> {
                            if (aborted.get() || cancelled()) {
                                CANCELLED
                            } else {
                                val err = processPiece(i, raf)
                                if (err != null) aborted.set(true)
                                err
                            }
                        })
                    }
                    var firstFailure: FetchResult? = null
                    var sawCancel = false
                    for (f in futures) {
                        val err = try {
                            f.get()
                        } catch (e: ExecutionException) {
                            aborted.set(true)
                            FetchResult.Error(e.cause?.message ?: "Can't reach the LEZ RPC.")
                        } catch (_: InterruptedException) {
                            aborted.set(true)
                            Thread.currentThread().interrupt()
                            return FileFetchResult.Cancelled
                        }
                        if (err != null) {
                            aborted.set(true)
                            if (err === CANCELLED) {
                                sawCancel = true
                            } else if (firstFailure == null) {
                                firstFailure = err
                            }
                        }
                    }
                    if (cancelled()) return FileFetchResult.Cancelled
                    firstFailure?.let { return mapFailure(it) }
                    if (sawCancel) return FileFetchResult.Cancelled
                    null
                } finally {
                    pool.shutdownNow()
                }
            }
        } catch (e: IOException) {
            FileFetchResult.Error(e.message ?: "Could not open the cache file.")
        }
    }

    private fun verifyFileSha256(
        file: File,
        expectedSize: Long,
        expectedSha256: ByteArray,
        cancelled: () -> Boolean,
    ): FileFetchResult? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        try {
            FileInputStream(file).use { input ->
                while (true) {
                    if (cancelled()) return FileFetchResult.Cancelled
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    digest.update(buf, 0, n)
                }
            }
        } catch (e: IOException) {
            return FileFetchResult.Error(e.message ?: "Could not check the downloaded file.")
        }
        if (total != expectedSize) {
            return FileFetchResult.Unverified("This file's size doesn't match its record.")
        }
        val actual = digest.digest()
        if (!MessageDigest.isEqual(actual, expectedSha256)) {
            return FileFetchResult.Unverified("This file doesn't match the hash in its record.")
        }
        return null
    }

    private fun decompressAndVerifyFile(
        storedPart: File,
        decodedPart: File,
        expectedSize: Long,
        expectedSha256: ByteArray,
        cancelled: () -> Boolean,
    ): FileFetchResult? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var produced = 0L
        try {
            FileInputStream(storedPart).use { rawIn ->
                ZstdInputStream(rawIn).use { zin ->
                    zin.setLongMax(ZSTD_WINDOW_LOG_MAX)
                    FileOutputStream(decodedPart).use { out ->
                        while (true) {
                            if (cancelled()) return FileFetchResult.Cancelled
                            val n = zin.read(buf, 0, buf.size)
                            if (n < 0) break
                            produced += n
                            if (produced > expectedSize) {
                                return FileFetchResult.Unverified("This file's compressed data doesn't match its record.")
                            }
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
        } catch (_: IOException) {
            return FileFetchResult.Unverified("This file's compressed data doesn't match its record.")
        } catch (_: RuntimeException) {
            return FileFetchResult.Unverified("This file's compressed data doesn't match its record.")
        } catch (_: LinkageError) {
            return FileFetchResult.Unverified("This compressed file can't be opened on this phone.")
        }
        if (produced != expectedSize) {
            return FileFetchResult.Unverified("This file's decoded size doesn't match its record.")
        }
        val actual = digest.digest()
        if (!MessageDigest.isEqual(actual, expectedSha256)) {
            return FileFetchResult.Unverified("This file doesn't match the hash in its record.")
        }
        return null
    }

    private fun moveAtomically(src: File, dst: File) {
        if (dst.exists()) dst.delete()
        if (src.renameTo(dst)) return
        FileInputStream(src).use { input ->
            FileOutputStream(dst).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        src.delete()
    }

    /**
     * Fetches and validates ONLY the manifest transaction for [manifestHashHex] and returns the decoded [Manifest]
     * without downloading piece transactions, or null if the manifest is missing or invalid. Throws [IOException] on
     * RPC/network error.
     */
    @Throws(IOException::class)
    fun probeManifest(
        manifestHashHex: String,
        fetcher: TransactionFetcher,
        allowedProgramIds: List<String> = emptyList(),
    ): Manifest? {
        val manifestHash = hexDecode32(manifestHashHex) ?: return null
        val normalizedManifestHex = hexEncode(manifestHash)
        val allowedProgBytes = decodeProgramIds(allowedProgramIds) ?: return null
        val manifestTxBytes = fetcher.fetchTransaction(normalizedManifestHex) ?: return null
        if (!txHashMatches(manifestTxBytes, manifestHash)) return null
        val decodedManifestTx = try {
            decodePublicTransaction(manifestTxBytes)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (!programAllowed(decodedManifestTx.programAccountId, allowedProgBytes)) {
            return null
        }
        val manifestIx = try {
            decodeInstruction(decodedManifestTx.rootMessage)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return (manifestIx as? Instruction.ManifestIx)?.manifest
    }

    /**
     * Fetches and validates ONLY the manifest transaction for [manifestHashHex] and returns the size of the file
     * it describes, the ORIGINAL size (`original_size`; for version 1 that is `total_size`), without downloading
     * piece transactions, or null if the manifest is missing or invalid. Throws [IOException] on RPC/network error.
     */
    @Throws(IOException::class)
    fun probeManifestSize(
        manifestHashHex: String,
        fetcher: TransactionFetcher,
        allowedProgramIds: List<String> = emptyList(),
    ): Long? = probeManifest(manifestHashHex, fetcher, allowedProgramIds)?.originalSize

    private sealed class PiecesOutcome {
        data class Ok(val pieces: List<PieceData>) : PiecesOutcome()
        data class Failed(val result: FetchResult) : PiecesOutcome()
    }

    private sealed class SinglePieceOutcome {
        data class Ok(val piece: PieceData) : SinglePieceOutcome()
        data class Failed(val result: FetchResult) : SinglePieceOutcome()
    }

    private fun fetchOnePiece(
        index: Int,
        manifest: Manifest,
        manifestProgramId: ByteArray,
        fetcher: TransactionFetcher,
    ): SinglePieceOutcome {
        val expectedHash = manifest.pieceTxs[index]
        val txHex = hexEncode(expectedHash)
        val txBytes = try {
            fetcher.fetchTransaction(txHex)
        } catch (e: IOException) {
            return SinglePieceOutcome.Failed(FetchResult.Error(e.message ?: "Can't reach the LEZ RPC."))
        } ?: return SinglePieceOutcome.Failed(FetchResult.NotFound("This file isn't on LEZ."))

        if (!txHashMatches(txBytes, expectedHash)) {
            return SinglePieceOutcome.Failed(FetchResult.Unverified("A piece of this file doesn't match its manifest."))
        }
        val decodedTx = try {
            decodePublicTransaction(txBytes)
        } catch (_: IllegalArgumentException) {
            return SinglePieceOutcome.Failed(FetchResult.Unverified("A piece of this file doesn't match its manifest."))
        }
        if (!MessageDigest.isEqual(decodedTx.programAccountId, manifestProgramId)) {
            return SinglePieceOutcome.Failed(FetchResult.Unverified("A piece of this file doesn't match its manifest."))
        }
        val ix = try {
            decodeInstruction(decodedTx.rootMessage)
        } catch (_: IllegalArgumentException) {
            return SinglePieceOutcome.Failed(FetchResult.Unverified("A piece of this file doesn't match its manifest."))
        }
        val piece = (ix as? Instruction.Piece)?.piece
            ?: return SinglePieceOutcome.Failed(FetchResult.Unverified("A piece of this file doesn't match its manifest."))
        if (!MessageDigest.isEqual(piece.root, manifest.root) ||
            piece.index != index ||
            piece.total != manifest.total
        ) {
            return SinglePieceOutcome.Failed(FetchResult.Unverified("A piece of this file doesn't match its manifest."))
        }
        return SinglePieceOutcome.Ok(piece)
    }

    /** The outcome of a piece skipped because another piece already failed; never the reason shown. */
    private val CANCELLED: FetchResult = FetchResult.Error("Cancelled.")

    private fun fetchAllPieces(
        manifest: Manifest,
        manifestProgramId: ByteArray,
        fetcher: TransactionFetcher,
        parallelism: Int,
    ): PiecesOutcome {
        val total = manifest.total
        if (total == 1 || parallelism <= 1) {
            val out = ArrayList<PieceData>(total)
            for (i in 0 until total) {
                when (val r = fetchOnePiece(i, manifest, manifestProgramId, fetcher)) {
                    is SinglePieceOutcome.Ok -> out.add(r.piece)
                    is SinglePieceOutcome.Failed -> return PiecesOutcome.Failed(r.result)
                }
            }
            return PiecesOutcome.Ok(out)
        }

        val workers = minOf(parallelism.coerceAtLeast(1), total)
        val pool = Executors.newFixedThreadPool(workers)
        val aborted = AtomicBoolean(false)
        try {
            val futures = (0 until total).map { i ->
                pool.submit(Callable {
                    if (aborted.get()) {
                        SinglePieceOutcome.Failed(CANCELLED)
                    } else {
                        val res = fetchOnePiece(i, manifest, manifestProgramId, fetcher)
                        if (res is SinglePieceOutcome.Failed) aborted.set(true)
                        res
                    }
                })
            }
            // Wait for every piece, then report the first REAL failure in piece order. A piece that was skipped because
            // another one had already failed says "Cancelled."; it must never hide the real reason (a race: CI 2026-12-05).
            val out = ArrayList<PieceData>(total)
            var firstFailure: FetchResult? = null
            var cancelled: FetchResult? = null
            for (f in futures) {
                val r = try {
                    f.get()
                } catch (e: ExecutionException) {
                    aborted.set(true)
                    SinglePieceOutcome.Failed(FetchResult.Error(e.cause?.message ?: "Can't reach the LEZ RPC."))
                } catch (_: InterruptedException) {
                    aborted.set(true)
                    Thread.currentThread().interrupt()
                    return PiecesOutcome.Failed(FetchResult.Error("Loading was interrupted."))
                }
                when (r) {
                    is SinglePieceOutcome.Ok -> out.add(r.piece)
                    is SinglePieceOutcome.Failed -> {
                        aborted.set(true)
                        if (r.result === CANCELLED) {
                            if (cancelled == null) cancelled = r.result
                        } else if (firstFailure == null) {
                            firstFailure = r.result
                        }
                    }
                }
            }
            firstFailure?.let { return PiecesOutcome.Failed(it) }
            cancelled?.let { return PiecesOutcome.Failed(it) }
            return PiecesOutcome.Ok(out)
        } finally {
            pool.shutdownNow()
        }
    }

    // ---- HTTP JSON-RPC `getTransaction` client -------------------------------------------------

    /**
     * HTTPS JSON-RPC transaction reader for LEZ 0.4 (`getTransaction`), sharing the same security rules
     * as [HttpLez04AccountFetcher]: HTTPS only (loopback allowed for tests), no redirects, timeouts,
     * capped reply, and optional chain-id / zone-id pinning.
     */
    class HttpTransactionFetcher(
        private val rpcUrl: String,
        private val pinnedChainId: String? = null,
        private val pinnedZoneId: String? = null,
        private val connectTimeoutMs: Int = 6_000,
        private val readTimeoutMs: Int = 15_000,
    ) : TransactionFetcher {

        private val pinLock = Any()
        @Volatile private var chainVerified = false
        @Volatile private var zoneVerified = false

        override fun fetchTransaction(txHashHex: String): ByteArray? {
            if (!LnsUrl.isValidSha256(txHashHex)) {
                throw IOException("Invalid transaction hash.")
            }
            HttpLez04AccountFetcher.validateRpcUrl(rpcUrl)
            verifyPinsIfNeeded()

            val params = JSONArray().put(txHashHex.lowercase(Locale.ROOT))
            val result = rpcCall("getTransaction", params) ?: return null
            val b64 = when (result) {
                is JSONArray -> {
                    if (result.length() == 0 || result.isNull(0)) return null
                    result.optString(0, "").trim()
                }
                is String -> result.trim()
                else -> throw IOException("Unexpected LEZ RPC reply.")
            }
            if (b64.isEmpty()) return null
            return try {
                Base64.getDecoder().decode(b64)
            } catch (_: IllegalArgumentException) {
                throw IOException("The LEZ RPC returned invalid transaction data.")
            }
        }

        private fun verifyPinsIfNeeded() {
            val needChain = !pinnedChainId.isNullOrBlank() && !chainVerified
            val needZone = !pinnedZoneId.isNullOrBlank() && !zoneVerified
            if (!needChain && !needZone) return
            synchronized(pinLock) {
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
            }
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
                val raw = HttpLez04AccountFetcher.readCapped(conn.inputStream, MAX_TX_RPC_REPLY_BYTES)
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
    }

    // ---- Internal Borsh write helpers ----------------------------------------------------------

    private fun writeU32LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun writeU64LE(out: ByteArrayOutputStream, v: Long) {
        for (i in 0 until 8) {
            out.write(((v ushr (i * 8)) and 0xFFL).toInt())
        }
    }

    private fun writeString(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        writeU32LE(out, bytes.size)
        out.write(bytes)
    }
}
