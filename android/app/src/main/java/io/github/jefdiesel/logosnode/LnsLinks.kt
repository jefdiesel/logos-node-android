package io.github.jefdiesel.logosnode

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * `lns-links/1` folder-list parser, legacy v1 JSON manifest parser, site-record extraction,
 * and MIME/image safety helpers. Ported from lns-browser core (links.rs / logic.mjs / cache.rs).
 */
object LnsLinks {
    const val LINKS_HEADER = "# lns-links/1"
    const val MAX_LINKS_BYTES = 2 * 1024 * 1024       // 2 MiB
    const val MAX_LINKS_ENTRIES = 10_000
    const val MAX_LINKS_DEPTH = 32
    const val MAX_ONCHAIN_LINKS_BYTES = 10_240        // 10 KiB
    const val MAX_ONCHAIN_PAGE_BYTES = 81_920         // 80 KiB
    const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024    // 2 MiB
    const val MAX_FILE_BYTES = 16 * 1024 * 1024       // 16 MiB
    const val MAX_SEGMENT_BYTES = 255
    const val MAX_IMAGE_DIM = 4096
    const val MAX_IMAGE_PIXELS = 16L * 1024L * 1024L  // 16 MP

    data class SiteInfo(
        val name: String,
        val cid: String?,
        val cidSha256: String?,
        val cidType: String?,
        val gatewayOff: Boolean,
        val display: String?,
        val bio: String?,
        val chunkProgram: String? = null,
        val chunkError: String? = null,
    )

    data class LinksEntry(
        val name: String,
        val isDir: Boolean,
        val cid: String,
        val sha256: String?,
    )

    data class LinksList(
        val index: String,
        val title: String?,
        val entries: List<LinksEntry>,
        val byName: Map<String, LinksEntry>,
    )

    data class ManifestEntry(
        val path: String,
        val cid: String,
        val sha256: String?,
        val mime: String?,
        val size: Long?,
    )

    data class SiteManifest(
        val index: String,
        val title: String?,
        val files: Map<String, ManifestEntry>,
    )

    /**
     * Extracts LNS site fields from decrypted record texts.
     * Always binds [SiteInfo.name] to [requestedName] rather than any untrusted RPC-supplied field.
     */
    fun extractSiteInfo(requestedName: String, texts: Map<String, String>): SiteInfo {
        val rawCid = texts["cid"]?.trim().orEmpty()
        val strippedCid = stripCidPrefix(rawCid)
        val rawChunk = texts["chunk"]?.trim().orEmpty()
        val rawChunkProgram = texts["chunk.program"]?.trim().orEmpty()

        var validCid: String? = null
        var chunkProgram: String? = null
        var chunkError: String? = null

        val legacyFromCid = parseLegacyLezChunkHex(strippedCid)
        if (legacyFromCid != null) {
            validCid = LezChunk.cidFromHashHex(legacyFromCid)
        } else if (strippedCid.isNotEmpty() && LnsUrl.isValidCid(strippedCid)) {
            validCid = strippedCid
        } else if (rawChunk.isNotEmpty()) {
            // Map legacy `chunk` record (64-hex, `lezchunk:<hex>`, or lez-chunk CID) to a lez-chunk CID.
            val chunkHex = parseLegacyLezChunkHex(rawChunk)
                ?: rawChunk.takeIf { LnsUrl.isValidSha256(it) }?.lowercase()
                ?: LezChunk.hashFromCid(stripCidPrefix(rawChunk))
            if (chunkHex != null) {
                validCid = LezChunk.cidFromHashHex(chunkHex)
            } else {
                chunkError = "The LNS chunk record is not a valid 64-character hex handle."
            }
        }

        val rawSha = texts["cid.sha256"]?.trim().orEmpty()
        val validSha = rawSha.takeIf { LnsUrl.isValidSha256(it) }?.lowercase()

        val cidType = texts["cid.type"]?.trim()?.lowercase()?.takeIf { it in setOf("links", "manifest", "single") }
        val gatewayOff = texts["gateway"]?.trim()?.equals("off", ignoreCase = true) == true
        val display = texts["display"]?.let { LnsUrl.cleanDisplayText(it, 120) }?.ifEmpty { null }
        val bio = texts["bio"]?.let { LnsUrl.cleanDisplayText(it, 300) }?.ifEmpty { null }

        if (rawChunkProgram.isNotEmpty()) {
            if (LezChunk.isValidProgramId(rawChunkProgram)) {
                chunkProgram = rawChunkProgram
            } else if (chunkError == null) {
                chunkError = "The LNS chunk.program record is not a valid base58 LEZ program id."
            }
        }

        return SiteInfo(
            name = requestedName,
            cid = validCid,
            cidSha256 = validSha,
            cidType = cidType,
            gatewayOff = gatewayOff,
            display = display,
            bio = bio,
            chunkProgram = chunkProgram,
            chunkError = chunkError,
        )
    }

