package io.github.jefdiesel.logosnode

import java.net.URI

/**
 * Pure-Kotlin navigation, subresource interception, verification badge, and history policies
 * for the Android LNS Browser WebView.
 *
 * Verified pages are loaded into the WebView on the RFC 2606 synthetic origin
 * `https://lns-site.invalid/`. That isolates them completely from `http://127.0.0.1:18190/`
 * (the wallet server and its `app_key` cookie) and from the public internet.
 * Every WebView request passes through [decideSubresourceRequest]; anything outside
 * `https://lns-site.invalid/` is blocked.
 */
object LnsLinkPolicy {
    const val SITE_HOST = "lns-site.invalid"
    const val SITE_ORIGIN = "https://$SITE_HOST"

    /**
     * Domains the public https gateway serves LNS sites on, as `https://<name>.<domain>/` (lns-gateway:
     * `GATEWAY_DOMAIN=lnsweb.online`; `<name>.nameswallet.app` redirects there).
     */
    val GATEWAY_DOMAINS = listOf("lnsweb.online", "nameswallet.app")

    /**
     * Hosts on those domains that are not LNS sites: lns-gateway's `RESERVED_LABELS` (reserved.mjs, 2026-11-28),
     * which include `lez` (the chain RPC) and `www`. `xn--*` labels are refused as well.
     */
    val GATEWAY_RESERVED_LABELS: Set<String> = setOf(
        "www", "mail", "smtp", "imap", "pop", "mx", "ns", "ns1", "ns2", "dns", "ftp", "cdn", "static", "assets",
        "media", "proxy", "gateway", "gw", "tunnel", "origin", "edge", "cache", "api", "rpc", "ws", "status",
        "health", "metrics", "admin", "root", "system", "internal", "localhost", "autoconfig", "autodiscover",
        "wpad", "mta-sts", "bimi", "abuse", "report", "legal", "dmca", "terms", "privacy", "security", "trust",
        "safety", "help", "support", "contact", "billing", "login", "signin", "auth", "oauth", "sso", "account",
        "verify", "official", "claim", "claims", "airdrop", "airdrops", "giveaway", "reward", "rewards", "bonus",
        "refund", "refunds", "download", "downloads", "recovery", "recover", "restore", "backup", "seed",
        "seedphrase", "unlock", "validate", "validation", "verification", "migrate", "migration", "sync", "connect",
        "walletconnect", "kyc", "presale", "whitelist", "allowlist", "update", "updates", "release", "releases",
        "storage", "files", "staging", "docs", "blog", "beta", "lez"
    )

