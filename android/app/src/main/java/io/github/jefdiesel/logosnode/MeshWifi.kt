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
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide Wi-Fi helper for local mesh pairing (main process):
 * - Starts/stops Android's LocalOnlyHotspot (host phone: "Let nearby phones connect to this one", in Bridge).
 *   Android names it (AndroidShare_XXXX) and gives it a password; an app can't choose them on SDK 36 (MeshResume.kt).
 *   The phones show the host's own name instead (PhoneName); the Wi-Fi name only under Details.
 * - Joins a peer's LocalOnlyHotspot via WifiNetworkSpecifier + ConnectivityManager.requestNetwork (guest phone).
 * - Tracks whether the current network is a private hotspot or user-marked private Wi-Fi (keyed on [Network]).
 * - Discovers local private IPv4 addresses and renders QR bitmaps with ZXing.
 */
object MeshWifi {
    /** Events delivered on the main thread to registered listeners (never capturing Activity callbacks). */
    sealed class WifiEvent {
        data class HotspotReady(val wifi: MeshQr.WifiInfo) : WifiEvent()
        data class HotspotError(val message: String) : WifiEvent()
        object HotspotStopped : WifiEvent()
        data class JoinReady(val wifi: MeshQr.WifiInfo, val networkHandle: Long? = null) : WifiEvent()
        /** [unreachable]: Android found no such network (the other phone turned it off, or is out of reach). */
        data class JoinError(val message: String, val unreachable: Boolean = false) : WifiEvent()
        object JoinLost : WifiEvent()
        object StateChanged : WifiEvent()
    }

    private val lock = Object()
    private val main = Handler(Looper.getMainLooper())
    private val stateListeners = CopyOnWriteArraySet<() -> Unit>()
    private val eventListeners = CopyOnWriteArraySet<(WifiEvent) -> Unit>()
    private val networkHandleListeners = CopyOnWriteArraySet<(Long?) -> Unit>()

    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var hotspotStartCancelled = false
    @Volatile var hotspotWifi: MeshQr.WifiInfo? = null
        private set

    private var joinedCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile var joinedWifi: MeshQr.WifiInfo? = null
        private set
    @Volatile var joinedNetwork: Network? = null
        private set
    @Volatile var joinedNetworkHandle: Long? = null
        private set
    /** The name of the phone whose network this phone joined ("Pixel8"), as known when it joined; never the Wi-Fi name. */
    @Volatile var joinedHostName: String? = null
        private set

    /** Private Wi-Fi mark keyed strictly on Android's Network object; cleared on any change of default network. */
    private val privateWifiMark = PrivateWifiMark<Network>()

    val isHostingHotspot: Boolean get() = hotspotWifi != null
    val isJoinedHotspot: Boolean get() = joinedWifi != null

