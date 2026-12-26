package io.github.jefdiesel.logosnode.map

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.github.jefdiesel.logosnode.AppAppearance
import io.github.jefdiesel.logosnode.BrowserActivity
import io.github.jefdiesel.logosnode.HttpLez04AccountFetcher
import io.github.jefdiesel.logosnode.LnsLinks
import io.github.jefdiesel.logosnode.LnsNameResolver
import io.github.jefdiesel.logosnode.WalletLock
import io.github.jefdiesel.logosnode.WalletServer
import java.io.File

/** What the app around the map gives it: its light or dark look, the LNS Browser, and the wallet's lock (as BrowserActivity tells it). */
object MapHost {
    const val EVERY_MS = 5_000L
    fun dark(c: Context) = AppAppearance.isDark(c)
    fun site(a: Activity, name: String, code: Int): Boolean {
        @Suppress("DEPRECATION") a.startActivityForResult(Intent(a, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_INITIAL_URL, "lns://$name"), code)
        return true
    }
    /** Whether the Browser would find a site at this name (LnsVerifier.SiteLoader.openParsed's own steps). Null: LEZ couldn't be asked. */
    fun hasSite(c: Context, name: String): Boolean? = try {
        val shipped = try { c.assets.open("webapp/lez04.json").use { it.readBytes().toString(Charsets.UTF_8) } } catch (_: java.io.IOException) { null }
        val net = LnsNameResolver.loadConfig(File(c.filesDir, "webapp"), WalletServer.dataDir(c), shipped)
        when (val r = LnsNameResolver(net.lnsRegistry, net.rpcHost, HttpLez04AccountFetcher(net.rpcUrl, net.chainId, net.zoneId)).resolve(name)) {
            is LnsNameResolver.Resolution.Found -> LnsLinks.extractSiteInfo(name, r.texts).let { it.cid != null || it.chunkError != null } || r.fetchOnChainPage() != null
            is LnsNameResolver.Resolution.NotFound -> false
            is LnsNameResolver.Resolution.RpcError -> null
        }
    } catch (_: Exception) { null }
    /** "visible", "browsing" (the person's own touch) or "hidden". Never unlocks a wallet and never starts its process. */
    fun tell(c: Context, what: String) = WalletLock.report(c, what, onlyIfRunning = true)
}
