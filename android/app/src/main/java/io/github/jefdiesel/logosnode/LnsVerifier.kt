package io.github.jefdiesel.logosnode

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import org.json.JSONObject

/**
 * Core LNS site verifier, byte sources (Logos Storage, the public gateway's raw route as a byte source only,
 * and LEZ transactions for ChunkTech `lez-chunk` CIDs), content-addressed SHA-256 cache, and HTML
 * defense-in-depth sanitizer.
 *
 * Security invariants:
 * - Every file fetched from Storage or the public gateway is SHA-256 verified against the hash
 *   pinned in the on-chain LNS record / folder list / manifest BEFORE being parsed or displayed.
 * - `lez-chunk` CIDs are fetched ONLY from LEZ (never Storage or the gateway), self-verified
 *   (CID -> manifest -> Merkle root -> file SHA-256), and ALSO checked against any SHA-256 pinned
 *   by the parent record, folder list, or manifest.
 * - Unverified or tampered files are refused with a plain error and NEVER returned for rendering.
 * - Bare non-lez-chunk `cid://` URLs and Storage records with `cid` but no `cid.sha256` are refused without fetching.
 * - Unregistered names, names with no site, expired names, and `gateway=off` (without Storage)
 *   all return the identical single line: `There's no site at lns://NAME`.
 */
object LnsVerifier {

    enum class VerificationStatus {
        NONE,       // Home or no-site (no badge shown)
        LOADING,    // Resolving / checking files
        VERIFIED,   // Verified against on-chain SHA-256 / self-verifying CID from your LEZ RPC
        ON_CHAIN,   // Verified page stored directly in the LNS record from your LEZ RPC
        UNVERIFIED, // Refused / tampered / missing hash / fetch error
    }

    enum class RootKind {
        LINKS,
        MANIFEST,
        SINGLE,
        ON_CHAIN,
    }

    sealed class HashCheck {
        data class Ok(val sha256: String) : HashCheck()
        data class Mismatch(val expected: String, val actual: String, val reason: String) : HashCheck()
    }

