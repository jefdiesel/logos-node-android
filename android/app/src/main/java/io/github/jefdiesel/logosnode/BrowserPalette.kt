package io.github.jefdiesel.logosnode

/**
 * The LNS browser's colours (its screen and its dialogs), light and dark, as plain ARGB ints so a JVM test can check
 * them (BrowserPaletteTest): every text colour on every background it is drawn on meets WCAG 2.x AA (4.5:1), and the
 * field border 3:1 (a control's boundary). Jef 2026-11-28: the verification details needed AA contrast in light and
 * dark; the dialogs now draw with these colours instead of the system's dialog theme (whose orange buttons on its dark
 * grey were about 3:1).
 */
data class BrowserPalette(
    val bg: Int,
    val card: Int,
    val ink: Int,
    val dim: Int,
    val line: Int,
    val field: Int,
    val fieldLine: Int,
    val accent: Int,
    val accentInk: Int,
    val accentText: Int,
    val warn: Int,
    val bad: Int,
) {
    companion object {
        private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

        val DARK = BrowserPalette(
            bg = rgb(0x11, 0x11, 0x0F), card = rgb(0x20, 0x1F, 0x1B), ink = rgb(0xED, 0xEA, 0xE2), dim = rgb(0xA2, 0x9D, 0x91),
            line = rgb(0x3A, 0x38, 0x32), field = rgb(0x16, 0x16, 0x13), fieldLine = rgb(0x7D, 0x78, 0x6E),
            accent = rgb(0xF0, 0x79, 0x4A), accentInk = rgb(0x1B, 0x1A, 0x17), accentText = rgb(0xF0, 0x79, 0x4A),
            warn = rgb(0xD9, 0xB4, 0x5F), bad = rgb(0xE8, 0x80, 0x6F),
        )
        val LIGHT = BrowserPalette(
            bg = rgb(0xF4, 0xF2, 0xEC), card = rgb(0xFF, 0xFE, 0xFB), ink = rgb(0x1B, 0x1A, 0x17), dim = rgb(0x6D, 0x69, 0x60),
            line = rgb(0xD6, 0xD1, 0xC4), field = rgb(0xF7, 0xF5, 0xEF), fieldLine = rgb(0x8A, 0x84, 0x76),
            accent = rgb(0xE8, 0x66, 0x2F), accentInk = rgb(0x1B, 0x1A, 0x17), accentText = rgb(0xA8, 0x47, 0x0C),
            warn = rgb(0x7F, 0x5D, 0x0C), bad = rgb(0xA8, 0x32, 0x2A),
        )

        fun of(dark: Boolean) = if (dark) DARK else LIGHT

        /** WCAG 2.x contrast ratio of two opaque colours (1 to 21). */
        fun contrast(a: Int, b: Int): Double {
            fun lin(c: Int): Double { val s = c / 255.0; return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4) }
            fun lum(c: Int) = 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
            val x = lum(a); val y = lum(b)
            return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
        }
    }
}