    private fun parseLegacyLezChunkHex(raw: String): String? {
        val lower = LnsUrl.lowercaseAscii(raw)
        val rest = when {
            lower.startsWith("lezchunk://") -> raw.substring(11).trim()
            lower.startsWith("lezchunk:") -> raw.substring(9).trim()
            else -> return null
        }
        return rest.takeIf { LnsUrl.isValidSha256(it) }?.lowercase()
    }

    private fun stripCidPrefix(raw: String): String {
        val lower = LnsUrl.lowercaseAscii(raw)
        return when {
            lower.startsWith("cid://") -> raw.substring(6).trim()
            lower.startsWith("cid=") -> raw.substring(4).trim()
            lower.startsWith("cid:") -> raw.substring(4).trim()
            else -> raw
        }
    }

    fun isLinksContentType(contentType: String?): Boolean {
        val base = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return false
        return base == "text/vnd.logos.lns-links"
    }

    fun isLinksListText(text: String): Boolean {
        val firstLine = text.removePrefix("\uFEFF").lineSequence().firstOrNull()?.trim() ?: return false
        return firstLine == LINKS_HEADER
    }

    fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("File is not valid UTF-8.")
        }
    }

    fun isValidSegmentName(segment: String): Boolean {
        if (segment.isEmpty() || segment == "." || segment == "..") return false
        if (segment.toByteArray(StandardCharsets.UTF_8).size > MAX_SEGMENT_BYTES) return false
        for (ch in segment) {
            if (ch.isWhitespace() || LnsUrl.isBidiOrControl(ch)) return false
            if (ch == '/' || ch == '\\' || ch == '?' || ch == '#' || ch == '<' || ch == '>' || ch == '"' || ch == '\'') {
                return false
            }
        }
        return true
    }

    /**
     * Parses an `lns-links/1` folder list strictly per the lns://web specification.
     * Throws [IllegalArgumentException] on any format violation.
     */
    fun parseLinksList(bytes: ByteArray): LinksList {
        if (bytes.size > MAX_LINKS_BYTES) {
            throw IllegalArgumentException("Folder list exceeds the 2 MiB size limit.")
        }
        val text = decodeStrictUtf8(bytes)
        for (ch in text) {
            if (ch != '\t' && ch != '\r' && ch != '\n' && LnsUrl.isBidiOrControl(ch)) {
                throw IllegalArgumentException("Folder list contains disallowed control or formatting characters.")
            }
        }

        val lines = text.split('\n')
        if (lines.isEmpty() || lines[0].trim() != LINKS_HEADER) {
            throw IllegalArgumentException("Folder list does not start with $LINKS_HEADER.")
        }

        var indexFile: String? = null
        var title: String? = null
        val entries = ArrayList<LinksEntry>()
        val byName = LinkedHashMap<String, LinksEntry>()

        for (i in 1 until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                val directive = line.substring(1).trim()
                if (directive.startsWith("index ") || directive.startsWith("index\t")) {
                    if (indexFile != null) {
                        throw IllegalArgumentException("Folder list declares more than one # index directive.")
                    }
                    val idxVal = directive.substring(5).trim()
                    if (!isValidSegmentName(idxVal)) {
                        throw IllegalArgumentException("Invalid # index filename in folder list.")
                    }
                    indexFile = idxVal
                } else if (directive.startsWith("title ") || directive.startsWith("title\t")) {
                    val cleaned = LnsUrl.cleanDisplayText(directive.substring(5), LnsUrl.MAX_DISPLAY_TEXT)
                    if (cleaned.isNotEmpty()) title = cleaned
                }
                continue
            }

            if (entries.size >= MAX_LINKS_ENTRIES) {
                throw IllegalArgumentException("Folder list has too many entries (limit $MAX_LINKS_ENTRIES).")
            }
            val tokens = line.split(Regex("\\s+"))
            if (tokens.size != 2 && tokens.size != 3) {
                throw IllegalArgumentException("Malformed entry on line ${i + 1} of folder list.")
            }
            val rawName = tokens[0]
            val isDir = rawName.endsWith("/")
            val segName = if (isDir) rawName.substring(0, rawName.length - 1) else rawName
            if (!isValidSegmentName(segName)) {
                throw IllegalArgumentException("Invalid filename '$segName' in folder list.")
            }
            if (byName.containsKey(segName)) {
                throw IllegalArgumentException("Duplicate entry '$segName' in folder list.")
            }
            val cid = tokens[1]
            if (!LnsUrl.isValidCid(cid)) {
                throw IllegalArgumentException("Invalid CID for '$segName' in folder list.")
            }
            val sha = if (tokens.size == 3) {
                val candidate = tokens[2]
                if (!LnsUrl.isValidSha256(candidate)) {
                    throw IllegalArgumentException("Invalid SHA-256 hash for '$segName' in folder list.")
                }
                candidate.lowercase()
            } else {
                null
            }
            val entry = LinksEntry(segName, isDir, cid, sha)
            entries.add(entry)
            byName[segName] = entry
        }

        return LinksList(
            index = indexFile ?: "index.html",
            title = title,
            entries = entries,
            byName = byName,
        )
    }

    /**
     * Parses a legacy v1 JSON `lns-site-manifest`.
     * Returns null if bytes are not JSON or not `kind == "lns-site-manifest"`.
     * Throws [IllegalArgumentException] if it declares `lns-site-manifest` but is malformed or missing hashes.
     */
    fun tryParseManifest(bytes: ByteArray): SiteManifest? {
        if (bytes.size > MAX_MANIFEST_BYTES) return null
        val text = try {
            decodeStrictUtf8(bytes).trim()
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (!text.startsWith("{")) return null
        val obj = try {
            JSONObject(text)
        } catch (_: Exception) {
            return null
        }
        if (obj.optString("kind", "") != "lns-site-manifest") return null
        if (obj.optInt("version", -1) != 1) {
            throw IllegalArgumentException("Unsupported manifest version.")
        }
        val filesObj = obj.optJSONObject("files")
            ?: throw IllegalArgumentException("Site manifest is missing its files table.")
        val rawIndex = obj.optString("index", "/index.html").ifBlank { "/index.html" }
        val indexNorm = LnsUrl.normalizeSitePath(rawIndex).path
        val title = obj.optString("title", "").let { LnsUrl.cleanDisplayText(it) }.ifEmpty { null }

        val files = LinkedHashMap<String, ManifestEntry>()
        val keys = filesObj.keys()
        var count = 0
        while (keys.hasNext()) {
            count++
            if (count > MAX_LINKS_ENTRIES) {
                throw IllegalArgumentException("Site manifest has too many files.")
            }
            val rawPath = keys.next()
            val normPath = LnsUrl.normalizeSitePath(rawPath).path
            if (files.containsKey(normPath)) {
                throw IllegalArgumentException("Site manifest has duplicate path $normPath.")
            }
            val item = filesObj.optJSONObject(rawPath)
                ?: throw IllegalArgumentException("Site manifest entry for $normPath is not an object.")
            val cid = item.optString("cid", "").trim()
            if (!LnsUrl.isValidCid(cid)) {
                throw IllegalArgumentException("Site manifest entry for $normPath has an invalid CID.")
            }
            val rawSha = item.optString("sha256", "").trim()
            val isLezChunk = LezChunk.hashFromCid(cid) != null
            val sha = when {
                rawSha.isEmpty() && isLezChunk -> null
                LnsUrl.isValidSha256(rawSha) -> rawSha.lowercase()
                else -> throw IllegalArgumentException(
                    "Unverified file skipped — manifest entry for $normPath has no valid SHA-256 hash."
                )
            }
            val mime = item.optString("mime", "").trim().ifEmpty { null }
            val size = if (item.has("size") && !item.isNull("size")) {
                val s = item.optLong("size", -1L)
                // video, audio, and PDFs are downloaded to a file under their own caps, not held in memory
                val maxSize = when {
                    LnsMedia.isMediaPath(normPath) -> LnsMedia.MAX_CAP_MB * LnsMedia.MB
                    LnsPdf.isPdfPath(normPath) -> LnsPdf.VIEWER_MAX_BYTES
                    else -> MAX_FILE_BYTES.toLong()
                }
                if (s < 0L || s > maxSize) {
                    throw IllegalArgumentException("Site manifest entry for $normPath has an invalid size.")
                }
                s
            } else {
                null
            }
            files[normPath] = ManifestEntry(normPath, cid, sha, mime, size)
        }
        return SiteManifest(index = indexNorm, title = title, files = files)
    }

    /** Resolves a path in a v1 JSON manifest (exact, root -> index, or folder -> folder/index.html). */
    fun resolveManifestPath(manifest: SiteManifest, path: String, trailingSlash: Boolean): ManifestEntry? {
        val clean = path.trimEnd('/').ifEmpty { "/" }
        if (clean == "/") {
            return manifest.files[manifest.index] ?: manifest.files["/index.html"]
        }
        if (!trailingSlash) {
            manifest.files[clean]?.let { return it }
        }
        return manifest.files["$clean/index.html"]
    }

    /** Extension-based MIME type for verified site files. Scripts are never returned as executable JS. */
    fun mimeForPath(path: String): String {
        LnsMedia.mimeForMediaPath(path)?.let { return it }
        val ext = path.substringAfterLast('/', path).substringAfterLast('.', "").lowercase()
        return when (ext) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "txt" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    /** True if the path is a script extension that this locked-down browser refuses to serve. */
    fun isBlockedScriptPath(path: String): Boolean {
        val ext = path.substringAfterLast('/', path).substringAfterLast('.', "").lowercase()
        return ext == "js" || ext == "mjs" || ext == "cjs" || ext == "wasm"
    }

    /** Sniffs raster image magic bytes and validates header dimensions (<= 4096x4096, <= 16 MP). */
    fun validateRasterImageIfApplicable(mime: String, bytes: ByteArray): String? {
        if (mime != "image/png" && mime != "image/jpeg" && mime != "image/gif" && mime != "image/webp") {
            return null
        }
        val dims = parseImageDimensions(bytes) ?: return "Image header could not be verified."
        val (w, h) = dims
        if (w <= 0 || h <= 0) return "Image has zero dimensions."
        if (w > MAX_IMAGE_DIM || h > MAX_IMAGE_DIM) {
            return "Image dimensions ${w}x$h exceed the ${MAX_IMAGE_DIM}x$MAX_IMAGE_DIM limit."
        }
        if (w.toLong() * h.toLong() > MAX_IMAGE_PIXELS) {
            return "Image pixel count exceeds the safety limit."
        }
        return null
    }

    fun parseImageDimensions(bytes: ByteArray): Pair<Int, Int>? {
        // PNG
        if (bytes.size >= 24 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[12] == 'I'.code.toByte() && bytes[13] == 'H'.code.toByte() &&
            bytes[14] == 'D'.code.toByte() && bytes[15] == 'R'.code.toByte()
        ) {
            val w = u32BE(bytes, 16)
            val h = u32BE(bytes, 20)
            return w to h
        }
        // GIF
        if (bytes.size >= 10 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
        ) {
            val w = u16LE(bytes, 6)
            val h = u16LE(bytes, 8)
            return w to h
        }
        // JPEG
        if (bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var pos = 2
            while (pos + 1 < bytes.size) {
                while (pos < bytes.size && bytes[pos] != 0xFF.toByte()) pos++
                while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
                if (pos >= bytes.size) break
                val marker = bytes[pos].toInt() and 0xFF
                pos++
                if (marker == 0xD9 || marker == 0xDA) break
                if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD8) continue
                if (pos + 2 > bytes.size) break
                val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                if (segLen < 2 || pos + segLen > bytes.size) break
                val isSof = marker in setOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)
                if (isSof && segLen >= 7 && pos + 7 <= bytes.size) {
                    val h = ((bytes[pos + 3].toInt() and 0xFF) shl 8) or (bytes[pos + 4].toInt() and 0xFF)
                    val w = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
                    return w to h
                }
                pos += segLen
            }
            return null
        }
        // WebP
        if (bytes.size >= 16 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            val chunk = String(bytes, 12, 4, StandardCharsets.US_ASCII)
            if (chunk == "VP8 " && bytes.size >= 30 &&
                bytes[23] == 0x9D.toByte() && bytes[24] == 0x01.toByte() && bytes[25] == 0x2A.toByte()
            ) {
                val w = u16LE(bytes, 26) and 0x3FFF
                val h = u16LE(bytes, 28) and 0x3FFF
                return w to h
            }
            if (chunk == "VP8L" && bytes.size >= 25 && bytes[20] == 0x2F.toByte()) {
                val bits = u32LE(bytes, 21)
                val w = (bits and 0x3FFF) + 1
                val h = ((bits ushr 14) and 0x3FFF) + 1
                return w to h
            }
            if (chunk == "VP8X" && bytes.size >= 30) {
                val w = ((bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or ((bytes[26].toInt() and 0xFF) shl 16)) + 1
                val h = ((bytes[27].toInt() and 0xFF) or ((bytes[28].toInt() and 0xFF) shl 8) or ((bytes[29].toInt() and 0xFF) shl 16)) + 1
                return w to h
            }
        }
        return null
    }

    private fun u16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u32BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
}
