package io.github.jefdiesel.logosnode

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Video and audio in the LNS Browser (Android). The rules (approved 2026-11-28):
 *
 * - **Same-site files only.** A `<video>`/`<audio>` `src` (or, without one, a `<source src>`) must name a file of the
 *   site being shown. Anything else (another origin, `data:`, `blob:`, `cid://`, `lns://`) is not loaded, and the page
 *   says so in one line where the player would be.
 * - **Tap to play.** Every element is rebuilt from scratch with `controls` and `preload="none"`; `autoplay` (muted or
 *   not), `<track>` and every other attribute or child are dropped, so nothing is downloaded until the person taps play.
 * - **A size cap**, 50 MB per file unless Settings > Browser says otherwise (0 turns video and audio off). The size is
 *   shown under the player before playing; a file known to be bigger gets a line instead of a player, and a download is
 *   cut off the moment it passes the cap. On a metered network the browser asks before downloading more than 10 MB.
 * - **The phone's own decoders.** Playback is the WebView's own player; the app adds no media library.
 * - **Only checked bytes play.** On the tap the file is downloaded in full to a temporary file, hashed, and handed to the
 *   player (with byte ranges, so seeking works) only if its SHA-256 matches the hash pinned for it in the site's tree.
 *
 * The player's address is `https://lns-site.invalid/.lns-media/<token>/<file>`, where the token is random for each page
 * view, so a page cannot name it in an `<img>`, a stylesheet or another tag to start a download without a tap.
 */
object LnsMedia {
    const val MB = 1_000_000L
    const val DEFAULT_CAP_MB = 50
    const val MAX_CAP_MB = 200
    val CAP_CHOICES_MB = listOf(0, 10, 25, 50, 100, 200)
    const val ASK_ON_METERED_OVER_BYTES = 10L * MB
    const val MAX_MEDIA_PER_PAGE = 16
    const val PATH_PREFIX = "/.lns-media/"

    private val TOKEN_RE = Regex("^[0-9a-f]{32}$")
    private val FILE_SEGMENT_RE = Regex("^[A-Za-z0-9._-]{1,100}$")
    private val random = SecureRandom()

    enum class Kind(val tag: String, val word: String) {
        VIDEO("video", "Video"),
        AUDIO("audio", "Audio"),
    }

