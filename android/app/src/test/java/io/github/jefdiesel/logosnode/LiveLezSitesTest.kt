package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The LIVE check (Jef, 2026-12-05: test the real path before a release candidate). Runs the browser's own code, name ->
 * record -> unsealed profile -> cid -> bytes from LEZ, against real names on the official LEZ testnet, with the network
 * settings the app ships (app/lez04.json). Network only when asked: `LIVE_LEZ=1 ./gradlew testDebugUnitTest --tests
 * '*LiveLezSitesTest*'`. Skipped (not failed) otherwise, so ordinary CI never depends on the testnet.
 */
class LiveLezSitesTest {
    private fun loader(): LnsVerifier.SiteLoader {
        val shipped = listOf("../../app/lez04.json", "../app/lez04.json", "app/lez04.json").map(::File).first { it.isFile }
        val cfg = LnsNameResolver.loadConfig(null, null, shipped.readText())
        val resolver = LnsNameResolver(
            cfg.lnsRegistry, cfg.rpcHost, HttpLez04AccountFetcher(cfg.rpcUrl, cfg.chainId, cfg.zoneId),
        )
        return LnsVerifier.SiteLoader(
            resolver = resolver,
            storageSourceProvider = { null },
            gatewaySourceProvider = { null },   // never the gateway: a ChunkTech site must load from LEZ alone
            lezChunkFetcherProvider = { LezChunk.HttpTransactionFetcher(cfg.rpcUrl, cfg.chainId, cfg.zoneId) },
            defaultChunkPrograms = cfg.lezChunkPrograms,
        )
    }

    @Test
    fun roykeaneChunkTechImageLoadsFromLez() {
        assumeTrue("set LIVE_LEZ=1 to run the live testnet check", System.getenv("LIVE_LEZ") == "1")
        val out = loader().open("roykeane")
        assertTrue("lns://roykeane: $out", out is LnsVerifier.SiteLoadOutcome.Loaded)
        val file = (out as LnsVerifier.SiteLoadOutcome.Loaded).file
        assertEquals(4_558_074, file.bytes.size)
        assertEquals("image/png", file.mime)
        assertEquals("e588fbdd3b6b4d4699c39c85a64f3617906eef7dc407d81ccb920c6a8591717c", LnsCrypto.sha256Hex(file.bytes))
    }

    @Test
    fun chunktechNameLoads() {
        assumeTrue("set LIVE_LEZ=1 to run the live testnet check", System.getenv("LIVE_LEZ") == "1")
        val out = loader().open("chunktech")
        assertTrue("lns://chunktech: $out", out is LnsVerifier.SiteLoadOutcome.Loaded)
    }

    /** A whole folder published with ChunkTech 0.3.0 (store_folder): front page, stylesheet and about/ from LEZ. */
    @Test
    fun foldertest1205FolderSiteLoadsEveryPageFromLez() {
        assumeTrue("set LIVE_LEZ=1 to run the live testnet check", System.getenv("LIVE_LEZ") == "1")
        val out = loader().open("foldertest1205")
        assertTrue("lns://foldertest1205: $out", out is LnsVerifier.SiteLoadOutcome.Loaded)
        val loaded = out as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals("text/html", loaded.file.mime)
        assertTrue(String(loaded.file.bytes).contains("A whole site on LEZ"))
        val css = loaded.session.loadPath("style.css", false)
        assertTrue("style.css: $css", css is LnsVerifier.FileOutcome.Ready)
        assertEquals("text/css", (css as LnsVerifier.FileOutcome.Ready).file.mime)
        val about = loaded.session.loadPath("about/", true)
        assertTrue("about/: $about", about is LnsVerifier.FileOutcome.Ready)
        assertTrue(String((about as LnsVerifier.FileOutcome.Ready).file.bytes).contains("<h1>About</h1>"))
    }

    /** The ChunkTech info site (11 files, 6 folders, ChunkTech 0.3.0): pages, stylesheet and every image kind from LEZ. */
    @Test
    fun chunktestFullSiteLoadsPagesCssAndImagesFromLez() {
        assumeTrue("set LIVE_LEZ=1 to run the live testnet check", System.getenv("LIVE_LEZ") == "1")
        val out = loader().open("chunktest")
        assertTrue("lns://chunktest: $out", out is LnsVerifier.SiteLoadOutcome.Loaded)
        val loaded = out as LnsVerifier.SiteLoadOutcome.Loaded
        assertTrue(String(loaded.file.bytes).contains("Files that live"))
        val expect = mapOf(
            "css/site.css" to "text/css", "img/photo.jpg" to "image/jpeg", "img/hero.png" to "image/png",
            "img/tile.webp" to "image/webp", "img/badge.gif" to "image/gif", "img/logo.svg" to "image/svg+xml",
        )
        for ((path, mime) in expect) {
            val f = loaded.session.loadPath(path, false)
            assertTrue("$path: $f", f is LnsVerifier.FileOutcome.Ready)
            assertEquals(path, mime, (f as LnsVerifier.FileOutcome.Ready).file.mime)
        }
        for ((dir, text) in listOf("how/" to "How it", "gallery/" to "Gallery", "faq/" to "Questions")) {
            val page = loaded.session.loadPath(dir, true)
            assertTrue("$dir: $page", page is LnsVerifier.FileOutcome.Ready)
            assertTrue(dir, String((page as LnsVerifier.FileOutcome.Ready).file.bytes).contains(text))
        }
    }
}
