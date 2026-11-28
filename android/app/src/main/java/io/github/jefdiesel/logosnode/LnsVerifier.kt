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
import org.json.JSONObject

/**
 * Core LNS site verifier, byte sources (Logos Storage, and the public gateway's raw route as a byte source only),
 * content-addressed SHA-256 cache, and HTML defense-in-depth sanitizer.
 *
 * Security invariants:
 * - Every file fetched from Storage or the public gateway is SHA-256 verified against the hash
 *   pinned in the on-chain LNS record / folder list / manifest BEFORE being parsed or displayed.
 * - Unverified or tampered files are refused with a plain error and NEVER returned for rendering.
 * - Bare `cid://` URLs and records with `cid` but no `cid.sha256` are refused without fetching.
 * - Unregistered names, names with no site, expired names, and `gateway=off` (without Storage)
 *   all return the identical single line: `There's no site at lns://NAME`.
 */
object LnsVerifier {

    enum class VerificationStatus {
        NONE,       // Home or no-site (no badge shown)
        LOADING,    // Resolving / checking files
        VERIFIED,   // Verified against on-chain SHA-256 from your LEZ RPC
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

    /**
     * Byte source abstraction: a Logos Storage node, or the public gateway's raw route (byte source only). Either way
     * every blob is fetched by its CID as stored, never as a rewritten page, and checked against its pinned SHA-256
     * by the caller before it is used.
     */
    interface ByteSource {
        val label: String

        /** The stored bytes of [cid], a blob of [name]'s site (root, folder list or file). Null on 404. */
        @Throws(IOException::class)
        fun fetch(name: String, cid: String, maxBytes: Int): ByteArray?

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
        data class GateBlocked(val state: LnsGate.GateBlockState) : FileOutcome()
    }

