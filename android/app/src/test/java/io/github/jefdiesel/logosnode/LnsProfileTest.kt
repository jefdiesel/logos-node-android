package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The browser reads the same network profile as the wallet (app/lez04.json + the Settings override), with nothing built in. */
class LnsProfileTest {

    private val shipped = File("../../app/lez04.json")

    @Test
    fun theShippedProfileIsTheOnlySourceAndItsNullsAreUnset() {
        val web = Files.createTempDirectory("web").toFile()
        shipped.copyTo(File(web, "lez04.json"))
        val c = LnsNameResolver.loadConfig(web, null)
        val json = org.json.JSONObject(shipped.readText())
        assertEquals(json.getString("rpc_url"), c.rpcUrl)
        assertEquals(json.getString("lns_registry"), c.lnsRegistry)
        assertNull("a JSON null chain_id is not the text \"null\"", c.chainId)
        assertEquals(json.getString("zone_id"), c.zoneId)
    }

    @Test
    fun anOverrideForAnotherRpcDropsTheShippedPins() {
        val data = Files.createTempDirectory("data").toFile()
        File(data, "wallet-net04-config.json").writeText("""{"rpc_url":"https://lez.example/"}""")
        val c = LnsNameResolver.loadConfig(null, data, shipped.readText())
        assertEquals("https://lez.example/", c.rpcUrl)
        assertNull(c.zoneId)
        assertNull(c.chainId)
    }

    @Test
    fun theShippedTextServesBeforeTheWebAppIsUnpacked() {
        val c = LnsNameResolver.loadConfig(null, null, shipped.readText())
        assertEquals(org.json.JSONObject(shipped.readText()).getString("rpc_url"), c.rpcUrl)
    }

    @Test
    fun nothingIsBuiltIn() {
        val c = LnsNameResolver.loadConfig(null, null)
        assertEquals("", c.rpcUrl)
        assertEquals("", c.lnsRegistry)
    }

    @Test
    fun theSettingsOverrideWinsWithItsPins() {
        val data = Files.createTempDirectory("data").toFile()
        File(data, "wallet-net04-config.json").writeText(
            """{"rpc_url":"https://lez.example/","chain_id":"${"ab".repeat(32)}","lez_version":"v0.4.1","zone_id":"${"cd".repeat(32)}","lns_registry":"${"1".repeat(32)}"}"""
        )
        val c = LnsNameResolver.loadConfig(null, data, shipped.readText())
        assertEquals("https://lez.example/", c.rpcUrl)
        assertEquals("1".repeat(32), c.lnsRegistry)
        assertEquals("ab".repeat(32), c.chainId)
        assertEquals("cd".repeat(32), c.zoneId)
    }
}
