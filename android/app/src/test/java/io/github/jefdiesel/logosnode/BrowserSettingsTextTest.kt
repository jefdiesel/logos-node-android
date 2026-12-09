package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Browser settings, now inside the Browser (Jef 2026-12-09): the same words as the wallet's old Settings > Browser,
 *  and the settings file it writes is the one the browser reads. */
class BrowserSettingsTextTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun storageMessages() {
        val dir = tmp.newFolder()
        val saved = LnsBrowserSettings.setStorageUrl(dir, "https://storage.example.com/api/storage/v1")
        assertEquals("Saved. The browser uses it from the next page you open." to true, BrowserSettingsText.storageSaved(saved))
        assertEquals("https://storage.example.com/api/storage/v1", LnsBrowserSettings.storageUrl(dir))
        val refused = LnsBrowserSettings.setStorageUrl(dir, "http://127.0.0.1:8080/api/storage/v1")
        val (text, ok) = BrowserSettingsText.storageSaved(refused)
        assertFalse(ok)
        assertTrue(text, text.startsWith("That address isn't allowed."))
        assertEquals("a refused address leaves the saved one", "https://storage.example.com/api/storage/v1", LnsBrowserSettings.storageUrl(dir))
        assertEquals("Cleared. The browser uses the public gateway." to true, BrowserSettingsText.storageSaved(LnsBrowserSettings.setStorageUrl(dir, "  ")))
        assertEquals(null, LnsBrowserSettings.storageUrl(dir))
    }

    @Test fun mediaCapChoices() {
        assertEquals(listOf("Off: don't load video or audio", "10 MB", "25 MB", "50 MB", "100 MB", "200 MB"),
            LnsMedia.CAP_CHOICES_MB.map { BrowserSettingsText.capLabel(it) })
        assertEquals("Saved. Video and audio are off.", BrowserSettingsText.capSaved(0))
        assertEquals("Saved. Up to 25 MB per file, from the next page you open.", BrowserSettingsText.capSaved(25))
        val dir = tmp.newFolder()
        assertTrue(LnsBrowserSettings.setMediaCapMb(dir, 25))
        assertEquals(25, LnsBrowserSettings.mediaCapMb(dir))
        assertFalse(LnsBrowserSettings.setMediaCapMb(dir, 7))
        assertEquals(25, LnsBrowserSettings.mediaCapMb(dir))
    }
}
