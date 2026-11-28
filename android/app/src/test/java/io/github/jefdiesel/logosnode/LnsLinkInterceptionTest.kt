package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LnsLinkInterceptionTest {

    @Test fun navigationRoutesLnsAndSameSiteInternallyAndConfirmsHttps() {
        // Other lns:// link navigates inside the browser
        val lnsNav = LnsLinkPolicy.decideNavigation("lns://bob/about.html", "alice", "/index.html")
        assertTrue(lnsNav is LnsLinkPolicy.NavDecision.NavigateLns)
        assertEquals("lns://bob/about.html", (lnsNav as LnsLinkPolicy.NavDecision.NavigateLns).target.canonical)

        // Same-site link on synthetic origin navigates inside the browser
        val sameSite = LnsLinkPolicy.decideNavigation("https://lns-site.invalid/docs/start.html", "alice", "/index.html")
        assertTrue(sameSite is LnsLinkPolicy.NavDecision.NavigateLns)
        assertEquals("lns://alice/docs/start.html", (sameSite as LnsLinkPolicy.NavDecision.NavigateLns).target.canonical)

        // Same-page #anchor scrolls without reloading
        val anchor = LnsLinkPolicy.decideNavigation("https://lns-site.invalid/index.html#top", "alice", "/index.html")
        assertTrue(anchor is LnsLinkPolicy.NavDecision.SamePageAnchor)
        assertEquals("#top", (anchor as LnsLinkPolicy.NavDecision.SamePageAnchor).fragment)

        // External https:// requires confirmation
        val ext = LnsLinkPolicy.decideNavigation("https://example.org/docs", "alice", "/index.html")
        assertTrue(ext is LnsLinkPolicy.NavDecision.ConfirmExternalHttps)
        assertEquals("https://example.org/docs", (ext as LnsLinkPolicy.NavDecision.ConfirmExternalHttps).url)
    }

    @Test fun navigationBlocksUnsafeSchemesAndLocalhostAndCid() {
        val blocked = listOf(
            "http://example.org/",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "content://com.android.contacts/data",
            "intent://scan/#Intent;scheme=zxing;end",
            "mailto:alice@example.org",
            "cid://zDvZRwzm1234567890",
            "https://user:pass@example.org/",
            "https://127.0.0.1:18190/api/wallet",
            "https://localhost:18190/",
        )
        for (url in blocked) {
            val d = LnsLinkPolicy.decideNavigation(url, "alice", "/index.html")
            assertTrue("Expected Block for $url, got $d", d is LnsLinkPolicy.NavDecision.Block)
        }
    }

    @Test fun subresourceInterceptionAllowsOnlySameSiteNonScriptFiles() {
        val css = LnsLinkPolicy.decideSubresourceRequest("https://lns-site.invalid/assets/style.css")
        assertEquals(LnsLinkPolicy.SubresourceDecision.ServeSiteFile("/assets/style.css"), css)

        val img = LnsLinkPolicy.decideSubresourceRequest("https://lns-site.invalid/a/../img/logo.png")
        assertEquals(LnsLinkPolicy.SubresourceDecision.ServeSiteFile("/img/logo.png"), img)

        // Scripts, external origins, loopback wallet server, and local files MUST all be blocked
        val blocked = listOf(
            "https://lns-site.invalid/app.js",
            "https://lns-site.invalid/mod.mjs",
            "https://lns-site.invalid/code.wasm",
            "https://tracker.example.com/pixel.png",
            "http://lns-site.invalid/style.css",
            "http://127.0.0.1:18190/api/wallet",
            "https://lns-site.invalid:8443/style.css",
            "file:///data/data/io.github.jefdiesel.logosnode/files/node/keystore.yaml",
            "content://provider/secret",
        )
        for (url in blocked) {
            val d = LnsLinkPolicy.decideSubresourceRequest(url)
            assertTrue("Expected subresource Block for $url, got $d", d is LnsLinkPolicy.SubresourceDecision.Block)
        }
    }

    @Test fun verifiedPageIsOpenedAtItsSiteUrlNeverThroughData() {
        val page = LnsLinkPolicy.pageUrlForSitePath("/docs/index.html")
        assertEquals("https://lns-site.invalid/docs/index.html", page)
        // the main-frame request for that page (with or without a fragment or query) is the page itself
        assertTrue(LnsLinkPolicy.isSamePageUrl("https://lns-site.invalid/docs/index.html", page))
        assertTrue(LnsLinkPolicy.isSamePageUrl("https://lns-site.invalid/docs/index.html#part-2", page))
        assertTrue(LnsLinkPolicy.isSamePageUrl("https://LNS-SITE.invalid/docs/./index.html?x=1", page))
        // anything else at the top level is not
        for (other in listOf(
            "https://lns-site.invalid/docs/other.html",
            "https://lns-site.invalid/",
            "data:text/html;charset=utf-8;base64,PGgxPmhpPC9oMT4=",
            "http://lns-site.invalid/docs/index.html",
            "https://lns-site.invalid:8443/docs/index.html",
            "https://evil.example/docs/index.html",
            "about:blank",
        )) {
            assertFalse(other, LnsLinkPolicy.isSamePageUrl(other, page))
        }
        // inline data: images are left to the WebView (no network); every other URL goes through the site rules
        assertTrue(LnsLinkPolicy.isDataUrl("data:image/png;base64,iVBORw0KGgo="))
        assertFalse(LnsLinkPolicy.isDataUrl("https://lns-site.invalid/data:x"))
    }

    @Test fun htmlSanitizerStripsScriptsEventsIframesAndInjectsStrictCsp() {
        val raw = """
            <!doctype html>
            <html>
            <head>
              <title>Test &#39;Page&#39;</title>
              <meta http-equiv="refresh" content="0;url=https://evil.example">
              <script>alert('xss')</script>
            </head>
            <body onload="steal()">
              <h1 onclick="bad()">Hello</h1>
              <iframe src="https://evil.example"></iframe>
              <a href="javascript:alert(1)">Bad</a>
              <a href="lns://bob">Good</a>
            </body>
            </html>
        """.trimIndent()

        val prepared = LnsHtmlSanitizer.sanitizeHtml(raw)
        assertEquals("Test 'Page'", prepared.title)
        assertTrue(prepared.html.contains("Content-Security-Policy"))
        assertTrue(prepared.html.contains("script-src 'none'"))
        assertTrue(prepared.html.contains("connect-src 'none'"))
        assertFalse(prepared.html.contains("<script", ignoreCase = true))
        assertFalse(prepared.html.contains("alert('xss')"))
        assertFalse(prepared.html.contains("onload=", ignoreCase = true))
        assertFalse(prepared.html.contains("onclick=", ignoreCase = true))
        assertFalse(prepared.html.contains("<iframe", ignoreCase = true))
        assertFalse(prepared.html.contains("http-equiv=\"refresh\"", ignoreCase = true))
        assertFalse(prepared.html.contains("javascript:alert", ignoreCase = true))
        assertTrue(prepared.html.contains("href=\"lns://bob\""))
    }

    @Test fun badgeStatesMatchDesktopRules() {
        assertFalse(LnsLinkPolicy.badgeFor(LnsVerifier.VerificationStatus.NONE).visible)
        assertEquals("Checking…", LnsLinkPolicy.badgeFor(LnsVerifier.VerificationStatus.LOADING).label)
        assertEquals("Verified", LnsLinkPolicy.badgeFor(LnsVerifier.VerificationStatus.VERIFIED).label)
        assertEquals("On chain", LnsLinkPolicy.badgeFor(LnsVerifier.VerificationStatus.ON_CHAIN).label)
        assertEquals("Unverified", LnsLinkPolicy.badgeFor(LnsVerifier.VerificationStatus.UNVERIFIED).label)
    }

    @Test fun browserHistoryBackForwardAndTruncate() {
        val h = LnsLinkPolicy.BrowserHistory()
        assertFalse(h.canGoBack)
        assertFalse(h.canGoForward)
        assertNull(h.current)

        h.push("lns://alice")
        h.push("lns://bob")
        h.push("lns://carol")
        assertTrue(h.canGoBack)
        assertFalse(h.canGoForward)

        assertEquals("lns://bob", h.goBack())
        assertTrue(h.canGoBack)
        assertTrue(h.canGoForward)
        assertEquals("lns://alice", h.goBack())
        assertFalse(h.canGoBack)

        assertEquals("lns://bob", h.goForward())
        // Pushing a new URL clears forward branch
        h.push("lns://dave")
        assertFalse(h.canGoForward)
        assertEquals("lns://dave", h.current)
        assertEquals("lns://bob", h.goBack())
    }

    @Test fun gatewayHttpsLinksToLnsSitesOpenInsideAsLns() {
        // https://<name>.lnsweb.online/... and https://<name>.nameswallet.app/... are LNS sites: open them here.
        val cases = mapOf(
            "https://vest.lnsweb.online/" to "lns://vest",
            "https://vest.lnsweb.online" to "lns://vest",
            "https://Vest.nameswallet.app/docs/start.html#top" to "lns://vest/docs/start.html#top",
            "https://tokens.nameswallet.app/browser/?ref=x" to "lns://tokens/browser/",
        )
        for ((url, lns) in cases) {
            val d = LnsLinkPolicy.decideNavigation(url, "jef", "/index.html")
            assertTrue(url, d is LnsLinkPolicy.NavDecision.NavigateLns)
            assertEquals(url, lns, (d as LnsLinkPolicy.NavDecision.NavigateLns).target.canonical)
            assertEquals(url, lns, LnsLinkPolicy.addressInput(url))
        }
        assertEquals("vest", LnsLinkPolicy.gatewayLinkToLns("https://vest.lnsweb.online/a")!!.name)

        // Not one LNS site on a gateway domain: stays an external https link (with the confirmation) or is refused.
        val notSites = listOf(
            "https://lez.nameswallet.app/",
            "https://www.nameswallet.app/",
            "https://abuse.lnsweb.online/",
            "https://nameswallet.app/apps/",
            "https://lnsweb.online/",
            "https://a.b.lnsweb.online/",
            "https://evil-lnsweb.online/",
            "https://vest.lnsweb.online.evil.com/",
            "https://vest.lnsweb.online:8443/",
            "https://user@vest.lnsweb.online/",
            "https://vest.lnsweb.online/.lns/raw/zDvZRwzkxAgm61SbYoYUPYc2MdbqKWMQVjiyftVC8aCeTVGrN4mr",
            "https://xn--80ak6aa92e.lnsweb.online/",
            "https://blog--alice.lnsweb.online/",
            "https://bad_name.lnsweb.online/",
            "http://vest.lnsweb.online/",
        )
        for (url in notSites) {
            assertNull(url, LnsLinkPolicy.gatewayLinkToLns(url))
            assertEquals(url, url, LnsLinkPolicy.addressInput(url))
            assertFalse(url, LnsLinkPolicy.decideNavigation(url, "jef", "/index.html") is LnsLinkPolicy.NavDecision.NavigateLns)
        }
        assertTrue(
            LnsLinkPolicy.decideNavigation("https://nameswallet.app/apps/", "jef", "/index.html")
                is LnsLinkPolicy.NavDecision.ConfirmExternalHttps
        )
        // Typed names and lns:// addresses pass through the address bar unchanged.
        assertEquals("alice", LnsLinkPolicy.addressInput("alice"))
        assertEquals("lns://alice/docs", LnsLinkPolicy.addressInput("lns://alice/docs"))
    }
}
