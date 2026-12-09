package io.github.jefdiesel.logosnode

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connections screen: mode selector (Online / Mesh only / Bridge), private Wi-Fi status,
 * live paired devices (rename / remove), and "Pair a device".
 * Uses the process-wide [NodeService.mesh] singleton and coalesced sync queue.
 */
class ConnectionsActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    /** Separate executor for user taps and gate checks — never queued behind 3 s refresh or mesh sync. */
    private val actionIo = Executors.newSingleThreadExecutor { r -> Thread(r, "conn-action").apply { isDaemon = true } }
    /** Dedicated executor for the periodic 3 s refresh, skipped whenever the previous refresh is still running. */
    private val refreshIo = Executors.newSingleThreadExecutor { r -> Thread(r, "conn-refresh").apply { isDaemon = true } }
    private val refreshInFlight = AtomicBoolean(false)
    private val gate = NodeGate { WalletLock.ask(this) }

    private lateinit var mesh: NodeService.MeshRuntime
    private lateinit var meshFiles: MeshFiles
    private lateinit var pairedStore: PairedDeviceStore
    private lateinit var controller: MeshController

    private lateinit var content: ScrollView
    private lateinit var lockedNote: TextView
    private val controls = mutableListOf<View>()
    private var dialog: AlertDialog? = null

    private val modeButtons = LinkedHashMap<MeshMode, RadioButton>()
    private lateinit var modeNoteView: TextView
    private lateinit var networkView: TextView
    private lateinit var privateWifiSwitch: Switch
    private lateinit var hotspotStopButton: Button
    private lateinit var statusView: TextView
    private lateinit var feedbackView: TextView
    private lateinit var reconnectButton: Button
    private lateinit var pairButton: Button
    private lateinit var devicesContainer: LinearLayout

    private var syncingUi = false
    private var busy = false
    private var visible = false
    private var launchingChild = false

    private val wifiStateListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            runAction {
                val list = pairedStore.list()
                main.post { renderAll(currentState(), list) }
            }
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!visible || isFinishing || isDestroyed) return
            if (refreshInFlight.compareAndSet(false, true)) {
                try {
                    refreshIo.execute {
                        try {
                            if (!visible || isFinishing || isDestroyed) return@execute
                            val screen = gate.refresh()
                            if (screen == NodeGate.Screen.FULL) WalletLock.report(this@ConnectionsActivity, "visible")
                            main.post { show(screen) }
                            if (screen == NodeGate.Screen.FULL) refreshState()
                        } finally {
                            refreshInFlight.set(false)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    refreshInFlight.set(false)
                }
            }
            main.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mesh = NodeService.mesh(this)
        meshFiles = mesh.meshFiles
        pairedStore = mesh.pairedStore
        controller = mesh.controller

        content = layout().also { Insets.pad(it) }
        content.visibility = View.INVISIBLE
        setContentView(content)
        runAction {
            val screen = gate.enter()
            val list = pairedStore.list()
            main.post {
                show(screen)
                if (screen == NodeGate.Screen.FULL) renderAll(currentState(), list)
            }
            if (screen == NodeGate.Screen.FULL) {
                requestServiceSync("screen opened") { st ->
                    val updated = pairedStore.list()
                    main.post { renderAll(st, updated) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        launchingChild = false
        if (::pairButton.isInitialized) {
            pairButton.isEnabled = !busy
            pairButton.text = "Pair a device"
        }
        MeshWifi.addStateListener(wifiStateListener)
        runAction {
            val screen = gate.enter()
            val list = pairedStore.list()
            main.post {
                show(screen)
                if (screen == NodeGate.Screen.FULL && visible) {
                    renderAll(currentState(), list)
                    main.removeCallbacks(refresh)
                    main.post(refresh)
                }
            }
        }
    }

    override fun onPause() {
        visible = false
        main.removeCallbacks(refresh)
        MeshWifi.removeStateListener(wifiStateListener)
        super.onPause()
    }

    override fun onStop() {
        if (!isFinishing && !launchingChild && gate.screen == NodeGate.Screen.FULL) {
            runAction { WalletLock.report(this, "hidden") }
        }
        super.onStop()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        MeshWifi.removeStateListener(wifiStateListener)
        main.removeCallbacks(refresh)
        actionIo.shutdownNow()
        refreshIo.shutdownNow()
        super.onDestroy()
    }

    private fun runAction(block: () -> Unit) {
        if (isFinishing || isDestroyed || actionIo.isShutdown) return
        try {
            actionIo.execute {
                if (isFinishing || isDestroyed) return@execute
                block()
            }
        } catch (_: RejectedExecutionException) {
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
        if (isFinishing || isDestroyed || actionIo.isShutdown) {
            onDenied()
            return
        }
        try {
            actionIo.execute {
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
        fun text(size: Float, value: String = "") = TextView(this).apply {
            textSize = size
            text = value
            setPadding(0, pad / 2, 0, pad / 2)
            setTextIsSelectable(true)
        }
        fun control(v: View) = v.also { controls += it; column.addView(it) }

        column.addView(text(22f, "Connections"))
        lockedNote = text(
            14f,
            "The wallet is locked, so connection controls are hidden. Go back and unlock the wallet to use them.",
        ).apply { visibility = View.GONE }.also { column.addView(it) }

        control(text(18f, "Mode"))
        for (mode in MeshMode.entries) {
            val rb = RadioButton(this).apply {
                text = mode.label
                textSize = 16f
                setOnClickListener {
                    if (!syncingUi) selectMode(mode)
                }
            }
            modeButtons[mode] = rb
            control(rb)
            val desc = TextView(this).apply {
                text = mode.summary
                textSize = 13f
                setPadding((32 * dp).toInt(), 0, 0, (10 * dp).toInt())
            }
            control(desc)
        }
        modeNoteView = text(13f).apply { visibility = View.GONE }.also { control(it) }

        control(text(18f, "Local Wi-Fi"))
        networkView = text(14f).also { control(it) }
        privateWifiSwitch = Switch(this).apply {
            text = "This Wi-Fi is private (allow mesh)"
            visibility = View.GONE
            setOnCheckedChangeListener { _, on ->
                if (!syncingUi) togglePrivateWifi(on)
            }
        }.also { control(it) }
        hotspotStopButton = Button(this).apply {
            text = "Stop hotspot"
            visibility = View.GONE
            setOnClickListener { stopOrLeaveHotspot() }
        }.also { control(it) }

        control(text(18f, "Status"))
        statusView = text(14f).also { control(it) }
        feedbackView = text(14f).apply { visibility = View.GONE }.also { control(it) }
        reconnectButton = Button(this).apply {
            text = "Reconnect paired devices"
            setOnClickListener { reconnectNow() }
        }.also { control(it) }
        control(
            text(
                13f,
                "Reconnect works on a lasting private Wi-Fi. A pair made over a phone hotspot needs a new scan " +
                    "next time because Android gives each hotspot a new name and password.",
            )
        )

        control(text(18f, "Paired devices"))
        pairButton = Button(this).apply {
            text = "Pair a device"
            setOnClickListener {
                if (busy) return@setOnClickListener
                isEnabled = false
                text = "Opening…"
                guarded(
                    onDenied = {
                        isEnabled = !busy
                        text = "Pair a device"
                    },
                ) {
                    launchingChild = true
                    startActivity(Intent(this@ConnectionsActivity, MeshPairActivity::class.java))
                }
            }
        }.also { control(it) }
        devicesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, pad / 2, 0, pad)
        }.also { control(it) }

        return ScrollView(this).apply { addView(column, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }

    private fun selectMode(mode: MeshMode) {
        if (busy) {
            renderModeSelection(meshFiles.readMode(), currentState())
            return
        }
        val prev = meshFiles.readMode()
        if (prev == mode) return
        if (mode != MeshMode.ONLINE && !currentState().meshModesAllowed) {
            renderModeSelection(prev, currentState())
            return
        }
        val needsNodeRestart = MeshMode.requiresNodeRestart(prev, mode) && NodeService.active
        setBusy(true, if (needsNodeRestart) "Restarting the node…" else "Applying ${mode.label}…")
        guarded(
            onDenied = {
                setBusy(false, null)
                renderModeSelection(meshFiles.readMode(), currentState())
            },
        ) {
            runAction {
                try {
                    meshFiles.writeMode(mode)
                    if (needsNodeRestart) {
                        startForegroundService(
                            Intent(this, NodeService::class.java)
                                .setAction(NodeService.ACTION_MESH_SYNC)
                                .putExtra("reason", "mode changed to ${mode.key}")
                                .putExtra("restart_node", true)
                        )
                        val list = pairedStore.list()
                        main.post {
                            if (isFinishing || isDestroyed) return@post
                            setBusy(false, "Mode set to ${mode.label}. Restarting the node…")
                            renderAll(currentState().copy(mode = mode), list)
                            main.postDelayed({
                                if (visible && !isFinishing && !isDestroyed) {
                                    runAction {
                                        val updated = pairedStore.list()
                                        main.post { renderAll(currentState(), updated) }
                                    }
                                }
                            }, 400)
                        }
                    } else {
                        requestServiceSync("mode changed to ${mode.key}") { st ->
                            val effective = meshFiles.readMode()
                            val list = pairedStore.list()
                            val extra = if (effective.dialsMesh != prev.dialsMesh && effective == mode) {
                                " Longer offline grace (24h) applies on the next node start."
                            } else ""
                            val base = if (effective == mode) {
                                "Mode set to ${mode.label}.$extra"
                            } else {
                                "Peer gate is not supported; reverted to ${effective.label}."
                            }
                            val msg = buildSyncResultMessage(base, st)
                            main.post {
                                if (isFinishing || isDestroyed) return@post
                                setBusy(false, msg)
                                renderAll(st, list)
                            }
                        }
                    }
                } catch (e: Exception) {
                    val list = pairedStore.list()
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setBusy(false, "Couldn't change mode: ${e.message ?: e.javaClass.simpleName}.")
                        renderAll(currentState(), list)
                    }
                }
            }
        }
    }

    private fun togglePrivateWifi(on: Boolean) {
        if (busy) {
            syncingUi = true
            privateWifiSwitch.isChecked = MeshWifi.isCurrentWifiMarkedPrivate(this)
            syncingUi = false
            return
        }
        setBusy(true, if (on) "Enabling mesh on this Wi-Fi…" else "Turning off mesh on this Wi-Fi…")
        guarded(
            onDenied = {
                setBusy(false, null)
                syncingUi = true
                privateWifiSwitch.isChecked = MeshWifi.isCurrentWifiMarkedPrivate(this)
                syncingUi = false
            },
        ) {
            runAction {
                MeshWifi.setPrivateWifi(this, on)
                requestServiceSync("private wifi changed") { st ->
                    val list = pairedStore.list()
                    val msg = if (on) {
                        "This Wi-Fi is marked private for local mesh until the network changes."
                    } else {
                        "This Wi-Fi is no longer marked private."
                    }
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setBusy(false, buildSyncResultMessage(msg, st))
                        renderAll(st, list)
                    }
                }
            }
        }
    }

    private fun stopOrLeaveHotspot() {
        if (busy) return
        val wasHost = MeshWifi.isHostingHotspot
        hotspotStopButton.isEnabled = false
        hotspotStopButton.text = if (wasHost) "Stopping…" else "Leaving…"
        setBusy(true, if (wasHost) "Stopping hotspot…" else "Leaving hotspot…")
        guarded(
            onDenied = {
                hotspotStopButton.text = if (wasHost) "Stop hotspot" else "Leave hotspot"
                setBusy(false, null)
            },
        ) {
            runAction {
                mesh.clearKeptPairingNetwork(hosted = wasHost, joined = !wasHost)
                if (wasHost) MeshWifi.stopHotspot() else MeshWifi.leaveHotspot(this)
                requestServiceSync("hotspot closed") { st ->
                    val list = pairedStore.list()
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setBusy(false, if (wasHost) "Private hotspot stopped." else "Disconnected from peer hotspot.")
                        renderAll(st, list)
                    }
                }
            }
        }
    }

    private fun reconnectNow() {
        if (busy) return
        reconnectButton.isEnabled = false
        reconnectButton.text = "Connecting…"
        setBusy(true, "Connecting…")
        guarded(
            onDenied = {
                reconnectButton.text = "Reconnect paired devices"
                setBusy(false, null)
            },
        ) {
            requestServiceSync("manual reconnect") { st ->
                val list = pairedStore.list()
                val msg = buildSyncResultMessage(
                    if (st.connectedNodePeers.isEmpty()) "Checked peers. No paired devices connected yet." else "Updated peer connections.",
                    st,
                )
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    reconnectButton.text = "Reconnect paired devices"
                    setBusy(false, msg)
                    renderAll(st, list)
                }
            }
        }
    }

    private fun confirmRename(device: PairedDevice, renameBtn: Button) {
        if (busy) return
        renameBtn.isEnabled = false
        renameBtn.text = "Opening…"
        guarded(
            onDenied = {
                renameBtn.text = "Rename"
                renameBtn.isEnabled = !busy
            },
        ) {
            renameBtn.text = "Rename"
            renameBtn.isEnabled = !busy
            val input = EditText(this).apply {
                setText(device.label.ifEmpty { device.claimedName.orEmpty() })
                hint = "Device name"
                setSingleLine(true)
            }
            dialog?.dismiss()
            dialog = AlertDialog.Builder(this)
                .setTitle("Rename device")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ ->
                    val newName = input.text.toString().trim()
                    setBusy(true, "Saving name…")
                    guarded(onDenied = { setBusy(false, null) }) {
                        runAction {
                            val ok = pairedStore.rename(device.nodeId, device.wakuId, newName)
                            val list = pairedStore.list()
                            main.post {
                                if (isFinishing || isDestroyed) return@post
                                setBusy(false, if (ok) "Device renamed." else "Device not found.")
                                renderAll(currentState(), list)
                            }
                        }
                    }
                }
                .show()
        }
    }

    private fun confirmRemove(device: PairedDevice, removeBtn: Button) {
        if (busy) return
        removeBtn.isEnabled = false
        removeBtn.text = "Opening…"
        guarded(
            onDenied = {
                removeBtn.text = "Remove"
                removeBtn.isEnabled = !busy
            },
        ) {
            removeBtn.text = "Remove"
            removeBtn.isEnabled = !busy
            dialog?.dismiss()
            dialog = AlertDialog.Builder(this)
                .setTitle("Remove ${device.displayLabel()}?")
                .setMessage("This device will be removed from your paired list and blocked on both nodes in Mesh modes.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ ->
                    removeBtn.isEnabled = false
                    removeBtn.text = "Removing…"
                    setBusy(true, "Removing device and updating nodes…")
                    guarded(
                        onDenied = {
                            removeBtn.text = "Remove"
                            setBusy(false, null)
                        },
                    ) {
                        runAction {
                            pairedStore.remove(device.nodeId, device.wakuId)
                            requestServiceSync("pair removed") { st ->
                                val list = pairedStore.list()
                                val msg = buildSyncResultMessage("Device removed and allowed list updated.", st)
                                main.post {
                                    if (isFinishing || isDestroyed) return@post
                                    setBusy(false, msg)
                                    renderAll(st, list)
                                }
                            }
                        }
                    }
                }
                .show()
        }
    }

    private fun refreshState() {
        val wakuRunning = NodeService.messaging?.running == true
        val st = controller.refreshConnected(wakuRunning)
        NodeService.meshStatus = st
        val list = pairedStore.list()
        main.post { renderAll(st, list) }
    }

    /** Asks the process-wide service coalescer to sync (never runs a parallel sync in this activity). */
    private fun requestServiceSync(reason: String, onDone: (MeshSyncState) -> Unit) {
        NodeService.requestMeshSync(this, reason, onDone)
    }

    private fun currentState(): MeshSyncState = controller.state

    private fun setBusy(isBusy: Boolean, message: String?) {
        busy = isBusy
        reconnectButton.isEnabled = !isBusy
        pairButton.isEnabled = !isBusy
        hotspotStopButton.isEnabled = !isBusy
        privateWifiSwitch.isEnabled = !isBusy
        val allowed = currentState().meshModesAllowed
        for ((mode, rb) in modeButtons) {
            rb.isEnabled = !isBusy && (mode == MeshMode.ONLINE || allowed)
        }
        if (!message.isNullOrBlank()) {
            feedbackView.text = message
            feedbackView.visibility = View.VISIBLE
        }
    }

    private fun buildSyncResultMessage(base: String, st: MeshSyncState): String {
        val issues = listOfNotNull(st.nodeMessage, st.wakuMessage, st.dialMessage)
        return if (issues.isEmpty()) base else "$base\n${issues.joinToString("\n")}"
    }

    private fun renderModeSelection(savedMode: MeshMode, st: MeshSyncState) {
        syncingUi = true
        val allowed = st.meshModesAllowed
        // When gate is unsupported, MeshController already saved ONLINE and turned the gate off.
        val shownMode = if (allowed) savedMode else MeshMode.ONLINE
        for ((mode, rb) in modeButtons) {
            rb.isChecked = (mode == shownMode)
            rb.isEnabled = !busy && (mode == MeshMode.ONLINE || allowed)
        }
        syncingUi = false
        val unsupported = listOfNotNull(
            if (!st.nodeGateSupported) st.nodeMessage ?: MeshNode.UNSUPPORTED_MESSAGE else null,
            if (st.wakuRunning && !st.wakuGateSupported) st.wakuMessage ?: MeshWaku.UNSUPPORTED_MESSAGE else null,
        )
        if (unsupported.isNotEmpty()) {
            modeNoteView.text = unsupported.joinToString("\n") + "\nMesh modes are disabled."
            modeNoteView.visibility = View.VISIBLE
        } else {
            modeNoteView.visibility = View.GONE
        }
    }

    private fun renderAll(st: MeshSyncState, devices: List<PairedDevice>) {
        if (isFinishing || isDestroyed) return
        renderModeSelection(meshFiles.readMode(), st)

        // Network / private Wi-Fi section
        val hosting = MeshWifi.hotspotWifi
        val joined = MeshWifi.joinedWifi
        val onWifi = MeshWifi.isOnWifi(this)
        val ssid = if (onWifi) MeshWifi.currentWifiSsid(this) else null
        syncingUi = true
        when {
            hosting != null -> {
                networkView.text = "Hosting private hotspot: ${hosting.ssid}. Mesh is active on this hotspot. " +
                    "Next time, scan a new QR code because Android gives each hotspot a new name and password."
                privateWifiSwitch.visibility = View.GONE
                hotspotStopButton.text = "Stop hotspot"
                hotspotStopButton.visibility = View.VISIBLE
            }
            joined != null -> {
                networkView.text = "Connected to peer hotspot: ${joined.ssid}. Mesh is active on this hotspot. " +
                    "Next time, scan a new QR code because Android gives each hotspot a new name and password."
                privateWifiSwitch.visibility = View.GONE
                hotspotStopButton.text = "Leave hotspot"
                hotspotStopButton.visibility = View.VISIBLE
            }
            onWifi -> {
                val marked = MeshWifi.isCurrentWifiMarkedPrivate(this)
                networkView.text = if (ssid != null) {
                    "On Wi-Fi \"$ssid\". Mesh is offered only on a private hotspot or a Wi-Fi you mark as private."
                } else {
                    "On Wi-Fi. Mesh is offered only on a private hotspot or a Wi-Fi you mark as private."
                }
                privateWifiSwitch.isChecked = marked
                privateWifiSwitch.visibility = View.VISIBLE
                hotspotStopButton.visibility = View.GONE
            }
            else -> {
                networkView.text = "Not on Wi-Fi. Start a private hotspot in Pair a device, or connect to a private Wi-Fi."
                privateWifiSwitch.visibility = View.GONE
                hotspotStopButton.visibility = View.GONE
            }
        }
        syncingUi = false

        // Status section
        val statusLines = mutableListOf<String>()
        statusLines += "Blockchain node: " + (st.nodeMessage ?: "gate ${st.mode.gateMode}, ${st.connectedNodePeers.size} peer(s) connected")
        statusLines += if (st.wakuRunning) {
            "Messaging node: " + (st.wakuMessage ?: "gate ${st.mode.gateMode}, ${st.connectedWakuPeers.size} peer(s) connected")
        } else {
            "Messaging node: off"
        }
        st.dialMessage?.let { statusLines += it }
        val restartMsg = NodeService.meshRestartMessage
        if (restartMsg != null) {
            statusLines += restartMsg
            if (!busy && feedbackView.visibility == View.VISIBLE &&
                feedbackView.text.toString().contains("Restarting the node")
            ) {
                feedbackView.text = "Mode set to ${meshFiles.readMode().label}."
            }
        }
        pairedStore.lastError?.let { statusLines += it }
        statusView.text = statusLines.joinToString("\n")

        // Paired devices list
        renderDevices(devices, st)
    }

    private fun renderDevices(devices: List<PairedDevice>, st: MeshSyncState) {
        val dp = resources.displayMetrics.density
        devicesContainer.removeAllViews()
        if (devices.isEmpty()) {
            devicesContainer.addView(TextView(this).apply {
                text = "No paired devices yet."
                textSize = 14f
                setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
            })
            return
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        for (d in devices) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
            }
            val nodeConn = d.nodeId in st.connectedNodePeers
            val wakuConn = !d.wakuId.isNullOrBlank() && d.wakuId in st.connectedWakuPeers
            val statusLine = when {
                nodeConn && (!st.wakuRunning || d.wakuId.isNullOrBlank() || wakuConn) -> "Connected"
                nodeConn -> "Connected (blockchain node only)"
                wakuConn -> "Connected (messaging node only)"
                d.lastSeenMs != null -> "Not connected · last seen ${fmt.format(Date(d.lastSeenMs))}"
                else -> "Not connected · not seen yet"
            }
            row.addView(TextView(this).apply {
                text = d.displayLabel()
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
            })
            row.addView(TextView(this).apply {
                text = statusLine
                textSize = 14f
                setPadding(0, (2 * dp).toInt(), 0, (2 * dp).toInt())
            })
            row.addView(TextView(this).apply {
                text = d.peerSummary()
                textSize = 12f
                typeface = Typeface.MONOSPACE
            })
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            val renameBtn = Button(this).apply {
                text = "Rename"
                isEnabled = !busy
            }
            renameBtn.setOnClickListener { confirmRename(d, renameBtn) }
            actions.addView(renameBtn)
            val removeBtn = Button(this).apply {
                text = "Remove"
                isEnabled = !busy
            }
            removeBtn.setOnClickListener { confirmRemove(d, removeBtn) }
            actions.addView(removeBtn)
            row.addView(actions)
            devicesContainer.addView(row)
        }
    }
}