    private val MEDIA_MIME = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "webm" to "video/webm",
        "ogv" to "video/ogg",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "oga" to "audio/ogg",
        "ogg" to "audio/ogg",
        "opus" to "audio/ogg",
        "wav" to "audio/wav",
        "flac" to "audio/flac",
    )

    private val MIME_TO_EXT = mapOf(
        "video/mp4" to "mp4",
        "video/webm" to "webm",
        "video/ogg" to "ogv",
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/aac" to "aac",
        "audio/ogg" to "ogg",
        "audio/wav" to "wav",
        "audio/flac" to "flac",
    )

    private fun ext(path: String): String =
        path.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

    /** The media type of a video or audio file, by extension only; null for any other file. */
    fun mimeForMediaPath(path: String): String? = MEDIA_MIME[ext(path)]

    fun isMediaPath(path: String): Boolean = mimeForMediaPath(path) != null

    /** True for a video or audio MIME type this browser plays via [LnsMedia]. */
    fun isMediaMime(mime: String): Boolean = MIME_TO_EXT.containsKey(mime.substringBefore(';').trim().lowercase(Locale.ROOT))

    /** [Kind.VIDEO] or [Kind.AUDIO] for a supported media MIME type, or null otherwise. */
    fun kindForMime(mime: String): Kind? {
        val norm = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (!MIME_TO_EXT.containsKey(norm)) return null
        return if (norm.startsWith("audio/")) Kind.AUDIO else Kind.VIDEO
    }

    /** A safe synthetic site path (e.g. `/clip.mp4`) for a standalone verified media file so it reuses [rewrite]. */
    fun syntheticPathForMime(mime: String, filenameHint: String? = null): String? {
        val norm = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        val defaultExt = MIME_TO_EXT[norm] ?: return null
        val cleaned = filenameHint?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.map { if ((it.isLetterOrDigit() && it.code < 128) || it == '.' || it == '-' || it == '_') it else '_' }
            ?.joinToString("")?.trim('.')?.take(80).orEmpty()
        val candidate = if (cleaned.isNotEmpty() && isMediaPath("/$cleaned")) cleaned else "media.$defaultExt"
        return "/$candidate"
    }

    private val POSTER_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp")

    /** The cap in bytes for a setting in MB (0 = video and audio off). */
    fun capBytes(capMb: Int): Long = capMb.coerceIn(0, MAX_CAP_MB).toLong() * MB

    // ---- the page: finding and rebuilding <video> and <audio> ----

    /** One `<video>`/`<audio>` element of a page: its same-site file, or why it can't be played. */
    data class Element(
        val kind: Kind,
        val attrs: Map<String, String>,
        val sitePath: String?,
        val refusal: String?,
    )

    /** What the page shows for one media file. */
    sealed class Plan {
        /** A player; the file is downloaded and checked on the tap. [size] is a hint (unchecked) or the pinned size. */
        data class Playable(val token: String, val mime: String, val size: Long?, val capBytes: Long) : Plan()
        data class TooBig(val size: Long, val capBytes: Long) : Plan()
        object GatewayTooBig : Plan()
        data class Refused(val reason: String) : Plan()
    }

    private val ELEMENT_RE = Regex(
        """<\s*(video|audio)\b([^>]*)>(.*?)<\s*/\s*\1\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val SOURCE_RE = Regex("""<\s*source\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val STRAY_RE = Regex("""<\s*/?\s*(video|audio|source|track)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ATTR_RE = Regex("""([^\s"'<>/=]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""")
    private val SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val DIMENSION_RE = Regex("^[0-9]{1,4}$")

    /** A tag's attributes, names lowercased; a repeated attribute keeps its first value, as HTML does. */
    fun parseAttributes(attrText: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in ATTR_RE.findAll(attrText)) {
            val name = m.groupValues[1].lowercase(Locale.ROOT)
            if (out.containsKey(name)) continue
            val raw = when {
                m.groups[2] != null -> m.groupValues[2]
                m.groups[3] != null -> m.groupValues[3]
                m.groups[4] != null -> m.groupValues[4]
                else -> ""
            }
            out[name] = decodeEntities(raw)
        }
        return out
    }

    /**
     * The site path a media `src` (or `poster`) names, resolved against the page's own path, or null when it is not a
     * plain path of this site: any scheme (`https:`, `http:`, `data:`, `blob:`, `cid:`, `lns:`, `file:`, ...),
     * `//host/...`, and control or direction characters are refused. `https://lns-site.invalid/...`, the page's own
     * synthetic origin, counts as this site.
     */
    fun resolveSameSite(rawSrc: String, pageSitePath: String): String? {
        val src = rawSrc.trim()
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
        if (norm.path.startsWith(PATH_PREFIX) || norm.path == PATH_PREFIX.trimEnd('/')) return null
        if (norm.segments.any { !LnsLinks.isValidSegmentName(it) }) return null
        return norm.path
    }

    private fun elementOf(m: MatchResult, pageSitePath: String): Element {
        val kind = if (m.groupValues[1].equals("audio", ignoreCase = true)) Kind.AUDIO else Kind.VIDEO
        val attrs = parseAttributes(m.groupValues[2])
        // As in HTML: with a src attribute the <source> children are ignored; without one, the first usable <source>.
        val candidates = ArrayList<String>()
        val src = attrs["src"]
        if (src != null) {
            candidates.add(src)
        } else {
            for (s in SOURCE_RE.findAll(m.groupValues[3])) {
                parseAttributes(s.groupValues[1])["src"]?.let { candidates.add(it) }
            }
        }
        if (candidates.isEmpty()) return Element(kind, attrs, null, "it names no file")
        var reason: String? = null
        for (c in candidates) {
            val p = resolveSameSite(c, pageSitePath)
            if (p == null) {
                if (reason == null) reason = "it is not a file of this site"
                continue
            }
            if (!isMediaPath(p)) {
                if (reason == null) reason = "it is not a video or audio file this browser plays"
                continue
            }
            return Element(kind, attrs, p, null)
        }
        return Element(kind, attrs, null, reason)
    }

    /** Every `<video>`/`<audio>` element of [html], in order (the activity looks their files up before the page shows). */
    fun scan(html: String, pageSitePath: String): List<Element> =
        ELEMENT_RE.findAll(html).map { elementOf(it, pageSitePath) }.toList()

    /**
     * [html] with every `<video>`/`<audio>` element rebuilt: a player for a [Plan.Playable] file and one plain line for
     * everything else. Stray `<video>`, `<audio>`, `<source>` and `<track>` tags (unclosed, or outside a player) are
     * removed. A file with no plan (none was made for it) is not loaded.
     */
    fun rewrite(html: String, pageSitePath: String, plans: Map<String, Plan>): String {
        // Stray tags are removed from the page's own markup only, never from the players written here. Each becomes a
        // space, not nothing, so the text around it can't join into a new tag (`<vid<video>eo autoplay>`).
        val out = StringBuilder(html.length + 256)
        var last = 0
        for (m in ELEMENT_RE.findAll(html)) {
            out.append(STRAY_RE.replace(html.substring(last, m.range.first), " "))
            val el = elementOf(m, pageSitePath)
            val plan = if (el.sitePath == null) {
                Plan.Refused(el.refusal ?: "it is not a file of this site")
            } else {
                plans[el.sitePath] ?: Plan.Refused("it could not be checked")
            }
            out.append(render(el, plan, pageSitePath))
            last = m.range.last + 1
        }
        out.append(STRAY_RE.replace(html.substring(last), " "))
        return out.toString()
    }

    private fun render(el: Element, plan: Plan, pageSitePath: String): String {
        val sb = StringBuilder(256)
        sb.append("<div class=\"lns-media\" style=\"margin:12px 0;max-width:100%\">")
        if (plan is Plan.Playable && el.sitePath != null) {
            val tag = el.kind.tag
            sb.append('<').append(tag).append(" controls preload=\"none\" controlslist=\"nodownload\"")
            if (el.kind == Kind.VIDEO) sb.append(" playsinline")
            sb.append(" src=\"").append(escapeAttr(tokenPath(plan.token, el.sitePath))).append('"')
            val a = el.attrs
            for (k in listOf("width", "height")) {
                a[k]?.trim()?.takeIf { DIMENSION_RE.matches(it) }?.let { sb.append(' ').append(k).append("=\"").append(it).append('"') }
            }
            if (a.containsKey("loop")) sb.append(" loop")
            if (a.containsKey("muted")) sb.append(" muted")
            if (el.kind == Kind.VIDEO) {
                a["poster"]?.let { resolveSameSite(it, pageSitePath) }
                    ?.takeIf { ext(it) in POSTER_EXTS }
                    ?.let { sb.append(" poster=\"").append(escapeAttr(it)).append('"') }
            }
            for (k in listOf("id", "class", "title", "aria-label")) {
                a[k]?.let { sb.append(' ').append(k).append("=\"").append(escapeAttr(it.take(200))).append('"') }
            }
            val style = a["style"]?.take(2000)
            sb.append(" style=\"").append(escapeAttr(style ?: "max-width:100%;height:auto")).append('"')
            sb.append("></").append(tag).append('>')
        }
        sb.append("<p class=\"lns-media-note\" style=\"margin:4px 0 0;font-size:0.9em\">")
        sb.append(LnsHtmlSanitizer.escapeHtml(noteFor(el.kind, plan)))
        sb.append("</p></div>")
        return sb.toString()
    }

    /** The line shown under a player, or instead of one. */
    fun noteFor(kind: Kind, plan: Plan): String = when (plan) {
        is Plan.Playable -> {
            val size = plan.size?.let { formatSize(it) } ?: "size not known (up to ${formatSize(plan.capBytes)})"
            "${kind.word}, $size. Tap play to download it; it is checked against the site's hash before it plays."
        }
        is Plan.TooBig ->
            "${kind.word} not loaded: it is ${formatSize(plan.size)}, over this browser's ${formatSize(plan.capBytes)} limit (Settings > Browser)."
        Plan.GatewayTooBig ->
            "${kind.word} not loaded: the public gateway doesn't serve files this big. Your own Storage node can (Settings > Browser)."
        is Plan.Refused -> "${kind.word} not loaded: ${plan.reason}."
    }

    /** Sizes in decimal units, as the cap is: 950 KB, 2.1 MB, 48 MB. */
    fun formatSize(bytes: Long): String = when {
        bytes < MB -> "${maxOf(1L, (bytes + 999) / 1000)} KB"
        bytes < 10 * MB -> String.format(Locale.ROOT, "%.1f MB", bytes / MB.toDouble()).replace(".0 MB", " MB")
        else -> "${(bytes + MB / 2) / MB} MB"
    }

    /** The plan for one file, from what is known before the page shows. */
    fun planFor(mime: String, size: Long?, capBytes: Long, gatewayTooBig: Boolean, token: String): Plan = when {
        capBytes <= 0 -> Plan.Refused("video and audio are off in Settings > Browser")
        size != null && size > capBytes -> Plan.TooBig(size, capBytes)
        size == null && gatewayTooBig -> Plan.GatewayTooBig
        else -> Plan.Playable(token, mime, size, capBytes)
    }

    // ---- the player's address ----

    fun newToken(): String {
        val b = ByteArray(16)
        random.nextBytes(b)
        return b.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
    }

    /** `/.lns-media/<token>/<file name>`: the name is only there to help the player; the token is what is looked up. */
    fun tokenPath(token: String, sitePath: String): String {
        val name = sitePath.substringAfterLast('/').map { if (it.isLetterOrDigit() && it.code < 128 || it == '.' || it == '-' || it == '_') it else '_' }
            .joinToString("").take(100).ifEmpty { "media" }
        return "$PATH_PREFIX$token/$name"
    }

    /** The token of a player request (`https://lns-site.invalid/.lns-media/<token>/<file>`), or null for any other URL. */
    fun tokenFromUrl(url: String): String? {
        val t = url.trim()
        if (t.isEmpty() || LnsUrl.hasControlOrBidi(t)) return null
        val uri = try { URI(t) } catch (_: Exception) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.userInfo != null || uri.port != -1 || !uri.host.equals(LnsLinkPolicy.SITE_HOST, ignoreCase = true)) return null
        val path = uri.rawPath ?: return null
        if (!path.startsWith(PATH_PREFIX)) return null
        val rest = path.substring(PATH_PREFIX.length).split('/')
        if (rest.size != 2) return null
        if (!TOKEN_RE.matches(rest[0]) || !FILE_SEGMENT_RE.matches(rest[1])) return null
        return rest[0]
    }

    /** True for a request with a `Range` header: the media player's, never an image's, a stylesheet's or a font's. */
    fun isRangeRequest(headers: Map<String, String>?): Boolean =
        headers?.keys?.any { it.equals("Range", ignoreCase = true) } == true

    fun header(headers: Map<String, String>?, name: String): String? =
        headers?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    // ---- byte ranges, served from the verified copy ----

    sealed class RangeAnswer {
        object Full : RangeAnswer()
        data class Partial(val start: Long, val end: Long) : RangeAnswer()
        object Unsatisfiable : RangeAnswer()
    }

    /** One `bytes=` range of a [total]-byte file (end inclusive); anything else is served whole. */
    fun parseRange(header: String?, total: Long): RangeAnswer {
        val h = header?.trim()?.lowercase(Locale.ROOT) ?: return RangeAnswer.Full
        if (total <= 0 || !h.startsWith("bytes=")) return RangeAnswer.Full
        val spec = h.substring(6).trim()
        if (spec.isEmpty() || spec.contains(',')) return RangeAnswer.Full
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeAnswer.Full
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        if ((a.isNotEmpty() && !a.all { it.isDigit() }) || (b.isNotEmpty() && !b.all { it.isDigit() })) return RangeAnswer.Full
        if (a.length > 18 || b.length > 18) return RangeAnswer.Full
        if (a.isEmpty()) {
            if (b.isEmpty()) return RangeAnswer.Full
            val n = b.toLong()
            if (n == 0L) return RangeAnswer.Unsatisfiable
            return RangeAnswer.Partial(maxOf(0L, total - n), total - 1)
        }
        val start = a.toLong()
        if (start >= total) return RangeAnswer.Unsatisfiable
        val end = if (b.isEmpty()) total - 1 else minOf(b.toLong(), total - 1)
        if (end < start) return RangeAnswer.Full
        return RangeAnswer.Partial(start, end)
    }

    /** On a metered network, ask before a download over 10 MB, or of a size that isn't known. */
    fun needsMeteredConsent(metered: Boolean, size: Long?): Boolean =
        metered && (size == null || size > ASK_ON_METERED_OVER_BYTES)

    // ---- downloading and checking ----

    sealed class Download {
        data class Ok(val file: File, val size: Long, val sourceLabel: String) : Download()
        data class TooBig(val capBytes: Long) : Download()
        object GatewayTooBig : Download()
        data class Unverified(val message: String) : Download()
        object NotFound : Download()
        data class Error(val message: String) : Download()
        object Cancelled : Download()
    }

    /**
     * Downloads [cid] of [name]'s site from [sources] (in order) into `<dir>/<stem>.part`, hashing as it goes, and keeps
     * it (renamed to `<stem>.media`) only when its SHA-256 is [sha256] (and its length [pinnedSize], when the tree pins
     * one). A download passing [capBytes] is cut off and deleted, whatever size the source said. A source whose bytes
     * don't match is never used; the next one is tried.
     */
    fun downloadVerified(
        name: String,
        cid: String,
        sha256: String?,
        pinnedSize: Long?,
        capBytes: Long,
        sources: List<LnsVerifier.ByteSource>,
        dir: File,
        stem: String,
        progress: (Long, Long?) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): Download {
        val isLezChunk = LezChunk.hashFromCid(cid) != null
        if (sha256 != null && !LnsUrl.isValidSha256(sha256)) {
            return Download.Unverified("The site's tree pins no SHA-256 hash for this file.")
        }
        if (sha256 == null && !isLezChunk) {
            return Download.Unverified("The site's tree pins no SHA-256 hash for this file.")
        }
        if (capBytes <= 0) return Download.TooBig(capBytes)
        if (pinnedSize != null && pinnedSize > capBytes) return Download.TooBig(capBytes)
        // Route strictly by CID kind: lez-chunk CIDs go only to LEZ, never Storage or the gateway.
        val eligibleSources = sources.filter { it.isLezSource == isLezChunk }
        if (eligibleSources.isEmpty()) {
            return Download.Error(
                if (isLezChunk) {
                    "No LEZ RPC is available to fetch this file."
                } else {
                    "No Storage node or gateway is available to fetch this file."
                }
            )
        }
        dir.mkdirs()
        val expected = sha256?.lowercase(Locale.ROOT)
        val part = File(dir, "$stem.part")
        val done = File(dir, "$stem.media")
        var hashFailure: String? = null
        var tooBig = false
        var sourceTooBig = false
        var lastError: String? = null
        var sawNotFound = false

        for (src in eligibleSources) {
            if (cancelled()) return Download.Cancelled
            val stream = try {
                src.openStream(name, cid)
            } catch (e: LnsVerifier.BlobUnverifiedException) {
                hashFailure = e.message ?: "Refused from ${src.label}: verification failed."
                continue
            } catch (_: LnsVerifier.SourceTooLargeException) {
                sourceTooBig = true
                continue
            } catch (e: IOException) {
                lastError = "${src.label}: ${e.message ?: "could not connect"}"
                continue
            }
            if (stream == null) {
                sawNotFound = true
                continue
            }
            var outcome: Download? = null
            try {
                stream.use { s ->
                    val declared = s.length
                    if (declared != null && declared > capBytes) {
                        tooBig = true
                        return@use
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var n = 0L
                    var over = false
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled()) {
                                outcome = Download.Cancelled
                                break
                            }
                            val r = s.input.read(buf)
                            if (r < 0) break
                            n += r
                            if (n > capBytes) {
                                over = true
                                break
                            }
                            digest.update(buf, 0, r)
                            out.write(buf, 0, r)
                            progress(n, pinnedSize ?: declared)
                        }
                    }
                    if (outcome != null) return@use
                    if (over) {
                        tooBig = true
                        return@use
                    }
                    val actual = digest.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
                    val sizeOk = pinnedSize == null || n == pinnedSize
                    val hashOk = if (expected != null) {
                        MessageDigest.isEqual(
                            expected.toByteArray(StandardCharsets.US_ASCII),
                            actual.toByteArray(StandardCharsets.US_ASCII),
                        )
                    } else {
                        isLezChunk && src.isLezSource
                    }
                    if (sizeOk && hashOk) {
                        done.delete()
                        if (!part.renameTo(done)) throw IOException("could not keep the checked file")
                        outcome = Download.Ok(done, n, src.label)
                    } else {
                        hashFailure = "Refused from ${src.label}: " + if (!sizeOk) {
                            "its size ($n bytes) is not the size pinned in the site's tree ($pinnedSize bytes)."
                        } else {
                            "it doesn't match the SHA-256 hash pinned in the site's tree."
                        }
                    }
                }
            } catch (e: IOException) {
                lastError = "${src.label}: ${e.message ?: "the download stopped"}"
            } finally {
                if (outcome !is Download.Ok) part.delete()
            }
            outcome?.let { return it }
        }
        return when {
            hashFailure != null -> Download.Unverified(hashFailure!!)
            tooBig -> Download.TooBig(capBytes)
            sourceTooBig && lastError == null && !sawNotFound -> Download.GatewayTooBig
            lastError != null -> Download.Error("Could not download it ($lastError).")
            sawNotFound -> Download.NotFound
            sourceTooBig -> Download.GatewayTooBig
            else -> Download.Error("Could not download it.")
        }
    }

    // ---- small helpers ----

    private fun escapeAttr(s: String): String = LnsHtmlSanitizer.escapeHtml(s)

    private fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        val numeric = Regex("&#(x[0-9a-fA-F]{1,6}|[0-9]{1,7});")
        val withNumbers = numeric.replace(s) { m ->
            val v = m.groupValues[1]
            val cp = if (v.startsWith("x") || v.startsWith("X")) v.substring(1).toIntOrNull(16) else v.toIntOrNull()
            if (cp == null || cp <= 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) "" else String(Character.toChars(cp))
        }
        return withNumbers
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&colon;", ":")
            .replace("&sol;", "/")
            .replace("&amp;", "&")
    }
}
