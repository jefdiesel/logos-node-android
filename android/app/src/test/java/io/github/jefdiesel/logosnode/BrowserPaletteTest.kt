package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The LNS browser's colours meet WCAG 2.x AA in light and dark (Jef 2026-11-28): every text colour on every surface
 *  it is drawn on 4.5:1, a field's border 3:1 against the field and the page. */
class BrowserPaletteTest {
    private fun aa(name: String, fg: Int, bg: Int, need: Double = 4.5) {
        val r = BrowserPalette.contrast(fg, bg)
        assertTrue("$name: %.2f:1, needs %.1f:1".format(r, need), r >= need)
    }

    @Test fun contrastFormulaMatchesWcag() {
        assertEquals(21.0, BrowserPalette.contrast(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 0.01)
        assertEquals(1.0, BrowserPalette.contrast(0xFF777777.toInt(), 0xFF777777.toInt()), 0.0001)
        assertEquals(4.48, BrowserPalette.contrast(0xFF777777.toInt(), 0xFFFFFFFF.toInt()), 0.01)   // the classic just-fails grey
    }

    @Test fun everyTextColourOnEverySurfaceIsAA() {
        for ((mode, p) in listOf("light" to BrowserPalette.LIGHT, "dark" to BrowserPalette.DARK)) {
            for ((surface, bg) in listOf("page" to p.bg, "card / dialog" to p.card, "field" to p.field)) {
                aa("$mode ink on $surface", p.ink, bg)
                aa("$mode dim on $surface", p.dim, bg)
                aa("$mode accent text (links, dialog buttons) on $surface", p.accentText, bg)
                aa("$mode warn on $surface", p.warn, bg)
                aa("$mode bad on $surface", p.bad, bg)
            }
            aa("$mode text on the accent button", p.accentInk, p.accent)
            aa("$mode field border against the field", p.fieldLine, p.field, 3.0)
            aa("$mode field border against the page", p.fieldLine, p.bg, 3.0)
        }
    }
}
