package io.github.jefdiesel.logosnode

import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * The LNS Browser's own settings file, `<wallet data>/lns-browser-settings.json`. Written by Settings > Browser in
 * the wallet (`LogosAndroid.setBrowserStorage`, the wallet's process) and read by the browser (its own process) at
 * each page load, so a change applies to the next page opened.
 *
 * - `storage_url`: the person's own Logos Storage node (optional; see [LnsUrl.normalizeStorageUrl]).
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
        return if (norm == null) SaveResult.Cleared else SaveResult.Saved(norm)
    }
}
