package io.github.jefdiesel.logosnode.map

import org.junit.Assert.assertEquals
import org.junit.Test

/** The rules Android shares with Basecamp's logic.mjs: the same answers as tests/logic.test.mjs asks for there. */
class MapRulesTest {
    private fun under(name: String, kind: String) = MapRules.under(MapRules.Pin(name, "x", kind, 1.0, 1.0, "", ""))

    @Test fun goesAsNearAsBasecamp() {
        val want = mapOf("country" to 5.0, "state" to 6.0, "capital" to 13.3, "city" to 13.3, "borough" to 13.3, "area" to 14.0, "cafe" to 16.5, "town" to 16.5, "" to 16.5)
        for ((kind, zoom) in want) assertEquals(kind, zoom, MapRules.zoomFor(kind, 16.5), 0.0)
        assertEquals(16.0, MapRules.zoomFor("cafe"), 0.0)
    }
    @Test fun canadaHasProvincesAndTerritories() {
        assertEquals("ontario-ca · Province", under("ontario-ca", "state"))
        for (n in listOf("yt", "yukon", "nt", "northwestterritories", "nu", "nunavut")) assertEquals("$n-ca · Territory", under("$n-ca", "state"))
        assertEquals("ny-us · State", under("ny-us", "state"))
        assertEquals("sacramento-ca · Capital city", under("sacramento-ca", "capital"))
    }
}