    fun verifyBytes(bytes: ByteArray, expectedSha256: String, expectedSize: Long? = null): HashCheck {
        if (!LnsUrl.isValidSha256(expectedSha256)) {
            return HashCheck.Mismatch(expectedSha256, "", "Missing or invalid pinned SHA-256 hash.")
        }
        val expected = expectedSha256.lowercase()
        if (expectedSize != null && bytes.size.toLong() != expectedSize) {
            return HashCheck.Mismatch(
                expected,
                LnsCrypto.sha256Hex(bytes),
                "File size (${bytes.size} bytes) does not match the pinned size ($expectedSize bytes).",
            )
        }
        val actual = LnsCrypto.sha256Hex(bytes)
        val ok = MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.US_ASCII),
            actual.toByteArray(StandardCharsets.US_ASCII),
        )
        return if (ok) {
            HashCheck.Ok(actual)
        } else {
            HashCheck.Mismatch(
                expected,
                actual,
                "SHA-256 mismatch: file content does not match the pinned on-chain hash.",
            )
        }
    }

    /** Bytes returned by a [ByteSource], with an optional MIME type declared by the source (untrusted; allowlist-filtered). */
    data class FetchedBlob(
        val bytes: ByteArray,
        val declaredMime: String? = null,
    )

    /**
     * Byte source abstraction: a Logos Storage node, the public gateway's raw route (byte source only),
     * or LEZ transactions for `lez-chunk` CIDs. Every blob is fetched by its CID as stored, never as a
     * rewritten page, and verified before it is used.
     */
    interface ByteSource {
        val label: String

        /** True only for a LEZ source that fetches and self-verifies `lez-chunk` CIDs. */
        val isLezSource: Boolean get() = false

        /** The stored bytes of [cid], a blob of [name]'s site (root, folder list or file). Null on 404. */
        @Throws(IOException::class)
        fun fetch(name: String, cid: String, maxBytes: Int): ByteArray?

        /** Same as [fetch], optionally carrying a source-declared MIME type (e.g. from a `lez-chunk` manifest). */
        @Throws(IOException::class)
        fun fetchBlob(name: String, cid: String, maxBytes: Int): FetchedBlob? =
            fetch(name, cid, maxBytes)?.let { FetchedBlob(it) }

        /**
         * The stored bytes of [cid] as a stream, for files too big to hold in memory (video, audio). Null on 404. The
         * caller counts and hashes every byte; [BlobStream.length] is only what the source says.
         */
        @Throws(IOException::class)
        fun openStream(name: String, cid: String): BlobStream? =
            fetch(name, cid, LnsLinks.MAX_FILE_BYTES)?.let { BlobStream(ByteArrayInputStream(it), it.size.toLong()) }

        /** The stored size of [cid] without downloading it, or null when this source can't say. A hint, never checked. */
        @Throws(IOException::class)
        fun probeSize(name: String, cid: String): Long? = null

        /** A verified `lez-chunk` manifest for [cid] (no pieces fetched), or null when this source has none. */
        @Throws(IOException::class)
        fun probeManifest(name: String, cid: String): LezChunk.Manifest? = null
    }

    /** An open download: [length] is the size the source declared, if any. Closing it closes the connection. */
    class BlobStream(val input: InputStream, val length: Long?, private val onClose: () -> Unit = {}) : Closeable {
        override fun close() {
            try { input.close() } catch (_: IOException) {}
            onClose()
        }
    }

    /** The source refuses the file as too big (the public gateway's 413). */
    class SourceTooLargeException(message: String) : IOException(message)

    /** The source fetched bytes that failed cryptographic or cap verification (e.g. a tampered `lez-chunk` blob). */
    class BlobUnverifiedException(message: String) : IOException(message)

    /**
     * LEZ ChunkTech (`lez-chunk` format versions 1 and 2) byte source: fetches and self-verifies `lez-chunk` CIDs
     * directly from LEZ transactions (`getTransaction`), never touching Logos Storage or the public gateway.
     * [allowedProgramIds]: the lez-chunk programs a manifest may be sent to (empty: not pinned).
     */
    class LezChunkByteSource(
        private val fetcher: LezChunk.TransactionFetcher,
        private val allowedProgramIds: List<String> = emptyList(),
        private val cache: VerifiedCache? = null,
        private val maxFileBytes: Long = LezChunk.BROWSER_MAX_FILE_BYTES.toLong(),
        private val maxPieces: Int = LezChunk.BROWSER_MAX_PIECES,
    ) : ByteSource {
        override val label: String = "LEZ"
        override val isLezSource: Boolean = true

        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? =
            fetchBlob(name, cid, maxBytes)?.bytes

        override fun fetchBlob(name: String, cid: String, maxBytes: Int): FetchedBlob? {
            val manifestHashHex = LezChunk.hashFromCid(cid)
                ?: throw BlobUnverifiedException("Not a lez-chunk CID.")
            val effectiveMax = minOf(maxFileBytes, maxBytes.toLong().coerceAtLeast(0L))
            return when (
                val res = LezChunk.fetchAndVerify(
                    manifestHashHex = manifestHashHex,
                    fetcher = fetcher,
                    allowedProgramIds = allowedProgramIds,
                    cache = cache,
                    maxFileBytes = effectiveMax,
                    maxPieces = maxPieces,
                )
            ) {
                is LezChunk.FetchResult.Ok -> FetchedBlob(
                    bytes = res.file.bytes,
                    declaredMime = res.file.manifest.mime.takeIf { it.isNotBlank() },
                )
                is LezChunk.FetchResult.NotFound -> null
                is LezChunk.FetchResult.Unverified -> throw BlobUnverifiedException(res.message)
                is LezChunk.FetchResult.Error -> throw IOException(res.message)
            }
        }

        override fun openStream(name: String, cid: String): BlobStream? =
            fetch(name, cid, maxFileBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                ?.let { BlobStream(ByteArrayInputStream(it), it.size.toLong()) }

        override fun probeSize(name: String, cid: String): Long? {
            val manifestHashHex = LezChunk.hashFromCid(cid) ?: return null
            return LezChunk.probeManifestSize(manifestHashHex, fetcher, allowedProgramIds)
        }

        override fun probeManifest(name: String, cid: String): LezChunk.Manifest? {
            val manifestHashHex = LezChunk.hashFromCid(cid) ?: return null
            return (LezChunk.fetchManifest(manifestHashHex, fetcher, allowedProgramIds) as? LezChunk.ManifestResult.Ok)
                ?.info?.manifest
        }
    }

    /** Logos Storage REST client (tries `/data/<cid>/network/stream`, then `/data/<cid>`). */
    class LogosStorageByteSource(
        apiUrl: String,
        private val connectTimeoutMs: Int = 5_000,
        private val readTimeoutMs: Int = 15_000,
    ) : ByteSource {
        private val baseUrl: String = LnsUrl.normalizeStorageUrl(apiUrl)
            ?: throw IllegalArgumentException("Invalid or disallowed Logos Storage URL (port 8080 is forbidden).")

        override val label: String = "Logos Storage"

        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? {
            if (!LnsUrl.isValidCid(cid)) throw IOException("Invalid CID.")
            val encodedCid = URLEncoder.encode(cid, "UTF-8")
            // Logos Storage REST API v0.5.x: <base>/data/<cid>/network/stream (and /data/<cid> for local blocks),
            // where <base> is the API root, e.g. http://127.0.0.1:<port>/api/storage/v1 (as the desktop browser
            // and lns publish take it). A bare http://127.0.0.1:<port> gets the /api/storage/v1 root added.
            val api = if (baseUrl.endsWith("/api/storage/v1")) baseUrl else "$baseUrl/api/storage/v1"
            val urls = listOf(
                "$api/data/$encodedCid/network/stream",
                "$api/data/$encodedCid",
            )
            var lastError: IOException? = null
            for (u in urls) {
                try {
                    val res = httpGet(u, maxBytes, connectTimeoutMs, readTimeoutMs)
                    if (res != null) return res
                } catch (e: IOException) {
                    lastError = e
                }
            }
            if (lastError != null) throw lastError
            return null
        }

        private fun api(): String = if (baseUrl.endsWith("/api/storage/v1")) baseUrl else "$baseUrl/api/storage/v1"

        override fun openStream(name: String, cid: String): BlobStream? {
            if (!LnsUrl.isValidCid(cid)) throw IOException("Invalid CID.")
            val encodedCid = URLEncoder.encode(cid, "UTF-8")
            var lastError: IOException? = null
            for (u in listOf("${api()}/data/$encodedCid/network/stream", "${api()}/data/$encodedCid")) {
                try {
                    val res = httpOpen(u, "GET", connectTimeoutMs, readTimeoutMs)
                    if (res != null) return res
                } catch (e: IOException) {
                    lastError = e
                }
            }
            if (lastError != null) throw lastError
            return null
        }

        /** `<api>/data/<cid>/network/manifest`: the dataset's `datasetSize`. */
        override fun probeSize(name: String, cid: String): Long? {
            if (!LnsUrl.isValidCid(cid)) return null
            val u = "${api()}/data/${URLEncoder.encode(cid, "UTF-8")}/network/manifest"
            val body = httpGet(u, 64 * 1024, minOf(connectTimeoutMs, 3_000), 3_000) ?: return null
            return try {
                val size = JSONObject(String(body, StandardCharsets.UTF_8)).optJSONObject("manifest")?.optLong("datasetSize", -1L) ?: -1L
                if (size >= 0) size else null
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * The public HTTPS gateway's raw route, `https://<name>.lnsweb.online/.lns/raw/<cid>`: the unmodified stored bytes
     * of one blob of that name's current tree (the gateway's pages are sanitized, so their bytes never match the
     * pinned hash and are never asked for). Used strictly as an untrusted byte source: every returned byte array is
     * SHA-256 verified before use. [rawUrlTemplate] has `{name}` and `{cid}` in it; the tests point it at a stand-in.
     */
    class GatewayByteSource(
        private val rawUrlTemplate: String = DEFAULT_RAW_URL_TEMPLATE,
        private val connectTimeoutMs: Int = 6_000,
        private val readTimeoutMs: Int = 15_000,
    ) : ByteSource {
        init {
            require(isAllowedRawUrlTemplate(rawUrlTemplate)) { "Invalid gateway raw URL template." }
        }

        override val label: String = "Public gateway (byte source)"

        fun rawUrl(name: String, cid: String): String {
            if (!LnsUrl.isValidName(name)) throw IOException("Invalid LNS name.")
            if (!LnsUrl.isValidCid(cid)) throw IOException("Invalid CID.")
            return rawUrlTemplate.replace("{name}", name).replace("{cid}", cid)
        }

        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? =
            httpGet(rawUrl(name, cid), maxBytes, connectTimeoutMs, readTimeoutMs)

        override fun openStream(name: String, cid: String): BlobStream? =
            httpOpen(rawUrl(name, cid), "GET", connectTimeoutMs, readTimeoutMs)

        /** A HEAD of the raw route: its Content-Length. */
        override fun probeSize(name: String, cid: String): Long? {
            val s = httpOpen(rawUrl(name, cid), "HEAD", minOf(connectTimeoutMs, 3_000), 3_000) ?: return null
            s.close()
            return s.length
        }

        companion object {
            const val DEFAULT_RAW_URL_TEMPLATE = "https://{name}.lnsweb.online/.lns/raw/{cid}"

            /** `https://...` anywhere, or plain `http://` only to this device (127.0.0.1), with both placeholders. */
            fun isAllowedRawUrlTemplate(t: String): Boolean {
                if (!t.contains("{name}") || !t.contains("{cid}")) return false
                if (t.any { it.isWhitespace() || it.code < 0x20 }) return false
                return t.startsWith("https://") || t.startsWith("http://127.0.0.1:")
            }
        }
    }

    /**
     * Verified content-addressed cache keyed strictly by lowercase 64-hex SHA-256 (never by CID).
     * Re-hashes bytes on every disk read and immediately deletes any corrupted cache entry.
     */
    class VerifiedCache(
        private val cacheDir: File? = null,
        private val maxMemBytes: Int = 8 * 1024 * 1024,
        private val maxDiskBytes: Long = 64L * 1024L * 1024L,
    ) {
        private val memLock = Any()
        private var memBytes = 0
        private val mem = LinkedHashMap<String, ByteArray>(32, 0.75f, true)

        fun getVerified(expectedSha256: String): ByteArray? {
            if (!LnsUrl.isValidSha256(expectedSha256)) return null
            val key = expectedSha256.lowercase()

            synchronized(memLock) {
                mem[key]?.let { return it }
            }

            val dir = cacheDir ?: return null
            val file = safeCacheFile(dir, key) ?: return null
            if (!file.isFile) return null
            return try {
                val bytes = file.readBytes()
                if (verifyBytes(bytes, key) is HashCheck.Ok) {
                    putMem(key, bytes)
                    bytes
                } else {
                    file.delete()
                    null
                }
            } catch (_: Exception) {
                file.delete()
                null
            }
        }

        fun putVerified(expectedSha256: String, bytes: ByteArray) {
            if (verifyBytes(bytes, expectedSha256) !is HashCheck.Ok) {
                throw IllegalArgumentException("Refusing to cache unverified bytes.")
            }
            val key = expectedSha256.lowercase()
            putMem(key, bytes)

            val dir = cacheDir ?: return
            if (bytes.size > LnsLinks.MAX_FILE_BYTES) return
            try {
                dir.mkdirs()
                val target = safeCacheFile(dir, key) ?: return
                val tmp = File(dir, "$key.part")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    target.writeBytes(bytes)
                    tmp.delete()
                }
                evictDiskIfNeeded(dir)
            } catch (_: Exception) {
            }
        }

        private fun putMem(key: String, bytes: ByteArray) {
            if (bytes.size > maxMemBytes / 2) return
            synchronized(memLock) {
                mem.remove(key)?.let { memBytes -= it.size }
                mem[key] = bytes
                memBytes += bytes.size
                val iter = mem.entries.iterator()
                while (memBytes > maxMemBytes && iter.hasNext()) {
                    val eldest = iter.next()
                    memBytes -= eldest.value.size
                    iter.remove()
                }
            }
        }

        private fun safeCacheFile(dir: File, sha256: String): File? {
            if (!LnsUrl.isValidSha256(sha256)) return null
            val f = File(dir, "$sha256.bin")
            val dirCanon = try { dir.canonicalPath } catch (_: Exception) { return null }
            val fileCanon = try { f.canonicalPath } catch (_: Exception) { return null }
            if (!fileCanon.startsWith(dirCanon + File.separator)) return null
            return f
        }

        private fun evictDiskIfNeeded(dir: File) {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".bin") } ?: return
            var total = files.sumOf { it.length() }
            if (total <= maxDiskBytes) return
            files.sortBy { it.lastModified() }
            for (f in files) {
                if (total <= maxDiskBytes) break
                val len = f.length()
                if (f.delete()) total -= len
            }
        }
    }

    data class VerifiedFile(
        val canonicalPath: String,
        val bytes: ByteArray,
        val mime: String,
        val cid: String?,
        val sha256: String?,
        val status: VerificationStatus,
        val sourceLabel: String,
        val titleHint: String? = null,
    )

    sealed class FileOutcome {
        data class Ready(val file: VerifiedFile) : FileOutcome()
        data class NotFound(val path: String) : FileOutcome()
        data class Unverified(val message: String) : FileOutcome()
        data class FetchError(val message: String) : FileOutcome()
    }

    internal sealed class VerifiedFetch {
        data class Ok(
            val bytes: ByteArray,
            val sha256: String,
            val sourceLabel: String,
            val declaredMime: String? = null,
        ) : VerifiedFetch()
        object NotFound : VerifiedFetch()
        data class Unverified(val message: String) : VerifiedFetch()
        data class Error(val message: String) : VerifiedFetch()
    }

    /** Active verified site session for loading pages and same-site subresources. */
    class VerifiedSiteSession(
        val name: String,
        val rootKind: RootKind,
        val rootCid: String?,
        val rootSha256: String?,
        val rpcHost: String,
        val sourceLabel: String,
        private val rootLinks: LnsLinks.LinksList? = null,
        private val manifest: LnsLinks.SiteManifest? = null,
        private val singleBytes: ByteArray? = null,
        private val singleDeclaredMime: String? = null,
        private val onChainPage: LnsNameResolver.OnChainPage? = null,
        private val primarySource: ByteSource? = null,
        private val fallbackSource: ByteSource? = null,
        private val lezSource: ByteSource? = null,
        private val gatewayOff: Boolean = false,
        private val cache: VerifiedCache = VerifiedCache(),
        val allowedChunkPrograms: List<String> = emptyList(),
    ) {
        private val folderCache: MutableMap<String, LnsLinks.LinksList> =
            Collections.synchronizedMap(HashMap())

        fun loadPath(path: String, trailingSlash: Boolean): FileOutcome = when (rootKind) {
            RootKind.ON_CHAIN -> loadSingleOrOnChain(
                path = path,
                bytes = onChainPage?.body ?: ByteArray(0),
                mime = onChainPage?.contentType?.substringBefore(';')?.trim()?.lowercase() ?: "text/html",
                status = VerificationStatus.ON_CHAIN,
            )
            RootKind.SINGLE -> loadSingleOrOnChain(
                path = path,
                bytes = singleBytes ?: ByteArray(0),
                mime = resolveSingleMime(singleBytes ?: ByteArray(0), singleDeclaredMime),
                status = VerificationStatus.VERIFIED,
            )
            RootKind.MANIFEST -> loadFromManifest(path, trailingSlash)
            RootKind.LINKS -> loadFromLinks(path, trailingSlash)
        }

        /** The Storage/gateway sources a big file (video, audio) is downloaded from, in order. */
        val mediaSources: List<ByteSource>
            get() = listOfNotNull(primarySource, if (gatewayOff) null else fallbackSource)

        /** The sources for [cid]: LEZ only for a `lez-chunk` CID, otherwise Storage/gateway. */
        fun sourcesFor(cid: String): List<ByteSource> =
            if (LezChunk.hashFromCid(cid) != null) {
                listOfNotNull(lezSource)
            } else {
                mediaSources
            }

        /**
         * Where the file at [sitePath] is (its CID, pinned SHA-256 and, from a v1 manifest, its pinned size), without
         * downloading it: the folder lists on the way are fetched and verified as for any page.
         */
        fun lookupFile(sitePath: String): FileLookup {
            val norm = try {
                LnsUrl.normalizeSitePath(sitePath)
            } catch (e: IllegalArgumentException) {
                return FileLookup.Unverified(e.message ?: "Invalid path.")
            }
            if (norm.trailingSlash || norm.segments.isEmpty()) return FileLookup.NotFound
            when (rootKind) {
                RootKind.MANIFEST -> {
                    val e = manifest?.files?.get(norm.path) ?: return FileLookup.NotFound
                    return FileLookup.Found(FileRef(e.path, e.cid, e.sha256, e.size))
                }
                RootKind.LINKS -> Unit
                else -> return FileLookup.NotFound
            }
            var list = rootLinks ?: return FileLookup.NotFound
            if (norm.segments.size > LnsLinks.MAX_LINKS_DEPTH) return FileLookup.Unverified("Path exceeds maximum folder depth.")
            val walked = ArrayList<String>()
            for ((i, seg) in norm.segments.withIndex()) {
                val entry = list.byName[seg] ?: return FileLookup.NotFound
                val sha = entry.sha256
                if (!isEntryPinOk(entry.cid, sha)) {
                    return FileLookup.Unverified("'${entry.name}' has no pinned SHA-256 hash in its folder list.")
                }
                walked.add(seg)
                if (i == norm.segments.lastIndex) {
                    if (entry.isDir) return FileLookup.NotFound
                    return FileLookup.Found(FileRef("/${walked.joinToString("/")}", entry.cid, sha, null))
                }
                if (!entry.isDir) return FileLookup.NotFound
                list = when (val sub = loadVerifiedFolder(entry.cid, "/${walked.joinToString("/")}/", sha)) {
                    is FolderOutcome.Ok -> sub.list
                    is FolderOutcome.NotFound -> return FileLookup.NotFound
                    is FolderOutcome.Unverified -> return FileLookup.Unverified(sub.message)
                    is FolderOutcome.Error -> return FileLookup.Error(sub.message)
                }
            }
            return FileLookup.NotFound
        }

        /**
         * The file's size as the first source that can say tells it (a hint for the page, not checked: the download is
         * counted and capped on its own), and whether a source refused it as too big.
         */
        fun probeSize(cid: String, deadlineMs: Long): SizeProbe {
            var tooBig = false
            for (src in sourcesFor(cid)) {
                if (System.currentTimeMillis() >= deadlineMs) break
                try {
                    src.probeSize(name, cid)?.let { return SizeProbe(it, tooBig) }
                } catch (_: SourceTooLargeException) {
                    tooBig = true
                } catch (_: IOException) {
                }
            }
            return SizeProbe(null, tooBig)
        }

        /** Loads a verified same-site subresource for WebView `shouldInterceptRequest`. */
        fun loadSubresource(sitePath: String): FileOutcome {
            if (LnsLinks.isBlockedScriptPath(sitePath)) {
                return FileOutcome.Unverified("Scripts are disabled in the LNS browser.")
            }
            val norm = try {
                LnsUrl.normalizeSitePath(sitePath)
            } catch (e: IllegalArgumentException) {
                return FileOutcome.Unverified(e.message ?: "Invalid subresource path.")
            }
            val outcome = loadPath(norm.path, norm.trailingSlash)
            if (outcome is FileOutcome.Ready) {
                val imgErr = LnsLinks.validateRasterImageIfApplicable(outcome.file.mime, outcome.file.bytes)
                if (imgErr != null) {
                    return FileOutcome.Unverified("Unverified image skipped — $imgErr")
                }
            }
            return outcome
        }

        private fun loadSingleOrOnChain(
            path: String,
            bytes: ByteArray,
            mime: String,
            status: VerificationStatus,
        ): FileOutcome {
            val clean = path.trimEnd('/').ifEmpty { "/" }
            if (clean != "/" && clean != "/index.html") {
                return FileOutcome.NotFound(path)
            }
            return FileOutcome.Ready(
                VerifiedFile(
                    canonicalPath = "/",
                    bytes = bytes,
                    mime = mime,
                    cid = rootCid,
                    sha256 = rootSha256,
                    status = status,
                    sourceLabel = sourceLabel,
                )
            )
        }

        private fun loadFromManifest(path: String, trailingSlash: Boolean): FileOutcome {
            val m = manifest ?: return FileOutcome.NotFound(path)
            val entry = LnsLinks.resolveManifestPath(m, path, trailingSlash) ?: return FileOutcome.NotFound(path)
            val fetched = fetchVerified(
                cid = entry.cid,
                sitePath = entry.path,
                expectedSha256 = entry.sha256,
                expectedSize = entry.size,
                maxBytes = LnsLinks.MAX_FILE_BYTES,
            )
            return when (fetched) {
                is VerifiedFetch.Ok -> FileOutcome.Ready(
                    VerifiedFile(
                        canonicalPath = entry.path,
                        bytes = fetched.bytes,
                        mime = entry.mime ?: LnsLinks.mimeForPath(entry.path),
                        cid = entry.cid,
                        sha256 = fetched.sha256,
                        status = VerificationStatus.VERIFIED,
                        sourceLabel = fetched.sourceLabel,
                        titleHint = m.title,
                    )
                )
                is VerifiedFetch.NotFound -> FileOutcome.NotFound(entry.path)
                is VerifiedFetch.Unverified -> FileOutcome.Unverified(fetched.message)
                is VerifiedFetch.Error -> FileOutcome.FetchError(fetched.message)
            }
        }

        private fun loadFromLinks(path: String, trailingSlash: Boolean): FileOutcome {
            var currentList = rootLinks ?: return FileOutcome.NotFound(path)
            val norm = try {
                LnsUrl.normalizeSitePath(path)
            } catch (e: IllegalArgumentException) {
                return FileOutcome.Unverified(e.message ?: "Invalid path.")
            }
            val segments = norm.segments
            if (segments.size > LnsLinks.MAX_LINKS_DEPTH) {
                return FileOutcome.Unverified("Path exceeds maximum folder depth (${LnsLinks.MAX_LINKS_DEPTH}).")
            }

            val walked = ArrayList<String>()
            var lastTitle = currentList.title

            for (i in segments.indices) {
                val seg = segments[i]
                val isLast = i == segments.lastIndex
                val entry = currentList.byName[seg] ?: return FileOutcome.NotFound(norm.path)
                val entrySha = entry.sha256
                if (!isEntryPinOk(entry.cid, entrySha)) {
                    return FileOutcome.Unverified(
                        "Unverified file skipped — '${entry.name}' has no pinned SHA-256 hash in its folder list."
                    )
                }

                walked.add(seg)
                val curSitePath = "/${walked.joinToString("/")}"

                if (entry.isDir) {
                    val subList = loadVerifiedFolder(entry.cid, "$curSitePath/", entrySha)
                    when (subList) {
                        is FolderOutcome.Ok -> {
                            currentList = subList.list
                            if (subList.list.title != null) lastTitle = subList.list.title
                        }
                        is FolderOutcome.NotFound -> return FileOutcome.NotFound(norm.path)
                        is FolderOutcome.Unverified -> return FileOutcome.Unverified(subList.message)
                        is FolderOutcome.Error -> return FileOutcome.FetchError(subList.message)
                    }
                } else {
                    if (!isLast || trailingSlash) {
                        return FileOutcome.NotFound(norm.path)
                    }
                    return fetchTargetFile(entry, curSitePath, entrySha, lastTitle)
                }
            }

            // Directory target: serve `# index` (default `index.html`)
            val idxEntry = currentList.byName[currentList.index] ?: return FileOutcome.NotFound(norm.path)
            if (idxEntry.isDir) return FileOutcome.NotFound(norm.path)
            val idxSha = idxEntry.sha256
            if (!isEntryPinOk(idxEntry.cid, idxSha)) {
                return FileOutcome.Unverified(
                    "Unverified file skipped — '${idxEntry.name}' has no pinned SHA-256 hash in its folder list."
                )
            }
            val filePath = if (walked.isEmpty()) {
                "/${idxEntry.name}"
            } else {
                "/${walked.joinToString("/")}/${idxEntry.name}"
            }
            return fetchTargetFile(idxEntry, filePath, idxSha, lastTitle)
        }

        private fun fetchTargetFile(
            entry: LnsLinks.LinksEntry,
            filePath: String,
            expectedSha: String?,
            titleHint: String?,
        ): FileOutcome {
            val fetched = fetchVerified(
                cid = entry.cid,
                sitePath = filePath,
                expectedSha256 = expectedSha,
                expectedSize = null,
                maxBytes = LnsLinks.MAX_FILE_BYTES,
            )
            return when (fetched) {
                is VerifiedFetch.Ok -> FileOutcome.Ready(
                    VerifiedFile(
                        canonicalPath = filePath,
                        bytes = fetched.bytes,
                        mime = LnsLinks.mimeForPath(filePath),
                        cid = entry.cid,
                        sha256 = fetched.sha256,
                        status = VerificationStatus.VERIFIED,
                        sourceLabel = fetched.sourceLabel,
                        titleHint = titleHint,
                    )
                )
                is VerifiedFetch.NotFound -> FileOutcome.NotFound(filePath)
                is VerifiedFetch.Unverified -> FileOutcome.Unverified(fetched.message)
                is VerifiedFetch.Error -> FileOutcome.FetchError(fetched.message)
            }
        }

        private sealed class FolderOutcome {
            data class Ok(val list: LnsLinks.LinksList) : FolderOutcome()
            object NotFound : FolderOutcome()
            data class Unverified(val message: String) : FolderOutcome()
            data class Error(val message: String) : FolderOutcome()
        }

        private fun loadVerifiedFolder(cid: String, folderPath: String, expectedSha: String?): FolderOutcome {
            expectedSha?.let { folderCache[it] }?.let { return FolderOutcome.Ok(it) }
            val fetched = fetchVerified(
                cid = cid,
                sitePath = folderPath,
                expectedSha256 = expectedSha,
                expectedSize = null,
                maxBytes = LnsLinks.MAX_LINKS_BYTES,
            )
            return when (fetched) {
                is VerifiedFetch.Ok -> {
                    val parsed = try {
                        LnsLinks.parseLinksList(fetched.bytes)
                    } catch (e: IllegalArgumentException) {
                        return FolderOutcome.Unverified("Invalid folder list: ${e.message}")
                    }
                    folderCache[fetched.sha256] = parsed
                    FolderOutcome.Ok(parsed)
                }
                is VerifiedFetch.NotFound -> FolderOutcome.NotFound
                is VerifiedFetch.Unverified -> FolderOutcome.Unverified(fetched.message)
                is VerifiedFetch.Error -> FolderOutcome.Error(fetched.message)
            }
        }

        private fun fetchVerified(
            cid: String,
            sitePath: String,
            expectedSha256: String?,
            expectedSize: Long?,
            maxBytes: Int,
        ): VerifiedFetch {
            if (expectedSha256 != null) {
                cache.getVerified(expectedSha256)?.let { cached ->
                    val check = verifyBytes(cached, expectedSha256, expectedSize)
                    if (check is HashCheck.Ok) {
                        val cacheLabel = if (LezChunk.hashFromCid(cid) != null) "LEZ (cached)" else "$sourceLabel (cached)"
                        return VerifiedFetch.Ok(cached, check.sha256, cacheLabel)
                    }
                }
            }
            return fetchAndVerifyFromSources(
                name = name,
                cid = cid,
                sitePath = sitePath,
                expectedSha256 = expectedSha256,
                expectedSize = expectedSize,
                maxBytes = maxBytes,
                primary = primarySource,
                fallback = if (gatewayOff) null else fallbackSource,
                lezSource = lezSource,
                cache = cache,
            )
        }
    }

    /** A file of a site's tree: where it is and what it must hash to. [sha256] is optional only for self-verifying `lez-chunk` CIDs. */
    data class FileRef(val sitePath: String, val cid: String, val sha256: String?, val size: Long?)

    sealed class FileLookup {
        data class Found(val ref: FileRef) : FileLookup()
        object NotFound : FileLookup()
        data class Unverified(val message: String) : FileLookup()
        data class Error(val message: String) : FileLookup()
    }

    data class SizeProbe(val size: Long?, val sourceTooBig: Boolean)

    sealed class SiteLoadOutcome {
        data class Loaded(
            val url: LnsUrl.ParsedUrl.Address,
            val session: VerifiedSiteSession,
            val file: VerifiedFile,
        ) : SiteLoadOutcome()

        /** Single identical no-site outcome for unregistered, no-site, expired, and gateway=off. */
        data class NoSite(val name: String, val message: String) : SiteLoadOutcome()

        data class NotFound(
            val url: LnsUrl.ParsedUrl.Address,
            val session: VerifiedSiteSession,
            val message: String,
        ) : SiteLoadOutcome()

        data class Unverified(val message: String, val rpcHost: String? = null) : SiteLoadOutcome()

        /**
         * The address is one `lez-chunk` PDF too big for the in-page cap: open it in the PDF viewer (streamed to disk
         * and verified there, up to [LezChunk.PDF_MAX_FILE_BYTES]).
         */
        data class LargePdf(
            val url: LnsUrl.ParsedUrl.Address,
            val cid: String,
            val title: String?,
            val sizeBytes: Long,
            val allowedChunkPrograms: List<String>,
            val rpcHost: String? = null,
        ) : SiteLoadOutcome()

        data class LoadError(val message: String, val rpcHost: String? = null) : SiteLoadOutcome()
    }

    /** End-to-end site loader orchestrating URL parsing, LEZ 0.4 resolution, fetching, and verification. */
    class SiteLoader(
        private val resolver: LnsNameResolver,
        private val storageSourceProvider: () -> ByteSource? = { null },
        private val gatewaySourceProvider: () -> ByteSource? = { GatewayByteSource() },
        private val cache: VerifiedCache = VerifiedCache(),
        private val lezChunkFetcherProvider: () -> LezChunk.TransactionFetcher? = { null },
        /** The network profile's accepted lez-chunk program ids (`lez_chunk` in lez04.json); empty: not pinned. */
        private val defaultChunkPrograms: List<String> = emptyList(),
        private val lezSourceProvider: ((allowedProgramIds: List<String>) -> ByteSource?)? = null,
    ) {
        /** A name's own `chunk.program` record narrows to that one program; otherwise the profile's list. */
        private fun lezSourceFor(namePinnedProgram: String?): ByteSource? {
            val progs = namePinnedProgram?.let { listOf(it) } ?: defaultChunkPrograms
            lezSourceProvider?.let { return it(progs) }
            val fetcher = lezChunkFetcherProvider() ?: return null
            return LezChunkByteSource(fetcher = fetcher, allowedProgramIds = progs, cache = cache)
        }

        fun open(rawInput: String): SiteLoadOutcome {
            val parsed = LnsUrl.parseUrl(rawInput)
            when (parsed) {
                is LnsUrl.ParsedUrl.Invalid -> return SiteLoadOutcome.LoadError(parsed.reason)
                is LnsUrl.ParsedUrl.Cid -> {
                    if (LezChunk.hashFromCid(parsed.cid) != null) {
                        val syntheticSite = LnsLinks.SiteInfo(
                            name = "",
                            cid = parsed.cid,
                            cidSha256 = null,
                            cidType = null,
                            gatewayOff = false,
                            display = null,
                            bio = null,
                        )
                        return openCidSite(
                            parsed = parsed,
                            site = syntheticSite,
                            rpcHost = resolver.rpcHost,
                            trailingSlash = parsed.trailingSlash,
                        )
                    }
                    // MUST refuse bare non-lez-chunk cid:// without fetching anything
                    return SiteLoadOutcome.Unverified(
                        "Unverified file skipped — direct cid:// addresses have no pinned SHA-256 hash."
                    )
                }
                is LnsUrl.ParsedUrl.Lns -> return openParsed(parsed)
            }
        }

        fun openParsed(parsed: LnsUrl.ParsedUrl.Lns): SiteLoadOutcome {
            val resolution = resolver.resolve(parsed.name)
            val found = when (resolution) {
                is LnsNameResolver.Resolution.NotFound -> {
                    return SiteLoadOutcome.NoSite(parsed.name, LnsUrl.formatNoSiteMessage(parsed.name))
                }
                is LnsNameResolver.Resolution.RpcError -> {
                    return SiteLoadOutcome.LoadError(resolution.message, resolver.rpcHost)
                }
                is LnsNameResolver.Resolution.Found -> resolution
            }

            val site = LnsLinks.extractSiteInfo(parsed.name, found.texts)
            if (site.chunkError != null) {
                return SiteLoadOutcome.Unverified(site.chunkError, found.rpcHost)
            }

            // CID-backed site (Storage CID or ChunkTech lez-chunk CID — one unified path)
            if (site.cid != null) {
                return openCidSite(
                    parsed = parsed,
                    site = site,
                    rpcHost = found.rpcHost,
                    trailingSlash = parsed.trailingSlash,
                )
            }

            val storage = storageSourceProvider()
            val gateway = if (site.gatewayOff) null else gatewaySourceProvider()
            val lezSource = lezSourceFor(site.chunkProgram)

            // No `cid` in record -> check on-chain page
            val page = try {
                found.fetchOnChainPage()
            } catch (e: IOException) {
                return SiteLoadOutcome.LoadError(
                    e.message ?: "Can't read the on-chain page from ${found.rpcHost}.",
                    found.rpcHost,
                )
            }
            if (page == null) {
                return SiteLoadOutcome.NoSite(parsed.name, LnsUrl.formatNoSiteMessage(parsed.name))
            }

            if (LnsLinks.isLinksContentType(page.contentType)) {
                if (page.body.size >= LnsLinks.MAX_ONCHAIN_LINKS_BYTES) {
                    return SiteLoadOutcome.Unverified(
                        "Unverified site skipped — on-chain folder list exceeds the 10 KiB limit.",
                        found.rpcHost,
                    )
                }
                val parsedLinks = try {
                    LnsLinks.parseLinksList(page.body)
                } catch (e: IllegalArgumentException) {
                    return SiteLoadOutcome.Unverified(
                        "Unverified site skipped — ${e.message ?: "invalid on-chain folder list."}",
                        found.rpcHost,
                    )
                }
                val hasLezEntry = parsedLinks.entries.any { LezChunk.hashFromCid(it.cid) != null }
                if (storage == null && site.gatewayOff && !hasLezEntry) {
                    return SiteLoadOutcome.NoSite(parsed.name, LnsUrl.formatNoSiteMessage(parsed.name))
                }
                val session = VerifiedSiteSession(
                    name = parsed.name,
                    rootKind = RootKind.LINKS,
                    rootCid = null,
                    rootSha256 = LnsCrypto.sha256Hex(page.body),
                    rpcHost = found.rpcHost,
                    sourceLabel = storage?.label ?: (gateway?.label ?: "On chain"),
                    rootLinks = parsedLinks,
                    primarySource = storage,
                    fallbackSource = gateway,
                    lezSource = lezSource,
                    gatewayOff = site.gatewayOff,
                    cache = cache,
                    allowedChunkPrograms = site.chunkProgram?.let { listOf(it) } ?: defaultChunkPrograms,
                )
                return loadFromSession(parsed, session)
            }

            // Regular on-chain page (HTML / text)
            if (page.body.size > LnsLinks.MAX_ONCHAIN_PAGE_BYTES) {
                return SiteLoadOutcome.Unverified(
                    "Unverified page skipped — on-chain page exceeds the 80 KiB limit.",
                    found.rpcHost,
                )
            }
            val session = VerifiedSiteSession(
                name = parsed.name,
                rootKind = RootKind.ON_CHAIN,
                rootCid = null,
                rootSha256 = LnsCrypto.sha256Hex(page.body),
                rpcHost = found.rpcHost,
                sourceLabel = "On chain (${found.rpcHost})",
                onChainPage = page,
                lezSource = lezSource,
                cache = cache,
                allowedChunkPrograms = site.chunkProgram?.let { listOf(it) } ?: defaultChunkPrograms,
            )
            return loadFromSession(parsed, session)
        }

        private fun openCidSite(
            parsed: LnsUrl.ParsedUrl.Address,
            site: LnsLinks.SiteInfo,
            rpcHost: String,
            trailingSlash: Boolean,
        ): SiteLoadOutcome {
            val cid = site.cid ?: return SiteLoadOutcome.NoSite(site.name, LnsUrl.formatNoSiteMessage(site.name))
            val isLezChunk = LezChunk.hashFromCid(cid) != null
            val expectedSha = site.cidSha256
            if (!isLezChunk && expectedSha == null) {
                // MUST refuse Storage CID without cid.sha256 without fetching anything
                return SiteLoadOutcome.Unverified(
                    "Unverified file skipped — the LNS record for ${site.name} has no pinned cid.sha256 hash.",
                    rpcHost,
                )
            }

            val storage = storageSourceProvider()
            val gateway = if (site.gatewayOff || site.name.isEmpty()) null else gatewaySourceProvider()
            val lezSource = lezSourceFor(site.chunkProgram)

            if (!isLezChunk && storage == null && site.gatewayOff) {
                return SiteLoadOutcome.NoSite(site.name, LnsUrl.formatNoSiteMessage(site.name))
            }

            if (isLezChunk && lezSource != null) {
                val manifest = try {
                    lezSource.probeManifest(site.name, cid)
                } catch (_: IOException) {
                    null
                }
                if (manifest != null) {
                    val size = maxOf(manifest.totalSize, manifest.originalSize)
                    val isPdf = manifest.mime.equals("application/pdf", ignoreCase = true) ||
                        manifest.filename.endsWith(".pdf", ignoreCase = true)
                    if (isPdf && size > LezChunk.BROWSER_MAX_FILE_BYTES && size <= LezChunk.PDF_MAX_FILE_BYTES &&
                        manifest.total <= LezChunk.PDF_MAX_PIECES
                    ) {
                        return SiteLoadOutcome.LargePdf(
                            url = parsed,
                            cid = cid,
                            title = manifest.filename.takeIf { it.isNotBlank() },
                            sizeBytes = size,
                            allowedChunkPrograms = site.chunkProgram?.let { listOf(it) } ?: defaultChunkPrograms,
                            rpcHost = rpcHost,
                        )
                    }
                }
            }

            val rootFetch = fetchRootBytes(
                name = site.name,
                cid = cid,
                expectedSha256 = expectedSha,
                storage = storage,
                gateway = gateway,
                lezSource = lezSource,
            )
            val rootOk = when (rootFetch) {
                is RootFetch.Ok -> rootFetch
                is RootFetch.NotFound -> {
                    val msg = if (isLezChunk) {
                        "This file isn't on LEZ."
                    } else {
                        "The site's root file could not be found on ${storage?.label ?: "the gateway"}."
                    }
                    return SiteLoadOutcome.LoadError(msg, rpcHost)
                }
                is RootFetch.Unverified -> {
                    return SiteLoadOutcome.Unverified(rootFetch.message, rpcHost)
                }
                is RootFetch.Error -> {
                    return SiteLoadOutcome.LoadError(rootFetch.message, rpcHost)
                }
            }

            val session = try {
                buildSessionFromVerifiedRoot(
                    name = site.name,
                    site = site,
                    rootBytes = rootOk.bytes,
                    rootSha256 = rootOk.sha256,
                    rootDeclaredMime = rootOk.declaredMime,
                    rpcHost = rpcHost,
                    sourceLabel = rootOk.sourceLabel,
                    storage = storage,
                    gateway = gateway,
                    lezSource = lezSource,
                )
            } catch (e: IllegalArgumentException) {
                return SiteLoadOutcome.Unverified(
                    "Unverified site skipped — ${e.message ?: "invalid site index."}",
                    rpcHost,
                )
            }
            return loadFromSession(parsed, session, trailingSlash)
        }

        private fun loadFromSession(
            parsed: LnsUrl.ParsedUrl.Lns,
            session: VerifiedSiteSession,
        ): SiteLoadOutcome = loadFromSession(parsed, session, parsed.trailingSlash)

        private fun loadFromSession(
            parsed: LnsUrl.ParsedUrl.Address,
            session: VerifiedSiteSession,
            trailingSlash: Boolean,
        ): SiteLoadOutcome = when (val res = session.loadPath(parsed.path, trailingSlash)) {
            is FileOutcome.Ready -> SiteLoadOutcome.Loaded(parsed, session, res.file)
            is FileOutcome.NotFound -> SiteLoadOutcome.NotFound(
                parsed,
                session,
                "Page not found at ${parsed.canonical}.",
            )
            is FileOutcome.Unverified -> SiteLoadOutcome.Unverified(res.message, session.rpcHost)
            is FileOutcome.FetchError -> SiteLoadOutcome.LoadError(res.message, session.rpcHost)
        }

        private sealed class RootFetch {
            data class Ok(
                val bytes: ByteArray,
                val sha256: String,
                val sourceLabel: String,
                val declaredMime: String? = null,
            ) : RootFetch()
            object NotFound : RootFetch()
            data class Unverified(val message: String) : RootFetch()
            data class Error(val message: String) : RootFetch()
        }

        private fun fetchRootBytes(
            name: String,
            cid: String,
            expectedSha256: String?,
            storage: ByteSource?,
            gateway: ByteSource?,
            lezSource: ByteSource?,
        ): RootFetch {
            if (expectedSha256 != null) {
                cache.getVerified(expectedSha256)?.let { cached ->
                    val label = if (LezChunk.hashFromCid(cid) != null) {
                        "LEZ (cached)"
                    } else {
                        (storage?.label ?: gateway?.label ?: "Cache") + " (cached)"
                    }
                    return RootFetch.Ok(cached, expectedSha256.lowercase(), label)
                }
            }
            return when (
                val res = fetchAndVerifyFromSources(
                    name = name,
                    cid = cid,
                    sitePath = "/",
                    expectedSha256 = expectedSha256,
                    expectedSize = null,
                    maxBytes = LnsLinks.MAX_FILE_BYTES,
                    primary = storage,
                    fallback = gateway,
                    lezSource = lezSource,
                    cache = cache,
                )
            ) {
                is VerifiedFetch.Ok -> RootFetch.Ok(res.bytes, res.sha256, res.sourceLabel, res.declaredMime)
                is VerifiedFetch.NotFound -> RootFetch.NotFound
                is VerifiedFetch.Unverified -> RootFetch.Unverified(res.message)
                is VerifiedFetch.Error -> RootFetch.Error(res.message)
            }
        }

        private fun buildSessionFromVerifiedRoot(
            name: String,
            site: LnsLinks.SiteInfo,
            rootBytes: ByteArray,
            rootSha256: String,
            rootDeclaredMime: String?,
            rpcHost: String,
            sourceLabel: String,
            storage: ByteSource?,
            gateway: ByteSource?,
            lezSource: ByteSource?,
        ): VerifiedSiteSession {
            val headText = try {
                LnsLinks.decodeStrictUtf8(rootBytes.copyOfRange(0, minOf(rootBytes.size, 256)))
            } catch (_: IllegalArgumentException) {
                null
            }
            val allowedChunkProgs = site.chunkProgram?.let { listOf(it) } ?: defaultChunkPrograms
            val isLinks = site.cidType == "links" || (site.cidType == null && headText != null && LnsLinks.isLinksListText(headText))
            if (isLinks) {
                val links = LnsLinks.parseLinksList(rootBytes)
                return VerifiedSiteSession(
                    name = name,
                    rootKind = RootKind.LINKS,
                    rootCid = site.cid,
                    rootSha256 = rootSha256,
                    rpcHost = rpcHost,
                    sourceLabel = sourceLabel,
                    rootLinks = links,
                    primarySource = storage,
                    fallbackSource = gateway,
                    lezSource = lezSource,
                    gatewayOff = site.gatewayOff,
                    cache = cache,
                    allowedChunkPrograms = allowedChunkProgs,
                )
            }

            if (site.cidType == "manifest" || site.cidType == null) {
                val manifest = LnsLinks.tryParseManifest(rootBytes)
                if (manifest != null) {
                    return VerifiedSiteSession(
                        name = name,
                        rootKind = RootKind.MANIFEST,
                        rootCid = site.cid,
                        rootSha256 = rootSha256,
                        rpcHost = rpcHost,
                        sourceLabel = sourceLabel,
                        manifest = manifest,
                        primarySource = storage,
                        fallbackSource = gateway,
                        lezSource = lezSource,
                        gatewayOff = site.gatewayOff,
                        cache = cache,
                        allowedChunkPrograms = allowedChunkProgs,
                    )
                }
                if (site.cidType == "manifest") {
                    throw IllegalArgumentException("Record declares cid.type=manifest, but root file is not a valid manifest.")
                }
            }

            val resolvedMime = resolveSingleMime(rootBytes, rootDeclaredMime)
            val imgErr = LnsLinks.validateRasterImageIfApplicable(resolvedMime, rootBytes)
            if (imgErr != null) {
                throw IllegalArgumentException(imgErr)
            }
            return VerifiedSiteSession(
                name = name,
                rootKind = RootKind.SINGLE,
                rootCid = site.cid,
                rootSha256 = rootSha256,
                rpcHost = rpcHost,
                sourceLabel = sourceLabel,
                singleBytes = rootBytes,
                singleDeclaredMime = rootDeclaredMime,
                primarySource = storage,
                fallbackSource = gateway,
                lezSource = lezSource,
                gatewayOff = site.gatewayOff,
                cache = cache,
                allowedChunkPrograms = allowedChunkProgs,
            )
        }
    }

    private fun isEntryPinOk(cid: String, sha256: String?): Boolean =
        if (sha256 != null) LnsUrl.isValidSha256(sha256) else LezChunk.hashFromCid(cid) != null

    internal fun fetchAndVerifyFromSources(
        name: String,
        cid: String,
        sitePath: String,
        expectedSha256: String?,
        expectedSize: Long?,
        maxBytes: Int,
        primary: ByteSource?,
        fallback: ByteSource?,
        lezSource: ByteSource?,
        cache: VerifiedCache,
    ): VerifiedFetch {
        val isLezChunk = LezChunk.hashFromCid(cid) != null
        if (expectedSha256 != null && !LnsUrl.isValidSha256(expectedSha256)) {
            return VerifiedFetch.Unverified("Missing or invalid pinned SHA-256 hash.")
        }
        if (expectedSha256 == null && !isLezChunk) {
            return VerifiedFetch.Unverified("Missing or invalid pinned SHA-256 hash.")
        }

        // Route strictly by CID kind: lez-chunk CIDs go ONLY to LEZ (never Storage or gateway).
        val sources = if (isLezChunk) {
            listOfNotNull(lezSource)
        } else {
            listOfNotNull(primary, fallback)
        }
        if (sources.isEmpty()) {
            return VerifiedFetch.Error(
                if (isLezChunk) {
                    "No LEZ RPC is configured to fetch this file."
                } else {
                    "No storage node or gateway is available to fetch this file."
                }
            )
        }

        var lastError: String? = null
        var hashFailure: String? = null
        var sawNotFound = false

        for (src in sources) {
            val blob = try {
                src.fetchBlob(name, cid, maxBytes)
            } catch (e: BlobUnverifiedException) {
                hashFailure = e.message ?: "Unverified file refused from ${src.label}."
                continue
            } catch (e: IOException) {
                lastError = "${src.label}: ${e.message ?: "could not connect"}"
                continue
            }
            if (blob == null) {
                sawNotFound = true
                continue
            }
            val bytes = blob.bytes
            if (expectedSha256 != null) {
                when (val check = verifyBytes(bytes, expectedSha256, expectedSize)) {
                    is HashCheck.Ok -> {
                        cache.putVerified(check.sha256, bytes)
                        return VerifiedFetch.Ok(bytes, check.sha256, src.label, blob.declaredMime)
                    }
                    is HashCheck.Mismatch -> {
                        hashFailure = "Unverified file refused from ${src.label} — ${check.reason}"
                    }
                }
            } else {
                // Self-verifying lez-chunk CID with no parent SHA-256 pin
                if (!src.isLezSource) {
                    hashFailure = "Unverified file refused from ${src.label} — missing pinned SHA-256 hash."
                    continue
                }
                if (expectedSize != null && bytes.size.toLong() != expectedSize) {
                    hashFailure = "Unverified file refused from ${src.label} — " +
                        "File size (${bytes.size} bytes) does not match the pinned size ($expectedSize bytes)."
                    continue
                }
                val actualSha = LnsCrypto.sha256Hex(bytes)
                cache.putVerified(actualSha, bytes)
                return VerifiedFetch.Ok(bytes, actualSha, src.label, blob.declaredMime)
            }
        }

        if (hashFailure != null) {
            return VerifiedFetch.Unverified(hashFailure)
        }
        if (lastError != null) {
            return VerifiedFetch.Error("Could not fetch file ($lastError).")
        }
        if (sawNotFound) {
            return VerifiedFetch.NotFound
        }
        return VerifiedFetch.Error("Could not fetch file.")
    }

    internal fun resolveSingleMime(bytes: ByteArray, declaredMime: String? = null): String {
        val rawDeclared = declaredMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (rawDeclared.isNotEmpty()) {
            val normalized = when (rawDeclared) {
                "image/jpg" -> "image/jpeg"
                "audio/mp3" -> "audio/mpeg"
                else -> rawDeclared
            }
            if (normalized in LezChunk.ALLOWED_MIMES) {
                if (normalized == "image/png" || normalized == "image/jpeg" ||
                    normalized == "image/gif" || normalized == "image/webp"
                ) {
                    return LezChunk.sniffRasterImageMime(bytes) ?: normalized
                }
                return normalized
            }
            if (normalized != "application/octet-stream") {
                return "application/octet-stream"
            }
            LezChunk.sniffRasterImageMime(bytes)?.let { return it }
            return sniffTextOrHtmlMime(bytes, fallback = "application/octet-stream")
        }
        LezChunk.sniffRasterImageMime(bytes)?.let { return it }
        return sniffTextOrHtmlMime(bytes, fallback = "text/plain")
    }

    private fun sniffTextOrHtmlMime(bytes: ByteArray, fallback: String): String {
        val head = String(bytes, 0, minOf(bytes.size, 256), StandardCharsets.UTF_8)
            .removePrefix("\uFEFF")
            .trimStart()
            .lowercase(Locale.ROOT)
        return when {
            head.startsWith("<!doctype html") || head.startsWith("<html") || head.startsWith("<head") ||
                head.startsWith("<body") || head.startsWith("<h1") || head.startsWith("<p") || head.startsWith("<div") -> "text/html"
            head.startsWith("<svg") || (head.startsWith("<?xml") && head.contains("<svg")) -> "image/svg+xml"
            else -> fallback
        }
    }

    /** An open GET (or HEAD) of [url]: null on 404/410; a 413 is [SourceTooLargeException]; redirects are refused. */
    private fun httpOpen(url: String, method: String, connectTimeoutMs: Int, readTimeoutMs: Int): BlobStream? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", "logos-node-app")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code == 404 || code == 410) {
                conn.disconnect()
                return null
            }
            if (code == 413) throw SourceTooLargeException("The source doesn't serve files this big.")
            if (code in 300..399) throw IOException("Refused redirect (HTTP $code).")
            if (code != 200) throw IOException("HTTP $code")
            val len = conn.contentLengthLong.takeIf { it >= 0 }
            val input = if (method == "HEAD") ByteArrayInputStream(ByteArray(0)) else conn.inputStream
            return BlobStream(input, len) { conn.disconnect() }
        } catch (e: IOException) {
            conn.disconnect()
            throw e
        }
    }

    private fun httpGet(url: String, maxBytes: Int, connectTimeoutMs: Int, readTimeoutMs: Int): ByteArray? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", "logos-node-app")
        }
        try {
            val code = conn.responseCode
            if (code == 404 || code == 410) return null
            if (code in 300..399) {
                throw IOException("Refused redirect (HTTP $code).")
            }
            if (code != 200) {
                throw IOException("HTTP $code")
            }
            return HttpLez04AccountFetcher.readCapped(conn.inputStream, maxBytes)
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * Defense-in-depth HTML sanitizer for verified pages before loading into the locked-down WebView.
 *
 * Even though the WebView runs with JavaScript disabled and blocks all external requests in
 * `shouldInterceptRequest`, this sanitizer strips active tags (`<script>`, `<iframe>`, `<object>`,
 * `<embed>`, `<applet>`, `<base>`, `<meta http-equiv>`), inline `on*=` event handlers, and
 * dangerous URI schemes, and injects a strict Content-Security-Policy meta tag.
 */
object LnsHtmlSanitizer {
    const val STRICT_CSP =
        "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; " +
            "font-src 'self' data:; media-src 'self'; script-src 'none'; connect-src 'none'; " +
            "object-src 'none'; frame-src 'none'; form-action 'none'; base-uri 'none'"

    private val STRIP_BLOCK_TAGS = listOf("script", "iframe", "object", "applet", "noscript")
    private val STRIP_VOID_TAGS = Regex(
        """<\s*/?\s*(embed|base|frame|frameset)\b[^>]*>""",
        setOf(RegexOption.IGNORE_CASE),
    )
    private val META_HTTP_EQUIV = Regex(
        """<\s*meta\b[^>]*\bhttp-equiv\s*=[^>]*>""",
        setOf(RegexOption.IGNORE_CASE),
    )
    private val EVENT_HANDLER_ATTR = Regex(
        """\s+\bon[a-z0-9_-]+\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""",
        setOf(RegexOption.IGNORE_CASE),
    )
    private val DANGEROUS_URI_ATTR = Regex(
        """\b(href|src|action|formaction|xlink:href)\s*=\s*(?:"(\s*(?:javascript|vbscript|data\s*:\s*text/html|file|content|intent)\s*:[^"]*)"|'(\s*(?:javascript|vbscript|data\s*:\s*text/html|file|content|intent)\s*:[^']*)')""",
        setOf(RegexOption.IGNORE_CASE),
    )
    private val TITLE_REGEX = Regex(
        """<\s*title\b[^>]*>(.*?)<\s*/\s*title\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val HEAD_OPEN_REGEX = Regex("""<\s*head\b[^>]*>""", setOf(RegexOption.IGNORE_CASE))
    private val VIEWPORT_META_REGEX = Regex("""name\s*=\s*["']?viewport["']?""", setOf(RegexOption.IGNORE_CASE))

    data class PreparedHtml(
        val html: String,
        val title: String?,
        val autoOpenPdf: LnsPdf.PdfFrame? = null,
    )

    const val SINGLE_ASSET_PATH = "/.lns-file"

    private val DISPLAY_IMAGE_MIMES = setOf(
        "image/png",
        "image/jpeg",
        "image/gif",
        "image/webp",
        "image/svg+xml",
        "image/x-icon",
    )

    private val PLAIN_TEXT_MIMES = setOf(
        "text/plain",
        "text/markdown",
        "text/css",
        "application/json",
        "application/xml",
        "text/xml",
    )

    fun isDisplayImageMime(mime: String): Boolean = mime in DISPLAY_IMAGE_MIMES

    fun prepareForWebView(
        file: LnsVerifier.VerifiedFile,
        darkTheme: Boolean,
        mediaPlans: Map<String, LnsMedia.Plan> = emptyMap(),
        pdfPlans: Map<LnsPdf.PdfTarget, LnsPdf.PdfPlan> = emptyMap(),
    ): PreparedHtml {
        if (file.mime == "text/html") {
            val rawText = String(file.bytes, StandardCharsets.UTF_8)
            return sanitizeHtml(rawText, file.titleHint, file.canonicalPath, mediaPlans, pdfPlans, darkTheme)
        }
        val bg = if (darkTheme) "#11110F" else "#F4F2EC"
        val fg = if (darkTheme) "#EDEAE2" else "#1B1A17"
        val dim = if (darkTheme) "#A29D91" else "#6D6960"
        val card = if (darkTheme) "#201F1B" else "#FFFEFB"
        val line = if (darkTheme) "#3A3832" else "#D6D1C4"

        if (file.mime == "application/pdf") {
            val title = file.titleHint?.takeIf { it.isNotBlank() } ?: "PDF"
            val href = when {
                file.cid != null && LezChunk.hashFromCid(file.cid) != null -> "/${LnsPdf.LEZ_MOUNT_SEGMENT}/${file.cid}"
                LnsPdf.isPdfPath(file.canonicalPath) -> file.canonicalPath
                else -> "${LnsPdf.PATH_PREFIX}current"
            }
            val cardHtml = LnsPdf.renderCard(
                title = title,
                hrefPath = href,
                plan = LnsPdf.PdfPlan.Openable(file.bytes.size.toLong()),
                darkTheme = darkTheme,
            )
            val body = """<!doctype html><html><head><meta charset="utf-8">""" +
                """<meta http-equiv="Content-Security-Policy" content="$STRICT_CSP">""" +
                """<meta name="viewport" content="width=device-width, initial-scale=1">""" +
                """<style>html,body{margin:0;padding:16px;min-height:100%;background:$bg;color:$fg;font-family:sans-serif;box-sizing:border-box;}</style>""" +
                """</head><body>$cardHtml</body></html>"""
            return PreparedHtml(body, title)
        }

        if (isDisplayImageMime(file.mime)) {
            val alt = escapeHtml(file.titleHint ?: "Image")
            val body = """<!doctype html><html><head><meta charset="utf-8">""" +
                """<meta http-equiv="Content-Security-Policy" content="$STRICT_CSP">""" +
                """<meta name="viewport" content="width=device-width, initial-scale=1">""" +
                """<style>html,body{margin:0;padding:0;min-height:100%;background:$bg;color:$fg;display:flex;align-items:center;justify-content:center;}img{max-width:100%;max-height:100vh;height:auto;display:block;object-fit:contain;}</style>""" +
                """</head><body><img src="$SINGLE_ASSET_PATH" alt="$alt"></body></html>"""
            return PreparedHtml(body, file.titleHint)
        }

        val mediaKind = LnsMedia.kindForMime(file.mime)
        val mediaPath = if (mediaKind != null) LnsMedia.syntheticPathForMime(file.mime, file.titleHint) else null
        if (mediaKind != null && mediaPath != null) {
            val rawMediaTag = "<${mediaKind.tag} src=\"${escapeHtml(mediaPath)}\"></${mediaKind.tag}>"
            val rewritten = LnsMedia.rewrite(rawMediaTag, "/", mediaPlans)
            val titleHtml = file.titleHint?.let {
                """<h1 style="margin:0 0 12px;font-size:18px;word-break:break-word;">${escapeHtml(it)}</h1>"""
            }.orEmpty()
            val body = """<!doctype html><html><head><meta charset="utf-8">""" +
                """<meta http-equiv="Content-Security-Policy" content="$STRICT_CSP">""" +
                """<meta name="viewport" content="width=device-width, initial-scale=1">""" +
                """<style>body{margin:16px;background:$bg;color:$fg;font-family:sans-serif;font-size:15px;line-height:1.5;}</style>""" +
                """</head><body>$titleHtml$rewritten</body></html>"""
            return PreparedHtml(body, file.titleHint)
        }

        if (file.mime in PLAIN_TEXT_MIMES) {
            val rawText = String(file.bytes, StandardCharsets.UTF_8)
            val escaped = escapeHtml(rawText)
            val body = """<!doctype html><html><head><meta charset="utf-8">""" +
                """<meta http-equiv="Content-Security-Policy" content="$STRICT_CSP">""" +
                """<meta name="viewport" content="width=device-width, initial-scale=1">""" +
                """<style>body{margin:16px;background:$bg;color:$fg;font-family:monospace;font-size:15px;line-height:1.5;white-space:pre-wrap;overflow-wrap:anywhere;}</style>""" +
                """</head><body>$escaped</body></html>"""
            return PreparedHtml(body, file.titleHint)
        }

        val nameLabel = escapeHtml(file.titleHint ?: "Verified file")
        val mimeLabel = escapeHtml(file.mime)
        val sizeLabel = escapeHtml(LnsMedia.formatSize(file.bytes.size.toLong()))
        val shaRow = file.sha256?.let {
            """<p style="margin:8px 0 0;color:$dim;font-family:monospace;font-size:13px;word-break:break-all;">SHA-256: ${escapeHtml(it)}</p>"""
        }.orEmpty()
        val body = """<!doctype html><html><head><meta charset="utf-8">""" +
            """<meta http-equiv="Content-Security-Policy" content="$STRICT_CSP">""" +
            """<meta name="viewport" content="width=device-width, initial-scale=1">""" +
            """<style>body{margin:20px;background:$bg;color:$fg;font-family:sans-serif;font-size:15px;line-height:1.5;}.card{padding:18px;background:$card;border:1px solid $line;border-radius:12px;}</style>""" +
            """</head><body><div class="card"><h1 style="margin:0 0 8px;font-size:18px;word-break:break-word;">$nameLabel</h1>""" +
            """<p style="margin:0;color:$dim;">$mimeLabel · $sizeLabel</p>$shaRow""" +
            """<p style="margin:12px 0 0;color:$dim;">This file was verified, but this browser cannot display this file type inline.</p></div></body></html>"""
        return PreparedHtml(body, file.titleHint)
    }

    /**
     * [mediaPlans] says, for each video and audio file of the page (by site path), whether it gets a tap-to-play player
     * (LnsMedia); every `<video>`/`<audio>` element is rebuilt, and without a plan its file is not loaded.
     * [pdfPlans] provides known sizes or refusals for same-site PDF `<iframe>`/`<embed>`/`<object>` tags, which are
     * replaced with a plain card while all other frames remain stripped.
     */
    fun sanitizeHtml(
        rawHtml: String,
        titleFallback: String? = null,
        pageSitePath: String = "/",
        mediaPlans: Map<String, LnsMedia.Plan> = emptyMap(),
        pdfPlans: Map<LnsPdf.PdfTarget, LnsPdf.PdfPlan> = emptyMap(),
        darkTheme: Boolean = false,
    ): PreparedHtml {
        val extractedTitle = TITLE_REGEX.find(rawHtml)?.groupValues?.getOrNull(1)
            ?.let { decodeBasicEntities(it) }
            ?.let { LnsUrl.cleanDisplayText(it) }
            ?.ifEmpty { null }
            ?: titleFallback

        var clean = rawHtml
        // Strip script/noscript/applet before scanning for PDF embeds so script strings can't fake a frame.
        for (tag in listOf("script", "noscript", "applet")) {
            val blockRx = Regex(
                """<\s*$tag\b[^>]*>.*?<\s*/\s*$tag\s*>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            )
            clean = blockRx.replace(clean, "")
            val openRx = Regex("""<\s*/?\s*$tag\b[^>]*>""", setOf(RegexOption.IGNORE_CASE))
            clean = openRx.replace(clean, "")
        }
        val pdfRewrite = LnsPdf.rewrite(clean, pageSitePath, pdfPlans, darkTheme)
        clean = pdfRewrite.html
        for (tag in STRIP_BLOCK_TAGS) {
            val blockRx = Regex(
                """<\s*$tag\b[^>]*>.*?<\s*/\s*$tag\s*>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            )
            clean = blockRx.replace(clean, "")
            val openRx = Regex("""<\s*/?\s*$tag\b[^>]*>""", setOf(RegexOption.IGNORE_CASE))
            clean = openRx.replace(clean, "")
        }
        clean = STRIP_VOID_TAGS.replace(clean, "")
        clean = META_HTTP_EQUIV.replace(clean, "")
        clean = EVENT_HANDLER_ATTR.replace(clean, "")
        clean = DANGEROUS_URI_ATTR.replace(clean) { m -> "${m.groupValues[1]}=\"#blocked\"" }
        clean = LnsMedia.rewrite(clean, pageSitePath, mediaPlans)

        val cspTag = """<meta http-equiv="Content-Security-Policy" content="$STRICT_CSP">"""
        val viewportTag = if (VIEWPORT_META_REGEX.containsMatchIn(clean)) {
            ""
        } else {
            """<meta name="viewport" content="width=device-width, initial-scale=1">"""
        }
        val injection = cspTag + viewportTag

        val headMatch = HEAD_OPEN_REGEX.find(clean)
        clean = if (headMatch != null) {
            clean.substring(0, headMatch.range.last + 1) + injection + clean.substring(headMatch.range.last + 1)
        } else if (pdfRewrite.autoOpen != null) {
            val bg = if (darkTheme) "#11110F" else "#F4F2EC"
            val fg = if (darkTheme) "#EDEAE2" else "#1B1A17"
            """<!doctype html><html><head><meta charset="utf-8">$injection<style>html,body{margin:0;padding:16px;min-height:100%;background:$bg;color:$fg;font-family:sans-serif;box-sizing:border-box;}</style></head><body>$clean</body></html>"""
        } else {
            """<!doctype html><html><head><meta charset="utf-8">$injection</head><body>$clean</body></html>"""
        }

        val finalTitle = extractedTitle ?: pdfRewrite.autoOpen?.title?.takeIf { it != "PDF" }
        return PreparedHtml(clean, finalTitle, pdfRewrite.autoOpen)
    }

    fun escapeHtml(text: String): String = buildString(text.length + 16) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun decodeBasicEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
}
