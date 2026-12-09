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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Connections screen: mode selector (Online / Mesh only / Bridge), private Wi-Fi status,
 * live paired devices (rename / remove), and "Pair a device".
 * Follows NodeActivity's left-aligned style, orange-only accent theme, and WalletLock gate.
 */
class ConnectionsActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val gate = NodeGate { WalletLock.ask(this) }

    private lateinit var nodeFiles: NodeFiles
    private lateinit var meshFiles: MeshFiles
    private lateinit var pairedStore: PairedDeviceStore
    private lateinit var wifiStore: PrivateWifiStore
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

    private val refresh = object : Runnable {
        override fun run() {
            if (!visible) return
            io.execute {
                val screen = gate.refresh()
                if (screen == NodeGate.Screen.FULL) WalletLock.report(this@ConnectionsActivity, "visible")
                main.post { show(screen) }
                if (screen == NodeGate.Screen.FULL) refreshState()
            }
            main.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nodeFiles = NodeFiles(this)
        meshFiles = NodeService.meshFiles(this)
        meshFiles.mkdirs()
        pairedStore = PairedDeviceStore(meshFiles.pairedFile)
        wifiStore = PrivateWifiStore(meshFiles.privateWifiFile)
        controller = MeshController(
            modeStore = meshFiles,
            pairedStore = pairedStore,
            node = MeshNode(nodeFiles),
            waku = MeshWaku(MessagingFiles(File(filesDir, "waku"))) { NodeService.wakuIdentity(this) },
        )

        content = layout().also { Insets.pad(it) }
        content.visibility = View.INVISIBLE
        setContentView(content)
        io.execute {
            val screen = gate.enter()
            main.post { show(screen) }
            if (screen == NodeGate.Screen.FULL) {
                applySync("screen opened")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        launchingChild = false
        io.execute {
            val screen = gate.enter()
            main.post {
                show(screen)
                if (screen == NodeGate.Screen.FULL && visible) {
                    main.removeCallbacks(refresh)
                    main.post(refresh)
                }
            }
        }
    }

    override fun onPause() {
        visible = false
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onStop() {
        if (!isFinishing && !launchingChild && gate.screen == NodeGate.Screen.FULL) {
            io.execute { WalletLock.report(this, "hidden") }
        }
        super.onStop()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        io.shutdownNow()
        super.onDestroy()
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

    private fun guarded(action: () -> Unit) {
        io.execute {
            val ok = gate.allowed()
            main.post { if (ok && !isFinishing) action() else show(gate.screen) }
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

        control(text(18f, "Paired devices"))
        pairButton = Button(this).apply {
            text = "Pair a device"
            setOnClickListener {
                guarded {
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
        guarded {
            val prev = meshFiles.readMode()
            if (prev == mode) return@guarded
            setBusy(true, "Applying ${mode.label}…")
            io.execute {
                try {
                    meshFiles.writeMode(mode)
                    val st = runSync("mode changed to ${mode.key}")
                    notifyServiceSync("mode changed")
                    val extra = if (prev.dialsMesh != mode.dialsMesh) {
                        " Longer offline grace (24h) applies on the next node start."
                    } else ""
                    val msg = buildSyncResultMessage("Mode set to ${mode.label}.$extra", st)
                    main.post {
                        setBusy(false, msg)
                        renderAll(st, pairedStore.list())
                    }
                } catch (e: Exception) {
                    main.post {
                        setBusy(false, "Couldn't change mode: ${e.message ?: e.javaClass.simpleName}.")
                        renderAll(currentState(), pairedStore.list())
                    }
                }
            }
        }
    }

    private fun togglePrivateWifi(on: Boolean) {
        guarded {
            setBusy(true, if (on) "Enabling mesh on this Wi-Fi…" else "Turning off mesh on this Wi-Fi…")
            io.execute {
                val ssid = MeshWifi.currentWifiSsid(this)
                if (ssid != null) {
                    wifiStore.setPrivate(ssid, on)
                } else {
                    MeshWifi.sessionPrivateWifi = on
                }
                val st = runSync("private wifi changed")
                notifyServiceSync("private wifi changed")
                val msg = if (on) "This Wi-Fi is marked private for local mesh." else "This Wi-Fi is no longer marked private."
                main.post {
                    setBusy(false, buildSyncResultMessage(msg, st))
                    renderAll(st, pairedStore.list())
                }
            }
        }
    }

    private fun stopOrLeaveHotspot() {
        guarded {
            val wasHost = MeshWifi.isHostingHotspot
            setBusy(true, if (wasHost) "Stopping hotspot…" else "Leaving hotspot…")
            io.execute {
                if (wasHost) MeshWifi.stopHotspot() else MeshWifi.leaveHotspot(this)
                val st = runSync("hotspot closed")
                notifyServiceSync("hotspot closed")
                main.post {
                    setBusy(false, if (wasHost) "Private hotspot stopped." else "Disconnected from peer hotspot.")
                    renderAll(st, pairedStore.list())
                }
            }
        }
    }

    private fun reconnectNow() {
        if (busy) return
        guarded {
            setBusy(true, "Connecting…")
            reconnectButton.text = "Connecting…"
            io.execute {
                val st = runSync("manual reconnect")
                notifyServiceSync("manual reconnect")
                val msg = buildSyncResultMessage(
                    if (st.connectedNodePeers.isEmpty()) "Checked peers. No paired devices connected yet." else "Updated peer connections.",
                    st,
                )
                main.post {
                    reconnectButton.text = "Reconnect paired devices"
                    setBusy(false, msg)
                    renderAll(st, pairedStore.list())
                }
            }
        }
    }

    private fun confirmRename(device: PairedDevice) {
        guarded {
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
                    guarded {
                        setBusy(true, "Saving name…")
                        io.execute {
                            val ok = pairedStore.rename(device.nodeId, device.wakuId, newName)
                            val list = pairedStore.list()
                            main.post {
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
        guarded {
            dialog?.dismiss()
            dialog = AlertDialog.Builder(this)
                .setTitle("Remove ${device.displayLabel()}?")
                .setMessage("This device will be removed from your paired list and blocked on both nodes in Mesh modes.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ ->
                    guarded {
                        removeBtn.isEnabled = false
                        removeBtn.text = "Removing…"
                        setBusy(true, "Removing device and updating nodes…")
                        io.execute {
                            pairedStore.remove(device.nodeId, device.wakuId)
                            val st = runSync("pair removed")
                            notifyServiceSync("pair removed")
                            val list = pairedStore.list()
                            val msg = buildSyncResultMessage("Device removed and allowed list updated.", st)
                            main.post {
                                setBusy(false, msg)
                                renderAll(st, list)
                            }
                        }
                    }
                }
                .show()
        }
    }

    private fun applySync(reason: String) {
        val st = runSync(reason)
        val list = pairedStore.list()
        main.post { renderAll(st, list) }
    }

    private fun refreshState() {
        val wakuRunning = NodeService.messaging?.running == true
        val st = controller.refreshConnected(wakuRunning)
        NodeService.meshStatus = st
        val list = pairedStore.list()
        main.post { renderAll(st, list) }
    }

    private fun runSync(reason: String): MeshSyncState {
        val st = controller.sync(
            reason = reason,
            privateWifiAllowed = MeshWifi.isPrivateMeshAllowed(this, wifiStore),
            wakuRunning = NodeService.messaging?.running == true,
        )
        NodeService.meshStatus = st
        return st
    }

    private fun notifyServiceSync(reason: String) {
        if (!NodeService.active) return
        try {
            startForegroundService(
                Intent(this, NodeService::class.java)
                    .setAction(NodeService.ACTION_MESH_SYNC)
                    .putExtra("reason", reason)
            )
        } catch (_: Exception) {
        }
    }

    private fun currentState(): MeshSyncState = controller.state

    private fun setBusy(isBusy: Boolean, message: String?) {
        busy = isBusy
        reconnectButton.isEnabled = !isBusy
        pairButton.isEnabled = !isBusy
        hotspotStopButton.isEnabled = !isBusy
        privateWifiSwitch.isEnabled = !isBusy
        for (rb in modeButtons.values) {
            if (isBusy) rb.isEnabled = false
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
                networkView.text = "Hosting private hotspot: ${hosting.ssid}. Mesh is active on this hotspot."
                privateWifiSwitch.visibility = View.GONE
                hotspotStopButton.text = "Stop hotspot"
                hotspotStopButton.visibility = View.VISIBLE
            }
            joined != null -> {
                networkView.text = "Connected to peer hotspot: ${joined.ssid}. Mesh is active on this hotspot."
                privateWifiSwitch.visibility = View.GONE
                hotspotStopButton.text = "Leave hotspot"
                hotspotStopButton.visibility = View.VISIBLE
            }
            onWifi -> {
                val marked = if (ssid != null) wifiStore.isPrivate(ssid) else MeshWifi.sessionPrivateWifi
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
            val idParts = buildString {
                append("Node: ${MeshConnectionCheck.shortId(d.nodeId)}")
                if (!d.wakuId.isNullOrBlank()) append("  ·  Messaging: ${MeshConnectionCheck.shortId(d.wakuId)}")
            }
            row.addView(TextView(this).apply {
                text = idParts
                textSize = 12f
                typeface = Typeface.MONOSPACE
            })
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            actions.addView(Button(this).apply {
                text = "Rename"
                isEnabled = !busy
                setOnClickListener { confirmRename(d) }
            })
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