    internal sealed class VerifiedFetch {
        data class Ok(val bytes: ByteArray, val sourceLabel: String) : VerifiedFetch()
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
        private val onChainPage: LnsNameResolver.OnChainPage? = null,
        private val primarySource: ByteSource? = null,
        private val fallbackSource: ByteSource? = null,
        private val gatewayOff: Boolean = false,
        private val cache: VerifiedCache = VerifiedCache(),
        val gateConfig: LnsGate.GateConfigResult? = null,
        private val gateWallet: LnsGate.GateWalletClient? = null,
        private val gateCache: LnsGate.GateSessionCache? = null,
        private val clockMs: () -> Long = System::currentTimeMillis,
        private val onGateUnlocking: (() -> Unit)? = null,
    ) {
        private val folderCache: MutableMap<String, LnsLinks.LinksList> =
            Collections.synchronizedMap(HashMap())

        fun loadPath(path: String, trailingSlash: Boolean, notifyUnlocking: Boolean = true): FileOutcome {
            if (gateConfig != null) {
                val norm = try {
                    LnsUrl.normalizeSitePath(path)
                } catch (e: IllegalArgumentException) {
                    return FileOutcome.Unverified(e.message ?: "Invalid path.")
                }
                if (LnsGate.isInternalGatePath(norm.path)) {
                    return FileOutcome.NotFound(norm.path)
                }
                when (gateConfig) {
                    is LnsGate.GateConfigResult.Misconfigured -> {
                        return FileOutcome.Unverified(gateConfig.reason)
                    }
                    is LnsGate.GateConfigResult.Configured -> {
                        val matchedFolder = LnsGate.matchGatedPath(norm.path, gateConfig.config)
                        if (matchedFolder != null) {
                            if (rootKind != RootKind.LINKS) {
                                return FileOutcome.Unverified("Members pages require an lns-links/1 site tree.")
                            }
                            return loadGatedFromLinks(norm, trailingSlash, matchedFolder, gateConfig.config, notifyUnlocking)
                        }
                    }
                }
            }
            return when (rootKind) {
                RootKind.ON_CHAIN -> loadSingleOrOnChain(
                    path = path,
                    bytes = onChainPage?.body ?: ByteArray(0),
                    mime = onChainPage?.contentType?.substringBefore(';')?.trim()?.lowercase() ?: "text/html",
                    status = VerificationStatus.ON_CHAIN,
                )
                RootKind.SINGLE -> loadSingleOrOnChain(
                    path = path,
                    bytes = singleBytes ?: ByteArray(0),
                    mime = sniffSingleMime(singleBytes ?: ByteArray(0)),
                    status = VerificationStatus.VERIFIED,
                )
                RootKind.MANIFEST -> loadFromManifest(path, trailingSlash)
                RootKind.LINKS -> loadFromLinks(path, trailingSlash)
            }
        }

        /** The sources a big file (video, audio) is downloaded from, in order. */
        val mediaSources: List<ByteSource>
            get() = listOfNotNull(primarySource, if (gatewayOff) null else fallbackSource)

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
                if (sha == null || !LnsUrl.isValidSha256(sha)) {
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
            for (src in mediaSources) {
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
            val outcome = loadPath(norm.path, norm.trailingSlash, notifyUnlocking = false)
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
                        sha256 = entry.sha256,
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
                if (entrySha == null || !LnsUrl.isValidSha256(entrySha)) {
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
            if (idxSha == null || !LnsUrl.isValidSha256(idxSha)) {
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

        /**
         * LNS Gate v1 unlock pipeline for a path under [matchedFolder]:
         * 1. Check wallet lock & local tickets (zero chain RPC on browse).
         * 2. Use RAM-only epoch cache or fetch & SHA-256 verify `/lns-gate.ring` (incl. sharded rings)
         *    and ask the wallet to unwrap K(epoch) without exposing private keys.
         * 3. Verify head_commit, fetch & SHA-256 verify `<matchedFolder>/lns-gate.map`, decrypt map in RAM.
         * 4. Fetch & SHA-256 verify the opaque ciphertext blob (ciphertext only in disk cache), decrypt in
         *    RAM, verify plaintextSha256, and return VerifiedFile for WebView's in-memory interceptor.
         */
        private fun loadGatedFromLinks(
            norm: LnsUrl.NormalizedPath,
            trailingSlash: Boolean,
            matchedFolder: String,
            config: LnsGate.GateConfig,
            notifyUnlocking: Boolean,
        ): FileOutcome {
            val root = rootLinks ?: return FileOutcome.NotFound(norm.path)
            val publishSha = rootSha256
                ?: return FileOutcome.Unverified("Members site is missing its pinned root SHA-256 hash.")

            if (notifyUnlocking) onGateUnlocking?.invoke()

            val wallet = gateWallet
                ?: return FileOutcome.GateBlocked(LnsGate.GateBlockState.WalletLocked(name))

            val ticketsResp = wallet.listTickets(config.collectionId)
            val ticketsOk = when (ticketsResp) {
                is LnsGate.TicketsResponse.Locked -> {
                    gateCache?.clear()
                    return FileOutcome.GateBlocked(LnsGate.GateBlockState.WalletLocked(name))
                }
                is LnsGate.TicketsResponse.Error -> {
                    return FileOutcome.FetchError(ticketsResp.message)
                }
                is LnsGate.TicketsResponse.Ok -> ticketsResp
            }

            val effectiveListing = config.listingUrl ?: ticketsOk.listingUrl
            if (ticketsOk.tickets.isEmpty()) {
                return FileOutcome.GateBlocked(
                    LnsGate.GateBlockState.MembersOnly(
                        siteName = name,
                        listingUrl = effectiveListing,
                        collectionTitle = ticketsOk.collectionTitle,
                        terms = ticketsOk.terms,
                    )
                )
            }

            // Browser contract 4.1: prefer live tickets (latest end first); if every held ticket has ended, keep the one
            // that ended last: it still opens pages published before it ended. "Ended" shows only when the page is newer.
            val now = clockMs()
            val liveTickets = ticketsOk.tickets
                .filter { it.expiresMs == null || now < it.expiresMs }
                .sortedWith(compareByDescending<LnsGate.TicketSummary> { it.expiresMs == null }.thenByDescending { it.expiresMs ?: 0L })
            val endedOnly = liveTickets.isEmpty()
            val activeTickets = if (!endedOnly) liveTickets else listOf(ticketsOk.tickets.maxByOrNull { it.expiresMs ?: 0L }!!)
            val endedState = LnsGate.GateBlockState.Expired(
                siteName = name,
                expiresMs = activeTickets.first().expiresMs ?: 0L,
                listingUrl = effectiveListing,
                terms = ticketsOk.terms,
            )
            // a page in a newer epoch than the opened key: ended ticket -> "Your ticket ended", live one -> next publish
            val tooNewState: LnsGate.GateBlockState =
                if (endedOnly) endedState else LnsGate.GateBlockState.WaitingForNextPublish(name)

            var cachedUnlock = gateCache?.get(name, publishSha, config.collectionId)?.takeIf { c ->
                (endedOnly || c.expiresMs == null || now < c.expiresMs) && activeTickets.any { it.tokenIdHex == c.tokenIdHex }
            }

            var openedEpoch: Long
            var openedKey: ByteArray

            if (cachedUnlock != null) {
                openedEpoch = cachedUnlock.epoch
                openedKey = cachedUnlock.copyKey()
            } else {
                val ringResult = fetchAndParseBinaryRing(root, config.collectionId, activeTickets.first().serial)
                val binaryRing = when (ringResult) {
                    is RingFetchOutcome.Ok -> ringResult.ring
                    is RingFetchOutcome.Unverified -> return FileOutcome.Unverified(ringResult.message)
                    is RingFetchOutcome.Error -> return FileOutcome.FetchError(ringResult.message)
                }

                val ringWraps = ArrayList<LnsGate.RingWrapCandidate>()
                for (t in activeTickets) {
                    val tidBytes = try {
                        LnsGate.hexToBytes(t.tokenIdHex)
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                    val entry = binaryRing.findEntry(tidBytes)
                    if (entry != null) {
                        ringWraps.add(LnsGate.RingWrapCandidate(t.tokenIdHex, binaryRing.buildWrap(entry)))
                    }
                }

                val unwrapResp = wallet.unwrapKey(
                    LnsGate.UnwrapRequest(
                        siteName = name,
                        rootSha256 = publishSha,
                        collectionId = config.collectionId,
                        ringEpoch = binaryRing.epoch,
                        ringHeadCommitHex = binaryRing.headCommitHex,
                        ringWraps = ringWraps,
                    )
                )
                val unwrapped = when (unwrapResp) {
                    is LnsGate.UnwrapResponse.Locked -> {
                        gateCache?.clear()
                        return FileOutcome.GateBlocked(LnsGate.GateBlockState.WalletLocked(name))
                    }
                    is LnsGate.UnwrapResponse.NoTicket -> {
                        return FileOutcome.GateBlocked(
                            LnsGate.GateBlockState.MembersOnly(
                                siteName = name,
                                listingUrl = effectiveListing ?: unwrapResp.listingUrl,
                                collectionTitle = ticketsOk.collectionTitle,
                                terms = ticketsOk.terms,
                            )
                        )
                    }
                    is LnsGate.UnwrapResponse.Expired -> {
                        return FileOutcome.GateBlocked(
                            endedState.copy(
                                expiresMs = unwrapResp.expiresMs,
                                listingUrl = effectiveListing ?: unwrapResp.listingUrl,
                            )
                        )
                    }
                    is LnsGate.UnwrapResponse.HeadCommitMismatch -> {
                        return FileOutcome.GateBlocked(LnsGate.GateBlockState.HeadCommitMismatch(name))
                    }
                    is LnsGate.UnwrapResponse.NotInRing -> {
                        return FileOutcome.GateBlocked(tooNewState)
                    }
                    is LnsGate.UnwrapResponse.Error -> {
                        return FileOutcome.FetchError(unwrapResp.message)
                    }
                    is LnsGate.UnwrapResponse.Ok -> unwrapResp
                }

                if (unwrapped.epoch == binaryRing.epoch) {
                    val commit = LnsGate.computeHeadCommit(unwrapped.key)
                    if (!MessageDigest.isEqual(commit, binaryRing.headCommit)) {
                        LnsGate.zeroize(unwrapped.key)
                        return FileOutcome.GateBlocked(LnsGate.GateBlockState.HeadCommitMismatch(name))
                    }
                }

                openedEpoch = unwrapped.epoch
                openedKey = unwrapped.key
                cachedUnlock = gateCache?.put(
                    siteName = name,
                    rootSha256 = publishSha,
                    collectionId = config.collectionId,
                    epoch = unwrapped.epoch,
                    keyBytes = unwrapped.key,
                    tokenIdHex = unwrapped.tokenIdHex,
                    expiresMs = unwrapped.expiresMs,
                )
            }

            try {
                // Traverse plain lns-links/1 folder lists to the gated folder root (every folder SHA-256 verified)
                val folderSegments = matchedFolder.trim('/').split('/')
                var curList = root
                val walked = ArrayList<String>()
                for (seg in folderSegments) {
                    val dirEntry = curList.byName[seg] ?: return FileOutcome.NotFound(norm.path)
                    if (!dirEntry.isDir) return FileOutcome.NotFound(norm.path)
                    val dirSha = dirEntry.sha256
                    if (dirSha == null || !LnsUrl.isValidSha256(dirSha)) {
                        return FileOutcome.Unverified(
                            "Unverified folder skipped — '${dirEntry.name}' has no pinned SHA-256 hash."
                        )
                    }
                    walked.add(seg)
                    when (val sub = loadVerifiedFolder(dirEntry.cid, "/${walked.joinToString("/")}/", dirSha)) {
                        is FolderOutcome.Ok -> curList = sub.list
                        is FolderOutcome.NotFound -> return FileOutcome.NotFound(norm.path)
                        is FolderOutcome.Unverified -> return FileOutcome.Unverified(sub.message)
                        is FolderOutcome.Error -> return FileOutcome.FetchError(sub.message)
                    }
                }

                // Decrypt or retrieve RAM-cached lns-gate.map for this gated folder
                val gateMap = cachedUnlock?.maps?.get(matchedFolder) ?: run {
                    val mapEntry = curList.byName["lns-gate.map"]
                        ?: return FileOutcome.Unverified("Members folder '$matchedFolder' is missing lns-gate.map.")
                    if (mapEntry.isDir) {
                        return FileOutcome.Unverified("Members folder map is not a file.")
                    }
                    val mapSha = mapEntry.sha256
                    if (mapSha == null || !LnsUrl.isValidSha256(mapSha)) {
                        return FileOutcome.Unverified("Unverified members map skipped — missing pinned SHA-256 hash.")
                    }
                    val mapFetch = fetchVerified(
                        cid = mapEntry.cid,
                        sitePath = "${matchedFolder}lns-gate.map",
                        expectedSha256 = mapSha,
                        expectedSize = null,
                        maxBytes = LnsGate.MAX_MAP_BYTES,
                    )
                    val mapCipher = when (mapFetch) {
                        is VerifiedFetch.Ok -> mapFetch.bytes
                        is VerifiedFetch.NotFound -> return FileOutcome.NotFound(norm.path)
                        is VerifiedFetch.Unverified -> return FileOutcome.Unverified(mapFetch.message)
                        is VerifiedFetch.Error -> return FileOutcome.FetchError(mapFetch.message)
                    }
                    when (val dec = LnsGate.decryptMap(mapCipher, openedEpoch, openedKey, matchedFolder, config.collectionId)) {
                        is LnsGate.MapDecryptResult.Ok -> {
                            cachedUnlock?.maps?.put(matchedFolder, dec.map)
                            dec.map
                        }
                        is LnsGate.MapDecryptResult.EpochTooNew -> {
                            return FileOutcome.GateBlocked(tooNewState)
                        }
                        is LnsGate.MapDecryptResult.Corrupt -> {
                            return FileOutcome.Unverified(dec.reason)
                        }
                    }
                }

                // Resolve target relative path inside the decrypted gate map
                val bareFolder = matchedFolder.removeSuffix("/")
                val resolvedRel = if (norm.path == bareFolder || norm.path == matchedFolder) {
                    gateMap.index
                } else {
                    val rel = norm.path.removePrefix(matchedFolder).trimStart('/')
                    if (trailingSlash || rel.endsWith('/')) {
                        val trimmed = rel.trimEnd('/')
                        if (trimmed.isEmpty()) gateMap.index else "$trimmed/${gateMap.index}"
                    } else if (gateMap.files.containsKey(rel)) {
                        rel
                    } else {
                        "$rel/${gateMap.index}"
                    }
                }

                val mapFile = gateMap.files[resolvedRel] ?: return FileOutcome.NotFound(norm.path)
                val canonicalSitePath = "$matchedFolder$resolvedRel"
                if (LnsLinks.isBlockedScriptPath(canonicalSitePath)) {
                    return FileOutcome.Unverified("Scripts are disabled in the LNS browser.")
                }

                val opaqueEntry = curList.byName[mapFile.opaque]
                    ?: return FileOutcome.NotFound(canonicalSitePath)
                if (opaqueEntry.isDir) {
                    return FileOutcome.Unverified("Members file entry points to a folder.")
                }
                val opaqueSha = opaqueEntry.sha256
                if (opaqueSha == null || !LnsUrl.isValidSha256(opaqueSha)) {
                    return FileOutcome.Unverified(
                        "Unverified members file skipped — missing pinned SHA-256 hash in folder list."
                    )
                }
                if (mapFile.ciphertextSha256 != null && !mapFile.ciphertextSha256.equals(opaqueSha, ignoreCase = true)) {
                    return FileOutcome.Unverified(
                        "Unverified members file skipped — ciphertext hash does not match the pinned folder list."
                    )
                }

                val cipherFetch = fetchVerified(
                    cid = opaqueEntry.cid,
                    sitePath = canonicalSitePath,
                    expectedSha256 = opaqueSha,
                    expectedSize = null,
                    maxBytes = LnsLinks.MAX_FILE_BYTES,
                )
                val (cipherBytes, usedSource) = when (cipherFetch) {
                    is VerifiedFetch.Ok -> cipherFetch.bytes to cipherFetch.sourceLabel
                    is VerifiedFetch.NotFound -> return FileOutcome.NotFound(canonicalSitePath)
                    is VerifiedFetch.Unverified -> return FileOutcome.Unverified(cipherFetch.message)
                    is VerifiedFetch.Error -> return FileOutcome.FetchError(cipherFetch.message)
                }

                return when (
                    val dec = LnsGate.decryptFile(
                        cipherBytes = cipherBytes,
                        openedEpoch = openedEpoch,
                        openedKey = openedKey,
                        canonicalSitePath = canonicalSitePath,
                        expectedPlaintextSha256 = mapFile.plaintextSha256,
                    )
                ) {
                    is LnsGate.FileDecryptResult.Ok -> {
                        val mime = mapFile.contentType?.substringBefore(';')?.trim()?.lowercase()
                            ?.ifEmpty { null }
                            ?: LnsLinks.mimeForPath(canonicalSitePath)
                        FileOutcome.Ready(
                            VerifiedFile(
                                canonicalPath = canonicalSitePath,
                                bytes = dec.plaintext,
                                mime = mime,
                                cid = opaqueEntry.cid,
                                sha256 = opaqueSha,
                                status = VerificationStatus.VERIFIED,
                                sourceLabel = "$usedSource (unlocked)",
                                titleHint = curList.title,
                            )
                        )
                    }
                    is LnsGate.FileDecryptResult.EpochTooNew -> {
                        FileOutcome.GateBlocked(tooNewState)
                    }
                    is LnsGate.FileDecryptResult.Corrupt -> {
                        FileOutcome.Unverified(dec.reason)
                    }
                }
            } finally {
                LnsGate.zeroize(openedKey)
            }
        }

        private sealed class RingFetchOutcome {
            data class Ok(val ring: LnsGate.ParsedRing.Binary) : RingFetchOutcome()
            data class Unverified(val message: String) : RingFetchOutcome()
            data class Error(val message: String) : RingFetchOutcome()
        }

        private fun fetchAndParseBinaryRing(
            root: LnsLinks.LinksList,
            collectionId: String,
            ticketSerial: Long,
        ): RingFetchOutcome {
            val ringEntry = root.byName["lns-gate.ring"]
                ?: return RingFetchOutcome.Unverified("Members site is missing its lns-gate.ring file.")
            if (ringEntry.isDir) return RingFetchOutcome.Unverified("Site lns-gate.ring entry is not a file.")
            val ringSha = ringEntry.sha256
            if (ringSha == null || !LnsUrl.isValidSha256(ringSha)) {
                return RingFetchOutcome.Unverified("Unverified lns-gate.ring skipped — missing pinned SHA-256 hash.")
            }
            val fetched = fetchVerified(
                cid = ringEntry.cid,
                sitePath = "/lns-gate.ring",
                expectedSha256 = ringSha,
                expectedSize = null,
                maxBytes = LnsGate.MAX_RING_BYTES,
            )
            val raw = when (fetched) {
                is VerifiedFetch.Ok -> fetched.bytes
                is VerifiedFetch.NotFound -> return RingFetchOutcome.Error("Site lns-gate.ring could not be found.")
                is VerifiedFetch.Unverified -> return RingFetchOutcome.Unverified(fetched.message)
                is VerifiedFetch.Error -> return RingFetchOutcome.Error(fetched.message)
            }
            val parsed = try {
                LnsGate.parseRing(raw, collectionId)
            } catch (e: IllegalArgumentException) {
                return RingFetchOutcome.Unverified("Invalid lns-gate.ring: ${e.message}")
            }
            return when (parsed) {
                is LnsGate.ParsedRing.Binary -> RingFetchOutcome.Ok(parsed)
                is LnsGate.ParsedRing.Sharded -> {
                    val shard = parsed.shardForSerial(ticketSerial)
                        ?: return RingFetchOutcome.Unverified("Gate ring index does not contain a shard for this ticket.")
                    val shardEntry = root.byName[shard.file]
                        ?: return RingFetchOutcome.Unverified("Site is missing ring shard '${shard.file}'.")
                    if (shardEntry.isDir) {
                        return RingFetchOutcome.Unverified("Ring shard '${shard.file}' is not a file.")
                    }
                    val pinnedShardSha = shardEntry.sha256
                    if (pinnedShardSha == null || !pinnedShardSha.equals(shard.sha256, ignoreCase = true)) {
                        return RingFetchOutcome.Unverified("Ring shard '${shard.file}' SHA-256 does not match the pinned root list.")
                    }
                    val shardFetch = fetchVerified(
                        cid = shardEntry.cid,
                        sitePath = "/${shard.file}",
                        expectedSha256 = pinnedShardSha,
                        expectedSize = null,
                        maxBytes = LnsGate.MAX_RING_BYTES,
                    )
                    val shardBytes = when (shardFetch) {
                        is VerifiedFetch.Ok -> shardFetch.bytes
                        is VerifiedFetch.NotFound -> return RingFetchOutcome.Error("Ring shard '${shard.file}' could not be found.")
                        is VerifiedFetch.Unverified -> return RingFetchOutcome.Unverified(shardFetch.message)
                        is VerifiedFetch.Error -> return RingFetchOutcome.Error(shardFetch.message)
                    }
                    val bin = try {
                        LnsGate.parseBinaryRing(shardBytes, collectionId)
                    } catch (e: IllegalArgumentException) {
                        return RingFetchOutcome.Unverified("Invalid ring shard: ${e.message}")
                    }
                    RingFetchOutcome.Ok(bin)
                }
            }
        }

        private fun fetchTargetFile(
            entry: LnsLinks.LinksEntry,
            filePath: String,
            expectedSha: String,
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
                        sha256 = expectedSha,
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

        private fun loadVerifiedFolder(cid: String, folderPath: String, expectedSha: String): FolderOutcome {
            folderCache[expectedSha]?.let { return FolderOutcome.Ok(it) }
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
                    folderCache[expectedSha] = parsed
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
            expectedSha256: String,
            expectedSize: Long?,
            maxBytes: Int,
        ): VerifiedFetch {
            cache.getVerified(expectedSha256)?.let { cached ->
                val check = verifyBytes(cached, expectedSha256, expectedSize)
                if (check is HashCheck.Ok) return VerifiedFetch.Ok(cached, "$sourceLabel (cached)")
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
                cache = cache,
            )
        }
    }

    /** A file of a site's tree: where it is and what it must hash to. [size] is set only when the tree pins it. */
    data class FileRef(val sitePath: String, val cid: String, val sha256: String, val size: Long?)

    sealed class FileLookup {
        data class Found(val ref: FileRef) : FileLookup()
        object NotFound : FileLookup()
        data class Unverified(val message: String) : FileLookup()
        data class Error(val message: String) : FileLookup()
    }

    data class SizeProbe(val size: Long?, val sourceTooBig: Boolean)

    sealed class SiteLoadOutcome {
        data class Loaded(
            val url: LnsUrl.ParsedUrl.Lns,
            val session: VerifiedSiteSession,
            val file: VerifiedFile,
        ) : SiteLoadOutcome()

        /** Single identical no-site outcome for unregistered, no-site, expired, and gateway=off. */
        data class NoSite(val name: String, val message: String) : SiteLoadOutcome()

        data class NotFound(
            val url: LnsUrl.ParsedUrl.Lns,
            val session: VerifiedSiteSession,
            val message: String,
        ) : SiteLoadOutcome()

        data class Unverified(val message: String, val rpcHost: String? = null) : SiteLoadOutcome()

        data class LoadError(val message: String, val rpcHost: String? = null) : SiteLoadOutcome()

        data class GateBlocked(
            val url: LnsUrl.ParsedUrl.Lns,
            val session: VerifiedSiteSession,
            val state: LnsGate.GateBlockState,
        ) : SiteLoadOutcome()
    }

    /** End-to-end site loader orchestrating URL parsing, LEZ 0.4 resolution, fetching, and verification. */
    class SiteLoader(
        private val resolver: LnsNameResolver,
        private val storageSourceProvider: () -> ByteSource? = { null },
        private val gatewaySourceProvider: () -> ByteSource? = { GatewayByteSource() },
        private val cache: VerifiedCache = VerifiedCache(),
        private val gateWallet: LnsGate.GateWalletClient? = null,
        private val gateCache: LnsGate.GateSessionCache? = null,
        private val clockMs: () -> Long = System::currentTimeMillis,
        private val onGateUnlocking: (() -> Unit)? = null,
    ) {
        fun open(rawInput: String): SiteLoadOutcome {
            val parsed = LnsUrl.parseUrl(rawInput)
            when (parsed) {
                is LnsUrl.ParsedUrl.Invalid -> return SiteLoadOutcome.LoadError(parsed.reason)
                is LnsUrl.ParsedUrl.Cid -> {
                    // MUST refuse bare cid:// without fetching anything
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
            val storage = storageSourceProvider()
            val gateway = if (site.gatewayOff) null else gatewaySourceProvider()

            // Storage / CID-backed site
            if (site.cid != null) {
                val expectedSha = site.cidSha256
                if (expectedSha == null) {
                    // MUST refuse without fetching anything
                    return SiteLoadOutcome.Unverified(
                        "Unverified file skipped — the LNS record for ${parsed.name} has no pinned cid.sha256 hash.",
                        found.rpcHost,
                    )
                }
                if (storage == null && site.gatewayOff) {
                    return SiteLoadOutcome.NoSite(parsed.name, LnsUrl.formatNoSiteMessage(parsed.name))
                }

                val rootFetch = fetchRootBytes(
                    name = parsed.name,
                    cid = site.cid,
                    expectedSha256 = expectedSha,
                    storage = storage,
                    gateway = gateway,
                )
                val (rootBytes, usedSourceLabel) = when (rootFetch) {
                    is RootFetch.Ok -> rootFetch.bytes to rootFetch.sourceLabel
                    is RootFetch.NotFound -> {
                        return SiteLoadOutcome.LoadError(
                            "The site's root file could not be found on ${storage?.label ?: "the gateway"}.",
                            found.rpcHost,
                        )
                    }
                    is RootFetch.Unverified -> {
                        return SiteLoadOutcome.Unverified(rootFetch.message, found.rpcHost)
                    }
                    is RootFetch.Error -> {
                        return SiteLoadOutcome.LoadError(rootFetch.message, found.rpcHost)
                    }
                }

                val session = try {
                    buildSessionFromVerifiedRoot(
                        name = parsed.name,
                        site = site,
                        rootBytes = rootBytes,
                        rpcHost = found.rpcHost,
                        sourceLabel = usedSourceLabel,
                        storage = storage,
                        gateway = gateway,
                    )
                } catch (e: IllegalArgumentException) {
                    return SiteLoadOutcome.Unverified(
                        "Unverified site skipped — ${e.message ?: "invalid site index."}",
                        found.rpcHost,
                    )
                }
                return loadFromSession(parsed, session)
            }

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
                if (storage == null && site.gatewayOff) {
                    return SiteLoadOutcome.NoSite(parsed.name, LnsUrl.formatNoSiteMessage(parsed.name))
                }
                val parsedLinks = try {
                    LnsLinks.parseLinksList(page.body)
                } catch (e: IllegalArgumentException) {
                    return SiteLoadOutcome.Unverified(
                        "Unverified site skipped — ${e.message ?: "invalid on-chain folder list."}",
                        found.rpcHost,
                    )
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
                    gatewayOff = site.gatewayOff,
                    cache = cache,
                    gateConfig = site.gateConfig,
                    gateWallet = gateWallet,
                    gateCache = gateCache,
                    clockMs = clockMs,
                    onGateUnlocking = onGateUnlocking,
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
                cache = cache,
                gateConfig = site.gateConfig,
                gateWallet = gateWallet,
                gateCache = gateCache,
                clockMs = clockMs,
                onGateUnlocking = onGateUnlocking,
            )
            return loadFromSession(parsed, session)
        }

        private fun loadFromSession(
            parsed: LnsUrl.ParsedUrl.Lns,
            session: VerifiedSiteSession,
        ): SiteLoadOutcome = when (val res = session.loadPath(parsed.path, parsed.trailingSlash)) {
            is FileOutcome.Ready -> SiteLoadOutcome.Loaded(parsed, session, res.file)
            is FileOutcome.NotFound -> SiteLoadOutcome.NotFound(
                parsed,
                session,
                "Page not found at ${parsed.canonical}.",
            )
            is FileOutcome.Unverified -> SiteLoadOutcome.Unverified(res.message, session.rpcHost)
            is FileOutcome.FetchError -> SiteLoadOutcome.LoadError(res.message, session.rpcHost)
            is FileOutcome.GateBlocked -> SiteLoadOutcome.GateBlocked(parsed, session, res.state)
        }

        private sealed class RootFetch {
            data class Ok(val bytes: ByteArray, val sourceLabel: String) : RootFetch()
            object NotFound : RootFetch()
            data class Unverified(val message: String) : RootFetch()
            data class Error(val message: String) : RootFetch()
        }

        private fun fetchRootBytes(
            name: String,
            cid: String,
            expectedSha256: String,
            storage: ByteSource?,
            gateway: ByteSource?,
        ): RootFetch {
            cache.getVerified(expectedSha256)?.let { cached ->
                return RootFetch.Ok(cached, (storage?.label ?: gateway?.label ?: "Cache") + " (cached)")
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
                    cache = cache,
                )
            ) {
                is VerifiedFetch.Ok -> RootFetch.Ok(res.bytes, res.sourceLabel)
                is VerifiedFetch.NotFound -> RootFetch.NotFound
                is VerifiedFetch.Unverified -> RootFetch.Unverified(res.message)
                is VerifiedFetch.Error -> RootFetch.Error(res.message)
            }
        }

        private fun buildSessionFromVerifiedRoot(
            name: String,
            site: LnsLinks.SiteInfo,
            rootBytes: ByteArray,
            rpcHost: String,
            sourceLabel: String,
            storage: ByteSource?,
            gateway: ByteSource?,
        ): VerifiedSiteSession {
            val headText = try {
                LnsLinks.decodeStrictUtf8(rootBytes.copyOfRange(0, minOf(rootBytes.size, 256)))
            } catch (_: IllegalArgumentException) {
                null
            }
            val isLinks = site.cidType == "links" || (site.cidType == null && headText != null && LnsLinks.isLinksListText(headText))
            if (isLinks) {
                val links = LnsLinks.parseLinksList(rootBytes)
                return VerifiedSiteSession(
                    name = name,
                    rootKind = RootKind.LINKS,
                    rootCid = site.cid,
                    rootSha256 = site.cidSha256,
                    rpcHost = rpcHost,
                    sourceLabel = sourceLabel,
                    rootLinks = links,
                    primarySource = storage,
                    fallbackSource = gateway,
                    gatewayOff = site.gatewayOff,
                    cache = cache,
                    gateConfig = site.gateConfig,
                    gateWallet = gateWallet,
                    gateCache = gateCache,
                    clockMs = clockMs,
                    onGateUnlocking = onGateUnlocking,
                )
            }

            if (site.cidType == "manifest" || site.cidType == null) {
                val manifest = LnsLinks.tryParseManifest(rootBytes)
                if (manifest != null) {
                    return VerifiedSiteSession(
                        name = name,
                        rootKind = RootKind.MANIFEST,
                        rootCid = site.cid,
                        rootSha256 = site.cidSha256,
                        rpcHost = rpcHost,
                        sourceLabel = sourceLabel,
                        manifest = manifest,
                        primarySource = storage,
                        fallbackSource = gateway,
                        gatewayOff = site.gatewayOff,
                        cache = cache,
                        gateConfig = site.gateConfig,
                        gateWallet = gateWallet,
                        gateCache = gateCache,
                        clockMs = clockMs,
                        onGateUnlocking = onGateUnlocking,
                    )
                }
                if (site.cidType == "manifest") {
                    throw IllegalArgumentException("Record declares cid.type=manifest, but root file is not a valid manifest.")
                }
            }

            return VerifiedSiteSession(
                name = name,
                rootKind = RootKind.SINGLE,
                rootCid = site.cid,
                rootSha256 = site.cidSha256,
                rpcHost = rpcHost,
                sourceLabel = sourceLabel,
                singleBytes = rootBytes,
                primarySource = storage,
                fallbackSource = gateway,
                gatewayOff = site.gatewayOff,
                cache = cache,
                gateConfig = site.gateConfig,
                gateWallet = gateWallet,
                gateCache = gateCache,
                clockMs = clockMs,
                onGateUnlocking = onGateUnlocking,
            )
        }
    }

    private fun fetchAndVerifyFromSources(
        name: String,
        cid: String,
        sitePath: String,
        expectedSha256: String,
        expectedSize: Long?,
        maxBytes: Int,
        primary: ByteSource?,
        fallback: ByteSource?,
        cache: VerifiedCache,
    ): VerifiedFetch {
        var lastError: String? = null
        var hashFailure: String? = null
        var sawNotFound = false

        val sources = listOfNotNull(primary, fallback)
        if (sources.isEmpty()) {
            return VerifiedFetch.Error("No storage node or gateway is available to fetch this file.")
        }

        for (src in sources) {
            val bytes = try {
                src.fetch(name, cid, maxBytes)
            } catch (e: IOException) {
                lastError = "${src.label}: ${e.message ?: "could not connect"}"
                continue
            }
            if (bytes == null) {
                sawNotFound = true
                continue
            }
            when (val check = verifyBytes(bytes, expectedSha256, expectedSize)) {
                is HashCheck.Ok -> {
                    cache.putVerified(expectedSha256, bytes)
                    return VerifiedFetch.Ok(bytes, src.label)
                }
                is HashCheck.Mismatch -> {
                    hashFailure = "Unverified file refused from ${src.label} — ${check.reason}"
                }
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

    private fun sniffSingleMime(bytes: ByteArray): String {
        val head = String(bytes, 0, minOf(bytes.size, 256), StandardCharsets.UTF_8)
            .removePrefix("\uFEFF")
            .trimStart()
            .lowercase()
        return when {
            head.startsWith("<!doctype html") || head.startsWith("<html") || head.startsWith("<head") ||
                head.startsWith("<body") || head.startsWith("<h1") || head.startsWith("<p") || head.startsWith("<div") -> "text/html"
            head.startsWith("<svg") || (head.startsWith("<?xml") && head.contains("<svg")) -> "image/svg+xml"
            else -> "text/plain"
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
    )

    fun prepareForWebView(
        file: LnsVerifier.VerifiedFile,
        darkTheme: Boolean,
        mediaPlans: Map<String, LnsMedia.Plan> = emptyMap(),
    ): PreparedHtml {
        val rawText = String(file.bytes, StandardCharsets.UTF_8)
        if (file.mime == "text/html") {
            return sanitizeHtml(rawText, file.titleHint, file.canonicalPath, mediaPlans)
        }
        val bg = if (darkTheme) "#11110F" else "#F4F2EC"
        val fg = if (darkTheme) "#EDEAE2" else "#1B1A17"
        val escaped = escapeHtml(rawText)
        val body = """<!doctype html><html><head><meta charset="utf-8">""" +
            """<meta http-equiv="Content-Security-Policy" content="$STRICT_CSP">""" +
            """<meta name="viewport" content="width=device-width, initial-scale=1">""" +
            """<style>body{margin:16px;background:$bg;color:$fg;font-family:monospace;font-size:15px;line-height:1.5;white-space:pre-wrap;overflow-wrap:anywhere;}</style>""" +
            """</head><body>$escaped</body></html>"""
        return PreparedHtml(body, file.titleHint)
    }

    /**
     * [mediaPlans] says, for each video and audio file of the page (by site path), whether it gets a tap-to-play player
     * (LnsMedia); every `<video>`/`<audio>` element is rebuilt, and without a plan its file is not loaded.
     */
    fun sanitizeHtml(
        rawHtml: String,
        titleFallback: String? = null,
        pageSitePath: String = "/",
        mediaPlans: Map<String, LnsMedia.Plan> = emptyMap(),
    ): PreparedHtml {
        val extractedTitle = TITLE_REGEX.find(rawHtml)?.groupValues?.getOrNull(1)
            ?.let { decodeBasicEntities(it) }
            ?.let { LnsUrl.cleanDisplayText(it) }
            ?.ifEmpty { null }
            ?: titleFallback

        var clean = rawHtml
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
        } else {
            """<!doctype html><html><head><meta charset="utf-8">$injection</head><body>$clean</body></html>"""
        }

        return PreparedHtml(clean, extractedTitle)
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