    /**
     * `https://vest.lnsweb.online/docs/` (or `https://vest.nameswallet.app/docs/`) as `lns://vest/docs/`, or null when
     * the link is not one LNS site on a gateway domain: other domains (`evil-lnsweb.online`,
     * `lnsweb.online.evil.com`), the bare domain, two labels (`a.b.lnsweb.online`), reserved hosts (`lez`, `www`, …),
     * `xn--` and `--` labels,
     * a port or user info, plain http, an invalid name, or the gateway's own `/.lns/` paths. The query is dropped
     * (an LNS site is static files); the path and `#fragment` are kept.
     */
    fun gatewayLinkToLns(raw: String): LnsUrl.ParsedUrl.Lns? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > LnsUrl.MAX_URL_BYTES || LnsUrl.hasControlOrBidi(trimmed)) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        if (!"https".equals(uri.scheme, ignoreCase = true) || uri.rawUserInfo != null || uri.port != -1) return null
        val host = LnsUrl.lowercaseAscii(uri.host ?: return null)
        val domain = GATEWAY_DOMAINS.firstOrNull { host.endsWith(".$it") } ?: return null
        val label = host.removeSuffix(".$domain")
        // `--` is the gateway's subname form (`blog--alice` = blog.alice), which this browser does not open.
        if (label.isEmpty() || '.' in label || "--" in label || label in GATEWAY_RESERVED_LABELS) return null
        if (!LnsUrl.isValidName(label)) return null
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.startsWith("/.lns/")) return null
        val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
        return LnsUrl.parseUrl("lns://$label$rawPath$fragment") as? LnsUrl.ParsedUrl.Lns
    }

    /** What the address bar (or a link handed to the browser) opens: a gateway https address becomes its lns:// one. */
    fun addressInput(raw: String): String = gatewayLinkToLns(raw)?.canonical ?: raw

    /** Synthetic base URL of a verified site path (relative links and subresources resolve against it). */
    fun baseUrlForSitePath(sitePath: String): String {
        val clean = if (sitePath.startsWith("/")) sitePath else "/$sitePath"
        return "$SITE_ORIGIN$clean"
    }

    /**
     * The URL a verified page is opened at with `WebView.loadUrl`; `shouldInterceptRequest` answers that main-frame
     * request with the verified HTML it holds in memory (no `data:` URL is ever navigated to).
     */
    fun pageUrlForSitePath(sitePath: String): String = baseUrlForSitePath(sitePath)

    /** True when [requestUrl] is the same site page as [pageUrl] (same normalized path; query and fragment ignored). */
    fun isSamePageUrl(requestUrl: String, pageUrl: String): Boolean {
        val a = sitePathOf(requestUrl) ?: return false
        val b = sitePathOf(pageUrl) ?: return false
        return a == b
    }

    /** The normalized site path of an `https://lns-site.invalid/...` URL, or null for any other URL. */
    private fun sitePathOf(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || LnsUrl.hasControlOrBidi(trimmed)) return null
        val uri = try { URI(trimmed) } catch (_: Exception) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.userInfo != null || uri.port != -1 || !uri.host.equals(SITE_HOST, ignoreCase = true)) return null
        return try {
            LnsUrl.normalizeSitePath(uri.rawPath.orEmpty().ifEmpty { "/" }).path
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** A `data:` URL (an inline image or font in a verified page): decoded by the WebView, never fetched. */
    fun isDataUrl(url: String): Boolean = url.trimStart().startsWith("data:", ignoreCase = true)

    sealed class NavDecision {
        data class NavigateLns(val target: LnsUrl.ParsedUrl.Lns) : NavDecision()
        data class OpenPdf(val target: LnsPdf.PdfTarget) : NavDecision()
        data class SamePageAnchor(val fragment: String) : NavDecision()
        data class ConfirmExternalHttps(val url: String) : NavDecision()
        data class Block(val reason: String) : NavDecision()
    }

    sealed class SubresourceDecision {
        data class ServeSiteFile(val sitePath: String) : SubresourceDecision()
        data class Block(val reason: String) : SubresourceDecision()
    }

    enum class BadgeKind {
        HIDDEN,
        LOADING,
        VERIFIED,
        ON_CHAIN,
        UNVERIFIED,
    }

    data class BadgeUi(
        val visible: Boolean,
        val label: String,
        val contentDescription: String,
        val kind: BadgeKind,
    )

    /**
     * Decides what should happen when a link is tapped inside a verified LNS page.
     * - Same-site relative links (`https://lns-site.invalid/...`) navigate inside the browser.
     * - `lns://...` links navigate inside the browser.
     * - Safe `https://...` links require an explicit user confirmation dialog before opening outside.
     * - `cid://`, `http://`, `javascript:`, `data:`, `file:`, `content:`, `intent:`, `mailto:`,
     *   localhost, private IPs, and malformed links are blocked.
     */
    fun decideNavigation(
        requestUrl: String,
        currentSiteName: String,
        currentSitePath: String,
    ): NavDecision {
        val trimmed = requestUrl.trim()
        if (trimmed.isEmpty() || LnsUrl.hasControlOrBidi(trimmed)) {
            return NavDecision.Block("Blocked malformed link.")
        }
        val lower = LnsUrl.lowercaseAscii(trimmed)

        if (lower.startsWith("lns://") || lower.startsWith("lns:")) {
            return when (val parsed = LnsUrl.parseUrl(trimmed)) {
                is LnsUrl.ParsedUrl.Lns -> NavDecision.NavigateLns(parsed)
                is LnsUrl.ParsedUrl.Cid -> NavDecision.Block(
                    "Unverified link skipped — direct cid:// links have no pinned SHA-256 hash."
                )
                is LnsUrl.ParsedUrl.Invalid -> NavDecision.Block(parsed.reason)
            }
        }

        if (lower.startsWith("cid://")) {
            return NavDecision.Block(
                "Unverified link skipped — direct cid:// links have no pinned SHA-256 hash."
            )
        }

        if (lower.startsWith("https://")) {
            // A link to an LNS site on the https gateway opens here as lns://<name>, verified like any other.
            gatewayLinkToLns(trimmed)?.let { return NavDecision.NavigateLns(it) }
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return NavDecision.Block("Blocked malformed link.")
            }
            if (uri.userInfo == null && uri.port == -1 && uri.host?.equals(SITE_HOST, ignoreCase = true) == true) {
                val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
                val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
                val norm = try {
                    LnsUrl.normalizeSitePath(rawPath)
                } catch (e: IllegalArgumentException) {
                    return NavDecision.Block(e.message ?: "Blocked invalid path.")
                }
                val curNorm = try {
                    LnsUrl.normalizeSitePath(currentSitePath).path
                } catch (_: Exception) {
                    "/"
                }
                if (fragment.isNotEmpty() && norm.path == curNorm) {
                    return NavDecision.SamePageAnchor(fragment)
                }
                if (norm.path.startsWith(LnsPdf.PATH_PREFIX) || norm.path == LnsPdf.PATH_PREFIX.trimEnd('/')) {
                    return NavDecision.Block("Invalid PDF address.")
                }
                LnsPdf.targetFromSitePath(norm.path)?.let { pdfTarget ->
                    return NavDecision.OpenPdf(pdfTarget)
                }
                if (currentSiteName.isEmpty()) {
                    return NavDecision.Block("This file has no other pages.")
                }
                val canonical = if (norm.path == "/") {
                    "lns://$currentSiteName$fragment"
                } else {
                    "lns://$currentSiteName${norm.path}$fragment"
                }
                return NavDecision.NavigateLns(
                    LnsUrl.ParsedUrl.Lns(
                        name = currentSiteName,
                        path = norm.path,
                        segments = norm.segments,
                        trailingSlash = norm.trailingSlash,
                        fragment = fragment,
                        canonical = canonical,
                    )
                )
            }

            return if (LnsUrl.isSafeExternalHttpsUrl(trimmed)) {
                NavDecision.ConfirmExternalHttps(trimmed)
            } else {
                NavDecision.Block("Blocked unsafe external link.")
            }
        }

        // Everything else (http:, javascript:, data:, file:, content:, intent:, mailto:, etc.) is refused.
        return NavDecision.Block("Blocked unsupported link scheme.")
    }

    /**
     * Decides whether a WebView subresource request (`shouldInterceptRequest`) may be served.
     * ONLY same-site paths on `https://lns-site.invalid/` (excluding script extensions) are allowed;
     * every external URL, loopback URL, `file://`, and `content://` request is blocked.
     */
    fun decideSubresourceRequest(requestUrl: String): SubresourceDecision {
        val trimmed = requestUrl.trim()
        if (trimmed.isEmpty() || LnsUrl.hasControlOrBidi(trimmed)) {
            return SubresourceDecision.Block("Blocked malformed subresource URL.")
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return SubresourceDecision.Block("Blocked invalid subresource URL.")
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return SubresourceDecision.Block("Blocked non-HTTPS subresource request.")
        }
        if (uri.userInfo != null || uri.port != -1 || !uri.host.equals(SITE_HOST, ignoreCase = true)) {
            return SubresourceDecision.Block("Blocked external network request from page.")
        }
        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
        val norm = try {
            LnsUrl.normalizeSitePath(rawPath)
        } catch (e: IllegalArgumentException) {
            return SubresourceDecision.Block(e.message ?: "Blocked invalid subresource path.")
        }
        if (LnsLinks.isBlockedScriptPath(norm.path)) {
            return SubresourceDecision.Block("Blocked script resource.")
        }
        // Video and audio play only through their tap-to-play player (LnsMedia, `/.lns-media/<token>/...`), never as a
        // plain file a tag or a stylesheet could start downloading.
        if (LnsMedia.isMediaPath(norm.path)) {
            return SubresourceDecision.Block("Video and audio play only after a tap on their player.")
        }
        if (norm.path.startsWith(LnsMedia.PATH_PREFIX) || norm.path == LnsMedia.PATH_PREFIX.trimEnd('/')) {
            return SubresourceDecision.Block("Unknown player address.")
        }
        if (LnsPdf.isPdfPath(norm.path) || norm.path.startsWith(LnsPdf.PATH_PREFIX) || norm.path == LnsPdf.PATH_PREFIX.trimEnd('/')) {
            return SubresourceDecision.Block("PDFs open only in the PDF viewer.")
        }
        return SubresourceDecision.ServeSiteFile(norm.path)
    }

    /** Verification badge state matching the desktop browser rules (hidden on home/no-site, reset on nav/error). */
    fun badgeFor(status: LnsVerifier.VerificationStatus): BadgeUi = when (status) {
        LnsVerifier.VerificationStatus.NONE -> BadgeUi(
            visible = false,
            label = "",
            contentDescription = "",
            kind = BadgeKind.HIDDEN,
        )
        LnsVerifier.VerificationStatus.LOADING -> BadgeUi(
            visible = true,
            label = "Checking…",
            contentDescription = "Checking site verification",
            kind = BadgeKind.LOADING,
        )
        LnsVerifier.VerificationStatus.VERIFIED -> BadgeUi(
            visible = true,
            label = "Verified",
            contentDescription = "Verified. Every file matched the hash in the LNS record from your LEZ RPC. Tap for details.",
            kind = BadgeKind.VERIFIED,
        )
        LnsVerifier.VerificationStatus.ON_CHAIN -> BadgeUi(
            visible = true,
            label = "On chain",
            contentDescription = "Verified on chain. Page stored directly in the LNS record from your LEZ RPC. Tap for details.",
            kind = BadgeKind.ON_CHAIN,
        )
        LnsVerifier.VerificationStatus.UNVERIFIED -> BadgeUi(
            visible = true,
            label = "Unverified",
            contentDescription = "Unverified. Content could not be verified and is not shown. Tap for details.",
            kind = BadgeKind.UNVERIFIED,
        )
    }

    /** Simple bounded back/forward navigation stack for the single-page LNS browser. */
    class BrowserHistory(private val maxEntries: Int = 100) {
        private val entries = ArrayList<String>()
        private var index = -1

        val canGoBack: Boolean get() = index > 0
        val canGoForward: Boolean get() = index in 0 until (entries.size - 1)
        val current: String? get() = if (index in entries.indices) entries[index] else null
        val size: Int get() = entries.size

        fun push(url: String) {
            if (current == url) return
            while (entries.size - 1 > index) {
                entries.removeAt(entries.lastIndex)
            }
            entries.add(url)
            if (entries.size > maxEntries) {
                entries.removeAt(0)
            }
            index = entries.lastIndex
        }

        fun goBack(): String? {
            if (!canGoBack) return null
            index--
            return entries[index]
        }

        fun goForward(): String? {
            if (!canGoForward) return null
            index++
            return entries[index]
        }
    }
}
