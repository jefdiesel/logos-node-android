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
            defaultChunkProgram = cfg.lezChunkProgram,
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
}
