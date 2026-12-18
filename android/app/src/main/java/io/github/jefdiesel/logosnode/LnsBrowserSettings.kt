package io.github.jefdiesel.logosnode

import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * The LNS Browser's own settings file, `<wallet data>/lns-browser-settings.json`. Written by Browser settings inside
 * the browser (BrowserSettingsScreen, the browser's process; until 2026-12-09 Settings > Browser in the wallet) and
 * read by the browser at each page load, so a change applies to the next page opened.
 *
 * - `storage_url`: the person's own Logos Storage node (optional; see [LnsUrl.normalizeStorageUrl]).
 * - `media_max_mb`: the largest video or audio file the browser downloads, in MB (decimal); 0 turns video and audio off.
 *   50 when not set (LnsMedia). Browser settings offers 0, 10, 25, 50, 100 and 200.
 * - `gateway_raw_url`: where the gateway's raw route is (`{name}` and `{cid}` in it). Not shown anywhere: only the
 *   emulator test sets it, to point the browser at its stand-in; every byte from it is verified the same way.
 */
object LnsBrowserSettings {
    const val FILE_NAME = "lns-browser-settings.json"

    fun file(dataDir: File): File = File(dataDir, FILE_NAME)

    private fun read(dataDir: File): JSONObject = try {
        val f = file(dataDir)
        if (f.isFile) JSONObject(f.readText(StandardCharsets.UTF_8)) else JSONObject()
    } catch (_: Exception) {
        JSONObject()
    }

    fun storageUrl(dataDir: File): String? =
        LnsUrl.normalizeStorageUrl(read(dataDir).optString("storage_url", ""))

    fun gatewayRawUrlTemplate(dataDir: File): String {
        val t = read(dataDir).optString("gateway_raw_url", "")
        return if (t.isNotEmpty() && LnsVerifier.GatewayByteSource.isAllowedRawUrlTemplate(t)) t
        else LnsVerifier.GatewayByteSource.DEFAULT_RAW_URL_TEMPLATE
    }

    /** The video and audio cap in MB: `media_max_mb`, 0 to 200, or 50 when it isn't set or isn't a whole number. */
    fun mediaCapMb(dataDir: File): Int {
        val o = read(dataDir)
        if (!o.has("media_max_mb")) return LnsMedia.DEFAULT_CAP_MB
        val v = o.opt("media_max_mb")
        val n = when (v) {
            is Int -> v
            is Long -> if (v in 0L..LnsMedia.MAX_CAP_MB.toLong()) v.toInt() else -1
            else -> -1
        }
        return if (n in 0..LnsMedia.MAX_CAP_MB) n else LnsMedia.DEFAULT_CAP_MB
    }

    /** Sets the video and audio cap (Browser settings). Only the offered choices are saved. */
    fun setMediaCapMb(dataDir: File, mb: Int): Boolean {
        if (mb !in LnsMedia.CAP_CHOICES_MB) return false
        val o = read(dataDir)
        if (mb == LnsMedia.DEFAULT_CAP_MB) o.remove("media_max_mb") else o.put("media_max_mb", mb)
        write(dataDir, o)
        return true
    }

    private fun write(dataDir: File, o: JSONObject) {
        val f = file(dataDir)
        f.parentFile?.mkdirs()
        if (o.length() == 0) {
            f.delete()
        } else {
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(o.toString(), StandardCharsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(o.toString(), StandardCharsets.UTF_8)
                tmp.delete()
            }
        }
    }

    sealed class SaveResult {
        data class Saved(val url: String) : SaveResult()
        object Cleared : SaveResult()
        object Invalid : SaveResult()
    }

    /** Sets (or, for a blank [raw], clears) the Storage node; anything [LnsUrl.normalizeStorageUrl] refuses is not saved. */
    fun setStorageUrl(dataDir: File, raw: String): SaveResult {
        val trimmed = raw.trim()
        val norm = if (trimmed.isEmpty()) null else (LnsUrl.normalizeStorageUrl(trimmed) ?: return SaveResult.Invalid)
        val o = read(dataDir)
        if (norm == null) o.remove("storage_url") else o.put("storage_url", norm)
        write(dataDir, o)
        return if (norm == null) SaveResult.Cleared else SaveResult.Saved(norm)
    }
}
