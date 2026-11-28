package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Video and audio in the LNS Browser: the rules of LnsMedia (same site, tap to play, cap, only checked bytes play). */
class LnsMediaTest {

    private val token = "0123456789abcdef0123456789abcdef"
    private val cap = 50 * LnsMedia.MB

    private fun playable(size: Long? = 2_100_000L) = LnsMedia.Plan.Playable(token, "video/mp4", size, cap)

    private fun rewrite(html: String, plans: Map<String, LnsMedia.Plan>, page: String = "/index.html") =
        LnsMedia.rewrite(html, page, plans)

    // ---- tap to play: the element is rebuilt ----

    @Test fun autoplayIsDroppedAndThePlayerWaitsForATap() {
        val out = rewrite(
            """<video src="clip.mp4" autoplay muted preload="auto" loop onplay="x()" crossorigin="anonymous" width="320" height="240"></video>""",
            mapOf("/clip.mp4" to playable()),
        )
        assertFalse(out, out.contains("autoplay", ignoreCase = true))
        assertFalse(out, out.contains("preload=\"auto\""))
        assertFalse(out, out.contains("onplay"))
        assertFalse(out, out.contains("crossorigin"))
        assertTrue(out, out.contains("<video controls preload=\"none\" controlslist=\"nodownload\" playsinline src=\"/.lns-media/$token/clip.mp4\""))
        assertTrue(out, out.contains(" width=\"320\" height=\"240\""))
        assertTrue(out, out.contains(" loop"))
        assertTrue(out, out.contains(" muted"))
        assertTrue(out, out.contains("Video, 2.1 MB. Tap play to download it; it is checked against the site&#39;s hash before it plays."))
    }

    @Test fun aRepeatedAttributeKeepsItsFirstValueSoAPagesPreloadCannotWin() {
        val attrs = LnsMedia.parseAttributes(""" src="a.mp4" preload="auto" preload="none" SRC="b.mp4" """)
        assertEquals("a.mp4", attrs["src"])
        assertEquals("auto", attrs["preload"])
        // ...and the rebuilt tag never carries the page's preload at all
        val out = rewrite("""<video preload="auto" src="clip.mp4"></video>""", mapOf("/clip.mp4" to playable()))
        assertEquals(1, Regex("preload=").findAll(out).count())
        assertTrue(out.contains("preload=\"none\""))
    }

    @Test fun tracksChildrenAndStrayTagsAreRemoved() {
        val out = rewrite(
            """<p>a</p><video src="clip.mp4"><track src="subs.vtt"><p>fallback text</p></video>""" +
                """<source src="loose.mp4"><track src="t.vtt"></video><audio autoplay src="x.mp3"><p>b</p>""",
            mapOf("/clip.mp4" to playable()),
        )
        assertFalse(out, out.contains("<track", ignoreCase = true))
        assertFalse(out, out.contains("fallback text"))
        assertFalse(out, out.contains("loose.mp4"))
        assertFalse(out, out.contains("<source", ignoreCase = true))
        assertFalse(out, out.contains("autoplay"))
        assertFalse(out, out.contains("<audio", ignoreCase = true))   // unclosed: removed, never a player
        assertEquals(1, Regex("<video ").findAll(out).count())
        assertTrue(out.contains("<p>b</p>"))
    }

    @Test fun removingAStrayTagNeverJoinsTheTextAroundItIntoANewPlayer() {
        val plans = mapOf("/clip.mp4" to playable())
        for (html in listOf(
            """<vid<video>eo src="x.mp4" autoplay muted>""",
            """<vid<audio>eo src="x.mp4" autoplay>""",
            """<vi<source src=a>deo src="clip.mp4" autoplay></vi<track>deo>""",
            """<vid<video></video>eo src="clip.mp4" autoplay></vid</video>eo>""",
            """<au<video/>dio autoplay src="a.mp3">""",
        )) {
            val out = rewrite(html, plans)
            assertFalse(out, Regex("<(video|audio)\\b", RegexOption.IGNORE_CASE).containsMatchIn(out.replace(Regex("<video controls preload=\"none\"[^>]*></video>"), "")))
            assertFalse(out, Regex("<\\w*(video|audio)[^>]*autoplay", RegexOption.IGNORE_CASE).containsMatchIn(out))
        }
    }

    // ---- same-site files only ----

