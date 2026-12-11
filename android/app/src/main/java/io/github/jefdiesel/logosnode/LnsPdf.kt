package io.github.jefdiesel.logosnode

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure-Kotlin PDF detection, HTML card rewriting, document caps, mobile-data consent rules,
 * disk cache with 200 MB eviction, and verified streamed-to-file fetching for the LNS Browser.
 *
 * Security invariants:
 * - Only same-site `/.lez/<cid>` (valid ChunkTech CID) or same-site `.pdf` paths are accepted.
 * - `<iframe>`, `<object>`, and `<embed>` tags stay stripped: valid PDF embeds are replaced with
 *   a static card (`<div>` + `<a class="lns-pdf-open">`), and all other embeds are left for the
 *   sanitizer to strip.
 * - Bytes are streamed to disk and verified against the pinned SHA-256 (and ChunkTech Merkle root
 *   + manifest hash for LEZ files) plus `%PDF-` header check before the viewer ever opens them.
 * - Plain words in all user-facing strings (no "CID", "manifest", or "sha256" on screen).
 */
object LnsPdf {
    /** In-page cap remains 8 MiB / 128 pieces; viewer documents allow up to 64 MiB / MAX_PIECES. */
    const val IN_PAGE_MAX_BYTES = LezChunk.BROWSER_MAX_FILE_BYTES.toLong()
    const val IN_PAGE_MAX_PIECES = LezChunk.BROWSER_MAX_PIECES
    const val VIEWER_MAX_BYTES = LezChunk.PDF_MAX_FILE_BYTES
    const val VIEWER_MAX_PIECES = LezChunk.PDF_MAX_PIECES

    /** Same 10 MB mobile-data threshold as video and audio (LnsMedia). */
    const val ASK_ON_METERED_OVER_BYTES = LnsMedia.ASK_ON_METERED_OVER_BYTES

    /** Maximum total size of cached PDF files in `cache/lns-pdf/` before oldest files are deleted. */
    const val MAX_CACHE_BYTES = 200L * 1024L * 1024L

    const val PATH_PREFIX = "/.lns-pdf/"
    const val LEZ_MOUNT_SEGMENT = ".lez"

