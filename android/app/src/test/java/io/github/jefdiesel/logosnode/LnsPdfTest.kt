package io.github.jefdiesel.logosnode

import com.github.luben.zstd.Zstd
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Random

/**
 * Pure-Kotlin JVM unit tests for LNS Browser PDF handling:
 * - finding PDF frames (`<iframe>`, `<embed>`, `<object>`) and links in sanitized HTML;
 * - replacing valid same-site PDF embeds with plain cards while keeping frames stripped;
 * - cap choice (in-page 8 MiB / 128 pieces vs viewer 64 MiB / MAX_PIECES) and 10 MB mobile-data ask;
 * - verified disk cache with 200 MB eviction and streamed-to-file verified PDF fetching;
 * - viewer page layout, lazy render range, page counter, and pinch-zoom math.
 */
class LnsPdfTest {

    private val lan03Cid = "zz3MgqSM53Bm3SjaFHfR6XYZQoHrdVLBfaVyaWrapvCCeN8TheXNY"
    private val account = ByteArray(32) { 0x11 }
    private val program = ByteArray(32) { 0x42 }
    private val programId = LezChunk.base58Encode(program)

    private class FakeRpc : LezChunk.TransactionFetcher {
        val txs = HashMap<String, ByteArray>()
        var calls = 0

        fun put(account: ByteArray, program: ByteArray, ix: LezChunk.Instruction): ByteArray {
            val raw = LezChunk.encodePublicTransaction(account, program, LezChunk.encodeInstruction(ix))
            val hash = LezChunk.publicTxHash(raw)
            txs[LezChunk.hexEncode(hash)] = raw
            return hash
        }

        override fun fetchTransaction(txHashHex: String): ByteArray? {
            synchronized(this) { calls++ }
            return txs[txHashHex.lowercase()]
        }
    }

    private class FakeStreamSource(
        override val label: String,
        val bytes: ByteArray?,
        val declared: Long? = bytes?.size?.toLong(),
    ) : LnsVerifier.ByteSource {
        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? =
            throw AssertionError("PDF download must stream, not buffer in fetch()")

        override fun openStream(name: String, cid: String): LnsVerifier.BlobStream? =
            bytes?.let { LnsVerifier.BlobStream(ByteArrayInputStream(it), declared) }
    }

    private fun fakePdf(size: Int = 4096, seed: Long = 3L): ByteArray {
        val hdr = "%PDF-1.6\n".toByteArray(StandardCharsets.US_ASCII)
        val out = ByteArray(maxOf(size, hdr.size))
        Random(seed).nextBytes(out)
        System.arraycopy(hdr, 0, out, 0, hdr.size)
        return out
    }