    @Test fun onlySameSiteFilesArePlayed() {
        val page = "/docs/index.html"
        assertEquals("/docs/clip.mp4", LnsMedia.resolveSameSite("clip.mp4", page))
        assertEquals("/media/clip.mp4", LnsMedia.resolveSameSite("../media/clip.mp4", page))
        assertEquals("/clip.mp4", LnsMedia.resolveSameSite("/clip.mp4", page))
        assertEquals("/clip.mp4", LnsMedia.resolveSameSite("../../../../clip.mp4", page))
        assertEquals("/docs/clip.mp4", LnsMedia.resolveSameSite("https://lns-site.invalid/docs/clip.mp4", page))
        assertEquals("/docs/clip.mp4", LnsMedia.resolveSameSite("clip.mp4?x=1#t=3", page))
        for (bad in listOf(
            "https://example.org/clip.mp4", "http://example.org/clip.mp4", "//example.org/clip.mp4",
            "data:video/mp4;base64,AAAA", "blob:https://lns-site.invalid/1234", "cid://zDvZabc", "lns://other/clip.mp4",
            "file:///sdcard/clip.mp4", "content://media/1", "javascript:alert(1)", "HTTPS://evil.example/a.mp4",
            "\\\\evil\\a.mp4", "clip‮4pm.mp4", "", "  ", "#t=1", "/", "folder/",
            "https://lns-site.invalid:8443/clip.mp4", "https://user@lns-site.invalid/clip.mp4",
            "/.lns-media/$token/clip.mp4",
        )) {
            assertNull("expected $bad to be refused", LnsMedia.resolveSameSite(bad, page))
        }
    }

    @Test fun anOutsideFileGetsALineAndNoPlayer() {
        val out = rewrite(
            """<video src="https://example.org/a.mp4" autoplay></video><audio controls src="//cdn.example/x.mp3"></audio>""" +
                """<video src="page.html"></video><video></video>""",
            emptyMap(),
        )
        assertFalse(out, out.contains("<video", ignoreCase = true))
        assertFalse(out, out.contains("<audio", ignoreCase = true))
        assertFalse(out, out.contains("example"))
        assertTrue(out, out.contains("Video not loaded: it is not a file of this site."))
        assertTrue(out, out.contains("Audio not loaded: it is not a file of this site."))
        assertTrue(out, out.contains("Video not loaded: it is not a video or audio file this browser plays."))
        assertTrue(out, out.contains("Video not loaded: it names no file."))
    }

    @Test fun withoutSrcTheFirstSameSiteSourceIsUsedAndASrcAttributeWins() {
        val els = LnsMedia.scan(
            """<video><source src="https://example.org/a.webm" type="video/webm"><source src="b.webm"><source src="c.mp4"></video>""" +
                """<video src="https://example.org/x.mp4"><source src="ok.mp4"></video>""",
            "/index.html",
        )
        assertEquals("/b.webm", els[0].sitePath)
        assertNull(els[1].sitePath)   // a src attribute is used alone, as in HTML; its <source> children are ignored
    }

    @Test fun withoutAPlanAFileIsNotLoaded() {
        val out = LnsHtmlSanitizer.sanitizeHtml("""<html><head></head><body><video src="clip.mp4" autoplay></video></body></html>""").html
        assertFalse(out, out.contains("<video", ignoreCase = true))
        assertTrue(out, out.contains("Video not loaded: it could not be checked."))
    }

    @Test fun sanitizerRebuildsMediaWithThePagesOwnPath() {
        val out = LnsHtmlSanitizer.sanitizeHtml(
            """<html><head></head><body><video src="clip.mp4" autoplay onclick="x()"></video></body></html>""",
            pageSitePath = "/docs/index.html",
            mediaPlans = mapOf("/docs/clip.mp4" to playable()),
        ).html
        assertTrue(out, out.contains("src=\"/.lns-media/$token/clip.mp4\""))
        assertFalse(out, out.contains("autoplay"))
        assertFalse(out, out.contains("onclick"))
        assertTrue(out, out.contains("media-src 'self'"))
    }

    @Test fun posterOnlyFromThisSite() {
        val plans = mapOf("/clip.mp4" to playable())
        assertTrue(rewrite("""<video src="clip.mp4" poster="img/p.png"></video>""", plans).contains("poster=\"/img/p.png\""))
        assertFalse(rewrite("""<video src="clip.mp4" poster="https://t.example/p.png"></video>""", plans).contains("poster"))
        assertFalse(rewrite("""<video src="clip.mp4" poster="p.svg"></video>""", plans).contains("poster"))
    }