    /** Registers a main-thread listener called whenever hotspot / joined-network state changes (e.g. system stop). */
    fun addStateListener(listener: () -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    /** Registers a main-thread listener for hotspot/join lifecycle events; callers MUST remove in onDestroy. */
    fun addEventListener(listener: (WifiEvent) -> Unit) {
        eventListeners.add(listener)
    }

    fun removeEventListener(listener: (WifiEvent) -> Unit) {
        eventListeners.remove(listener)
    }

    /** Registers a main-thread listener called whenever [joinedNetworkHandle] appears, changes, or clears. */
    fun addNetworkHandleListener(listener: (Long?) -> Unit) {
        networkHandleListeners.add(listener)
    }

    fun removeNetworkHandleListener(listener: (Long?) -> Unit) {
        networkHandleListeners.remove(listener)
    }

    private fun notifyNetworkHandleChanged(handle: Long?) {
        main.post {
            for (listener in networkHandleListeners) {
                try {
                    listener(handle)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun notifyStateChanged() {
        main.post {
            for (listener in stateListeners) {
                try {
                    listener()
                } catch (_: Exception) {
                }
            }
            for (listener in eventListeners) {
                try {
                    listener(WifiEvent.StateChanged)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun notifyEvent(event: WifiEvent) {
        main.post {
            for (listener in eventListeners) {
                try {
                    listener(event)
                } catch (_: Exception) {
                }
            }
        }
    }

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
            "To let nearby phones connect to this one, the app needs nearby Wi-Fi devices access."
        } else {
            "To let nearby phones connect to this one, Android requires location access on this version."
        }

    fun hasHotspotPermission(context: Context): Boolean =
        context.checkSelfPermission(hotspotPermission()) == PackageManager.PERMISSION_GRANTED

    /**
     * Starts a LocalOnlyHotspot and reports readiness/errors through registered [WifiEvent] listeners.
     * Never captures Activity callbacks in the long-lived WifiManager callback.
     * Caller must have verified [hasHotspotPermission] first.
     */
    @SuppressLint("MissingPermission")
    fun startHotspot(context: Context) {
        val app = context.applicationContext
        if (!hasHotspotPermission(app)) {
            notifyEvent(WifiEvent.HotspotError("Permission is needed to let nearby phones connect."))
            return
        }
        synchronized(lock) {
            hotspotStartCancelled = false
            val existing = hotspotWifi
            if (hotspotReservation != null && existing != null) {
                notifyEvent(WifiEvent.HotspotReady(existing))
                return
            }
        }
        val wm = app.getSystemService(WifiManager::class.java)
        if (wm == null) {
            notifyEvent(WifiEvent.HotspotError("Wi-Fi is not available on this device."))
            return
        }
        try {
            wm.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        val cancelled = synchronized(lock) {
                            val c = hotspotStartCancelled
                            hotspotStartCancelled = false
                            c
                        }
                        if (cancelled) {
                            try { reservation.close() } catch (_: Exception) {}
                            return
                        }
                        val info = extractCredentials(reservation)
                        if (info == null) {
                            try { reservation.close() } catch (_: Exception) {}
                            notifyEvent(WifiEvent.HotspotError("Started, but Android didn't give the network's details. Try again."))
                            return
                        }
                        synchronized(lock) {
                            try { hotspotReservation?.close() } catch (_: Exception) {}
                            hotspotReservation = reservation
                            hotspotWifi = info
                        }
                        notifyStateChanged()
                        notifyEvent(WifiEvent.HotspotReady(info))
                    }

                    override fun onStopped() {
                        val wasActive: Boolean
                        synchronized(lock) {
                            wasActive = hotspotReservation != null || hotspotWifi != null
                            hotspotReservation = null
                            hotspotWifi = null
                        }
                        if (wasActive) {
                            NodeService.requestMeshSync(app, "hotspot stopped by system")
                            notifyStateChanged()
                            notifyEvent(WifiEvent.HotspotStopped)
                        }
                    }

                    override fun onFailed(reason: Int) {
                        val msg = when (reason) {
                            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
                                "Couldn't let nearby phones connect: no Wi-Fi channel is free."
                            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
                                "Couldn't let nearby phones connect: this phone doesn't allow a hotspot."
                            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                                "Couldn't let nearby phones connect: turn off the phone's own hotspot or Wi-Fi sharing first."
                            else -> "Couldn't let nearby phones connect (error $reason)."
                        }
                        notifyEvent(WifiEvent.HotspotError(msg))
                    }
                },
                main,
            )
        } catch (_: SecurityException) {
            notifyEvent(WifiEvent.HotspotError("Permission refused: nearby phones can't connect."))
        } catch (e: Exception) {
            notifyEvent(WifiEvent.HotspotError("Couldn't let nearby phones connect: ${e.message ?: e.javaClass.simpleName}."))
        }
    }

    /** Cancels an in-flight startHotspot request if the caller closed before onStarted arrived. */
    fun cancelPendingHotspot() {
        val wasActive: Boolean
        synchronized(lock) {
            hotspotStartCancelled = true
            wasActive = hotspotReservation != null || hotspotWifi != null
            try { hotspotReservation?.close() } catch (_: Exception) {}
            hotspotReservation = null
            hotspotWifi = null
        }
        if (wasActive) {
            notifyStateChanged()
            notifyEvent(WifiEvent.HotspotStopped)
        }
    }

    fun stopHotspot() {
        val wasActive: Boolean
        synchronized(lock) {
            hotspotStartCancelled = false
            wasActive = hotspotReservation != null || hotspotWifi != null
            try { hotspotReservation?.close() } catch (_: Exception) {}
            hotspotReservation = null
            hotspotWifi = null
        }
        if (wasActive) {
            notifyStateChanged()
            notifyEvent(WifiEvent.HotspotStopped)
        }
    }

    /**
     * Joins a peer's LocalOnlyHotspot using WifiNetworkSpecifier + ConnectivityManager.requestNetwork.
     * Reports result through registered [WifiEvent] listeners (never captures Activity callbacks).
     * [hostName]: the other phone's name, for "Connected to Pixel8's network" ([joinedHostName]).
     */
    fun joinHotspot(
        context: Context,
        wifi: MeshQr.WifiInfo,
        hostName: String? = null,
    ) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            notifyEvent(
                WifiEvent.JoinError(
                    "Android 9 can't join the other phone's network by itself. Put both phones on your own Wi-Fi " +
                        "in Android settings, then scan again."
                )
            )
            return
        }
        val cm = app.getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            notifyEvent(WifiEvent.JoinError("Network service is not available."))
            return
        }
        leaveHotspot(app)

        val request = try {
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(wifi.ssid)
                .setWpa2Passphrase(wifi.pass)
                .build()
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
        } catch (_: Exception) {
            notifyEvent(WifiEvent.JoinError("Couldn't use the Wi-Fi details from the QR code."))
            return
        }

        val done = AtomicBoolean(false)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val prevHandle: Long?
                val nextHandle = network.networkHandle
                synchronized(lock) {
                    if (joinedCallback !== this) return
                    prevHandle = joinedNetworkHandle
                    joinedWifi = wifi
                    joinedHostName = hostName?.trim()?.takeIf { it.isNotEmpty() }
                    joinedNetwork = network
                    joinedNetworkHandle = nextHandle
                }
                if (prevHandle != nextHandle) {
                    notifyNetworkHandleChanged(nextHandle)
                }
                notifyStateChanged()
                if (done.compareAndSet(false, true)) {
                    notifyEvent(WifiEvent.JoinReady(wifi, nextHandle))
                }
            }

            override fun onUnavailable() {
                val prevHandle: Long?
                synchronized(lock) {
                    if (joinedCallback === this) {
                        prevHandle = joinedNetworkHandle
                        joinedCallback = null
                        joinedWifi = null
                        joinedHostName = null
                        joinedNetwork = null
                        joinedNetworkHandle = null
                    } else {
                        prevHandle = null
                    }
                }
                if (prevHandle != null) {
                    notifyNetworkHandleChanged(null)
                }
                notifyStateChanged()
                if (done.compareAndSet(false, true)) {
                    notifyEvent(
                        WifiEvent.JoinError(
                            "Couldn't join the other phone's network. Check that it still lets nearby phones connect.",
                            unreachable = true,
                        )
                    )
                }
            }

            override fun onLost(network: Network) {
                val wasJoined: Boolean
                val prevHandle: Long?
                synchronized(lock) {
                    wasJoined = joinedCallback === this && (joinedWifi != null || joinedNetwork != null || joinedNetworkHandle != null)
                    prevHandle = if (joinedCallback === this) joinedNetworkHandle else null
                    if (joinedCallback === this) {
                        joinedWifi = null
                        joinedHostName = null
                        joinedNetwork = null
                        joinedNetworkHandle = null
                    }
                }
                if (prevHandle != null) {
                    notifyNetworkHandleChanged(null)
                }
                if (wasJoined) {
                    NodeService.requestMeshSync(app, "peer hotspot lost")
                    notifyStateChanged()
                    notifyEvent(WifiEvent.JoinLost)
                }
            }
        }
        synchronized(lock) {
            joinedCallback = cb
        }
        try {
            cm.requestNetwork(request, cb, 30_000)
        } catch (e: Exception) {
            val prevHandle: Long?
            synchronized(lock) {
                if (joinedCallback === cb) {
                    prevHandle = joinedNetworkHandle
                    joinedCallback = null
                    joinedWifi = null
                    joinedHostName = null
                    joinedNetwork = null
                    joinedNetworkHandle = null
                } else {
                    prevHandle = null
                }
            }
            if (prevHandle != null) {
                notifyNetworkHandleChanged(null)
            }
            if (done.compareAndSet(false, true)) {
                notifyEvent(WifiEvent.JoinError("Couldn't ask Android to join the other phone's network: ${e.message ?: e.javaClass.simpleName}."))
            }
        }
    }

