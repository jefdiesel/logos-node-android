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
 * "Connect to a phone": the one way two phones connect (Jef 2026-12-09: "make one connect button for all"), in the
 * app's look (AppLook). Top to bottom: the step line ("1 Show your code ✓ · 2 Scan theirs · 3 Connect", PairSteps) and
 * what is left, the Scan button (the main action, above the code), the result, this phone's code (with the name the
 * other phone will see) and its optional LNS name, and one line about the network this phone is on. Peer ids and Wi-Fi
 * names only behind "Details".
 *
 * Both phones show their code and scan each other's (ScanActivity). What the scanned code holds decides what happens
 * (ConnectPlan): it carries the other phone's network ("Let nearby phones connect to this one", Bridge) → join it; both
 * already on one private network → connect there; on an ordinary Wi-Fi → ask once whether it is the person's own; a
 * phone paired before → just reconnect. The app dials both nodes and saves the pair ONLY once the scanned peer ids
 * appear in the connected-peer lists. This screen never starts a hotspot: the switch for that lives on Connections and
 * in the node's service (MeshRuntime.letNearbyPhonesConnect). Uses the process-wide [NodeService.mesh] singleton.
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
    @Volatile private var codeReady = false
    private var scanned = false
    private var connected = false
    /** The scanned phone was paired before (it reconnects), and its name as this phone shows it (PhoneName). */
    private var reconnecting = false
    @Volatile private var targetName: String = PhoneName.OTHER
    private val controls = mutableListOf<View>()
    private var dialog: AlertDialog? = null

    private lateinit var nameInput: EditText
    private lateinit var updateQrButton: Button
    private lateinit var networkView: TextView
    private lateinit var codeNameView: TextView
    private lateinit var qrImage: ImageView
    private lateinit var qrCaptionView: TextView
    private lateinit var scanButton: Button
    private lateinit var resultView: TextView

    @Volatile private var myNodeId: String? = null
    @Volatile private var claimedName: String? = null
    private val networkLock = Object()
    private var busy = false
    private var launchingChild = false
    private var joiningHotspotHere = false
    private var joinedHotspotHere = false
    private var pendingJoinPayload: MeshQr.Payload? = null
    /** The code whose hotspot this screen is joining or joined (kept after JoinReady, for the hand-over on close). */
    private var joinTargetPayload: MeshQr.Payload? = null

    private val wifiEventListener: (MeshWifi.WifiEvent) -> Unit = { event ->
        when (event) {
            // this phone's own network (the switch on Connections) came or went: its code carries it or not
            is MeshWifi.WifiEvent.HotspotReady, is MeshWifi.WifiEvent.HotspotError, MeshWifi.WifiEvent.HotspotStopped -> {
                if (!isFinishing && !isDestroyed) runIo { refreshOwnQr() }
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
                        waitAndConnectAfterHotspotJoin(payload, targetHandle)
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
                        setPairingBusy(false, if (event.unreachable) {
                            "Couldn't join ${PhoneName.network(targetName)}. Check that it still lets nearby phones " +
                                "connect, then scan its code again (it gets a new code each time that is turned on)."
                        } else event.message)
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
        val firstOpen = savedInstanceState == null
        runIo {
            val screen = gate.enter()
            main.post { show(screen) }
            if (screen == NodeGate.Screen.FULL) {
                refreshOwnQr()
                // paired phones already on a shared network reconnect by themselves: try them now, no scan needed
                if (firstOpen) NodeService.requestMeshSync(applicationContext, "connect screen opened")
            }
        }
    }

    /** The step line and what is left (PairSteps), from where pairing stands now. */
    private fun renderSteps() {
        if (!::stepView.isInitialized) return
        val st = PairSteps.State(codeReady = codeReady, scanned = scanned, connecting = busy && scanned, connected = connected, reconnect = reconnecting)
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
            // rejoin (its network got a new code): hand the join to the service, which finishes the connection,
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
                mesh.adoptPairingNetwork(hosted = false, joined = true, peer = PhoneName.forCode(keepFor, mesh.pairedStore.list()), peerNode = keepFor.nodeId)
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

    /** Leaves a network THIS screen joined (never this phone's own: that is the switch on Connections). */
    private fun releasePairingNetworks(reason: String) {
        val leaveJoinedHotspot: Boolean
        synchronized(networkLock) {
            leaveJoinedHotspot = joiningHotspotHere || joinedHotspotHere
            joiningHotspotHere = false
            joinedHotspotHere = false
            pendingJoinPayload = null
            joinTargetPayload = null
        }
        if (leaveJoinedHotspot) {
            MeshWifi.leaveHotspot(applicationContext)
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
        root.addView(look.bar(title()) { finish() }, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.dp(16), look.dp(12), look.dp(16), look.dp(32))
        }
        fun control(v: View, lp: LinearLayout.LayoutParams = LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) =
            v.also { controls += it; content.addView(it, lp) }

        lockedNote = look.body("The wallet is locked, so connecting is hidden. Go back and unlock the wallet to connect a phone.")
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
        codeNameView = look.body(size = 15f).also { codeCard.addView(it) }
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

        // where this phone is: one line (the switch for this phone's own network is on Connections, under Bridge)
        val networkCard = look.card().also { control(it, look.cardParams()) }
        networkCard.addView(look.heading("Network"))
        networkView = look.body().also { networkCard.addView(it) }

        control(look.body(
            "Phones connect over the network of a phone in Bridge (\"${ConnectPlan.LET_NEARBY}\", in Connections) or " +
                "over your own Wi-Fi. When that phone turns it on again, Android gives its network new details, so scan " +
                "its new code once.",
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
            resultView.text = "Could not read that code: ${parsed.reason}"
            return
        }
        val payload = (parsed as MeshQr.ParseResult.Ok).payload
        // what the code holds decides what happens (ConnectPlan): the person never picks join, pair or reconnect
        val plan = ConnectPlan.decide(
            payload = payload,
            myNodeId = myNodeId,
            paired = mesh.pairedStore.list(),
            here = ConnectPlan.Here(
                hosting = MeshWifi.isHostingHotspot,
                joinedSsid = MeshWifi.joinedWifi?.ssid,
                onWifi = MeshWifi.currentWifiNetwork(this) != null,
                wifiMarkedPrivate = MeshWifi.isCurrentWifiMarkedPrivate(this),
            ),
        )
        val message = ConnectPlan.message(plan)
        when (plan.step) {
            ConnectPlan.Step.OwnCode, ConnectPlan.Step.BothHosting, ConnectPlan.Step.NoNetwork -> {
                resultView.text = message
                return
            }
            else -> {}
        }
        scanned = true
        connected = false
        reconnecting = plan.reconnect
        targetName = plan.name
        renderSteps()

        when (val step = plan.step) {
            is ConnectPlan.Step.JoinNetwork -> {
                synchronized(networkLock) {
                    joiningHotspotHere = true
                    pendingJoinPayload = payload
                    joinTargetPayload = payload
                }
                setPairingBusy(true, message)
                MeshWifi.joinHotspot(applicationContext, step.wifi, plan.name)
            }
            ConnectPlan.Step.AskWifiPrivate -> askWifiPrivateThenConnect(payload, plan)
            else -> {
                setPairingBusy(true, message)
                runIo { connectAndVerify(payload) }
            }
        }
    }

    /** On an ordinary Wi-Fi: ask once whether it is the person's own; yes marks it private (as on Connections) and connects. */
    private fun askWifiPrivateThenConnect(payload: MeshQr.Payload, plan: ConnectPlan.Plan) {
        fun notNow(text: String?) {
            scanned = false
            if (text != null) resultView.text = text
            renderSteps()
        }
        dialog?.dismiss()
        dialog = look.show(AlertDialog.Builder(this)
            .setCustomTitle(look.dialogTitle(ConnectPlan.message(plan)))
            .setMessage(ConnectPlan.askWifiText(MeshWifi.currentWifiSsid(this)))
            .setNegativeButton("Cancel") { _, _ ->
                notNow("Not connected. Use your own Wi-Fi, or the network of a phone in Bridge.")
            }
            .setOnCancelListener { notNow(null) }       // Back or a tap outside: nothing scanned any more
            .setPositiveButton("Yes, it's mine") { _, _ ->
                guarded(onDenied = { notNow(null) }) {
                    MeshWifi.setPrivateWifi(this, true)
                    setPairingBusy(true, (if (plan.reconnect) "Reconnecting to " else "Connecting to ") + plan.name + "…")
                    // the nodes learn the Wi-Fi is private (the gate, dialing) before connecting
                    NodeService.requestMeshSync(applicationContext, "private wifi marked while connecting") {
                        runIo { connectAndVerify(payload) }
                    }
                }
            }
            .create())
    }

    private fun waitAndConnectAfterHotspotJoin(payload: MeshQr.Payload, targetHandle: Long?) {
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
                            setPairingBusy(false, "Cancelled.")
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
                        setPairingBusy(false, "Lost ${PhoneName.network(targetName)} while restarting the node.")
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
                            setPairingBusy(false, "The node didn't finish restarting on ${PhoneName.network(targetName)} in time.$detail")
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
                    // this phone's own network is the service's already (the switch); keeping it again names the phone
                    // that connected, for the line after a restart
                    val handHosted = MeshWifi.isHostingHotspot
                    val handJoined: Boolean
                    synchronized(networkLock) {
                        handJoined = joinedHotspotHere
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
                        // A reconnect needs nothing from the other phone; a new pair does (it saves this one once it scans).
                        if (reconnecting) res.banner
                        else "${res.banner}\nSaved. If the other phone hasn't scanned your code yet, let it scan now.",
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
                        setPairingBusy(false, "Cancelled.")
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
        // the name the other phone shows for this one (and for its network): chosen on Connections, else the model
        val ownName = mesh.meshFiles.phoneName(android.os.Build.MODEL)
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
                        device = ownName,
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
            nodeAddrs.isEmpty() -> "Your code shows once this phone is on a network: scan the other phone's code first."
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
                // the Wi-Fi names Android gives a phone's network: only here, never in the lines above
                if (hosting != null) append("\nThis phone's Wi-Fi: ${hosting.ssid}")
                MeshWifi.joinedWifi?.let { append("\nJoined Wi-Fi: ${it.ssid}") }
            }
        }

        val networkLine = ConnectPlan.networkLine(
            mode = mode,
            hosting = hosting != null,
            ownName = ownName,
            joinedName = if (MeshWifi.isJoinedHotspot) joinedHostName() else null,
            onWifi = MeshWifi.currentWifiNetwork(this) != null,
            wifiMarkedPrivate = MeshWifi.isCurrentWifiMarkedPrivate(this),
        )
        main.post {
            if (isFinishing || isDestroyed) return@post
            networkView.text = networkLine
            codeNameView.text = if (ownName != null) "Shown to the other phone as \"$ownName\" (change it in Connections)." else ""
            codeNameView.visibility = if (ownName != null) View.VISIBLE else View.GONE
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

    /** The phone whose network this one is on: its nickname here (the resume record, kept current), else the name it sent. */
    private fun joinedHostName(): String {
        val rec = mesh.resumeRecordNamed()?.takeIf { it.role == MeshResumeRecord.Role.JOINER && it.wifi?.ssid == MeshWifi.joinedWifi?.ssid }
        return PhoneName.pick(rec?.peer, MeshWifi.joinedHostName)
    }

    companion object {
        const val TITLE = "Connect to a phone"
        /** The same screen while this phone's own network is on: other phones connect to it, so it is "Add a phone". */
        const val HOST_TITLE = "Add a phone"
        fun title(): String = if (MeshWifi.hotspotWifi != null) HOST_TITLE else TITLE
        private const val SCAN_LABEL = "Scan their code"
        private const val REQ_SCAN_QR = 41
        private const val REQ_CAMERA_PERM = 42
        private const val DEFAULT_NODE_UDP_PORT = 3000
    }
}
