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
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Pair a device" screen: mutual QR pairing over a private hotspot or private Wi-Fi, in the app's look (AppLook).
 * Top to bottom: the step line ("1 Show your code ✓ · 2 Scan theirs · 3 Connect", PairSteps) and what is left, the
 * Scan button (the main action, above the code), the result, this phone's code, its optional LNS name, and the hotspot
 * (started here only in Bridge, MeshCards; Stop whenever this phone hosts one). Peer ids only behind "Details".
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

    private lateinit var look: AppLook
    private lateinit var content: LinearLayout
    private lateinit var lockedNote: TextView
    private lateinit var stepView: TextView
    private lateinit var nextView: TextView
    private lateinit var detailsButton: Button
    private lateinit var hotspotCard: LinearLayout
    @Volatile private var codeReady = false
    private var scanned = false
    private var connected = false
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
    private val networkLock = Object()
    private var busy = false
    private var launchingChild = false
    private var startingHotspotHere = false
    private var startedHotspotHere = false
    private var joiningHotspotHere = false
    private var joinedHotspotHere = false
    private var pendingJoinPayload: MeshQr.Payload? = null
    /** The code whose hotspot this screen is joining or joined (kept after JoinReady, for the hand-over on close). */
    private var joinTargetPayload: MeshQr.Payload? = null

    private val wifiEventListener: (MeshWifi.WifiEvent) -> Unit = { event ->
        when (event) {
            is MeshWifi.WifiEvent.HotspotReady -> {
                val ours = synchronized(networkLock) {
                    if (!startingHotspotHere) false
                    else {
                        startingHotspotHere = false
                        startedHotspotHere = true
                        true
                    }
                }
                if (ours && !isFinishing && !isDestroyed) {
                    hotspotButton.isEnabled = !busy
                    hotspotButton.text = "Stop hotspot"
                    resultView.text = "Hotspot \"${event.wifi.ssid}\" is ready. Let the other phone scan your code."
                    runIo { refreshOwnQr() }
                }
            }
            is MeshWifi.WifiEvent.HotspotError -> {
                val ours = synchronized(networkLock) {
                    if (!startingHotspotHere) false
                    else {
                        startingHotspotHere = false
                        startedHotspotHere = false
                        true
                    }
                }
                if (ours && !isFinishing && !isDestroyed) {
                    hotspotButton.isEnabled = !busy
                    hotspotButton.text = START_HOTSPOT
                    resultView.text = event.message
                }
            }
            MeshWifi.WifiEvent.HotspotStopped -> {
                val wasOurs = synchronized(networkLock) {
                    val w = startedHotspotHere || startingHotspotHere
                    startedHotspotHere = false
                    startingHotspotHere = false
                    w
                }
                if (!isFinishing && !isDestroyed) {
                    if (wasOurs && !busy) {
                        hotspotButton.isEnabled = true
                        hotspotButton.text = START_HOTSPOT
                        resultView.text = "Android stopped the hotspot."
                    }
                    runIo { refreshOwnQr() }
                }
            }
            is MeshWifi.WifiEvent.JoinReady -> {
                val payload = synchronized(networkLock) {
                    val p = pendingJoinPayload
                    if (p != null && p.wifi?.ssid == event.wifi.ssid) {
                        pendingJoinPayload = null
                        joiningHotspotHere = false
                        joinedHotspotHere = true
                        p
                    } else null
                }
                if (payload != null && !isFinishing && !isDestroyed) {
                    val targetHandle = event.networkHandle ?: MeshWifi.joinedNetworkHandle
                    runIo {
                        waitAndConnectAfterHotspotJoin(payload, targetHandle, event.wifi.ssid)
                    }
                }
            }
            is MeshWifi.WifiEvent.JoinError -> {
                val wasJoining = synchronized(networkLock) {
                    val w = joiningHotspotHere
                    pendingJoinPayload = null
                    joiningHotspotHere = false
                    joinedHotspotHere = false
                    w
                }
                if (wasJoining) {
                    MeshWifi.leaveHotspot(applicationContext)
                    if (!isFinishing && !isDestroyed) {
                        setPairingBusy(false, event.message)
                    }
                }
            }
            MeshWifi.WifiEvent.JoinLost -> {
                synchronized(networkLock) {
                    joinedHotspotHere = false
                }
                if (!isFinishing && !isDestroyed) {
                    runIo { refreshOwnQr() }
                }
            }
            MeshWifi.WifiEvent.StateChanged -> {
                if (!isFinishing && !isDestroyed) {
                    runIo { refreshOwnQr() }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mesh = NodeService.mesh(this)
        meshNode = mesh.meshNode
        meshWaku = mesh.meshWaku
        controller = mesh.controller
        look = AppLook(this)

        val root = layout()
        Insets.pad(root)
        look.applyWindow(root)
        content.visibility = View.INVISIBLE
        setContentView(root)
        renderSteps()
        MeshWifi.addEventListener(wifiEventListener)
        // opened from Connections' "Start hotspot" or "Scan its code": do that at once (once, not on recreation)
        val startHotspot = savedInstanceState == null && intent?.getBooleanExtra(EXTRA_START_HOTSPOT, false) == true
        val scanNow = savedInstanceState == null && intent?.getBooleanExtra(EXTRA_SCAN, false) == true
        runIo {
            val screen = gate.enter()
            main.post {
                show(screen)
                if (screen == NodeGate.Screen.FULL) {
                    if (startHotspot && !MeshWifi.isHostingHotspot) onHotspotButton()
                    else if (scanNow) onScanButton()
                }
            }
            if (screen == NodeGate.Screen.FULL) refreshOwnQr()
        }
    }

    /** The step line and what is left (PairSteps), from where pairing stands now. */
    private fun renderSteps() {
        if (!::stepView.isInitialized) return
        val st = PairSteps.State(codeReady = codeReady, scanned = scanned, connecting = busy && scanned, connected = connected)
        stepView.text = PairSteps.line(st)
        nextView.text = PairSteps.next(st)
        stepView.contentDescription = PairSteps.line(st).replace(" ✓", " done").replace(" · ", ". ") + ". " + PairSteps.next(st)
    }

    override fun onResume() {
        super.onResume()
        launchingChild = false
        if (::scanButton.isInitialized && !busy) {
            scanButton.isEnabled = true
            scanButton.text = SCAN_LABEL
        }
        runIo {
            val screen = gate.enter()
            if (screen == NodeGate.Screen.FULL) WalletLock.report(this, "visible")
            main.post { show(screen) }
            if (screen == NodeGate.Screen.FULL) refreshOwnQr()
        }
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
        MeshWifi.removeEventListener(wifiEventListener)
        // Release only networks THIS screen instance started/joined (and only when actually finishing,
        // never on recreation, and never touching networks handed over to MeshRuntime after a pair).
        if (isFinishing) {
            // Closing the screen while joining (or just joined) the hotspot of a phone that is ALREADY paired is a
            // rejoin (its hotspot got a new code): hand the join to the service, which finishes the connection,
            // instead of dropping back to the house Wi-Fi (seen live 2026-12-09: Back 3 s after the join left it).
            val keepFor: MeshQr.Payload? = synchronized(networkLock) {
                val p = joinTargetPayload
                if ((joiningHotspotHere || joinedHotspotHere) && p != null && NodeService.active &&
                    ::mesh.isInitialized && mesh.pairedStore.list().any { it.nodeId == p.nodeId }) {
                    joiningHotspotHere = false
                    joinedHotspotHere = false
                    p
                } else null
            }
            if (keepFor != null) {
                mesh.adoptPairingNetwork(hosted = false, joined = true, peer = keepFor.name ?: "", peerNode = keepFor.nodeId)
                NodeService.requestMeshSync(applicationContext, "rejoined a paired phone's hotspot")
            }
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
                try {
                    block()
                } catch (t: Throwable) {
                    if (t is InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@execute
                    }
                    if (::mesh.isInitialized) {
                        mesh.log("mesh pairing error: ${t.javaClass.simpleName}: ${t.message}")
                    }
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        if (busy) {
                            setPairingBusy(false, "Something went wrong while pairing. Please try again.")
                        } else if (::resultView.isInitialized) {
                            resultView.text = "Something went wrong. Please try again."
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun releasePairingNetworks(reason: String) {
        val stopPendingHotspot: Boolean
        val stopStartedHotspot: Boolean
        val leaveJoinedHotspot: Boolean
        synchronized(networkLock) {
            stopPendingHotspot = startingHotspotHere
            stopStartedHotspot = startedHotspotHere
            leaveJoinedHotspot = joiningHotspotHere || joinedHotspotHere
            startingHotspotHere = false
            startedHotspotHere = false
            joiningHotspotHere = false
            joinedHotspotHere = false
            pendingJoinPayload = null
            joinTargetPayload = null
        }
        var released = false
        if (leaveJoinedHotspot) {
            MeshWifi.leaveHotspot(applicationContext)
            released = true
        }
        if (stopPendingHotspot) {
            MeshWifi.cancelPendingHotspot()
            released = true
        }
        if (stopStartedHotspot) {
            MeshWifi.stopHotspot()
            released = true
        }
        if (released) {
            NodeService.requestMeshSync(applicationContext, reason)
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
                try {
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
                } catch (t: Throwable) {
                    if (t is InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@execute
                    }
                    if (::mesh.isInitialized) {
                        mesh.log("mesh pairing gate check error: ${t.javaClass.simpleName}: ${t.message}")
                    }
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        onDenied()
                        if (::resultView.isInitialized) {
                            resultView.text = "Something went wrong. Please try again."
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            onDenied()
        }
    }

    private fun layout(): LinearLayout {
        val p = look.p
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(look.bar("Pair a device") { finish() }, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.dp(16), look.dp(12), look.dp(16), look.dp(32))
        }
        fun control(v: View, lp: LinearLayout.LayoutParams = LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) =
            v.also { controls += it; content.addView(it, lp) }

        lockedNote = look.body("The wallet is locked, so pairing is hidden. Go back and unlock the wallet to pair a device.")
            .apply { visibility = View.GONE }.also { content.addView(it) }

        // the steps, then the main action (Scan) above the code
        stepView = TextView(this).apply {
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, look.dp(6), 0, look.dp(2))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also { control(it) }
        nextView = look.body(dim = true, size = 14f).also { control(it) }
        scanButton = look.primary(SCAN_LABEL).apply { setOnClickListener { onScanButton() } }
            .also { control(it, look.buttonParams()) }
        // Never selectable so hotspot details/status are never accidentally copied as selectable text.
        resultView = look.live().also { control(it) }

        // this phone's code
        val codeCard = look.card().also { control(it, look.cardParams(topDp = 10)) }
        codeCard.addView(look.heading("Your code"))
        codeCard.addView(look.body("The other phone scans this. Both phones scan each other; nothing is saved until they connect.", dim = true, size = 14f))
        val qrSize = (240 * dp).toInt()
        qrImage = ImageView(this).apply {
            visibility = View.GONE
            contentDescription = "This phone's pairing code"
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(look.dp(8), look.dp(8), look.dp(8), look.dp(8))
        }
        codeCard.addView(qrImage, LinearLayout.LayoutParams(qrSize, qrSize).apply { topMargin = look.dp(10) })
        qrCaptionView = look.body("Loading this phone's addresses…", dim = true, size = 13f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        detailsButton = look.secondary("Details").apply {
            setOnClickListener {
                val open = qrCaptionView.visibility != View.VISIBLE
                qrCaptionView.visibility = if (open) View.VISIBLE else View.GONE
                text = if (open) "Hide details" else "Details"
            }
        }
        codeCard.addView(detailsButton, look.buttonParams(10))
        codeCard.addView(qrCaptionView)
        codeCard.addView(look.body("Your LNS name, to show on their phone (optional)", dim = true, size = 13f).apply {
            setPadding(0, look.dp(14), 0, look.dp(4))
        })
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        nameInput = look.field("alice")
        nameRow.addView(nameInput, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f))
        updateQrButton = look.secondary("Update").apply { setOnClickListener { applyNameAndRefreshQr() } }
        nameRow.addView(updateQrButton, LinearLayout.LayoutParams(AppLook.WRAP, AppLook.WRAP).apply { marginStart = look.dp(8) })
        codeCard.addView(nameRow, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))

        // the hotspot: started here only in Bridge (MeshCards); Stop whenever this phone hosts one
        hotspotCard = look.card().also { control(it, look.cardParams()) }
        hotspotCard.addView(look.heading("Hotspot"))
        hotspotStatusView = look.body().also { hotspotCard.addView(it) }
        hotspotButton = look.secondary(START_HOTSPOT).apply {
            visibility = View.GONE                         // shown once refreshOwnQr knows the mode (Start: Bridge only)
            setOnClickListener { onHotspotButton() }
        }
            .also { hotspotCard.addView(it, look.buttonParams()) }

        control(look.body(
            "Pair over a private hotspot (one phone in Bridge hosts it) or a Wi-Fi you marked private in Connections. " +
                "When a phone starts its hotspot again it has a new name, so the other phone scans its new code once.",
            dim = true, size = 13f,
        ))
        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(content, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        }, LinearLayout.LayoutParams(AppLook.MATCH, 0, 1f))
        return root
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
                hotspotButton.text = if (MeshWifi.isHostingHotspot) "Stop hotspot" else START_HOTSPOT
            },
        ) {
            if (MeshWifi.isHostingHotspot) {
                synchronized(networkLock) {
                    startingHotspotHere = false
                    startedHotspotHere = false
                }
                mesh.forgetResume("hotspot stopped by the person")
                mesh.clearKeptPairingNetwork(hosted = true, joined = false)
                MeshWifi.stopHotspot()
                NodeService.requestMeshSync(applicationContext, "hotspot stopped")
                hotspotButton.isEnabled = !busy
                hotspotButton.text = START_HOTSPOT
                resultView.text = "Hotspot stopped."
                runIo { refreshOwnQr() }
                return@guarded
            }
            if (MeshWifi.hasHotspotPermission(this)) {
                startHotspotNow()
            } else {
                hotspotButton.isEnabled = !busy
                hotspotButton.text = START_HOTSPOT
                dialog?.dismiss()
                dialog = look.show(AlertDialog.Builder(this)
                    .setMessage(MeshWifi.hotspotPermissionReason())
                    .setPositiveButton("Continue") { _, _ ->
                        launchingChild = true
                        requestPermissions(arrayOf(MeshWifi.hotspotPermission()), REQ_HOTSPOT_PERM)
                    }
                    .setNegativeButton("Cancel", null)
                    .create())
            }
        }
    }

    private fun startHotspotNow() {
        if (isFinishing || isDestroyed) return
        synchronized(networkLock) {
            startingHotspotHere = true
        }
        hotspotButton.isEnabled = false
        hotspotButton.text = "Starting hotspot…"
        resultView.text = "Starting the hotspot…"
        MeshWifi.startHotspot(applicationContext)
    }

    private fun onScanButton() {
        if (busy) return
        scanButton.isEnabled = false
        scanButton.text = "Opening…"
        guarded(
            onDenied = {
                scanButton.isEnabled = !busy
                scanButton.text = SCAN_LABEL
            },
        ) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                openScanner()
            } else {
                scanButton.isEnabled = !busy
                scanButton.text = SCAN_LABEL
                dialog?.dismiss()
                dialog = look.show(AlertDialog.Builder(this)
                    .setMessage("To scan a pairing code, the app needs the camera while the scanner is open.")
                    .setPositiveButton("Continue") { _, _ ->
                        launchingChild = true
                        requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERM)
                    }
                    .setNegativeButton("Cancel", null)
                    .create())
            }
        }
    }

    private fun openScanner() {
        launchingChild = true
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(this, ScanActivity::class.java).putExtra(ScanActivity.EXTRA_PURPOSE, ScanPurpose.PAIRING.key),
                REQ_SCAN_QR,
            )
        } catch (_: Exception) {
            launchingChild = false
            scanButton.isEnabled = !busy
            scanButton.text = SCAN_LABEL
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
            resultView.text = "That is this phone's own code. Scan the other phone's instead."
            return
        }
        scanned = true
        connected = false
        renderSteps()

        // If QR carries hotspot credentials and we aren't hosting our own hotspot, join it first.
        val wifi = payload.wifi
        if (wifi != null && !MeshWifi.isHostingHotspot) {
            synchronized(networkLock) {
                joiningHotspotHere = true
                pendingJoinPayload = payload
                joinTargetPayload = payload
            }
            setPairingBusy(true, "Joining hotspot \"${wifi.ssid}\"…")
            MeshWifi.joinHotspot(applicationContext, wifi)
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

    private fun waitAndConnectAfterHotspotJoin(payload: MeshQr.Payload, targetHandle: Long?, ssid: String) {
        if (targetHandle != null && targetHandle != 0L && NodeService.active && NodeService.hasMeshBindLib(applicationContext)) {
            val waitWaku = NodeService.wakuExpectedOnHotspot(applicationContext)
            val wakuFiles = MessagingFiles(File(filesDir, "waku"))
            val waitStatus = controller.waitForHotspotRestart(
                targetHandle = targetHandle,
                currentHandle = { MeshWifi.joinedNetworkHandle },
                nodeBoundHandle = { NodeService.nodeBoundHandle },
                nodeReady = { meshNode.networkInfo() != null },
                waitWaku = waitWaku,
                wakuBoundHandle = { NodeService.wakuBoundHandle },
                wakuReady = { NodeApi.getUnix(wakuFiles.apiSocket, "/health", 2000) != null },
                onProgress = { msg ->
                    main.post {
                        if (!isFinishing && !isDestroyed) resultView.text = msg
                    }
                },
                cancelled = { pairingCancelled.get() || isFinishing || isDestroyed },
            )
            when (waitStatus) {
                RestartWaitStatus.READY -> {}
                RestartWaitStatus.CANCELLED -> {
                    NodeService.meshStatus = controller.state
                    NodeService.requestMeshSync(applicationContext, "pairing cancelled")
                    if (!isFinishing && !isDestroyed) {
                        releasePairingNetworks("pairing cancelled")
                        main.post {
                            if (isFinishing || isDestroyed) return@post
                            setPairingBusy(false, "Pairing cancelled.")
                        }
                    }
                    return
                }
                RestartWaitStatus.HOTSPOT_LOST -> {
                    NodeService.meshStatus = controller.state
                    releasePairingNetworks("pairing failed")
                    refreshOwnQr()
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setPairingBusy(false, "Lost connection to hotspot \"$ssid\" while restarting the node.")
                    }
                    return
                }
                RestartWaitStatus.TIMED_OUT -> {
                    val nodeUp = NodeService.nodeBoundHandle == targetHandle && meshNode.networkInfo() != null
                    if (!nodeUp) {
                        val detail = NodeService.meshRestartMessage?.let { " $it" } ?: ""
                        NodeService.meshStatus = controller.state
                        releasePairingNetworks("pairing failed")
                        refreshOwnQr()
                        main.post {
                            if (isFinishing || isDestroyed) return@post
                            setPairingBusy(false, "The node didn't finish restarting on the hotspot in time.$detail")
                        }
                        return
                    }
                }
            }
        }
        // Refresh our own QR with our new hotspot IP so the host can scan us back.
        refreshOwnQr()
        connectAndVerify(payload)
    }

    private fun connectAndVerify(payload: MeshQr.Payload) {
        val wakuRunning = NodeService.messaging?.running == true
        val res = try {
            controller.pairAndVerify(
                payload = payload,
                wakuRunning = wakuRunning,
                onProgress = { msg ->
                    main.post {
                        if (!isFinishing && !isDestroyed) resultView.text = msg
                    }
                },
                cancelled = { pairingCancelled.get() || isFinishing || isDestroyed },
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            PairConnectResult.Cancelled
        }
        when (res) {
            is PairConnectResult.Connected -> {
                if (NodeService.active) {
                    val handHosted: Boolean
                    val handJoined: Boolean
                    synchronized(networkLock) {
                        handHosted = startedHotspotHere
                        handJoined = joinedHotspotHere
                        startedHotspotHere = false
                        joinedHotspotHere = false
                    }
                    if (handHosted || handJoined) {
                        mesh.adoptPairingNetwork(hosted = handHosted, joined = handJoined, peer = res.device.shortName(), peerNode = res.device.nodeId)
                    }
                }
                NodeService.meshStatus = controller.state
                NodeService.requestMeshSync(applicationContext, "pair added")
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    connected = true
                    setPairingBusy(
                        false,
                        "${res.banner}\nSaved. If the other phone hasn't scanned your code yet, let it scan now.",
                    )
                }
            }
            PairConnectResult.Cancelled -> {
                NodeService.meshStatus = controller.state
                NodeService.requestMeshSync(applicationContext, "pairing cancelled")
                if (!isFinishing && !isDestroyed) {
                    releasePairingNetworks("pairing cancelled")
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setPairingBusy(false, "Pairing cancelled.")
                    }
                }
            }
            is PairConnectResult.Failed -> {
                NodeService.meshStatus = controller.state
                // Release hotspot / joined network started by this screen on failure so it is never left lingering.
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
        if (!isBusy && !connected) scanned = false         // failed or cancelled: scanning theirs is the step again
        scanButton.isEnabled = !isBusy
        scanButton.text = if (isBusy) "Connecting…" else if (connected) "Scan another phone" else SCAN_LABEL
        hotspotButton.isEnabled = !isBusy
        updateQrButton.isEnabled = !isBusy
        resultView.text = statusText
        renderSteps()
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

        val validWakuId = wakuId?.peerId?.takeIf { MeshQr.isValidBase58PeerId(it) }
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
                        device = MeshQr.cleanDevice(android.os.Build.MODEL),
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

        val waiting = when {
            nodePeerId == null -> "Your code shows once the blockchain node is running."
            nodeAddrs.isEmpty() -> "Your code shows once this phone is on a hotspot or a private Wi-Fi."
            else -> null
        }
        val mode = mesh.meshFiles.readMode()
        val caption = when {
            waiting != null -> waiting
            else -> buildString {
                append("Node: ${MeshConnectionCheck.shortId(nodePeerId ?: "")}\n")
                append(if (validWakuId != null) "Messaging: ${MeshConnectionCheck.shortId(validWakuId)}\n" else "Messaging: off (or peer id not exposed yet)\n")
                append("Addr: ${nodeAddrs.first()}")
                if (name != null) append("\nName claim: $name")
            }
        }

        val cards = MeshCards.visible(mode, hosting != null, MeshWifi.isJoinedHotspot, MeshWifi.isOnWifi(this))
        main.post {
            if (isFinishing || isDestroyed) return@post
            hotspotStatusView.text = when {
                hosting != null -> "This phone hosts the hotspot \"${hosting.ssid}\". Your code carries its name and password."
                cards.hostStart -> "In Bridge this phone can host the hotspot your paired phones join."
                MeshWifi.isJoinedHotspot -> "This phone is on a paired phone's hotspot."
                else -> "To host a hotspot, choose Bridge in Connections. Or scan the code of the phone that hosts one."
            }
            hotspotButton.text = if (hosting != null) "Stop hotspot" else START_HOTSPOT
            hotspotButton.visibility = if (hosting != null || cards.hostStart) View.VISIBLE else View.GONE
            if (bitmap != null) {
                qrImage.setImageBitmap(bitmap)
                qrImage.visibility = View.VISIBLE
            } else {
                qrImage.visibility = View.GONE
            }
            codeReady = bitmap != null
            qrCaptionView.text = caption
            if (waiting != null) {
                qrCaptionView.visibility = View.VISIBLE
                qrCaptionView.typeface = Typeface.DEFAULT
                detailsButton.visibility = View.GONE
            } else {
                qrCaptionView.typeface = Typeface.MONOSPACE
                if (detailsButton.visibility != View.VISIBLE) qrCaptionView.visibility = View.GONE
                detailsButton.visibility = View.VISIBLE
            }
            renderSteps()
        }
    }

    companion object {
        /** From Connections' "Start hotspot": start it at once. */
        const val EXTRA_START_HOTSPOT = "start_hotspot"
        /** From Connections' "Scan its code": open the scanner at once. */
        const val EXTRA_SCAN = "scan"
        private const val SCAN_LABEL = "Scan their code"
        private const val START_HOTSPOT = "Start hotspot"
        private const val REQ_SCAN_QR = 41
        private const val REQ_CAMERA_PERM = 42
        private const val REQ_HOTSPOT_PERM = 43
        private const val DEFAULT_NODE_UDP_PORT = 3000
    }
}
