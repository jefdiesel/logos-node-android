package io.github.jefdiesel.logosnode

import java.net.URI
import java.nio.charset.StandardCharsets

/**
 * URL, name, CID, SHA-256, and display-text rules for the LNS browser.
 * Ported directly from the lns://web specification and lns-browser core (links.rs / logic.mjs).
 */
object LnsUrl {
    const val MAX_URL_BYTES = 2048
    const val MIN_CID_LEN = 8
    const val MAX_CID_LEN = 128
    const val MAX_DISPLAY_TEXT = 200
    const val FORBIDDEN_STORAGE_PORT = 8080

    private val NAME_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$")
    private val CID_REGEX = Regex("^[A-Za-z0-9]{8,128}$")
    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

    data class NormalizedPath(
        val path: String,
        val segments: List<String>,
        val trailingSlash: Boolean,
    )

    sealed class ParsedUrl {
        interface Address {
            val path: String
            val canonical: String
        }

        data class Lns(
            val name: String,
            override val path: String,
            val segments: List<String>,
            val trailingSlash: Boolean,
            val fragment: String,
            override val canonical: String,
        ) : ParsedUrl(), Address

        /** Bare cid:// URL — lez-chunk CIDs load verified from LEZ; all other CIDs are refused. */
        data class Cid(
            val cid: String,
            override val path: String,
            override val canonical: String,
        ) : ParsedUrl(), Address {
            val trailingSlash: Boolean
                get() = path.endsWith("/")
        }

        data class Invalid(val reason: String) : ParsedUrl()
    }

    /** True for ASCII/C1 control characters and Unicode BiDi / zero-width spoofing code points. */
    fun isBidiOrControl(ch: Char): Boolean {
        val code = ch.code
        return code <= 0x1F ||
            code in 0x7F..0x9F ||
            code == 0x061C ||
            code in 0x200B..0x200F ||
            code == 0x2028 ||
            code == 0x2029 ||
            code in 0x202A..0x202E ||
            code in 0x2066..0x2069 ||
            code == 0xFEFF
    }

    fun hasControlOrBidi(s: String): Boolean = s.any { isBidiOrControl(it) }

    /** Cleans untrusted titles/display names: strips control/BiDi chars, collapses whitespace, caps length. */
    fun cleanDisplayText(raw: String, maxChars: Int = MAX_DISPLAY_TEXT): String {
        val sb = StringBuilder()
        var lastSpace = true
        for (ch in raw) {
            if (isBidiOrControl(ch)) continue
            if (ch.isWhitespace()) {
                if (!lastSpace) {
                    sb.append(' ')
                    lastSpace = true
                }
            } else {
                sb.append(ch)
                lastSpace = false
            }
            if (sb.length >= maxChars) break
        }
        return sb.toString().trim()
    }

    fun isValidName(name: String): Boolean = NAME_REGEX.matches(name)

    fun isValidCid(cid: String): Boolean = CID_REGEX.matches(cid)

    fun isValidSha256(sha: String): Boolean = SHA256_REGEX.matches(sha)

    /** Lowercases ASCII letters only (non-ASCII characters never turn into ASCII letters). */
    fun lowercaseAscii(s: String): String {
        val chars = s.toCharArray()
        for (i in chars.indices) {
            val c = chars[i]
            if (c in 'A'..'Z') chars[i] = (c.code + 32).toChar()
        }
        return String(chars)
    }