    fun leaveHotspot(context: Context) {
        val cb: ConnectivityManager.NetworkCallback?
        val wasActive: Boolean
        val prevHandle: Long?
        synchronized(lock) {
            cb = joinedCallback
            prevHandle = joinedNetworkHandle
            wasActive = joinedCallback != null || joinedWifi != null || joinedNetwork != null || joinedNetworkHandle != null
            joinedCallback = null
            joinedWifi = null
            joinedHostName = null
            joinedNetwork = null
            joinedNetworkHandle = null
        }
        if (cb != null) {
            try {
                context.applicationContext.getSystemService(ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        if (prevHandle != null) {
            notifyNetworkHandleChanged(null)
        }
        if (wasActive) {
            notifyStateChanged()
            notifyEvent(WifiEvent.JoinLost)
        }
    }

    /** Returns the active default [Network] when it carries Wi-Fi transport, else null. */
    fun currentWifiNetwork(context: Context): Network? = try {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            active
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    /** Whether the phone currently has an active Wi-Fi transport (or joined peer hotspot). */
    fun isOnWifi(context: Context): Boolean = joinedWifi != null || currentWifiNetwork(context) != null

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

    /** Marks or unmarks the current active Wi-Fi [Network] object as private. */
    fun setPrivateWifi(context: Context, isPrivate: Boolean) {
        privateWifiMark.mark(currentWifiNetwork(context), isPrivate)
        notifyStateChanged()
    }

    /** True only when the current active Wi-Fi [Network] is the exact one the user marked private. */
    fun isCurrentWifiMarkedPrivate(context: Context): Boolean =
        privateWifiMark.isMarked(currentWifiNetwork(context))

    /** Called by NodeService's default-network callback whenever a new default network becomes available. */
    fun onDefaultNetworkAvailable(network: Network) {
        privateWifiMark.onDefaultAvailable(network)
        notifyStateChanged()
    }

    /** Called by NodeService's default-network callback whenever default network capabilities change. */
    fun onDefaultCapabilitiesChanged(network: Network, isWifi: Boolean) {
        privateWifiMark.onDefaultCapabilitiesChanged(network, isWifi)
        if (!isWifi) notifyStateChanged()
    }

    /** Called by NodeService's default-network callback whenever the default network is lost. */
    fun onDefaultNetworkLost(network: Network?) {
        privateWifiMark.onDefaultLost(network)
        notifyStateChanged()
    }

    /** True only when hosting our hotspot, joined a peer hotspot, or on the Wi-Fi Network marked private. */
    fun isPrivateMeshAllowed(context: Context): Boolean {
        val hosting = isHostingHotspot
        val joined = isJoinedHotspot
        val wifiNet = currentWifiNetwork(context)
        val onWifi = joined || wifiNet != null
        val marked = wifiNet != null && privateWifiMark.isMarked(wifiNet)
        return MeshNetworkPolicy.isPrivateMeshAllowed(hosting, joined, onWifi, marked)
    }

    /**
     * Gateway IPv4 of the currently joined peer hotspot (from its [Network]'s LinkProperties routes),
     * or null when not joined or no private/link-local IPv4 gateway is reported.
     */
    fun joinedHotspotGatewayIpv4(context: Context): String? {
        val net = joinedNetwork ?: return null
        if (joinedWifi == null) return null
        return try {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
            val lp = cm.getLinkProperties(net) ?: return null
            var fallback: String? = null
            for (route in lp.routes) {
                val gw = route.gateway as? Inet4Address ?: continue
                if (gw.isAnyLocalAddress || gw.isLoopbackAddress) continue
                val ip = gw.hostAddress ?: continue
                if (!MeshQr.isPrivateOrLinkLocalIpv4(ip)) continue
                if (route.isDefaultRoute) return ip
                if (fallback == null) fallback = ip
            }
            if (fallback != null) return fallback
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val dhcp = lp.dhcpServerAddress
                val ip = dhcp?.hostAddress
                if (ip != null && !dhcp.isAnyLocalAddress && !dhcp.isLoopbackAddress && MeshQr.isPrivateOrLinkLocalIpv4(ip)) {
                    return ip
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** Private / link-local IPv4 addresses on this device, preferring hotspot interfaces when hosting. */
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
                    if (a !is Inet4Address || a.isLoopbackAddress) continue
                    val ip = a.hostAddress ?: continue
                    if (!MeshQr.isPrivateOrLinkLocalIpv4(ip)) continue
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

    /** Builds compact multiaddrs from local private IPv4s and the port found in a node's listen_addresses. */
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