    @Test fun attributeValuesAreEscapedInTheRebuiltTag() {
        val plans = mapOf("/clip.mp4" to playable())
        val out = rewrite("""<video src="clip.mp4" title='say "hi" &lt;b&gt;' class="c&quot;d"></video>""", plans)
        assertTrue(out, out.contains("title=\"say &quot;hi&quot; &lt;b&gt;\""))
        assertTrue(out, out.contains("class=\"c&quot;d\""))
        // a '>' inside a value ends the tag early for this parser: it fails closed (no player, nothing of the tag kept)
        val odd = rewrite("""<video title="x>" autoplay src="clip.mp4"><script>x</script></video>""", plans)
        assertFalse(odd, odd.contains("<video"))
        assertFalse(odd, odd.contains("autoplay"))
        assertFalse(odd, odd.contains("<script>"))
    }

    // ---- the cap, shown before playing ----

    @Test fun sizesAndCapLines() {
        assertEquals("950 KB", LnsMedia.formatSize(950_000))
        assertEquals("1 KB", LnsMedia.formatSize(10))
        assertEquals("2.1 MB", LnsMedia.formatSize(2_100_000))
        assertEquals("1 MB", LnsMedia.formatSize(1_000_000))
        assertEquals("48 MB", LnsMedia.formatSize(48_200_000))
        assertEquals("50 MB", LnsMedia.formatSize(cap))

        assertEquals(LnsMedia.Plan.TooBig(80_000_000, cap), LnsMedia.planFor("video/mp4", 80_000_000, cap, false, token))
        assertEquals(LnsMedia.Plan.Playable(token, "video/mp4", cap, cap), LnsMedia.planFor("video/mp4", cap, cap, false, token))
        assertEquals(LnsMedia.Plan.Playable(token, "video/mp4", null, cap), LnsMedia.planFor("video/mp4", null, cap, false, token))
        assertEquals(LnsMedia.Plan.GatewayTooBig, LnsMedia.planFor("video/mp4", null, cap, true, token))
        assertTrue(LnsMedia.planFor("video/mp4", 10, 0, false, token) is LnsMedia.Plan.Refused)

        val big = rewrite("""<video src="big.mp4" autoplay></video>""", mapOf("/big.mp4" to LnsMedia.Plan.TooBig(80_000_000, cap)))
        assertFalse(big, big.contains("<video"))
        assertTrue(big, big.contains("Video not loaded: it is 80 MB, over this browser&#39;s 50 MB limit (Settings &gt; Browser)."))
        val unknown = rewrite("""<audio src="a.mp3"></audio>""", mapOf("/a.mp3" to LnsMedia.Plan.Playable(token, "audio/mpeg", null, cap)))
        assertTrue(unknown, unknown.contains("<audio controls preload=\"none\" controlslist=\"nodownload\" src=\"/.lns-media/$token/a.mp3\""))
        assertTrue(unknown, unknown.contains("Audio, size not known (up to 50 MB)."))
    }

    @Test fun meteredNetworksAskOver10MbOrWhenTheSizeIsUnknown() {
        assertFalse(LnsMedia.needsMeteredConsent(false, 80_000_000))
        assertFalse(LnsMedia.needsMeteredConsent(true, 10_000_000))
        assertTrue(LnsMedia.needsMeteredConsent(true, 10_000_001))
        assertTrue(LnsMedia.needsMeteredConsent(true, null))
        assertEquals(50, LnsMedia.DEFAULT_CAP_MB)
        assertEquals(0L, LnsMedia.capBytes(0))
        assertEquals(200 * LnsMedia.MB, LnsMedia.capBytes(999))
    }