    /**
     * Normalizes a site path: strips query/fragment, refuses control/BiDi chars, collapses empty
     * segments and `.`, resolves `..` without escaping `/`, and preserves whether it refers to a folder.
     */
    fun normalizeSitePath(raw: String): NormalizedPath {
        if (hasControlOrBidi(raw)) {
            throw IllegalArgumentException("Path contains disallowed control or formatting characters.")
        }
        val noFrag = raw.substringBefore('#')
        val noQuery = noFrag.substringBefore('?')
        val trailingSlash = noQuery.isEmpty() || noQuery.endsWith('/')
        val parts = ArrayList<String>()
        for (seg in noQuery.split('/')) {
            when (seg) {
                "", "." -> continue
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        val normalized = if (parts.isEmpty()) {
            "/"
        } else if (trailingSlash) {
            "/${parts.joinToString("/")}/"
        } else {
            "/${parts.joinToString("/")}"
        }
        return NormalizedPath(normalized, parts, trailingSlash)
    }

    /** Resolves a relative href against [currentPath] inside the same site. */
    fun resolveRelativeSitePath(rawHref: String, currentPath: String): NormalizedPath {
        val noFrag = rawHref.substringBefore('#')
        val pathOnly = noFrag.substringBefore('?')
        val joined = if (pathOnly.startsWith("/")) {
            pathOnly
        } else {
            val cleanCur = currentPath.substringBefore('#').substringBefore('?')
            val dir = cleanCur.substringBeforeLast('/', "")
            if (dir.isEmpty()) "/$pathOnly" else "$dir/$pathOnly"
        }
        return normalizeSitePath(joined)
    }

    /**
     * Parses user input from the address bar or a link:
     * accepts `lns://name/path`, `lns:name/path`, `@name`, `name.lez`, plain `name`, `name/path`.
     * Refuses control/BiDi characters, oversized input (>2048 UTF-8 bytes), and web URLs.
     */
    fun parseUrl(raw: String): ParsedUrl {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ParsedUrl.Invalid("Enter an LNS address, like lns://alice or alice.")
        if (trimmed.toByteArray(StandardCharsets.UTF_8).size > MAX_URL_BYTES) {
            return ParsedUrl.Invalid("That address is too long.")
        }
        if (hasControlOrBidi(trimmed)) {
            return ParsedUrl.Invalid("That address contains disallowed control or hidden characters.")
        }

        val lower = lowercaseAscii(trimmed)
        if (lower.startsWith("cid://")) {
            val rest = trimmed.substring(6)
            val splitIdx = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val cid = if (splitIdx < 0) rest else rest.substring(0, splitIdx)
            val tail = if (splitIdx < 0) "" else rest.substring(splitIdx)
            if (!isValidCid(cid)) {
                return ParsedUrl.Invalid("That cid:// address is not valid.")
            }
            val norm = try {
                normalizeSitePath(tail)
            } catch (e: IllegalArgumentException) {
                return ParsedUrl.Invalid(e.message ?: "Invalid path.")
            }
            val canonical = if (norm.path == "/") "cid://$cid" else "cid://$cid${norm.path}"
            return ParsedUrl.Cid(cid, norm.path, canonical)
        }

        // A bare lez-chunk CID (as ChunkTech shows it, `z…`) opens that file on LEZ: the CID names the
        // manifest transaction, which pins the Merkle root and the file's SHA-256, so it checks itself.
        run {
            val splitIdx = trimmed.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val head = if (splitIdx < 0) trimmed else trimmed.substring(0, splitIdx)
            if (LezChunk.hashFromCid(head) != null) {
                return parseUrl("cid://$trimmed")
            }
        }

        // Refuse explicit non-LNS schemes in the address bar
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep > 0) {
            val scheme = lowercaseAscii(trimmed.substring(0, schemeSep))
            if (scheme != "lns") {
                return ParsedUrl.Invalid("This browser only opens lns:// sites. Enter a name like alice or lns://alice.")
            }
        } else {
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx > 0) {
                val prefix = lowercaseAscii(trimmed.substring(0, colonIdx))
                if (prefix != "lns") {
                    return ParsedUrl.Invalid("This browser only opens lns:// sites. Enter a name like alice or lns://alice.")
                }
            }
        }

        var rest = when {
            lower.startsWith("lns://") -> trimmed.substring(6)
            lower.startsWith("lns:") -> trimmed.substring(4)
            else -> trimmed
        }
        if (rest.startsWith("@")) rest = rest.substring(1)

        val splitIdx = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val hostRaw = if (splitIdx < 0) rest else rest.substring(0, splitIdx)
        val tail = if (splitIdx < 0) "" else rest.substring(splitIdx)

        var name = lowercaseAscii(hostRaw)
        if (name.endsWith(".lez")) {
            name = name.substring(0, name.length - 4)
        }
        if (!isValidName(name)) {
            return ParsedUrl.Invalid(
                "That isn't a valid LNS name. Use 1 to 32 letters (a–z), digits (0–9), or hyphens, like alice."
            )
        }

        val fragIdx = tail.indexOf('#')
        val beforeFrag = if (fragIdx < 0) tail else tail.substring(0, fragIdx)
        val fragment = if (fragIdx < 0) "" else tail.substring(fragIdx)
        if (fragment.any { it.isWhitespace() || it == '"' || it == '\'' || it == '<' || it == '>' }) {
            return ParsedUrl.Invalid("That address has an invalid section anchor.")
        }

        val norm = try {
            normalizeSitePath(beforeFrag)
        } catch (e: IllegalArgumentException) {
            return ParsedUrl.Invalid(e.message ?: "Invalid path.")
        }
        val canonical = if (norm.path == "/") {
            "lns://$name$fragment"
        } else {
            "lns://$name${norm.path}$fragment"
        }
        return ParsedUrl.Lns(
            name = name,
            path = norm.path,
            segments = norm.segments,
            trailingSlash = norm.trailingSlash,
            fragment = fragment,
            canonical = canonical,
        )
    }

    /**
     * Exact single-line reply for unregistered names, names with no site, expired names,
     * and gateway=off when no Storage node is reachable.
     */
    fun formatNoSiteMessage(name: String): String = "There's no site at lns://$name"

    /**
     * Strict validator for outbound `https://` links that may be offered via a user confirmation dialog.
     * Refuses non-https, control/whitespace, credentials (`user:pass@`), localhost, and private IPs.
     */
    fun isSafeExternalHttpsUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_BYTES) return false
        if (hasControlOrBidi(trimmed) || trimmed.any { it.isWhitespace() }) return false
        if (!lowercaseAscii(trimmed).startsWith("https://")) return false
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false
        val host = uri.host?.lowercase() ?: return false
        if (host.isEmpty() || !host.contains('.')) return false
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".invalid")) {
            return false
        }
        if (isPrivateOrLoopbackHost(host)) return false
        return true
    }

    private fun isPrivateOrLoopbackHost(host: String): Boolean {
        val h = host.trim('[', ']')
        if (h == "::1" || h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")) return true
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a == 100 && b in 64..127) return true
        }
        return false
    }

    /**
     * Validates an optional user-configured Logos Storage API URL.
     * Accepts `https://...` or loopback `http://127.0.0.1:<port>` / `http://localhost:<port>`,
     * and refuses port 8080 (reserved for the blockchain node / common conflict).
     */
    fun normalizeStorageUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 512 || hasControlOrBidi(trimmed) || trimmed.any { it.isWhitespace() }) {
            return null
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (uri.userInfo != null) return null
        val port = uri.port
        if (port == FORBIDDEN_STORAGE_PORT) return null
        val isLoopback = host == "127.0.0.1" || host == "localhost"
        if (scheme == "http" && !isLoopback) return null
        if (scheme != "http" && scheme != "https") return null
        return trimmed.trimEnd('/')
    }
}
