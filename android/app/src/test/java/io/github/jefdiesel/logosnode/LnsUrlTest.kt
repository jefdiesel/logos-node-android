package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LnsUrlTest {

    @Test fun parsesFullAndPlainLnsAddresses() {
        val full = LnsUrl.parseUrl("lns://alice/docs/guide.html#intro") as LnsUrl.ParsedUrl.Lns
        assertEquals("alice", full.name)
        assertEquals("/docs/guide.html", full.path)
        assertEquals(listOf("docs", "guide.html"), full.segments)
        assertFalse(full.trailingSlash)
        assertEquals("#intro", full.fragment)
        assertEquals("lns://alice/docs/guide.html#intro", full.canonical)

        val plain = LnsUrl.parseUrl("Alice") as LnsUrl.ParsedUrl.Lns
        assertEquals("alice", plain.name)
        assertEquals("/", plain.path)
        assertTrue(plain.trailingSlash)
        assertEquals("lns://alice", plain.canonical)

        val atLegacy = LnsUrl.parseUrl("@Bob-1.LEZ/notes/") as LnsUrl.ParsedUrl.Lns
        assertEquals("bob-1", atLegacy.name)
        assertEquals("/notes/", atLegacy.path)
        assertTrue(atLegacy.trailingSlash)
        assertEquals("lns://bob-1/notes/", atLegacy.canonical)

        val shortScheme = LnsUrl.parseUrl("LNS:carol") as LnsUrl.ParsedUrl.Lns
        assertEquals("carol", shortScheme.name)
        assertEquals("lns://carol", shortScheme.canonical)
    }

    @Test fun normalizesTraversalAndDropsQueryString() {
        val p = LnsUrl.parseUrl("lns://alice/a/b/../../c/./page.html?x=1&y=2#sec") as LnsUrl.ParsedUrl.Lns
        assertEquals("/c/page.html", p.path)
        assertEquals("#sec", p.fragment)
        assertEquals("lns://alice/c/page.html#sec", p.canonical)

        val clamped = LnsUrl.parseUrl("lns://alice/../../../../etc/passwd") as LnsUrl.ParsedUrl.Lns
        assertEquals("/etc/passwd", clamped.path)
    }

    @Test fun rejectsInvalidNamesControlCharsAndOversizedInputs() {
        assertTrue(LnsUrl.parseUrl("") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("   ") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("-alice") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("alice-") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("a".repeat(33)) is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("alice.bob") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("https://example.com") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("javascript:alert(1)") is LnsUrl.ParsedUrl.Invalid)
        // Unicode BiDi override and zero-width characters
        assertTrue(LnsUrl.parseUrl("lns://alice/\u202etest") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("lns://al\u200bice") is LnsUrl.ParsedUrl.Invalid)
        assertTrue(LnsUrl.parseUrl("lns://alice/\u0000") is LnsUrl.ParsedUrl.Invalid)
        // > 2048 byte URL
        assertTrue(LnsUrl.parseUrl("lns://alice/" + "a".repeat(2050)) is LnsUrl.ParsedUrl.Invalid)
    }

    @Test fun parsesBareCidSeparatelyForExplicitRefusal() {
        val parsed = LnsUrl.parseUrl("cid://zDvZRwzm1234567890abcdef/index.html")
        assertTrue(parsed is LnsUrl.ParsedUrl.Cid)
        assertEquals("zDvZRwzm1234567890abcdef", (parsed as LnsUrl.ParsedUrl.Cid).cid)
        assertTrue(LnsUrl.parseUrl("cid://short") is LnsUrl.ParsedUrl.Invalid)
    }

    @Test fun externalHttpsUrlSafetyChecks() {
        assertTrue(LnsUrl.isSafeExternalHttpsUrl("https://example.com/path?a=1#b"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("http://example.com/"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("javascript:alert(1)"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("data:text/html,<h1>hi</h1>"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("https://user:pass@example.com/"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("https://localhost/"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("https://127.0.0.1:18190/"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("https://192.168.1.1/"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("https://lns-site.invalid/page"))
        assertFalse(LnsUrl.isSafeExternalHttpsUrl("https://example.com/\u202espoof"))
    }

    @Test fun storageNodeUrlValidationRefusesPort8080AndRemoteHttp() {
        assertEquals("http://127.0.0.1:8081", LnsUrl.normalizeStorageUrl("http://127.0.0.1:8081/"))
        assertEquals("https://storage.example.org", LnsUrl.normalizeStorageUrl("https://storage.example.org/"))
        assertNull(LnsUrl.normalizeStorageUrl("http://127.0.0.1:8080"))
        assertNull(LnsUrl.normalizeStorageUrl("https://storage.example.org:8080"))
        assertNull(LnsUrl.normalizeStorageUrl("http://storage.example.org:8081"))
        assertNull(LnsUrl.normalizeStorageUrl("http://user:pass@127.0.0.1:8081"))
        assertNull(LnsUrl.normalizeStorageUrl(""))
    }

    @Test fun noSiteMessageMatchesSpec() {
        assertEquals("There's no site at lns://alice", LnsUrl.formatNoSiteMessage("alice"))
    }

    @Test fun cleanDisplayTextStripsControlAndBidiChars() {
        assertEquals("Hello world", LnsUrl.cleanDisplayText("  Hello \u202e  world\u0007\n"))
    }
}