    @Test fun capSettingDefaultsTo50AndKeepsOnlyTheOfferedChoices() {
        val dir = Files.createTempDirectory("lns-settings").toFile()
        try {
            assertEquals(50, LnsBrowserSettings.mediaCapMb(dir))
            assertTrue(LnsBrowserSettings.setMediaCapMb(dir, 10))
            assertEquals(10, LnsBrowserSettings.mediaCapMb(dir))
            assertTrue(LnsBrowserSettings.setMediaCapMb(dir, 0))
            assertEquals(0, LnsBrowserSettings.mediaCapMb(dir))
            assertFalse(LnsBrowserSettings.setMediaCapMb(dir, 7))
            assertFalse(LnsBrowserSettings.setMediaCapMb(dir, 5000))
            assertEquals(0, LnsBrowserSettings.mediaCapMb(dir))
            // a hand-edited file: out of range or not a number falls back to 50; the Storage node setting is kept
            LnsBrowserSettings.file(dir).writeText("""{"media_max_mb": 9999, "storage_url": "https://storage.example/api/storage/v1"}""")
            assertEquals(50, LnsBrowserSettings.mediaCapMb(dir))
            LnsBrowserSettings.file(dir).writeText("""{"media_max_mb": "lots"}""")
            assertEquals(50, LnsBrowserSettings.mediaCapMb(dir))
            LnsBrowserSettings.file(dir).writeText("""{"media_max_mb": 1}""")
            assertEquals(1, LnsBrowserSettings.mediaCapMb(dir))
            assertTrue(LnsBrowserSettings.setMediaCapMb(dir, 50))
            assertFalse(LnsBrowserSettings.file(dir).exists())   // the default is not written
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- the player's address ----

    @Test fun onlyTheTokenAddressReachesThePlayerAndPlainMediaPathsAreRefused() {
        assertEquals(token, LnsMedia.tokenFromUrl("https://lns-site.invalid/.lns-media/$token/clip.mp4"))
        for (bad in listOf(
            "https://lns-site.invalid/.lns-media/${token}0/clip.mp4",
            "https://lns-site.invalid/.lns-media/ABCDEF0123456789abcdef0123456789/clip.mp4",
            "https://lns-site.invalid/.lns-media/$token/a/clip.mp4",
            "https://lns-site.invalid/.lns-media/$token/",
            "http://lns-site.invalid/.lns-media/$token/clip.mp4",
            "https://lns-site.invalid:444/.lns-media/$token/clip.mp4",
            "https://evil.example/.lns-media/$token/clip.mp4",
            "https://lns-site.invalid/x/.lns-media/$token/clip.mp4",
        )) {
            assertNull(bad, LnsMedia.tokenFromUrl(bad))
        }
        assertEquals("/.lns-media/$token/my_clip_.mp4", LnsMedia.tokenPath(token, "/a/my clip!.mp4"))
        assertEquals(32, LnsMedia.newToken().length)
        assertTrue(LnsMedia.newToken() != LnsMedia.newToken())

        // a plain request for a media file (an <img>, a stylesheet, a link) never downloads it
        for (url in listOf(
            "https://lns-site.invalid/clip.mp4", "https://lns-site.invalid/a/b.webm", "https://lns-site.invalid/s.MP3",
            "https://lns-site.invalid/.lns-media/$token/clip.mp4", "https://lns-site.invalid/.lns-media",
        )) {
            assertTrue(url, LnsLinkPolicy.decideSubresourceRequest(url) is LnsLinkPolicy.SubresourceDecision.Block)
        }
        assertTrue(LnsMedia.isRangeRequest(mapOf("range" to "bytes=0-")))
        assertFalse(LnsMedia.isRangeRequest(mapOf("Accept" to "*/*")))
        assertEquals("video/mp4", LnsLinks.mimeForPath("/a/clip.mp4"))
        assertEquals("audio/mpeg", LnsLinks.mimeForPath("/a/x.mp3"))
    }

    @Test fun rangesFromTheCheckedCopy() {
        val t = 1000L
        assertEquals(LnsMedia.RangeAnswer.Full, LnsMedia.parseRange(null, t))
        assertEquals(LnsMedia.RangeAnswer.Partial(0, 999), LnsMedia.parseRange("bytes=0-", t))
        assertEquals(LnsMedia.RangeAnswer.Partial(100, 199), LnsMedia.parseRange("bytes=100-199", t))
        assertEquals(LnsMedia.RangeAnswer.Partial(900, 999), LnsMedia.parseRange("bytes=900-5000", t))
        assertEquals(LnsMedia.RangeAnswer.Partial(500, 999), LnsMedia.parseRange("bytes=-500", t))
        assertEquals(LnsMedia.RangeAnswer.Partial(0, 999), LnsMedia.parseRange("bytes=-5000", t))
        assertEquals(LnsMedia.RangeAnswer.Unsatisfiable, LnsMedia.parseRange("bytes=1000-", t))
        assertEquals(LnsMedia.RangeAnswer.Unsatisfiable, LnsMedia.parseRange("bytes=-0", t))
        for (odd in listOf("bytes=5-1", "bytes=a-b", "items=0-1", "bytes=0-1,5-9", "bytes=", "bytes=-", "bytes=99999999999999999999-")) {
            assertEquals(odd, LnsMedia.RangeAnswer.Full, LnsMedia.parseRange(odd, t))
        }
    }

    // ---- only checked bytes play ----

    private class StreamSource(
        override val label: String,
        val bytes: ByteArray?,
        val declared: Long? = bytes?.size?.toLong(),
        val failWith: IOException? = null,
    ) : LnsVerifier.ByteSource {
        var opened = 0
        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? = throw AssertionError("media must stream")
        override fun openStream(name: String, cid: String): LnsVerifier.BlobStream? {
            opened++
            failWith?.let { throw it }
            return bytes?.let { LnsVerifier.BlobStream(ByteArrayInputStream(it), declared) }
        }
    }

    private val clip = ByteArray(300_000) { (it * 31 + 7).toByte() }
    private val clipSha = LnsCrypto.sha256Hex(clip)

    private fun download(vararg sources: LnsVerifier.ByteSource, pinned: Long? = null, capBytes: Long = cap, dir: File): LnsMedia.Download =
        LnsMedia.downloadVerified("fixvideo", "zDvZClip0001", clipSha, pinned, capBytes, sources.toList(), dir, token)

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("lns-media").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun rightBytesAreKeptAndHashChecked() = withDir { dir ->
        val res = download(StreamSource("Logos Storage", clip), dir = dir)
        assertTrue(res.toString(), res is LnsMedia.Download.Ok)
        val f = (res as LnsMedia.Download.Ok).file
        assertEquals(clipSha, LnsCrypto.sha256Hex(f.readBytes()))
        assertEquals("$token.media", f.name)
        assertFalse(File(dir, "$token.part").exists())
    }

    @Test fun oneChangedByteIsRefusedAndNothingIsKept() = withDir { dir ->
        val tampered = clip.copyOf().also { it[1234] = (it[1234] + 1).toByte() }
        val res = download(StreamSource("Public gateway (byte source)", tampered), dir = dir)
        assertTrue(res.toString(), res is LnsMedia.Download.Unverified)
        assertTrue((res as LnsMedia.Download.Unverified).message.contains("doesn't match the SHA-256"))
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun aBadSourceIsSkippedForTheNextOne() = withDir { dir ->
        val tampered = clip.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val first = StreamSource("Logos Storage", tampered)
        val second = StreamSource("Public gateway (byte source)", clip)
        val res = download(first, second, dir = dir)
        assertTrue(res.toString(), res is LnsMedia.Download.Ok)
        assertEquals("Public gateway (byte source)", (res as LnsMedia.Download.Ok).sourceLabel)
    }

    @Test fun overTheCapIsCutOffWhateverTheSourceSays() = withDir { dir ->
        // says nothing about its size: cut off at the cap while streaming
        val quiet = StreamSource("Logos Storage", clip, declared = null)
        assertEquals(LnsMedia.Download.TooBig(100_000), download(quiet, capBytes = 100_000, dir = dir))
        assertEquals(0, dir.listFiles()!!.size)
        // lies that it is small: still cut off
        val liar = StreamSource("Logos Storage", clip, declared = 10)
        assertEquals(LnsMedia.Download.TooBig(100_000), download(liar, capBytes = 100_000, dir = dir))
        assertEquals(0, dir.listFiles()!!.size)
        // says it is too big: not read
        val honest = StreamSource("Logos Storage", clip)
        assertEquals(LnsMedia.Download.TooBig(100_000), download(honest, capBytes = 100_000, dir = dir))
        // pinned too big in a manifest: no source is asked
        val unasked = StreamSource("Logos Storage", clip)
        assertEquals(LnsMedia.Download.TooBig(100_000), download(unasked, pinned = 300_000, capBytes = 100_000, dir = dir))
        assertEquals(0, unasked.opened)
        // exactly the cap is fine
        assertTrue(download(StreamSource("Logos Storage", clip), capBytes = clip.size.toLong(), dir = dir) is LnsMedia.Download.Ok)
    }

    @Test fun aPinnedSizeMustMatchToo() = withDir { dir ->
        val res = download(StreamSource("Logos Storage", clip), pinned = clip.size + 1L, dir = dir)
        assertTrue(res.toString(), res is LnsMedia.Download.Unverified)
    }

    @Test fun gatewayRefusingABigFileAndMissingFiles() = withDir { dir ->
        val gw = StreamSource("Public gateway (byte source)", null, failWith = LnsVerifier.SourceTooLargeException("413"))
        assertEquals(LnsMedia.Download.GatewayTooBig, download(gw, dir = dir))
        assertEquals(LnsMedia.Download.NotFound, download(StreamSource("Logos Storage", null), dir = dir))
        val down = StreamSource("Logos Storage", null, failWith = IOException("connection refused"))
        val res = download(down, dir = dir)
        assertTrue(res.toString(), res is LnsMedia.Download.Error)
        assertTrue(download(dir = dir) is LnsMedia.Download.Error)
        val noHash = LnsMedia.downloadVerified("n", "zDvZClip0001", "not-a-hash", null, cap, listOf(StreamSource("s", clip)), dir, token)
        assertTrue(noHash is LnsMedia.Download.Unverified)
    }

    @Test fun cancelledDownloadsLeaveNothing() = withDir { dir ->
        var calls = 0
        val res = LnsMedia.downloadVerified(
            "fixvideo", "zDvZClip0001", clipSha, null, cap, listOf(StreamSource("Logos Storage", clip)), dir, token,
            cancelled = { ++calls > 2 },
        )
        assertEquals(LnsMedia.Download.Cancelled, res)
        assertEquals(0, dir.listFiles()!!.size)
    }

    // ---- finding the file in the site's tree, without downloading it ----

    @Test fun lookupFindsAFileOfTheTreeWithoutFetchingIt() {
        val sub = "# lns-links/1\nclip.mp4 zDvZClip0001 $clipSha\n".toByteArray(StandardCharsets.UTF_8)
        val subSha = LnsCrypto.sha256Hex(sub)
        val root = LnsLinks.parseLinksList(
            "# lns-links/1\nindex.html zDvZIndex0001 ${"a".repeat(64)}\nmedia/ zDvZMediaDir01 $subSha\nnohash.mp4 zDvZNoHash0001\n"
                .toByteArray(StandardCharsets.UTF_8),
        )
        val fetched = ArrayList<String>()
        val storage = object : LnsVerifier.ByteSource {
            override val label = "Logos Storage"
            override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? {
                fetched.add(cid)
                return if (cid == "zDvZMediaDir01") sub else null
            }
            override fun probeSize(name: String, cid: String): Long? = if (cid == "zDvZClip0001") 300_000L else null
        }
        val session = LnsVerifier.VerifiedSiteSession(
            name = "fixvideo", rootKind = LnsVerifier.RootKind.LINKS, rootCid = "zDvZRoot00001", rootSha256 = "b".repeat(64),
            rpcHost = "rpc", sourceLabel = "Logos Storage", rootLinks = root, primarySource = storage,
        )
        val found = session.lookupFile("/media/clip.mp4")
        assertEquals(LnsVerifier.FileLookup.Found(LnsVerifier.FileRef("/media/clip.mp4", "zDvZClip0001", clipSha, null)), found)
        assertEquals(listOf("zDvZMediaDir01"), fetched)   // the folder list, never the file
        assertEquals(LnsVerifier.FileLookup.NotFound, session.lookupFile("/media/other.mp4"))
        assertEquals(LnsVerifier.FileLookup.NotFound, session.lookupFile("/media"))
        assertTrue(session.lookupFile("/nohash.mp4") is LnsVerifier.FileLookup.Unverified)
        assertEquals(LnsVerifier.SizeProbe(300_000L, false), session.probeSize("zDvZClip0001", System.currentTimeMillis() + 5_000))
        assertNotNull(session.mediaSources.singleOrNull())

        val onChain = LnsVerifier.VerifiedSiteSession(
            name = "x", rootKind = LnsVerifier.RootKind.ON_CHAIN, rootCid = null, rootSha256 = null, rpcHost = "rpc", sourceLabel = "On chain",
        )
        assertEquals(LnsVerifier.FileLookup.NotFound, onChain.lookupFile("/clip.mp4"))
    }

    @Test fun aManifestMayPinABigMediaSizeButNotABigPage() {
        val sha = "c".repeat(64)
        val m = LnsLinks.tryParseManifest(
            """{"kind":"lns-site-manifest","version":1,"files":{"/v.mp4":{"cid":"zDvZVideo00001","sha256":"$sha","size":40000000}}}"""
                .toByteArray(StandardCharsets.UTF_8),
        )
        assertEquals(40_000_000L, m!!.files["/v.mp4"]!!.size)
        try {
            LnsLinks.tryParseManifest(
                """{"kind":"lns-site-manifest","version":1,"files":{"/p.html":{"cid":"zDvZPage000001","sha256":"$sha","size":40000000}}}"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            throw AssertionError("a 40 MB page was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }
}
