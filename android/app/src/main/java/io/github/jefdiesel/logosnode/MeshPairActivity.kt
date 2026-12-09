package io.github.jefdiesel.logosnode

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Pair a device" screen: mutual QR pairing over a private hotspot or private Wi-Fi.
 *
 * One phone starts a LocalOnlyHotspot (putting its SSID/password in its QR) or both share a Wi-Fi
 * marked private. Both phones show their QR and scan each other's (reusing ScanActivity).
 * After scanning, the app dials both nodes and saves the pair ONLY once the scanned peer ids appear
 * in the connected-peer lists. Uses the process-wide [NodeService.mesh] singleton.
 */
class MeshPairActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "mesh-pair").apply { isDaemon = true } }
    private val gate = NodeGate { WalletLock.ask(this) }
    private val pairingCancelled = AtomicBoolean(false)

    private lateinit var mesh: NodeService.MeshRuntime
    private lateinit var meshNode: MeshNode
    private lateinit var meshWaku: MeshWaku
    private lateinit var controller: MeshController

    private lateinit var content: ScrollView
    private lateinit var lockedNote: TextView
    private val controls = mutableListOf<View>()
    private var dialog: AlertDialog? = null

    private lateinit var nameInput: EditText
    private lateinit var updateQrButton: Button
    private lateinit var hotspotStatusView: TextView
    private lateinit var hotspotButton: Button
    private lateinit var qrImage: ImageView
    private lateinit var qrCaptionView: TextView
    private lateinit var scanButton: Button
    private lateinit var resultView: TextView

    @Volatile private var myNodeId: String? = null
    @Volatile private var claimedName: String? = null
    private var busy = false
    private var launchingChild = false
    private var startedHotspotHere = false
    private var joinedHotspotHere = false
    private var pairedInSession = false

    private val wifiStateListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            val hostStoppedBySystem = startedHotspotHere && !MeshWifi.isHostingHotspot
            if (hostStoppedBySystem) {
                startedHotspotHere = false
                if (!busy) {
                    hotspotButton.isEnabled = true
                    hotspotButton.text = "Start private hotspot"
                    resultView.text = "Private hotspot was stopped by Android."
                }
            }
            if (joinedHotspotHere && !MeshWifi.isJoinedHotspot) {
                joinedHotspotHere = false
            }
            runIo { refreshOwnQr() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mesh = NodeService.mesh(this)
        meshNode = mesh.meshNode
        meshWaku = mesh.meshWaku
        controller = mesh.controller

        content = layout().also { Insets.pad(it) }
        content.visibility = View.INVISIBLE
        setContentView(content)
        runIo {
            val screen = gate.enter()
            main.post { show(screen) }
            if (screen == NodeGate.Screen.FULL) refreshOwnQr()
        }
    }

    override fun onResume() {
        super.onResume()
        launchingChild = false
        if (::scanButton.isInitialized && !busy) {
            scanButton.isEnabled = true
            scanButton.text = "Scan other device's QR"
        }
        MeshWifi.addStateListener(wifiStateListener)
        runIo {
            val screen = gate.enter()
            if (screen == NodeGate.Screen.FULL) WalletLock.report(this, "visible")
            main.post { show(screen) }
            if (screen == NodeGate.Screen.FULL) refreshOwnQr()
        }
    }

    override fun onPause() {
        MeshWifi.removeStateListener(wifiStateListener)
        super.onPause()
    }

    override fun onStop() {
        if (!isFinishing && !launchingChild && gate.screen == NodeGate.Screen.FULL) {
            runIo { WalletLock.report(this, "hidden") }
        }
        super.onStop()
    }

    override fun onDestroy() {
        pairingCancelled.set(true)
        dialog?.dismiss()
        dialog = null
        MeshWifi.removeStateListener(wifiStateListener)
        // Release the hotspot / joined network on leaving the screen unless a completed pair is
        // actively running under NodeService (which releases them on stop/destroy or Stop/Leave).
        if (!pairedInSession || !NodeService.active) {
            releasePairingNetworks("pairing screen closed")
        }
        io.shutdownNow()
        super.onDestroy()
    }

    private fun runIo(block: () -> Unit) {
        if (isFinishing || isDestroyed || io.isShutdown) return
        try {
            io.execute {
                if (isFinishing || isDestroyed) return@execute
                block()
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun releasePairingNetworks(reason: String) {
        var released = false
        if (joinedHotspotHere || MeshWifi.isJoinedHotspot) {
            MeshWifi.leaveHotspot(this)
            joinedHotspotHere = false
            released = true
        }
        if (startedHotspotHere && !pairedInSession) {
            MeshWifi.stopHotspot()
            startedHotspotHere = false
            released = true
        } else if (startedHotspotHere && !NodeService.active) {
            MeshWifi.stopHotspot()
            startedHotspotHere = false
            released = true
        }
        if (released) {
            NodeService.requestMeshSync(this, reason)
        }
    }

    private fun show(screen: NodeGate.Screen) {
        if (isFinishing || isDestroyed) return
        when (screen) {
            NodeGate.Screen.CLOSE -> {
                dialog?.dismiss(); dialog = null
                content.visibility = View.INVISIBLE
                finish()
            }
            NodeGate.Screen.READ_ONLY -> {
                dialog?.dismiss(); dialog = null
                controls.forEach { it.visibility = View.GONE }
                lockedNote.visibility = View.VISIBLE
                content.visibility = View.VISIBLE
            }
            NodeGate.Screen.FULL -> {
                controls.forEach { it.visibility = View.VISIBLE }
                lockedNote.visibility = View.GONE
                content.visibility = View.VISIBLE
            }
        }
    }

    private fun guarded(onDenied: () -> Unit = {}, action: () -> Unit) {
        if (isFinishing || isDestroyed || io.isShutdown) {
            onDenied()
            return
        }
        try {
            io.execute {
                val ok = gate.allowed()
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    if (ok) {
                        action()
                    } else {
                        onDenied()
                        show(gate.screen)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            onDenied()
        }
    }

    private fun layout(): ScrollView {
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun text(size: Float, value: String = "", selectable: Boolean = true) = TextView(this).apply {
            textSize = size
            text = value
            setPadding(0, pad / 2, 0, pad / 2)
            setTextIsSelectable(selectable)
        }
        fun control(v: View) = v.also { controls += it; column.addView(it) }

        column.addView(text(22f, "Pair a device"))
        lockedNote = text(
            14f,
            "The wallet is locked, so pairing is hidden. Go back and unlock the wallet to pair a device.",
        ).apply { visibility = View.GONE }.also { column.addView(it) }

        control(
            text(
                14f,
                "Pairing is mutual: both devices scan each other's QR code over a private hotspot or a private Wi-Fi. " +
                    "Nothing is saved until the connection succeeds. A pair made over a phone hotspot needs a new scan " +
                    "next time because Android gives each hotspot a new name and password; Reconnect works on a lasting private Wi-Fi.",
            )
        )

        control(text(18f, "1. Private hotspot (host phone)"))
        // Never selectable so hotspot details/status are never accidentally copied as selectable text.
        hotspotStatusView = text(14f, selectable = false).also { control(it) }
        hotspotButton = Button(this).apply {
            text = "Start private hotspot"
            setOnClickListener { onHotspotButton() }
        }.also { control(it) }

        control(text(18f, "2. Your QR code"))
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        nameInput = EditText(this).apply {
            hint = "Your LNS name (optional)"
            setSingleLine(true)
        }
        nameRow.addView(nameInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        updateQrButton = Button(this).apply {
            text = "Update QR"
            setOnClickListener { applyNameAndRefreshQr() }
        }
        nameRow.addView(updateQrButton)
        control(nameRow)

        val qrSize = (240 * dp).toInt()
        qrImage = ImageView(this).apply {
            visibility = View.GONE
            contentDescription = "This device's pairing QR code"
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
        }.also {
            controls += it
            column.addView(it, LinearLayout.LayoutParams(qrSize, qrSize))
        }
        qrCaptionView = text(13f, "Loading this device's addresses…").apply {
            typeface = Typeface.MONOSPACE
        }.also { control(it) }

        control(text(18f, "3. Scan the other device"))
        scanButton = Button(this).apply {
            text = "Scan other device's QR"
            setOnClickListener { onScanButton() }
        }.also { control(it) }
        resultView = text(15f, selectable = false).also { control(it) }

        return ScrollView(this).apply { addView(column, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }

    private fun applyNameAndRefreshQr() {
        val raw = nameInput.text.toString().trim().lowercase()
        if (raw.isNotEmpty() && !MeshQr.isValidName(raw)) {
            resultView.text = "Use a bare lowercase LNS name like alice (letters, digits, hyphens)."
            return
        }
        claimedName = raw.ifEmpty { null }
        updateQrButton.isEnabled = false
        updateQrButton.text = "Updating…"
        runIo {
            refreshOwnQr()
            main.post {
                if (isFinishing || isDestroyed) return@post
                updateQrButton.isEnabled = !busy
                updateQrButton.text = "Update QR"
            }
        }
    }

    private fun onHotspotButton() {
        if (busy) return
        val wasHosting = MeshWifi.isHostingHotspot
        hotspotButton.isEnabled = false
        hotspotButton.text = if (wasHosting) "Stopping…" else "Opening…"
        guarded(
            onDenied = {
                hotspotButton.isEnabled = !busy
                hotspotButton.text = if (MeshWifi.isHostingHotspot) "Stop hotspot" else "Start private hotspot"
            },
        ) {
            if (MeshWifi.isHostingHotspot) {
                startedHotspotHere = false
                MeshWifi.stopHotspot()
                NodeService.requestMeshSync(this, "hotspot stopped")
                hotspotButton.isEnabled = !busy
                hotspotButton.text = "Start private hotspot"
                resultView.text = "Private hotspot stopped."
                runIo { refreshOwnQr() }
                return@guarded
            }
            if (MeshWifi.hasHotspotPermission(this)) {
                startHotspotNow()
            } else {
                hotspotButton.isEnabled = !busy
                hotspotButton.text = "Start private hotspot"
                dialog?.dismiss()
                dialog = AlertDialog.Builder(this)
                    .setMessage(MeshWifi.hotspotPermissionReason())
                    .setPositiveButton("Continue") { _, _ ->
                        launchingChild = true
                        requestPermissions(arrayOf(MeshWifi.hotspotPermission()), REQ_HOTSPOT_PERM)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun startHotspotNow() {
        if (isFinishing || isDestroyed) return
        hotspotButton.isEnabled = false
        hotspotButton.text = "Starting hotspot…"
        resultView.text = "Starting private Wi-Fi hotspot…"
        MeshWifi.startHotspot(
            context = this,
            onReady = { info ->
                if (isFinishing || isDestroyed) {
                    MeshWifi.stopHotspot()
                    return@startHotspot
                }
                startedHotspotHere = true
                hotspotButton.isEnabled = !busy
                hotspotButton.text = "Stop hotspot"
                resultView.text = "Private hotspot \"${info.ssid}\" is ready. Let the other device scan your QR code."
                runIo { refreshOwnQr() }
            },
            onError = { err ->
                if (isFinishing || isDestroyed) return@startHotspot
                startedHotspotHere = false
                hotspotButton.isEnabled = !busy
                hotspotButton.text = "Start private hotspot"
                resultView.text = err
            },
        )
    }

    private fun onScanButton() {
        if (busy) return
        scanButton.isEnabled = false
        scanButton.text = "Opening…"
        guarded(
            onDenied = {
                scanButton.isEnabled = !busy
                scanButton.text = "Scan other device's QR"
            },
        ) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                openScanner()
            } else {
                scanButton.isEnabled = !busy
                scanButton.text = "Scan other device's QR"
                dialog?.dismiss()
                dialog = AlertDialog.Builder(this)
                    .setMessage("To scan a pairing QR code, the app needs the camera while the scanner is open.")
                    .setPositiveButton("Continue") { _, _ ->
                        launchingChild = true
                        requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERM)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun openScanner() {
        launchingChild = true
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, ScanActivity::class.java), REQ_SCAN_QR)
        } catch (_: Exception) {
            launchingChild = false
            scanButton.isEnabled = !busy
            scanButton.text = "Scan other device's QR"
            resultView.text = QrScan.NO_SCANNER
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        launchingChild = false
        if (isFinishing || isDestroyed) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_HOTSPOT_PERM -> {
                if (granted) startHotspotNow()
                else resultView.text = "Hotspot permission was refused. Allow it in Android settings to host a pairing hotspot."
            }
            REQ_CAMERA_PERM -> {
                if (granted) openScanner()
                else resultView.text = QrScan.CAMERA_OFF
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        launchingChild = false
        if (isFinishing || isDestroyed) return
        if (requestCode != REQ_SCAN_QR) return
        when (val res = ScanActivity.result(resultCode, data)) {
            is QrScan.Result.Scanned -> handleScannedQr(res.text)
            is QrScan.Result.Failed -> resultView.text = res.message
            QrScan.Result.Cancelled -> {}
        }
    }

    private fun handleScannedQr(raw: String) {
        val parsed = MeshQr.decode(raw)
        if (parsed is MeshQr.ParseResult.Error) {
            resultView.text = "Could not read pairing QR: ${parsed.reason}"
            return
        }
        val payload = (parsed as MeshQr.ParseResult.Ok).payload
        if (myNodeId != null && payload.nodeId == myNodeId) {
            resultView.text = "That is this device's own QR code. Scan the other device instead."
            return
        }

        // If QR carries hotspot credentials and we aren't hosting our own hotspot, join it first.
        val wifi = payload.wifi
        if (wifi != null && !MeshWifi.isHostingHotspot) {
            setPairingBusy(true, "Joining hotspot \"${wifi.ssid}\"…")
            MeshWifi.joinHotspot(
                context = this,
                wifi = wifi,
                onJoined = {
                    if (isFinishing || isDestroyed) {
                        MeshWifi.leaveHotspot(this)
                        return@joinHotspot
                    }
                    joinedHotspotHere = true
                    // Refresh our own QR with our new hotspot IP so the host can scan us back.
                    runIo {
                        refreshOwnQr()
                        connectAndVerify(payload)
                    }
                },
                onError = { err ->
                    MeshWifi.leaveHotspot(this)
                    joinedHotspotHere = false
                    if (isFinishing || isDestroyed) return@joinHotspot
                    setPairingBusy(false, err)
                },
            )
            return
        }

        // Otherwise require an active private hotspot or user-marked private Wi-Fi.
        if (!MeshWifi.isPrivateMeshAllowed(this)) {
            resultView.text = "Mesh pairing is only offered on a private hotspot or a Wi-Fi you marked as private on the Connections screen."
            return
        }

        setPairingBusy(true, "Connecting…")
        runIo { connectAndVerify(payload) }
    }

    private fun connectAndVerify(payload: MeshQr.Payload) {
        val wakuRunning = NodeService.messaging?.running == true
        val res = controller.pairAndVerify(
            payload = payload,
            wakuRunning = wakuRunning,
            onProgress = { msg ->
                main.post {
                    if (!isFinishing && !isDestroyed) resultView.text = msg
                }
            },
            cancelled = { pairingCancelled.get() || isFinishing || isDestroyed },
        )
        when (res) {
            is PairConnectResult.Connected -> {
                pairedInSession = true
                NodeService.meshStatus = controller.state
                NodeService.requestMeshSync(this, "pair added")
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    setPairingBusy(
                        false,
                        "${res.banner}\nSaved. If the other device hasn't scanned your QR code yet, let it scan now.",
                    )
                }
            }
            is PairConnectResult.Failed -> {
                NodeService.meshStatus = controller.state
                // Release hotspot / joined network on failure so it is never left lingering.
                releasePairingNetworks("pairing failed")
                refreshOwnQr()
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    setPairingBusy(false, res.message)
                }
            }
        }
    }

    private fun setPairingBusy(isBusy: Boolean, statusText: String) {
        if (isFinishing || isDestroyed) return
        busy = isBusy
        scanButton.isEnabled = !isBusy
        scanButton.text = if (isBusy) "Connecting…" else "Scan other device's QR"
        hotspotButton.isEnabled = !isBusy
        updateQrButton.isEnabled = !isBusy
        resultView.text = statusText
    }

    /** Reads local peer ids and local private IPv4s off the main thread and renders this phone's QR. */
    private fun refreshOwnQr() {
        if (isFinishing || isDestroyed) return
        val hosting = MeshWifi.hotspotWifi
        val info = meshNode.networkInfo()
        val wakuId = meshWaku.selfIdentity()
        val ips = MeshWifi.localIpv4Addresses(preferHotspot = hosting != null)

        val nodePeerId = info?.peerId?.takeIf { MeshQr.isValidPeerId(it) }
        myNodeId = nodePeerId
        val nodeAddrs = if (info != null && nodePeerId != null) {
            MeshWifi.buildLocalMultiaddrs(ips, info.listenAddresses, "udp", DEFAULT_NODE_UDP_PORT, "/quic-v1")
        } else emptyList()

        val validWakuId = wakuId?.peerId?.takeIf { MeshQr.isValidPeerId(it) }
        val wakuAddrs = if (wakuId != null && validWakuId != null) {
            MeshWifi.buildLocalMultiaddrs(ips, wakuId.multiaddrs, "tcp", MessagingSettings.TCP_PORT, "")
        } else emptyList()

        val name = claimedName
        val qrPayload = if (nodePeerId != null && nodeAddrs.isNotEmpty()) {
            try {
                MeshQr.encode(
                    MeshQr.Payload(
                        nodeId = nodePeerId,
                        wakuId = validWakuId,
                        nodeAddrs = nodeAddrs,
                        wakuAddrs = wakuAddrs,
                        wifi = hosting,
                        name = name,
                    )
                )
            } catch (_: Exception) {
                null
            }
        } else null

        val dp = resources.displayMetrics.density
        val bitmap = qrPayload?.let {
            try { MeshWifi.qrBitmap(it, (240 * dp).toInt()) } catch (_: Exception) { null }
        }

        val caption = when {
            nodePeerId == null -> "Blockchain node peer id is not available yet. Start the blockchain node first."
            nodeAddrs.isEmpty() -> "No local Wi-Fi or hotspot address yet. Start a private hotspot or connect to Wi-Fi."
            else -> buildString {
                append("Node: ${MeshConnectionCheck.shortId(nodePeerId)}\n")
                append(if (validWakuId != null) "Messaging: ${MeshConnectionCheck.shortId(validWakuId)}\n" else "Messaging: off (or peer id not exposed yet)\n")
                append("Addr: ${nodeAddrs.first()}")
                if (name != null) append("\nName claim: $name")
            }
        }

        main.post {
            if (isFinishing || isDestroyed) return@post
            hotspotStatusView.text = if (hosting != null) {
                "Private hotspot active: ${hosting.ssid}"
            } else {
                "No hotspot running. Start one on the host phone, or use a Wi-Fi marked private."
            }
            hotspotButton.text = if (hosting != null) "Stop hotspot" else "Start private hotspot"
            if (bitmap != null) {
                qrImage.setImageBitmap(bitmap)
                qrImage.visibility = View.VISIBLE
            } else {
                qrImage.visibility = View.GONE
            }
            qrCaptionView.text = caption
        }
    }

    companion object {
        private const val REQ_SCAN_QR = 41
        private const val REQ_CAMERA_PERM = 42
        private const val REQ_HOTSPOT_PERM = 43
        private const val DEFAULT_NODE_UDP_PORT = 3000
    }
}
