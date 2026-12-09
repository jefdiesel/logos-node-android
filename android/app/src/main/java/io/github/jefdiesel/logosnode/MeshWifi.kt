package io.github.jefdiesel.logosnode

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide Wi-Fi helper for local mesh pairing (main process):
 * - Starts/stops Android's LocalOnlyHotspot (host phone).
 * - Joins a peer's LocalOnlyHotspot via WifiNetworkSpecifier + ConnectivityManager.requestNetwork (guest phone).
 * - Tracks whether the current network is a private hotspot or user-marked private Wi-Fi.
 * - Discovers local IPv4 addresses and renders QR bitmaps with ZXing.
 */
object MeshWifi {
    private val lock = Object()
    private val main = Handler(Looper.getMainLooper())

    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile var hotspotWifi: MeshQr.WifiInfo? = null
        private set

    private var joinedCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile var joinedWifi: MeshQr.WifiInfo? = null
        private set

    /** Session-only fallback when on Wi-Fi whose SSID Android hides without location permission. */
    @Volatile var sessionPrivateWifi: Boolean = false

    val isHostingHotspot: Boolean get() = hotspotWifi != null
    val isJoinedHotspot: Boolean get() = joinedWifi != null

    /** Runtime permission needed to call WifiManager.startLocalOnlyHotspot on this Android version. */
    @SuppressLint("InlinedApi")
    fun hotspotPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }

    /** Plain one-line explanation shown before Android's own permission dialog. */
    fun hotspotPermissionReason(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            "To start a private Wi-Fi hotspot for pairing, the app needs nearby Wi-Fi devices access."
        } else {
            "To start a private Wi-Fi hotspot for pairing, Android requires location access on this version."
        }

    fun hasHotspotPermission(context: Context): Boolean =
        context.checkSelfPermission(hotspotPermission()) == PackageManager.PERMISSION_GRANTED

    /**
     * Starts a LocalOnlyHotspot and reports its SSID/password.
     * Caller must have verified [hasHotspotPermission] first.
     */
    @SuppressLint("MissingPermission")
    fun startHotspot(
        context: Context,
        onReady: (MeshQr.WifiInfo) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (!hasHotspotPermission(context)) {
            onError("Permission is needed to start a private hotspot.")
            return
        }
        synchronized(lock) {
            val existing = hotspotWifi
            if (hotspotReservation != null && existing != null) {
                main.post { onReady(existing) }
                return
            }
        }
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        if (wm == null) {
            onError("Wi-Fi is not available on this device.")
            return
        }
        try {
            wm.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        val info = extractCredentials(reservation)
                        if (info == null) {
                            try { reservation.close() } catch (_: Exception) {}
                            onError("Hotspot started, but its name or password could not be read.")
                            return
                        }
                        synchronized(lock) {
                            try { hotspotReservation?.close() } catch (_: Exception) {}
                            hotspotReservation = reservation
                            hotspotWifi = info
                        }
                        onReady(info)
                    }

                    override fun onStopped() {
                        synchronized(lock) {
                            hotspotReservation = null
                            hotspotWifi = null
                        }
                    }

                    override fun onFailed(reason: Int) {
                        val msg = when (reason) {
                            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
                                "Couldn't start hotspot: no Wi-Fi channel available."
                            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
                                "Couldn't start hotspot: hotspot is disallowed on this phone."
                            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                                "Couldn't start hotspot: turn off mobile hotspot or Wi-Fi sharing first."
                            else -> "Couldn't start private hotspot (error $reason)."
                        }
                        onError(msg)
                    }
                },
                main,
            )
        } catch (e: SecurityException) {
            onError("Permission refused for starting a private hotspot.")
        } catch (e: Exception) {
            onError("Couldn't start private hotspot: ${e.message ?: e.javaClass.simpleName}.")
        }
    }

    fun stopHotspot() {
        synchronized(lock) {
            try { hotspotReservation?.close() } catch (_: Exception) {}
            hotspotReservation = null
            hotspotWifi = null
        }
    }

    /** Joins a peer's LocalOnlyHotspot using WifiNetworkSpecifier + ConnectivityManager.requestNetwork. */
    fun joinHotspot(
        context: Context,
        wifi: MeshQr.WifiInfo,
        onJoined: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onError(
                "Android 9 can't join a hotspot automatically. Connect to Wi-Fi \"${wifi.ssid}\" " +
                    "(password: ${wifi.pass}) in Android settings, then scan again."
            )
            return
        }
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            onError("Network service is not available.")
            return
        }
        leaveHotspot(context)

        val done = AtomicBoolean(false)
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(wifi.ssid)
            .setWpa2Passphrase(wifi.pass)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(lock) {
                    if (joinedCallback !== this) return
                    joinedWifi = wifi
                }
                if (done.compareAndSet(false, true)) {
                    main.post { onJoined() }
                }
            }

            override fun onUnavailable() {
                synchronized(lock) {
                    if (joinedCallback === this) {
                        joinedCallback = null
                        joinedWifi = null
                    }
                }
                if (done.compareAndSet(false, true)) {
                    main.post {
                        onError("Couldn't join hotspot \"${wifi.ssid}\". Check that the other device's hotspot is on.")
                    }
                }
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    if (joinedCallback === this) {
                        joinedWifi = null
                    }
                }
            }
        }
        synchronized(lock) {
            joinedCallback = cb
        }
        try {
            cm.requestNetwork(request, cb, 30_000)
        } catch (e: Exception) {
            synchronized(lock) {
                if (joinedCallback === cb) joinedCallback = null
                joinedWifi = null
            }
            if (done.compareAndSet(false, true)) {
                main.post { onError("Couldn't request hotspot Wi-Fi: ${e.message ?: e.javaClass.simpleName}.") }
            }
        }
    }

    fun leaveHotspot(context: Context) {
        val cb: ConnectivityManager.NetworkCallback?
        synchronized(lock) {
            cb = joinedCallback
            joinedCallback = null
            joinedWifi = null
        }
        if (cb != null) {
            try {
                context.applicationContext.getSystemService(ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
    }

    /** Whether the phone currently has an active Wi-Fi transport (or joined peer hotspot). */
    fun isOnWifi(context: Context): Boolean {
        if (joinedWifi != null) return true
        return try {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
            val active = cm.activeNetwork ?: return false
            cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } catch (_: Exception) {
            false
        }
    }

    /** Current Wi-Fi SSID when Android makes it available, else null. */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun currentWifiSsid(context: Context): String? {
        joinedWifi?.let { return it.ssid }
        return try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
            val raw = wm.connectionInfo?.ssid?.trim()?.trim('"') ?: return null
            if (raw.isEmpty() || raw.equals("<unknown ssid>", ignoreCase = true)) null else raw
        } catch (_: Exception) {
            null
        }
    }

    /** Clears session-only private Wi-Fi mark when Wi-Fi disconnects. */
    fun onWifiLost() {
        sessionPrivateWifi = false
    }

    /** True only when hosting our hotspot, joined a peer hotspot, or on a Wi-Fi marked private by the user. */
    fun isPrivateMeshAllowed(context: Context, store: PrivateWifiStore): Boolean {
        val hosting = isHostingHotspot
        val joined = isJoinedHotspot
        val onWifi = isOnWifi(context)
        val ssid = if (onWifi) currentWifiSsid(context) else null
        val marked = when {
            !onWifi -> false
            ssid != null -> store.isPrivate(ssid)
            else -> sessionPrivateWifi
        }
        return MeshNetworkPolicy.isPrivateMeshAllowed(hosting, joined, onWifi, marked)
    }

    /** Private LAN / hotspot IPv4 addresses on this device, preferring hotspot interfaces when hosting. */
    fun localIpv4Addresses(preferHotspot: Boolean): List<String> {
        val ranked = ArrayList<Pair<Int, String>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a !is Inet4Address || a.isLoopbackAddress || a.isLinkLocalAddress) continue
                    val ip = a.hostAddress ?: continue
                    val rank = interfaceRank(name, a.isSiteLocalAddress, preferHotspot)
                    ranked += rank to ip
                }
            }
        } catch (_: Exception) {
        }
        return ranked.sortedBy { it.first }.map { it.second }.distinct()
    }

    private fun interfaceRank(name: String, siteLocal: Boolean, preferHotspot: Boolean): Int {
        val isAp = name.startsWith("ap") || name.contains("softap") || name.startsWith("swlan") || name == "wlan1"
        val isWlan = name.startsWith("wlan") || name.startsWith("wifi")
        val base = when {
            preferHotspot && isAp -> 0
            preferHotspot && isWlan -> 1
            !preferHotspot && isWlan -> 0
            !preferHotspot && isAp -> 1
            else -> 2
        }
        return base * 2 + if (siteLocal) 0 else 1
    }

    /** Builds compact multiaddrs from local IPv4s and the port found in a node's listen_addresses. */
    fun buildLocalMultiaddrs(
        ips: List<String>,
        reportedListenAddrs: List<String>,
        transport: String,
        defaultPort: Int,
        suffix: String,
    ): List<String> {
        val port = extractPort(reportedListenAddrs, transport) ?: defaultPort
        val out = ArrayList<String>()
        for (ip in ips) {
            val candidate = "/ip4/$ip/$transport/$port$suffix"
            if (MeshQr.isValidMultiaddr(candidate)) out += candidate
            if (out.size >= MeshQr.MAX_ADDRS_PER_NODE) break
        }
        return out
    }

    private fun extractPort(addrs: List<String>, transport: String): Int? {
        val marker = "/$transport/"
        for (a in addrs) {
            val idx = a.indexOf(marker)
            if (idx < 0) continue
            val p = a.substring(idx + marker.length).substringBefore('/').toIntOrNull()
            if (p != null && p in 1..65535) return p
        }
        return null
    }

    /** Renders a crisp black-on-white QR code Bitmap using ZXing core (already bundled). */
    fun qrBitmap(text: String, sizePx: Int): Bitmap {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 2,
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                pixels[row + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }

    private fun extractCredentials(reservation: WifiManager.LocalOnlyHotspotReservation): MeshQr.WifiInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cfg = reservation.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cfg.wifiSsid?.bytes?.let { String(it, Charsets.UTF_8) }?.trim('"')
            } else {
                @Suppress("DEPRECATION") cfg.ssid?.trim('"')
            }
            val pass = cfg.passphrase
            if (!ssid.isNullOrBlank() && !pass.isNullOrBlank()) MeshQr.WifiInfo(ssid, pass) else null
        } else {
            @Suppress("DEPRECATION") val cfg = reservation.wifiConfiguration
            val ssid = cfg?.SSID?.trim('"')
            val pass = cfg?.preSharedKey?.trim('"')
            if (!ssid.isNullOrBlank() && !pass.isNullOrBlank()) MeshQr.WifiInfo(ssid, pass) else null
        }
    }
}