    private fun putChunkPdf(
        rpc: FakeRpc,
        data: ByteArray,
        pieceSize: Int = 512,
        filename: String = "lan-issue-03.pdf",
        zstd: Boolean = false,
    ): Pair<String, String> {
        val stored = if (zstd) Zstd.compress(data, 9) else data
        val bundle = LezChunk.buildBundle(stored, pieceSize)
        val pieceHashes = bundle.pieces.mapIndexed { i, bytes ->
            rpc.put(account, program, LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, i, bundle.total, bytes)))
        }
        val manifest = LezChunk.Manifest(
            version = if (zstd) LezChunk.VERSION_2 else LezChunk.VERSION_1,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = bundle.pieceSize,
            total = bundle.total,
            fileSha256 = LezChunk.sha256(data),
            filename = filename,
            mime = "application/pdf",
            pieceTxs = pieceHashes,
            encoding = if (zstd) LezChunk.ENCODING_ZSTD else LezChunk.ENCODING_NONE,
            originalSize = data.size.toLong(),
        )
        val manifestHash = rpc.put(account, program, LezChunk.Instruction.ManifestIx(manifest))
        return LezChunk.cidFromHash(manifestHash) to LezChunk.hexEncode(manifest.fileSha256)
    }

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("lns-pdf-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- 1. Finding PDF frames & links in sanitized HTML ----

    @Test fun lan03IframeBecomesPlainCardWithAutoOpenAndNoIframeSurvives() {
        val raw = """<iframe class="lns-pdf" src="/.lez/$lan03Cid?lns-view=inline" title="lan-issue-03"></iframe>"""
        val target = LnsPdf.PdfTarget.LezCid(lan03Cid)
        val plans = mapOf<LnsPdf.PdfTarget, LnsPdf.PdfPlan>(
            target to LnsPdf.PdfPlan.Openable(26_598_171L),
        )

        val frames = LnsPdf.scanFrames(raw, "/")
        assertEquals(1, frames.size)
        assertEquals(target, frames[0].target)
        assertEquals("lan-issue-03", frames[0].title)
        assertTrue(LnsPdf.isPdfOnlyPage(raw, "/"))

        val prepared = LnsHtmlSanitizer.sanitizeHtml(
            rawHtml = raw,
            pageSitePath = "/",
            pdfPlans = plans,
            darkTheme = false,
        )
        assertFalse(prepared.html, prepared.html.contains("<iframe", ignoreCase = true))
        assertTrue(prepared.html, prepared.html.contains("frame-src 'none'"))
        assertTrue(prepared.html, prepared.html.contains("lan-issue-03"))
        assertTrue(prepared.html, prepared.html.contains("27 MB"))
        assertTrue(prepared.html, prepared.html.contains("Open PDF"))
        assertTrue(prepared.html, prepared.html.contains("""href="/.lez/$lan03Cid""""))
        assertNotNull(prepared.autoOpenPdf)
        assertEquals(target, prepared.autoOpenPdf!!.target)
        assertEquals("lan-issue-03", prepared.autoOpenPdf!!.title)

        // Plain words: no "CID", "manifest", or "sha256" in visible card text.
        val visibleText = prepared.html
            .replace(Regex("<style[^>]*>.*?</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "")
            .replace(Regex("<[^>]*>"), " ")
        assertFalse(visibleText, visibleText.contains("cid", ignoreCase = true))
        assertFalse(visibleText, visibleText.contains("manifest", ignoreCase = true))
        assertFalse(visibleText, visibleText.contains("sha256", ignoreCase = true))
    }

    @Test fun embedObjectAndSitePdfFramesBecomeCardsWhileExternalAndNonPdfStayStripped() {
        val raw = """
            <!doctype html>
            <html><head><title>Library</title></head><body>
              <h1>Papers</h1>
              <embed src="docs/paper.pdf" title="Paper One">
              <object data="../shared/guide.PDF" onload="evil()"><p>fallback</p></object>
              <iframe src="https://evil.example/a.pdf" title="Evil"></iframe>
              <iframe src="/other.html" title="NotPdf"></iframe>
              <iframe src="/.lez/not-a-valid-lez-cid" title="BadCid"></iframe>
              <script>var s = '<iframe src="/fake.pdf" title="InScript"></iframe>';</script>
            </body></html>
        """.trimIndent()

        val frames = LnsPdf.scanFrames(raw, "/sub/index.html")
        assertEquals(2, frames.size)
        assertEquals(LnsPdf.PdfTarget.SiteFile("/sub/docs/paper.pdf"), frames[0].target)
        assertEquals("Paper One", frames[0].title)
        assertEquals(LnsPdf.PdfTarget.SiteFile("/shared/guide.PDF"), frames[1].target)
        assertEquals("PDF", frames[1].title) // no title attribute -> defaults to "PDF"

        val prepared = LnsHtmlSanitizer.sanitizeHtml(raw, pageSitePath = "/sub/index.html")
        assertNull("Page with heading and two PDFs must not auto-open", prepared.autoOpenPdf)
        assertFalse(prepared.html, prepared.html.contains("<iframe", ignoreCase = true))
        assertFalse(prepared.html, prepared.html.contains("<embed", ignoreCase = true))
        assertFalse(prepared.html, prepared.html.contains("<object", ignoreCase = true))
        assertFalse(prepared.html, prepared.html.contains("<script", ignoreCase = true))
        assertFalse(prepared.html, prepared.html.contains("onload=", ignoreCase = true))
        assertFalse(prepared.html, prepared.html.contains("Evil"))
        assertFalse(prepared.html, prepared.html.contains("NotPdf"))
        assertFalse(prepared.html, prepared.html.contains("BadCid"))
        assertFalse(prepared.html, prepared.html.contains("InScript"))
        assertTrue(prepared.html, prepared.html.contains("Paper One"))
        assertTrue(prepared.html, prepared.html.contains("""href="/sub/docs/paper.pdf""""))
        assertTrue(prepared.html, prepared.html.contains("""href="/shared/guide.PDF""""))
    }

    @Test fun pdfOnlyPageDetectionHandlesWrapperAndRejectsExtraContent() {
        val wrapped = """
            <!doctype html>
            <html>
              <head><meta charset="utf-8"><title>Issue 3</title><style>body{margin:0}</style></head>
              <body><main><iframe src="/.lez/$lan03Cid?lns-view=inline" title="lan-issue-03"></iframe></main></body>
            </html>
        """.trimIndent()
        assertTrue(LnsPdf.isPdfOnlyPage(wrapped, "/"))

        val withText = """<html><body><p>Intro</p><iframe src="/doc.pdf"></iframe></body></html>"""
        assertFalse(LnsPdf.isPdfOnlyPage(withText, "/"))

        val withImage = """<html><body><img src="cover.png"><iframe src="/doc.pdf"></iframe></body></html>"""
        assertFalse(LnsPdf.isPdfOnlyPage(withImage, "/"))

        val twoFrames = """<iframe src="/a.pdf"></iframe><iframe src="/b.pdf"></iframe>"""
        assertFalse(LnsPdf.isPdfOnlyPage(twoFrames, "/"))
    }

    @Test fun titleAttributeInjectionIsEscapedInCard() {
        val raw = """<iframe src="/doc.pdf" title='Bad &quot;Title&quot; &lt;script&gt;alert(1)&lt;/script&gt;' onclick="x()"></iframe>"""
        val prepared = LnsHtmlSanitizer.sanitizeHtml(raw)
        assertFalse(prepared.html, prepared.html.contains("<script", ignoreCase = true))
        assertFalse(prepared.html, prepared.html.contains("onclick=", ignoreCase = true))
        assertTrue(prepared.html, prepared.html.contains("&lt;script&gt;"))
    }

    @Test fun directPdfLinksAreDetectedAndRoutedToOpenPdfWhileSubresourcesAreBlocked() {
        val html = """
            <p><a href="/.lez/$lan03Cid?lns-view=inline">Read Issue 3</a></p>
            <p><a href="docs/spec.pdf">Spec PDF</a></p>
            <p><a href="https://example.org/ext.pdf">External PDF</a></p>
        """.trimIndent()
        val links = LnsPdf.scanLinks(html, "/index.html")
        assertEquals(2, links.size)
        assertEquals(LnsPdf.PdfTarget.LezCid(lan03Cid), links[0].target)
        assertEquals("Read Issue 3", links[0].title)
        assertEquals(LnsPdf.PdfTarget.SiteFile("/docs/spec.pdf"), links[1].target)
        assertEquals("Spec PDF", links[1].title)

        // Navigation decisions
        val lezNav = LnsLinkPolicy.decideNavigation(
            "https://lns-site.invalid/.lez/$lan03Cid?lns-view=inline",
            "lan-03",
            "/index.html",
        )
        assertEquals(LnsLinkPolicy.NavDecision.OpenPdf(LnsPdf.PdfTarget.LezCid(lan03Cid)), lezNav)

        val sitePdfNav = LnsLinkPolicy.decideNavigation(
            "https://lns-site.invalid/docs/spec.pdf",
            "alice",
            "/index.html",
        )
        assertEquals(LnsLinkPolicy.NavDecision.OpenPdf(LnsPdf.PdfTarget.SiteFile("/docs/spec.pdf")), sitePdfNav)

        // External PDF still requires external link confirmation, never opens in PDF viewer
        val extNav = LnsLinkPolicy.decideNavigation("https://example.org/ext.pdf", "alice", "/index.html")
        assertTrue(extNav is LnsLinkPolicy.NavDecision.ConfirmExternalHttps)

        // Subresource requests for PDFs are blocked so <img src="big.pdf"> cannot trigger downloads
        assertTrue(
            LnsLinkPolicy.decideSubresourceRequest("https://lns-site.invalid/docs/spec.pdf")
                is LnsLinkPolicy.SubresourceDecision.Block
        )
        assertTrue(
            LnsLinkPolicy.decideSubresourceRequest("https://lns-site.invalid/.lns-pdf/current")
                is LnsLinkPolicy.SubresourceDecision.Block
        )
    }

    // ---- 2. Cap choice & mobile data ----

    @Test fun capsDifferBetweenInPageAndViewerAndMeteredAsksOver10Mb() {
        val inPage = LnsPdf.capFor(inViewer = false)
        assertEquals(8L * 1024L * 1024L, inPage.maxBytes)
        assertEquals(128, inPage.maxPieces)

        val viewer = LnsPdf.capFor(inViewer = true)
        assertEquals(64L * 1024L * 1024L, viewer.maxBytes)
        assertEquals(LezChunk.MAX_PIECES, viewer.maxPieces)

        // Mobile data ask at 10 MB (decimal, same as LnsMedia)
        assertFalse(LnsPdf.needsMeteredConsent(metered = false, sizeBytes = 60_000_000L))
        assertFalse(LnsPdf.needsMeteredConsent(metered = true, sizeBytes = 10_000_000L))
        assertTrue(LnsPdf.needsMeteredConsent(metered = true, sizeBytes = 10_000_001L))
        assertTrue(LnsPdf.needsMeteredConsent(metered = true, sizeBytes = 26_598_171L))
        assertTrue(LnsPdf.needsMeteredConsent(metered = true, sizeBytes = null))

        // Progress text
        assertEquals("Loading PDF… 12 of 27 MB", LnsPdf.formatProgress(12_000_000L, 26_598_171L))
        assertEquals("Loading PDF… 2.5 of 5 MB", LnsPdf.formatProgress(2_500_000L, 5_000_000L))
        assertEquals("Loading PDF… 400 of 800 KB", LnsPdf.formatProgress(400_000L, 800_000L))
        assertEquals("Loading PDF… 3.2 MB", LnsPdf.formatProgress(3_200_000L, null))
    }

    // ---- 3. Verified PDF disk cache & 200 MB eviction ----

    @Test fun pdfCacheVerifiesHashDeletesCorruptionAndEvictsOldestBeyondLimit() = withDir { dir ->
        val cache = LnsPdf.PdfCache(dir, maxBytes = 5_000L)
        val a = fakePdf(2_000, seed = 1)
        val b = fakePdf(2_000, seed = 2)
        val c = fakePdf(2_000, seed = 3)
        val shaA = LnsCrypto.sha256Hex(a)
        val shaB = LnsCrypto.sha256Hex(b)
        val shaC = LnsCrypto.sha256Hex(c)

        val fileA = cache.putVerifiedBytes(a, shaA)
        fileA.setLastModified(1_000L)
        val fileB = cache.putVerifiedBytes(b, shaB)
        fileB.setLastModified(2_000L)

        // Both fit under 5,000 bytes
        assertNotNull(cache.getVerified(shaA))
        assertNotNull(cache.getVerified(shaB))
        // Make A oldest again explicitly so adding C evicts A
        fileA.setLastModified(1_000L)
        fileB.setLastModified(2_000L)

        val fileC = cache.putVerifiedBytes(c, shaC)
        assertFalse("Oldest file A should be evicted", fileA.exists())
        assertTrue("Newer file B should stay", fileB.exists())
        assertTrue("Newest file C should stay", fileC.exists())

        // Corrupt B on disk -> getVerified must refuse and delete it
        val corrupted = b.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
        fileB.writeBytes(corrupted)
        assertNull("Corrupted cache entry must be refused", cache.getVerified(shaB))
        assertFalse("Corrupted cache entry must be deleted", fileB.exists())
    }

    // ---- 4. End-to-end streamed verified PDF download ----

    @Test fun downloadLezPdfStreamsCachesAndRespectsMeteredConsentAndWrongHash() = withDir { dir ->
        val cache = LnsPdf.PdfCache(dir)
        val pdf = fakePdf(6_000, seed = 42)
        val rpc = FakeRpc()
        val (cid, sha) = putChunkPdf(rpc, pdf, pieceSize = 512, filename = "lan-issue-03.pdf", zstd = true)

        // Declining mobile-data consent cancels before downloading any pieces
        val declined = LnsPdf.downloadLezPdf(
            cid = cid,
            fetcher = rpc,
            cache = cache,
            allowedProgramIds = listOf(programId),
            beforeDownload = { size ->
                assertEquals(pdf.size.toLong(), size)
                false
            },
        )
        assertEquals(LnsPdf.PdfDownload.Cancelled, declined)
        assertEquals(1, rpc.calls) // manifest only; zero pieces fetched

        // Accepting downloads, verifies, and caches
        var beforeCalls = 0
        val ok = LnsPdf.downloadLezPdf(
            cid = cid,
            fetcher = rpc,
            cache = cache,
            allowedProgramIds = listOf(programId),
            beforeDownload = { beforeCalls++; true },
        )
        assertTrue("Expected Ok, got $ok", ok is LnsPdf.PdfDownload.Ok)
        val okRes = ok as LnsPdf.PdfDownload.Ok
        assertFalse(okRes.fromCache)
        assertEquals("lan-issue-03.pdf", okRes.title)
        assertEquals(sha, okRes.sha256)
        assertArrayEquals(pdf, okRes.file.readBytes())
        assertEquals(1, beforeCalls)

        // Second open hits verified cache: zero piece fetches and no mobile-data prompt
        val callsAfterFirst = rpc.calls
        val cached = LnsPdf.downloadLezPdf(
            cid = cid,
            fetcher = rpc,
            cache = cache,
            allowedProgramIds = listOf(programId),
            beforeDownload = { throw AssertionError("Cached PDF must not prompt for download") },
        )
        assertTrue(cached is LnsPdf.PdfDownload.Ok)
        assertTrue((cached as LnsPdf.PdfDownload.Ok).fromCache)
        assertEquals(callsAfterFirst + 1, rpc.calls) // manifest check only

        // Disagreeing parent SHA-256 is refused immediately
        val wrongPin = LnsPdf.downloadLezPdf(
            cid = cid,
            fetcher = rpc,
            cache = cache,
            allowedProgramIds = listOf(programId),
            expectedSha256 = "0".repeat(64),
        )
        assertTrue(wrongPin is LnsPdf.PdfDownload.Unverified)

        // Non-PDF bytes (e.g. HTML disguised as PDF) are refused and never cached
        val htmlBytes = "<html><body>not a pdf</body></html>".toByteArray(StandardCharsets.UTF_8)
        val (htmlCid, _) = putChunkPdf(rpc, htmlBytes, pieceSize = 64, filename = "fake.pdf")
        val notPdf = LnsPdf.downloadLezPdf(
            cid = htmlCid,
            fetcher = rpc,
            cache = cache,
            allowedProgramIds = listOf(programId),
        )
        assertTrue("Non-PDF bytes must be refused, got $notPdf", notPdf is LnsPdf.PdfDownload.Unverified)
    }

    @Test fun downloadSiteStoragePdfStreamsVerifiesAndRefusesWrongHash() = withDir { dir ->
        val cache = LnsPdf.PdfCache(dir)
        val pdf = fakePdf(8_000, seed = 9)
        val sha = LnsCrypto.sha256Hex(pdf)
        val ref = LnsVerifier.FileRef("/docs/book.pdf", "zDvZBookPdf00001", sha, pdf.size.toLong())

        val tampered = pdf.copyOf().also { it[500] = (it[500].toInt() xor 0x01).toByte() }
        val bad = LnsPdf.downloadSiteStoragePdf(
            siteName = "alice",
            ref = ref,
            sources = listOf(FakeStreamSource("Logos Storage", tampered)),
            cache = cache,
        )
        assertTrue("Tampered storage PDF must be refused, got $bad", bad is LnsPdf.PdfDownload.Unverified)
        assertEquals(0, dir.listFiles()!!.size)

        val good = LnsPdf.downloadSiteStoragePdf(
            siteName = "alice",
            ref = ref,
            sources = listOf(FakeStreamSource("Logos Storage", pdf)),
            cache = cache,
        )
        assertTrue("Expected Ok, got $good", good is LnsPdf.PdfDownload.Ok)
        assertArrayEquals(pdf, (good as LnsPdf.PdfDownload.Ok).file.readBytes())
        assertEquals("book.pdf", good.title)
    }

    // ---- 5. PDF viewer geometry, lazy render range, page counter, pinch zoom ----

    @Test fun pdfViewerMathComputesLayoutVisibleRangeCounterAndZoom() {
        val dims = List(40) { 612 to 792 } // 40 US Letter pages
        val layout = PdfViewerMath.layoutPages(dims, viewWidth = 1000, padPx = 20, gapPx = 20)
        assertEquals(40, layout.boxes.size)
        assertEquals(960, layout.boxes[0].baseWidth)
        assertEquals(1242, layout.boxes[0].baseHeight)
        assertEquals(20, layout.boxes[0].baseTop)

        // At top of document, viewport height 1800 -> pages 0 and 1 visible, renderOrder adds buffer page 2
        val visTop = PdfViewerMath.visiblePageRange(layout, scale = 1f, scrollY = 0f, viewHeight = 1800)
        assertEquals(0..1, visTop)
        assertEquals(listOf(0, 1, 2), PdfViewerMath.renderOrder(layout, 1f, 0f, 1800, buffer = 1))
        assertEquals("1 / 40", PdfViewerMath.pageCounterText(PdfViewerMath.currentPageIndex(layout, 1f, 0f, 1800), 40))

        // Scrolled so page index 2 (page 3) is centered
        val page2Center = layout.boxes[2].baseTop + layout.boxes[2].baseHeight / 2f
        val scrollForPage3 = (page2Center - 900f).coerceAtLeast(0f)
        assertEquals(2, PdfViewerMath.currentPageIndex(layout, 1f, scrollForPage3, 1800))
        assertEquals("3 / 40", PdfViewerMath.pageCounterText(2, 40))

        // Pinch zoom around (500, 900) keeps the document point pinned
        val (zx, zy) = PdfViewerMath.zoomAroundFocus(
            layout = layout,
            oldScale = 1f,
            newScale = 2f,
            scrollX = 0f,
            scrollY = scrollForPage3,
            focusX = 500f,
            focusY = 900f,
            viewWidth = 1000,
            viewHeight = 1800,
        )
        assertEquals(500f, zx, 0.5f)
        assertEquals((scrollForPage3 + 900f) * 2f - 900f, zy, 0.5f)

        // Target bitmap size is capped to stay memory-safe
        val (bw, bh) = PdfViewerMath.targetBitmapSize(baseWidth = 1200, baseHeight = 1600, scale = 4f)
        assertTrue(bw <= 2048)
        assertTrue(bh <= 4096)
    }
}