    private val SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val SCRIPT_STRIP_RE = Regex(
        """<\s*(script|noscript|applet)\b[^>]*>.*?<\s*/\s*\1\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val PDF_FRAME_RE = Regex(
        """<\s*(iframe|object)\b([^>]*)(?:/>|>.*?<\s*/\s*\1\s*>)|<\s*embed\b([^>]*)/?\s*>(?:\s*<\s*/\s*embed\s*>)?""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val LINK_RE = Regex(
        """<\s*a\b([^>]*)>(.*?)<\s*/\s*a\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val HEAD_BLOCK_RE = Regex(
        """<\s*head\b[^>]*>.*?<\s*/\s*head\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val STYLE_BLOCK_RE = Regex(
        """<\s*style\b[^>]*>.*?<\s*/\s*style\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val COMMENT_RE = Regex("""<!--.*?-->""", setOf(RegexOption.DOT_MATCHES_ALL))
    private val CONTENT_TAG_RE = Regex(
        """<\s*(img|video|audio|svg|a|button|input|textarea|select|table|iframe|embed|object|canvas)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ANY_TAG_RE = Regex("""<[^>]*>""")

    /** A same-site PDF reference found in a page or link. */
    sealed class PdfTarget {
        abstract val hrefPath: String

        /** A ChunkTech file at `/.lez/<cid>` (self-verifying on LEZ). */
        data class LezCid(val cid: String) : PdfTarget() {
            override val hrefPath: String get() = "/$LEZ_MOUNT_SEGMENT/$cid"
        }

        /** A same-site `.pdf` file path resolved in the site's tree (e.g. `/docs/issue.pdf`). */
        data class SiteFile(val sitePath: String) : PdfTarget() {
            override val hrefPath: String get() = sitePath
        }
    }

    /** One PDF embed frame (`<iframe>`, `<embed>`, `<object>`) or link found in HTML. */
    data class PdfFrame(
        val target: PdfTarget,
        val title: String,
        val tagName: String,
    )

    /** What is known about a PDF before the page card renders. */
    sealed class PdfPlan {
        data class Openable(val size: Long?, val maxBytes: Long = VIEWER_MAX_BYTES) : PdfPlan()
        data class TooBig(val size: Long, val maxBytes: Long = VIEWER_MAX_BYTES) : PdfPlan()
        data class Refused(val reason: String) : PdfPlan()
    }

    /** Result of rewriting PDF frames in an HTML page. */
    data class RewriteResult(
        val html: String,
        val frames: List<PdfFrame>,
        val autoOpen: PdfFrame?,
    )

    /** Cap choice: 8 MiB / 128 pieces in-page, vs 64 MiB / MAX_PIECES in the PDF viewer. */
    data class SizeCap(val maxBytes: Long, val maxPieces: Int)

    fun capFor(inViewer: Boolean): SizeCap = if (inViewer) {
        SizeCap(VIEWER_MAX_BYTES, VIEWER_MAX_PIECES)
    } else {
        SizeCap(IN_PAGE_MAX_BYTES, IN_PAGE_MAX_PIECES)
    }

    /** On a metered network, ask before fetching a PDF over 10 MB, or when its size isn't known. */
    fun needsMeteredConsent(metered: Boolean, sizeBytes: Long?): Boolean =
        metered && (sizeBytes == null || sizeBytes > ASK_ON_METERED_OVER_BYTES)

    /** Progress label during download, e.g. "Loading PDF… 12 of 26 MB". */
    fun formatProgress(downloadedBytes: Long, totalBytes: Long?): String {
        val doneSafe = downloadedBytes.coerceAtLeast(0L)
        if (totalBytes == null || totalBytes <= 0L) {
            return if (doneSafe > 0L) {
                "Loading PDF… ${LnsMedia.formatSize(doneSafe)}"
            } else {
                "Loading PDF…"
            }
        }
        val clamped = minOf(doneSafe, totalBytes)
        return when {
            totalBytes >= 10L * LnsMedia.MB -> {
                val totalMb = (totalBytes + LnsMedia.MB / 2) / LnsMedia.MB
                val doneMb = ((clamped + LnsMedia.MB / 2) / LnsMedia.MB).coerceAtMost(totalMb)
                "Loading PDF… $doneMb of $totalMb MB"
            }
            totalBytes >= LnsMedia.MB -> {
                val totalMb = String.format(Locale.ROOT, "%.1f", totalBytes / LnsMedia.MB.toDouble()).replace(".0", "")
                val doneMb = String.format(Locale.ROOT, "%.1f", clamped / LnsMedia.MB.toDouble()).replace(".0", "")
                "Loading PDF… $doneMb of $totalMb MB"
            }
            else -> {
                val totalKb = maxOf(1L, (totalBytes + 999L) / 1000L)
                val doneKb = ((clamped + 999L) / 1000L).coerceAtMost(totalKb)
                "Loading PDF… $doneKb of $totalKb KB"
            }
        }
    }

    // ---- Target detection ----

    private fun ext(path: String): String =
        path.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

    fun isPdfPath(path: String): Boolean = ext(path) == "pdf"

    /** Extracts a valid ChunkTech CID from an exact `/.lez/<cid>` normalized path, or null otherwise. */
    fun lezCidFromPath(normalizedPath: String): String? {
        val clean = normalizedPath.substringBefore('#').substringBefore('?')
        if (!clean.startsWith("/$LEZ_MOUNT_SEGMENT/")) return null
        val rest = clean.substring(LEZ_MOUNT_SEGMENT.length + 2)
        if (rest.isEmpty() || rest.contains('/')) return null
        return if (LezChunk.hashFromCid(rest) != null) rest else null
    }

    /** Recognizes `/.lez/<lez-chunk-cid>` or any same-site `.pdf` normalized path. */
    fun targetFromSitePath(normalizedPath: String): PdfTarget? {
        val clean = normalizedPath.substringBefore('#').substringBefore('?')
        if (clean.startsWith(PATH_PREFIX) || clean == PATH_PREFIX.trimEnd('/')) return null
        if (clean.startsWith(LnsMedia.PATH_PREFIX) || clean == LnsMedia.PATH_PREFIX.trimEnd('/')) return null
        lezCidFromPath(clean)?.let { return PdfTarget.LezCid(it) }
        if (isPdfPath(clean) && clean != "/" && !clean.endsWith("/")) {
            return PdfTarget.SiteFile(clean)
        }
        return null
    }

    /**
     * Resolves an untrusted `src`, `data`, or `href` attribute against [pageSitePath], accepting ONLY
     * same-site `/.lez/<cid>` (valid ChunkTech CID) or same-site `.pdf` paths. Any external URL,
     * scheme (`https://other`, `http://`, `data:`, `javascript:`, `cid://`, `file:`), `//`, `\`,
     * or control/BiDi character is refused (returns null).
     */
    fun resolveTarget(rawUrl: String, pageSitePath: String): PdfTarget? {
        val src = rawUrl.trim()
        if (src.isEmpty() || src.length > 1024 || LnsUrl.hasControlOrBidi(src)) return null
        val ownOrigin = "https://${LnsLinkPolicy.SITE_HOST}"
        val pathPart = when {
            src.lowercase(Locale.ROOT).startsWith("$ownOrigin/") -> src.substring(ownOrigin.length)
            src.startsWith("//") || src.contains('\\') -> return null
            SCHEME_RE.containsMatchIn(src) -> return null
            else -> src
        }
        if (pathPart.substringBefore('#').substringBefore('?').isEmpty()) return null
        val norm = try {
            LnsUrl.resolveRelativeSitePath(pathPart, pageSitePath)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (norm.trailingSlash || norm.path == "/") return null
        if (norm.segments.any { !LnsLinks.isValidSegmentName(it) }) return null
        return targetFromSitePath(norm.path)
    }

    /** Fallback display title for a PDF target when no `title` attribute is present. */
    fun fallbackTitleFor(target: PdfTarget, manifestFilename: String? = null): String {
        val fromManifest = manifestFilename?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.let { LnsUrl.cleanDisplayText(it, 120) }?.ifEmpty { null }
        if (fromManifest != null) return fromManifest
        if (target is PdfTarget.SiteFile) {
            val seg = target.sitePath.substringAfterLast('/')
            val cleaned = LnsUrl.cleanDisplayText(seg, 120)
            if (cleaned.isNotEmpty()) return cleaned
        }
        return "PDF"
    }

    // ---- HTML scanning & card rewriting ----

    private fun frameOf(m: MatchResult, pageSitePath: String): PdfFrame? {
        val tagName: String
        val attrText: String
        if (m.groups[1] != null) {
            tagName = m.groupValues[1].lowercase(Locale.ROOT)
            attrText = m.groupValues[2]
        } else {
            tagName = "embed"
            attrText = m.groupValues[3]
        }
        val attrs = LnsMedia.parseAttributes(attrText)
        val rawSrc = if (tagName == "object") {
            attrs["data"] ?: attrs["src"]
        } else {
            attrs["src"]
        } ?: return null
        val target = resolveTarget(rawSrc, pageSitePath) ?: return null
        val title = attrs["title"]?.let { LnsUrl.cleanDisplayText(it, 120) }?.ifEmpty { null } ?: "PDF"
        return PdfFrame(target = target, title = title, tagName = tagName)
    }

    /** Finds all same-site PDF `<iframe>`, `<embed>`, and `<object>` frames in [rawHtml] (ignoring `<script>` blocks). */
    fun scanFrames(rawHtml: String, pageSitePath: String = "/"): List<PdfFrame> {
        val withoutScripts = SCRIPT_STRIP_RE.replace(rawHtml, "")
        val out = ArrayList<PdfFrame>()
        for (m in PDF_FRAME_RE.findAll(withoutScripts)) {
            frameOf(m, pageSitePath)?.let { out.add(it) }
        }
        return out
    }

    /** Finds all same-site `<a href="/.lez/<cid>">` and `<a href="...pdf">` links in [rawHtml]. */
    fun scanLinks(rawHtml: String, pageSitePath: String = "/"): List<PdfFrame> {
        val withoutScripts = SCRIPT_STRIP_RE.replace(rawHtml, "")
        val out = ArrayList<PdfFrame>()
        for (m in LINK_RE.findAll(withoutScripts)) {
            val attrs = LnsMedia.parseAttributes(m.groupValues[1])
            val href = attrs["href"] ?: continue
            val target = resolveTarget(href, pageSitePath) ?: continue
            val innerText = ANY_TAG_RE.replace(m.groupValues[2], " ").let { LnsUrl.cleanDisplayText(it, 120) }
            val title = attrs["title"]?.let { LnsUrl.cleanDisplayText(it, 120) }?.ifEmpty { null }
                ?: innerText.ifEmpty { null }
                ?: "PDF"
            out.add(PdfFrame(target = target, title = title, tagName = "a"))
        }
        return out
    }

    /**
     * True when the page's ONLY visible content is a single same-site PDF frame (such as `lns://lan-03`),
     * so the browser opens the PDF viewer immediately with Back returning to the card.
     */
    fun isPdfOnlyPage(rawHtml: String, pageSitePath: String = "/"): Boolean {
        val withoutScripts = SCRIPT_STRIP_RE.replace(rawHtml, "")
        val matches = ArrayList<Pair<MatchResult, PdfFrame>>()
        for (m in PDF_FRAME_RE.findAll(withoutScripts)) {
            val f = frameOf(m, pageSitePath)
            if (f != null) matches.add(m to f)
        }
        if (matches.size != 1) return false
        return isOnlyContentMatch(withoutScripts, matches[0].first)
    }

    private fun isOnlyContentMatch(htmlWithoutScripts: String, match: MatchResult): Boolean {
        val withoutFrame = htmlWithoutScripts.substring(0, match.range.first) +
            htmlWithoutScripts.substring(match.range.last + 1)
        var rest = HEAD_BLOCK_RE.replace(withoutFrame, "")
        rest = STYLE_BLOCK_RE.replace(rest, "")
        rest = COMMENT_RE.replace(rest, "")
        if (CONTENT_TAG_RE.containsMatchIn(rest)) return false
        val textOnly = ANY_TAG_RE.replace(rest, "")
            .replace("&nbsp;", " ")
            .trim()
        return textOnly.isEmpty()
    }

    /**
     * Replaces matching same-site PDF `<iframe>`, `<embed>`, and `<object>` tags with a plain card
     * (title, size once known, and an "Open PDF" button). Non-PDF or external frames are left alone
     * so `LnsHtmlSanitizer` strips them completely.
     */
    fun rewrite(
        htmlWithoutScripts: String,
        pageSitePath: String,
        plans: Map<PdfTarget, PdfPlan> = emptyMap(),
        darkTheme: Boolean = false,
    ): RewriteResult {
        val out = StringBuilder(htmlWithoutScripts.length + 256)
        val frames = ArrayList<PdfFrame>()
        var singleMatch: MatchResult? = null
        var last = 0
        for (m in PDF_FRAME_RE.findAll(htmlWithoutScripts)) {
            val frame = frameOf(m, pageSitePath) ?: continue
            out.append(htmlWithoutScripts, last, m.range.first)
            val plan = plans[frame.target] ?: PdfPlan.Openable(size = null, maxBytes = VIEWER_MAX_BYTES)
            out.append(renderCard(frame.title, frame.target.hrefPath, plan, darkTheme))
            frames.add(frame)
            if (frames.size == 1) singleMatch = m
            last = m.range.last + 1
        }
        out.append(htmlWithoutScripts, last, htmlWithoutScripts.length)
        val autoOpen = if (frames.size == 1 && singleMatch != null && isOnlyContentMatch(htmlWithoutScripts, singleMatch)) {
            frames[0]
        } else {
            null
        }
        return RewriteResult(out.toString(), frames, autoOpen)
    }

    /** Renders a plain, WCAG-AA PDF card in the browser's light or dark palette (no scripts, no jargon). */
    fun renderCard(
        title: String,
        hrefPath: String,
        plan: PdfPlan,
        darkTheme: Boolean,
    ): String {
        val card = if (darkTheme) "#201F1B" else "#FFFEFB"
        val line = if (darkTheme) "#3A3832" else "#D6D1C4"
        val ink = if (darkTheme) "#EDEAE2" else "#1B1A17"
        val dim = if (darkTheme) "#A29D91" else "#6D6960"
        val accent = if (darkTheme) "#F0794A" else "#E8662F"
        val accentInk = "#1B1A17"
        val bad = if (darkTheme) "#E8806F" else "#A8322A"

        val safeTitle = LnsHtmlSanitizer.escapeHtml(LnsUrl.cleanDisplayText(title, 120).ifEmpty { "PDF" })
        val safeHref = LnsHtmlSanitizer.escapeHtml(hrefPath)

        val sb = StringBuilder(512)
        sb.append("""<div class="lns-pdf-card" style="margin:16px auto;max-width:480px;padding:18px;background:$card;color:$ink;border:1px solid $line;border-radius:14px;font-family:sans-serif;box-sizing:border-box;">""")
        sb.append("""<div class="lns-pdf-title" style="font-size:18px;font-weight:bold;color:$ink;word-break:break-word;margin:0 0 6px;">$safeTitle</div>""")
        when (plan) {
            is PdfPlan.Openable -> {
                val meta = if (plan.size != null) {
                    "PDF · ${LnsMedia.formatSize(plan.size)}"
                } else {
                    "PDF document"
                }
                sb.append("""<div class="lns-pdf-meta" style="font-size:14px;color:$dim;margin:0 0 14px;">${LnsHtmlSanitizer.escapeHtml(meta)}</div>""")
                sb.append("""<a class="lns-pdf-open" href="$safeHref" style="display:inline-block;padding:12px 20px;min-height:48px;line-height:24px;box-sizing:border-box;background:$accent;color:$accentInk;font-size:15px;font-weight:bold;text-decoration:none;border-radius:10px;">Open PDF</a>""")
            }
            is PdfPlan.TooBig -> {
                val msg = "This PDF is ${LnsMedia.formatSize(plan.size)}, over the ${LnsMedia.formatSize(plan.maxBytes)} limit."
                sb.append("""<p class="lns-pdf-note" style="font-size:14px;color:$bad;margin:8px 0 0;">${LnsHtmlSanitizer.escapeHtml(msg)}</p>""")
            }
            is PdfPlan.Refused -> {
                sb.append("""<p class="lns-pdf-note" style="font-size:14px;color:$bad;margin:8px 0 0;">${LnsHtmlSanitizer.escapeHtml(plan.reason)}</p>""")
            }
        }
        sb.append("</div>")
        return sb.toString()
    }

    // ---- File header & disk SHA-256 helpers ----

    private val PDF_MAGIC = "%PDF-".toByteArray(StandardCharsets.US_ASCII)

    /** True if [bytes] begins with a PDF header (`%PDF-` within the first 1024 bytes, per the PDF spec). */
    fun isPdfHeader(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, 1024)
        if (limit < PDF_MAGIC.size) return false
        outer@ for (i in 0..(limit - PDF_MAGIC.size)) {
            for (j in PDF_MAGIC.indices) {
                if (bytes[i + j] != PDF_MAGIC[j]) continue@outer
            }
            return true
        }
        return false
    }

    /** True if [file] contains a PDF header (`%PDF-`) within its first 1024 bytes. */
    fun isPdfHeader(file: File): Boolean {
        if (!file.isFile) return false
        return try {
            val buf = ByteArray(1024)
            val n = FileInputStream(file).use { it.read(buf) }
            if (n < PDF_MAGIC.size) false else isPdfHeader(if (n == buf.size) buf else buf.copyOf(n))
        } catch (_: IOException) {
            false
        }
    }

    /** Streaming SHA-256 of [file] in 64 KiB chunks (never holds the file in memory). */
    @Throws(IOException::class)
    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return LezChunk.hexEncode(md.digest())
    }

    // ---- Content-addressed PDF disk cache (200 MB LRU eviction) ----

    /**
     * Verified PDF cache keyed strictly by lowercase 64-hex SHA-256 (`<sha256>.pdf`).
     * Re-hashes from disk on every read and deletes corrupted files immediately.
     * Evicts oldest `.pdf` files whenever total cached bytes exceed [maxBytes] (default 200 MiB).
     */
    class PdfCache(
        val dir: File,
        val maxBytes: Long = MAX_CACHE_BYTES,
    ) {
        private val lock = Any()

        fun getVerified(expectedSha256: String, expectedSize: Long? = null): File? {
            if (!LnsUrl.isValidSha256(expectedSha256)) return null
            val key = expectedSha256.lowercase(Locale.ROOT)
            val file = safePdfFile(key) ?: return null
            synchronized(lock) {
                if (!file.isFile) return null
                if (expectedSize != null && file.length() != expectedSize) {
                    file.delete()
                    return null
                }
                return try {
                    val actual = sha256File(file)
                    if (MessageDigest.isEqual(
                            key.toByteArray(StandardCharsets.US_ASCII),
                            actual.toByteArray(StandardCharsets.US_ASCII),
                        ) && isPdfHeader(file)
                    ) {
                        file.setLastModified(System.currentTimeMillis())
                        file
                    } else {
                        file.delete()
                        null
                    }
                } catch (_: Exception) {
                    file.delete()
                    null
                }
            }
        }

        /** Moves an already-verified temporary file into `<sha256>.pdf` and evicts old files beyond [maxBytes]. */
        @Throws(IOException::class)
        fun putVerifiedFromTemp(tempFile: File, expectedSha256: String, keepFile: File? = null): File {
            if (!LnsUrl.isValidSha256(expectedSha256)) {
                tempFile.delete()
                throw IllegalArgumentException("Invalid file hash.")
            }
            val key = expectedSha256.lowercase(Locale.ROOT)
            val target = safePdfFile(key) ?: run {
                tempFile.delete()
                throw IOException("Invalid cache path.")
            }
            synchronized(lock) {
                dir.mkdirs()
                if (target.exists()) target.delete()
                if (!tempFile.renameTo(target)) {
                    FileInputStream(tempFile).use { input ->
                        FileOutputStream(target).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    tempFile.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                evictIfNeededLocked(keepFile ?: target)
                return target
            }
        }

        /** Writes already-verified in-memory PDF bytes (e.g. a small single-file PDF) to the cache. */
        @Throws(IOException::class)
        fun putVerifiedBytes(bytes: ByteArray, expectedSha256: String): File {
            if (LnsVerifier.verifyBytes(bytes, expectedSha256) !is LnsVerifier.HashCheck.Ok) {
                throw IllegalArgumentException("Refusing to cache unverified PDF bytes.")
            }
            dir.mkdirs()
            val tmp = File(dir, "mem-${System.nanoTime()}.part")
            try {
                tmp.writeBytes(bytes)
                return putVerifiedFromTemp(tmp, expectedSha256)
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }

        fun evictIfNeeded(keepFile: File? = null) {
            synchronized(lock) {
                evictIfNeededLocked(keepFile)
            }
        }

        /** Removes leftover `.part` or `.media` temporary files from interrupted downloads. */
        fun cleanStaleParts() {
            synchronized(lock) {
                if (!dir.isDirectory) return
                dir.listFiles { f -> f.isFile && (f.name.endsWith(".part") || f.name.endsWith(".media")) }
                    ?.forEach { it.delete() }
            }
        }

        private fun evictIfNeededLocked(keepFile: File?) {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".pdf") } ?: return
            var total = files.sumOf { it.length() }
            if (total <= maxBytes) return
            files.sortBy { it.lastModified() }
            val keepPath = try { keepFile?.canonicalPath } catch (_: Exception) { null }
            for (f in files) {
                if (total <= maxBytes) break
                val fPath = try { f.canonicalPath } catch (_: Exception) { null }
                if (keepPath != null && fPath == keepPath) continue
                val len = f.length()
                if (f.delete()) total -= len
            }
        }

        private fun safePdfFile(sha256: String): File? {
            if (!LnsUrl.isValidSha256(sha256)) return null
            val f = File(dir, "$sha256.pdf")
            val dirCanon = try { dir.canonicalPath } catch (_: Exception) { return null }
            val fileCanon = try { f.canonicalPath } catch (_: Exception) { return null }
            if (!fileCanon.startsWith(dirCanon + File.separator)) return null
            return f
        }
    }

    // ---- End-to-end verified streamed PDF downloads ----

    sealed class PdfDownload {
        data class Ok(
            val file: File,
            val size: Long,
            val sha256: String,
            val title: String,
            val sourceLabel: String,
            val fromCache: Boolean,
        ) : PdfDownload()
        data class TooBig(val size: Long?, val maxBytes: Long) : PdfDownload()
        data class Unverified(val message: String) : PdfDownload()
        object NotFound : PdfDownload()
        data class Error(val message: String) : PdfDownload()
        object Cancelled : PdfDownload()
    }

    /**
     * Fetches and verifies a ChunkTech PDF ([cid]) directly into [cache], checking the 64 MiB cap
     * and optional parent pins ([expectedSha256], [expectedSize]) before downloading pieces.
     *
     * [beforeDownload] is invoked ONLY on a cache miss, with the exact verified file size, so the
     * caller can prompt on mobile data before downloading pieces (returning false cancels cleanly).
     */
    fun downloadLezPdf(
        cid: String,
        fetcher: LezChunk.TransactionFetcher,
        cache: PdfCache,
        allowedProgramIds: List<String> = emptyList(),
        expectedSha256: String? = null,
        expectedSize: Long? = null,
        titleHint: String? = null,
        maxFileBytes: Long = VIEWER_MAX_BYTES,
        maxPieces: Int = VIEWER_MAX_PIECES,
        parallelism: Int = LezChunk.FETCH_PARALLELISM,
        beforeDownload: (sizeBytes: Long) -> Boolean = { true },
        progress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): PdfDownload {
        if (cancelled()) return PdfDownload.Cancelled
        val manifestHashHex = LezChunk.hashFromCid(cid)
            ?: return PdfDownload.Unverified("This PDF address is not valid.")
        if (expectedSha256 != null && !LnsUrl.isValidSha256(expectedSha256)) {
            return PdfDownload.Unverified("This PDF has an invalid hash in the site's record.")
        }

        val manifestInfo = when (val mRes = LezChunk.fetchManifest(manifestHashHex, fetcher, allowedProgramIds)) {
            is LezChunk.ManifestResult.Ok -> mRes.info
            is LezChunk.ManifestResult.NotFound -> return PdfDownload.NotFound
            is LezChunk.ManifestResult.Unverified -> return PdfDownload.Unverified("This PDF could not be checked against its record.")
            is LezChunk.ManifestResult.Error -> return PdfDownload.Error(mRes.message)
        }
        val manifest = manifestInfo.manifest

        if (manifest.totalSize > maxFileBytes || manifest.originalSize > maxFileBytes || manifest.total > maxPieces) {
            return PdfDownload.TooBig(maxOf(manifest.totalSize, manifest.originalSize), maxFileBytes)
        }

        val fileShaHex = LezChunk.hexEncode(manifest.fileSha256)
        if (expectedSha256 != null) {
            val expLower = expectedSha256.lowercase(Locale.ROOT)
            if (!MessageDigest.isEqual(
                    expLower.toByteArray(StandardCharsets.US_ASCII),
                    fileShaHex.toByteArray(StandardCharsets.US_ASCII),
                )
            ) {
                return PdfDownload.Unverified("This PDF doesn't match the hash in the site's record.")
            }
        }
        if (expectedSize != null && manifest.originalSize != expectedSize) {
            return PdfDownload.Unverified("This PDF's size doesn't match the site's record.")
        }

        val resolvedTitle = titleHint?.takeIf { it.isNotBlank() && it != "PDF" }
            ?: fallbackTitleFor(PdfTarget.LezCid(cid), manifest.filename)

        cache.getVerified(fileShaHex, manifest.originalSize)?.let { cached ->
            return PdfDownload.Ok(
                file = cached,
                size = manifest.originalSize,
                sha256 = fileShaHex,
                title = resolvedTitle,
                sourceLabel = "LEZ (cached)",
                fromCache = true,
            )
        }

        if (cancelled()) return PdfDownload.Cancelled
        if (!beforeDownload(manifest.originalSize)) return PdfDownload.Cancelled
        if (cancelled()) return PdfDownload.Cancelled

        cache.dir.mkdirs()
        val tempFile = File(cache.dir, "dl-${System.nanoTime()}.part")
        return try {
            when (
                val res = LezChunk.fetchAndVerifyToFile(
                    manifestHashHex = manifestHashHex,
                    fetcher = fetcher,
                    destFile = tempFile,
                    allowedProgramIds = allowedProgramIds,
                    maxFileBytes = maxFileBytes,
                    maxPieces = maxPieces,
                    parallelism = parallelism,
                    preVerifiedManifest = manifestInfo,
                    onProgress = progress,
                    cancelled = cancelled,
                )
            ) {
                is LezChunk.FileFetchResult.Ok -> {
                    if (!isPdfHeader(tempFile)) {
                        tempFile.delete()
                        return PdfDownload.Unverified("This file is not a valid PDF.")
                    }
                    val cached = try {
                        cache.putVerifiedFromTemp(tempFile, fileShaHex)
                    } catch (e: IOException) {
                        tempFile.delete()
                        return PdfDownload.Error(e.message ?: "Could not save the PDF to cache.")
                    }
                    PdfDownload.Ok(
                        file = cached,
                        size = manifest.originalSize,
                        sha256 = fileShaHex,
                        title = resolvedTitle,
                        sourceLabel = "LEZ",
                        fromCache = false,
                    )
                }
                is LezChunk.FileFetchResult.NotFound -> PdfDownload.NotFound
                is LezChunk.FileFetchResult.Unverified -> PdfDownload.Unverified("This PDF doesn't match the hash in its record.")
                is LezChunk.FileFetchResult.Error -> PdfDownload.Error(res.message)
                LezChunk.FileFetchResult.Cancelled -> PdfDownload.Cancelled
            }
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /**
     * Fetches and verifies a non-ChunkTech (Storage / gateway) PDF from a site's verified tree into [cache],
     * streaming to disk under the 64 MiB viewer cap and checking both SHA-256 and the `%PDF-` header.
     */
    fun downloadSiteStoragePdf(
        siteName: String,
        ref: LnsVerifier.FileRef,
        sources: List<LnsVerifier.ByteSource>,
        cache: PdfCache,
        titleHint: String? = null,
        sizeHint: Long? = null,
        maxFileBytes: Long = VIEWER_MAX_BYTES,
        beforeDownload: (sizeBytes: Long?) -> Boolean = { true },
        progress: (downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): PdfDownload {
        if (cancelled()) return PdfDownload.Cancelled
        val sha = ref.sha256
        if (sha == null || !LnsUrl.isValidSha256(sha)) {
            return PdfDownload.Unverified("This PDF has no hash in the site's record.")
        }
        val shaLower = sha.lowercase(Locale.ROOT)
        val knownSize = ref.size ?: sizeHint
        if (knownSize != null && knownSize > maxFileBytes) {
            return PdfDownload.TooBig(knownSize, maxFileBytes)
        }
        val resolvedTitle = titleHint?.takeIf { it.isNotBlank() && it != "PDF" }
            ?: fallbackTitleFor(PdfTarget.SiteFile(ref.sitePath))

        cache.getVerified(shaLower, ref.size)?.let { cached ->
            return PdfDownload.Ok(
                file = cached,
                size = cached.length(),
                sha256 = shaLower,
                title = resolvedTitle,
                sourceLabel = "Cache",
                fromCache = true,
            )
        }

        if (cancelled()) return PdfDownload.Cancelled
        if (!beforeDownload(knownSize)) return PdfDownload.Cancelled
        if (cancelled()) return PdfDownload.Cancelled

        val stem = "pdf-${System.nanoTime()}"
        return when (
            val dl = LnsMedia.downloadVerified(
                name = siteName,
                cid = ref.cid,
                sha256 = shaLower,
                pinnedSize = ref.size,
                capBytes = maxFileBytes,
                sources = sources,
                dir = cache.dir,
                stem = stem,
                progress = progress,
                cancelled = cancelled,
            )
        ) {
            is LnsMedia.Download.Ok -> {
                if (!isPdfHeader(dl.file)) {
                    dl.file.delete()
                    return PdfDownload.Unverified("This file is not a valid PDF.")
                }
                val cached = try {
                    cache.putVerifiedFromTemp(dl.file, shaLower)
                } catch (e: IOException) {
                    dl.file.delete()
                    return PdfDownload.Error(e.message ?: "Could not save the PDF to cache.")
                }
                PdfDownload.Ok(
                    file = cached,
                    size = dl.size,
                    sha256 = shaLower,
                    title = resolvedTitle,
                    sourceLabel = dl.sourceLabel,
                    fromCache = false,
                )
            }
            is LnsMedia.Download.TooBig -> PdfDownload.TooBig(knownSize, dl.capBytes)
            LnsMedia.Download.GatewayTooBig ->
                PdfDownload.Error("The public gateway doesn't serve files this big. Your own Storage node can (Browser settings).")
            is LnsMedia.Download.Unverified -> PdfDownload.Unverified("This PDF doesn't match the hash in the site's record.")
            LnsMedia.Download.NotFound -> PdfDownload.NotFound
            is LnsMedia.Download.Error -> PdfDownload.Error(dl.message)
            LnsMedia.Download.Cancelled -> PdfDownload.Cancelled
        }
    }
}

/** Pure geometry, scroll clamping, pinch-zoom, lazy render priority, and page-counter math for the PDF viewer. */
object PdfViewerMath {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 4f

    data class PageBox(
        val index: Int,
        val baseWidth: Int,
        val baseHeight: Int,
        val baseTop: Int,
    ) {
        val baseBottom: Int get() = baseTop + baseHeight
    }

    data class Layout(
        val boxes: List<PageBox>,
        val padPx: Int,
        val totalBaseHeight: Int,
        val viewWidth: Int,
    )

    fun layoutPages(
        pageDims: List<Pair<Int, Int>>,
        viewWidth: Int,
        padPx: Int,
        gapPx: Int,
    ): Layout {
        if (pageDims.isEmpty() || viewWidth <= 0) {
            return Layout(emptyList(), padPx, 0, viewWidth.coerceAtLeast(0))
        }
        val contentW = (viewWidth - 2 * padPx).coerceAtLeast(1)
        val boxes = ArrayList<PageBox>(pageDims.size)
        var y = padPx
        for (i in pageDims.indices) {
            val (pw, ph) = pageDims[i]
            val safeW = pw.coerceAtLeast(1)
            val safeH = ph.coerceAtLeast(1)
            val h = ((contentW.toLong() * safeH.toLong()) / safeW.toLong()).toInt().coerceAtLeast(1)
            boxes.add(PageBox(i, contentW, h, y))
            y += h + if (i < pageDims.lastIndex) gapPx else padPx
        }
        return Layout(boxes, padPx, y, viewWidth)
    }

    fun maxScrollX(layout: Layout, scale: Float, viewWidth: Int): Float =
        maxOf(0f, layout.viewWidth * scale - viewWidth)

    fun maxScrollY(layout: Layout, scale: Float, viewHeight: Int): Float =
        maxOf(0f, layout.totalBaseHeight * scale - viewHeight)

    fun clampScroll(
        layout: Layout,
        scale: Float,
        viewWidth: Int,
        viewHeight: Int,
        scrollX: Float,
        scrollY: Float,
    ): Pair<Float, Float> {
        val sx = scrollX.coerceIn(0f, maxScrollX(layout, scale, viewWidth))
        val sy = scrollY.coerceIn(0f, maxScrollY(layout, scale, viewHeight))
        return sx to sy
    }

    /** Keeps the content point under `(focusX, focusY)` pinned when zooming from [oldScale] to [newScale]. */
    fun zoomAroundFocus(
        layout: Layout,
        oldScale: Float,
        newScale: Float,
        scrollX: Float,
        scrollY: Float,
        focusX: Float,
        focusY: Float,
        viewWidth: Int,
        viewHeight: Int,
    ): Pair<Float, Float> {
        val ratio = newScale / oldScale.coerceAtLeast(0.01f)
        val nextX = (scrollX + focusX) * ratio - focusX
        val nextY = (scrollY + focusY) * ratio - focusY
        return clampScroll(layout, newScale, viewWidth, viewHeight, nextX, nextY)
    }

    /** Inclusive range of pages intersecting the viewport (or empty if no pages). */
    fun visiblePageRange(layout: Layout, scale: Float, scrollY: Float, viewHeight: Int): IntRange {
        if (layout.boxes.isEmpty() || viewHeight <= 0) return IntRange.EMPTY
        val safeScale = scale.coerceAtLeast(0.01f)
        val docTop = scrollY / safeScale
        val docBottom = (scrollY + viewHeight) / safeScale
        var first = -1
        var last = -1
        for (b in layout.boxes) {
            if (b.baseBottom >= docTop && b.baseTop <= docBottom) {
                if (first < 0) first = b.index
                last = b.index
            } else if (first >= 0) {
                break
            }
        }
        return if (first >= 0) first..last else IntRange.EMPTY
    }

    /** Pages to render lazily: visible pages first, then [buffer] adjacent pages above/below. */
    fun renderOrder(layout: Layout, scale: Float, scrollY: Float, viewHeight: Int, buffer: Int = 1): List<Int> {
        val vis = visiblePageRange(layout, scale, scrollY, viewHeight)
        if (vis.isEmpty()) return emptyList()
        val out = ArrayList<Int>(vis.last - vis.first + 1 + buffer * 2)
        for (i in vis) out.add(i)
        for (d in 1..buffer) {
            val next = vis.last + d
            if (next < layout.boxes.size) out.add(next)
            val prev = vis.first - d
            if (prev >= 0) out.add(prev)
        }
        return out
    }

    /** 0-based page index closest to the vertical center of the viewport. */
    fun currentPageIndex(layout: Layout, scale: Float, scrollY: Float, viewHeight: Int): Int {
        if (layout.boxes.isEmpty()) return 0
        val centerY = (scrollY + viewHeight * 0.5f) / scale.coerceAtLeast(0.01f)
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (b in layout.boxes) {
            if (centerY >= b.baseTop && centerY <= b.baseBottom) return b.index
            val dist = if (centerY < b.baseTop) b.baseTop - centerY else centerY - b.baseBottom
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = b.index
            }
        }
        return bestIdx
    }

    /** Formats the 1-based page counter, e.g. "3 / 40". */
    fun pageCounterText(pageIndex: Int, pageCount: Int): String {
        if (pageCount <= 0) return ""
        val shown = (pageIndex + 1).coerceIn(1, pageCount)
        return "$shown / $pageCount"
    }

    /** Computes capped bitmap pixel dimensions for one page so rendering stays within memory limits. */
    fun targetBitmapSize(
        baseWidth: Int,
        baseHeight: Int,
        scale: Float,
        maxWidthPx: Int = 2048,
        maxHeightPx: Int = 4096,
    ): Pair<Int, Int> {
        val renderScale = scale.coerceIn(1f, 2.5f)
        var w = (baseWidth * renderScale).toInt().coerceAtLeast(1)
        var h = (baseHeight * renderScale).toInt().coerceAtLeast(1)
        if (w > maxWidthPx) {
            val f = maxWidthPx.toFloat() / w.toFloat()
            w = maxWidthPx
            h = (h * f).toInt().coerceAtLeast(1)
        }
        if (h > maxHeightPx) {
            val f = maxHeightPx.toFloat() / h.toFloat()
            h = maxHeightPx
            w = (w * f).toInt().coerceAtLeast(1)
        }
        return w to h
    }
}
