package io.github.jefdiesel.logosnode

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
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
 * Connections screen, in the app's look (AppLook: the web app's colours, light or dark as Settings > Appearance chose):
 * a top bar with Back; Mode as three cards (Online / Mesh only / Bridge); the paired devices, one row each (its name,
 * connected now or not, each node's state; tap for Rename, Remove and the peer ids); the card for the chosen mode (the
 * hotspot under Bridge, the paired phone's hotspot under Mesh only, MeshCards); "Pair a new device"; the status last.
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
    private lateinit var look: AppLook

    private lateinit var content: LinearLayout
    private lateinit var lockedNote: TextView
    private val controls = mutableListOf<View>()
    private var dialog: AlertDialog? = null

    private val modeCards = LinkedHashMap<MeshMode, AppLook.Choice>()
    private lateinit var modeNoteView: TextView
    private lateinit var feedbackView: TextView
    private lateinit var devicesCard: LinearLayout
    private lateinit var hostCard: LinearLayout
    private lateinit var hostText: TextView
    private lateinit var hostButton: Button
    private lateinit var joinCard: LinearLayout
    private lateinit var joinText: TextView
    private lateinit var joinButton: Button
    private lateinit var wifiCard: LinearLayout
    private lateinit var wifiText: TextView
    private lateinit var privateWifiSwitch: Switch
    private lateinit var pairButton: Button
    private lateinit var statusView: TextView
    private lateinit var reconnectButton: Button

    private var syncingUi = false
    /** The mode card shown as chosen. */
    private var shownMode = MeshMode.DEFAULT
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
        look = AppLook(this)

        val root = layout()
        Insets.pad(root)
        look.applyWindow(root)
        content.visibility = View.INVISIBLE
        setContentView(root)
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
            pairButton.text = PAIR_LABEL
            hostButton.isEnabled = !busy                   // back from Pair a device: renderCards sets their words
            joinButton.isEnabled = !busy
        }
        MeshWifi.addStateListener(wifiStateListener)
        // in front now: a hotspot or join Android refused in the background after a restart is tried again
        mesh.resumeIfNeeded("Connections opened")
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
                renderCards()                              // the mode-specific cards show only for their mode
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

    private fun layout(): LinearLayout {
        val p = look.p
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(look.bar("Connections") { finish() }, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.dp(16), look.dp(12), look.dp(16), look.dp(32))
        }
        fun control(v: View, lp: LinearLayout.LayoutParams = LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) =
            v.also { controls += it; content.addView(it, lp) }

        lockedNote = look.body("The wallet is locked, so connection controls are hidden. Go back and unlock the wallet to use them.")
            .apply { visibility = View.GONE }.also { content.addView(it) }

        // 1. Mode
        control(look.section("Mode"))
        for (mode in MeshMode.entries) {
            val choice = look.choice(mode.label, modeLine(mode)) { if (!syncingUi) selectMode(mode) }
            modeCards[mode] = choice
            control(choice.view, look.cardParams(bottomDp = 10))
        }
        modeNoteView = look.body(dim = true, size = 14f).apply { visibility = View.GONE }.also { control(it) }
        feedbackView = look.live().apply { visibility = View.GONE }.also { control(it) }

        // 2. Paired devices
        control(look.section("Paired devices"))
        devicesCard = look.card().apply { setPadding(look.dp(14), look.dp(4), look.dp(14), look.dp(4)) }
            .also { control(it, look.cardParams()) }

        // 3. The chosen mode's card: the hotspot (Bridge), the paired phone's hotspot (Mesh only), a private Wi-Fi
        hostCard = look.card().also { control(it, look.cardParams()) }
        hostCard.addView(look.heading("Hotspot on this phone"))
        hostText = look.body().also { hostCard.addView(it) }
        hostButton = look.primary("Start hotspot").apply { setOnClickListener { onHostButton() } }
            .also { hostCard.addView(it, look.buttonParams()) }

        joinCard = look.card().also { control(it, look.cardParams()) }
        joinCard.addView(look.heading("Paired phone's hotspot"))
        joinText = look.body().also { joinCard.addView(it) }
        joinButton = look.primary("Scan its code").apply { setOnClickListener { onJoinButton() } }
            .also { joinCard.addView(it, look.buttonParams()) }

        wifiCard = look.card().also { control(it, look.cardParams()) }
        wifiCard.addView(look.heading("This Wi-Fi"))
        wifiText = look.body().also { wifiCard.addView(it) }
        privateWifiSwitch = Switch(this).apply {
            text = "This Wi-Fi is private (allow mesh)"
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            minHeight = look.dp(52)
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.fieldLine))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.line))
            setOnCheckedChangeListener { _, on -> if (!syncingUi) togglePrivateWifi(on) }
        }.also { wifiCard.addView(it, look.buttonParams(4)) }

        // 4. Pair a new device
        pairButton = look.primary(PAIR_LABEL).apply {
            setOnClickListener { openPairing(this, PAIR_LABEL) }
        }.also { control(it, look.buttonParams(4)) }

        // 5. Status, last
        control(look.section("Status"), LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP).apply { topMargin = look.dp(14) })
        val statusCard = look.card().also { control(it, look.cardParams()) }
        statusView = look.live().also { statusCard.addView(it) }
        reconnectButton = look.secondary("Reconnect paired devices").apply { setOnClickListener { reconnectNow() } }
            .also { statusCard.addView(it, look.buttonParams()) }
        statusCard.addView(look.body(
            "Reconnect works on a lasting private Wi-Fi, or while the same hotspot is still up. When a phone starts its " +
                "hotspot again it gets a new name from Android, so the other phone scans its new code once.",
            dim = true, size = 13f,
        ))

        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(content, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        }, LinearLayout.LayoutParams(AppLook.MATCH, 0, 1f))
        return root
    }

    private fun modeLine(mode: MeshMode): String = when (mode) {
        MeshMode.ONLINE -> "The internet only, like any app."
        MeshMode.MESH_ONLY -> "No internet: only your paired phones, nearby."
        MeshMode.BRIDGE -> "The internet, and hosts a hotspot for your paired phones."
    }

    /** Opens Pair a device (optionally starting the hotspot or the scanner at once there). */
    private fun openPairing(button: Button, label: String, extra: String? = null) {
        if (busy) return
        button.isEnabled = false
        button.text = "Opening…"
        guarded(
            onDenied = {
                button.isEnabled = !busy
                button.text = label
            },
        ) {
            launchingChild = true
            val i = Intent(this, MeshPairActivity::class.java)
            if (extra != null) i.putExtra(extra, true)
            startActivity(i)
        }
    }

    private fun onHostButton() {
        if (MeshWifi.isHostingHotspot) stopOrLeaveHotspot(host = true)
        else openPairing(hostButton, "Start hotspot", MeshPairActivity.EXTRA_START_HOTSPOT)
    }

    private fun onJoinButton() {
        if (MeshWifi.isJoinedHotspot) stopOrLeaveHotspot(host = false)
        else openPairing(joinButton, "Scan its code", MeshPairActivity.EXTRA_SCAN)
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
        renderModeSelection(mode, currentState())          // the card shows chosen at once
        guarded(
            onDenied = {
                setBusy(false, null)
                renderModeSelection(meshFiles.readMode(), currentState())
            },
        ) {
            runAction {
                try {
                    meshFiles.writeMode(mode)
                    if (mode == MeshMode.ONLINE) mesh.forgetResume("Online chosen")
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

    private fun stopOrLeaveHotspot(host: Boolean) {
        if (busy) return
        val button = if (host) hostButton else joinButton
        val idle = if (host) "Stop hotspot" else "Leave hotspot"
        button.isEnabled = false
        button.text = if (host) "Stopping…" else "Leaving…"
        setBusy(true, if (host) "Stopping the hotspot…" else "Leaving the hotspot…")
        guarded(
            onDenied = {
                button.text = idle
                setBusy(false, null)
            },
        ) {
            runAction {
                mesh.forgetResume(if (host) "hotspot stopped by the person" else "hotspot left by the person")
                mesh.clearKeptPairingNetwork(hosted = host, joined = !host)
                if (host) MeshWifi.stopHotspot() else MeshWifi.leaveHotspot(this)
                requestServiceSync("hotspot closed") { st ->
                    val list = pairedStore.list()
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setBusy(false, if (host) "Hotspot stopped." else "Left the paired phone's hotspot.")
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
                    if (MeshStatusText.nearbyNodes(list, st) == 0) "Checked. No paired device is connected yet." else "Updated the connections.",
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

    /** Tap on a device: its state, Rename, Remove, and its peer ids behind "Details". */
    private fun openDevice(device: PairedDevice) {
        if (busy) return
        guarded {
            val st = currentState()
            val row = MeshStatusText.deviceRow(device, st)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(look.dp(22), look.dp(4), look.dp(22), look.dp(4))
            }
            box.addView(look.body(listOf(row.connection, row.node, row.messaging).joinToString("\n")))
            val rename = look.secondary("Rename").also { box.addView(it, look.buttonParams()) }
            val remove = look.secondary("Remove").apply { setTextColor(look.p.bad) }.also { box.addView(it, look.buttonParams(10)) }
            val details = look.body(device.peerSummary().replace("  ·  ", "\n"), dim = true, size = 13f).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                visibility = View.GONE
            }
            val detailsButton = look.secondary("Details").also { box.addView(it, look.buttonParams(10)) }
            box.addView(details)
            detailsButton.setOnClickListener {
                val open = details.visibility != View.VISIBLE
                details.visibility = if (open) View.VISIBLE else View.GONE
                detailsButton.text = if (open) "Hide details" else "Details"
            }
            dialog?.dismiss()
            val d = AlertDialog.Builder(this)
                .setCustomTitle(look.dialogTitle(row.name))
                .setView(ScrollView(this).apply { addView(box) })
                .setNegativeButton("Close", null)
                .create()
            rename.setOnClickListener { d.dismiss(); confirmRename(device) }
            remove.setOnClickListener { d.dismiss(); confirmRemove(device) }
            dialog = look.show(d)
        }
    }

    private fun confirmRename(device: PairedDevice) {
        if (busy) return
        guarded {
            val input = look.field("Nickname").apply {
                setText(device.label.ifEmpty { device.shortName().takeIf { it != "Unnamed phone" }.orEmpty() })
                setSelection(text.length)
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(look.dp(22), look.dp(8), look.dp(22), look.dp(4))
                addView(input, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
                addView(look.body("Only on this phone. Empty: its device name.", dim = true, size = 13f))
            }
            dialog?.dismiss()
            dialog = look.show(AlertDialog.Builder(this)
                .setCustomTitle(look.dialogTitle("Rename ${device.shortName()}"))
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ ->
                    val newName = input.text.toString().trim()
                    setBusy(true, "Saving the name…")
                    guarded(onDenied = { setBusy(false, null) }) {
                        runAction {
                            val ok = pairedStore.rename(device.nodeId, device.wakuId, newName)
                            val list = pairedStore.list()
                            main.post {
                                if (isFinishing || isDestroyed) return@post
                                setBusy(false, if (ok) "Saved." else "That device isn't paired any more.")
                                renderAll(currentState(), list)
                            }
                        }
                    }
                }
                .create())
        }
    }

    private fun confirmRemove(device: PairedDevice) {
        if (busy) return
        guarded {
            dialog?.dismiss()
            dialog = look.show(AlertDialog.Builder(this)
                .setCustomTitle(look.dialogTitle("Remove ${device.shortName()}?"))
                .setMessage("It leaves your paired list, and in Mesh only and Bridge both nodes refuse it until you pair again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ ->
                    setBusy(true, "Removing it and updating the nodes…")
                    guarded(onDenied = { setBusy(false, null) }) {
                        runAction {
                            pairedStore.remove(device.nodeId, device.wakuId)
                            requestServiceSync("pair removed") { st ->
                                val list = pairedStore.list()
                                val msg = buildSyncResultMessage("Removed.", st)
                                main.post {
                                    if (isFinishing || isDestroyed) return@post
                                    setBusy(false, msg)
                                    renderAll(st, list)
                                }
                            }
                        }
                    }
                }
                .create())
        }
    }

    private fun refreshState() {
        val wakuRunning = NodeService.messaging?.running == true
        val st = controller.refreshConnected(wakuRunning)
        NodeService.meshStatus = st
        mesh.publishLive(st)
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
        hostButton.isEnabled = !isBusy
        joinButton.isEnabled = !isBusy
        privateWifiSwitch.isEnabled = !isBusy
        val allowed = currentState().meshModesAllowed
        for ((mode, card) in modeCards) {
            card.set(selected = mode == shownMode, enabled = !isBusy && (mode == MeshMode.ONLINE || allowed))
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

    private fun renderModeSelection(shown: MeshMode, st: MeshSyncState) {
        syncingUi = true
        val allowed = st.meshModesAllowed
        // When gate is unsupported, MeshController already saved ONLINE and turned the gate off.
        shownMode = if (allowed) shown else MeshMode.ONLINE
        for ((mode, card) in modeCards) {
            card.set(selected = mode == shownMode, enabled = !busy && (mode == MeshMode.ONLINE || allowed))
        }
        syncingUi = false
        val unsupported = listOfNotNull(
            if (!st.nodeGateSupported) st.nodeMessage ?: MeshNode.UNSUPPORTED_MESSAGE else null,
            if (st.wakuRunning && !st.wakuGateSupported) st.wakuMessage ?: MeshWaku.UNSUPPORTED_MESSAGE else null,
        )
        if (unsupported.isNotEmpty()) {
            modeNoteView.text = unsupported.joinToString("\n") + "\nMesh only and Bridge are off."
            modeNoteView.visibility = View.VISIBLE
        } else {
            modeNoteView.visibility = View.GONE
        }
    }

    /** Shows only the cards the chosen mode needs (MeshCards), and fills them. */
    private fun renderCards(resumeLine: String? = mesh.resumeLine(currentState())) {
        if (gate.screen != NodeGate.Screen.FULL) return
        val mode = meshFiles.readMode()
        val hosting = MeshWifi.hotspotWifi
        val joined = MeshWifi.joinedWifi
        val onWifi = MeshWifi.isOnWifi(this)
        val v = MeshCards.visible(mode, hosting != null, joined != null, onWifi)
        val resume = mesh.resumeRecordNamed()

        hostCard.visibility = if (v.hostCard) View.VISIBLE else View.GONE
        if (hosting != null) {
            hostText.text = "Hosting \"${hosting.ssid}\". A paired phone joins it by scanning this phone's code in " +
                "$PAIR_LABEL." + (if (resumeLine != null && resume?.role == MeshResumeRecord.Role.HOST) "\n$resumeLine" else "")
            restyle(hostButton, primary = false, label = "Stop hotspot")
        } else {
            hostText.text = (if (resumeLine != null && resume?.role == MeshResumeRecord.Role.HOST) "$resumeLine\n" else "") +
                "Start a private hotspot so your paired phones can join it. Android gives it a new name each time it starts."
            restyle(hostButton, primary = true, label = "Start hotspot")
        }
        hostButton.visibility = if (hosting != null || v.hostStart) View.VISIBLE else View.GONE

        joinCard.visibility = if (v.joinCard) View.VISIBLE else View.GONE
        val peer = resume?.takeIf { it.role == MeshResumeRecord.Role.JOINER }?.peer?.ifBlank { null }
        if (joined != null) {
            joinText.text = (if (peer != null) "On $peer's hotspot (\"${joined.ssid}\")." else "On a paired phone's hotspot (\"${joined.ssid}\").")
            restyle(joinButton, primary = false, label = "Leave hotspot")
        } else {
            joinText.text = resumeLine?.takeIf { resume?.role == MeshResumeRecord.Role.JOINER }
                ?: "Not on a paired phone's hotspot. Scan the code of the phone that hosts one (it hosts in Bridge)."
            restyle(joinButton, primary = true, label = if (resume?.needsScan == true) "Scan the new code" else "Scan its code")
        }

        wifiCard.visibility = if (v.privateWifi) View.VISIBLE else View.GONE
        if (v.privateWifi) {
            val ssid = MeshWifi.currentWifiSsid(this)
            wifiText.text = (if (ssid != null) "On Wi-Fi \"$ssid\". " else "On Wi-Fi. ") +
                "Mesh works here only if you mark this Wi-Fi as private (your own, not a café's)."
            syncingUi = true
            privateWifiSwitch.isChecked = MeshWifi.isCurrentWifiMarkedPrivate(this)
            syncingUi = false
        }
        // Reconnect dials paired devices: only in a mesh mode
        reconnectButton.visibility = if (mode.dialsMesh) View.VISIBLE else View.GONE
    }

    private fun restyle(b: Button, primary: Boolean, label: String) {
        if (b.text.toString().endsWith("…") && busy) return   // a press in progress keeps its own words
        val model = if (primary) look.primary(label) else look.secondary(label)
        b.background = model.background
        b.setTextColor(model.textColors)
        b.text = label
    }

    private fun renderAll(st: MeshSyncState, devices: List<PairedDevice>) {
        if (isFinishing || isDestroyed) return
        renderModeSelection(meshFiles.readMode(), st)
        val resumeLine = mesh.resumeLine(st)
        renderCards(resumeLine)

        // Status: the plain counts, then anything waiting or wrong
        val restartMsg = NodeService.meshRestartMessage
        if (restartMsg != null && !busy && feedbackView.visibility == View.VISIBLE &&
            feedbackView.text.toString().contains("Restarting the node")
        ) {
            feedbackView.text = "Mode set to ${meshFiles.readMode().label}."
        }
        statusView.text = MeshStatusText.statusLines(
            st, devices, restartMessage = restartMsg, storeError = pairedStore.lastError, resumeLine = resumeLine,
        ).joinToString("\n")

        renderDevices(devices, st)
    }

    private fun renderDevices(devices: List<PairedDevice>, st: MeshSyncState) {
        val p = look.p
        devicesCard.removeAllViews()
        if (devices.isEmpty()) {
            devicesCard.addView(look.body("No paired devices yet. Pair one below.", dim = true).apply {
                setPadding(0, look.dp(14), 0, look.dp(14))
            })
            return
        }
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.US)
        devices.forEachIndexed { i, d ->
            if (i > 0) devicesCard.addView(look.divider(), look.dividerParams())
            val row = MeshStatusText.deviceRow(d, st)
            val v = look.row { openDevice(d) }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            head.addView(TextView(this).apply {
                text = row.name
                setTextColor(p.ink)
                setTypeface(typeface, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            }, LinearLayout.LayoutParams(0, AppLook.WRAP, 1f))
            head.addView(TextView(this).apply {
                text = "›"
                setTextColor(p.dim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            v.addView(head)
            v.addView(look.body(row.connection, size = 15f).apply {
                if (row.connectedNow) setTypeface(typeface, Typeface.BOLD)
            })
            v.addView(look.body(row.node + "\n" + row.messaging, dim = true, size = 14f))
            if (!row.connectedNow && d.lastSeenMs != null) {
                v.addView(look.body("Last seen ${fmt.format(Date(d.lastSeenMs))}", dim = true, size = 13f))
            }
            v.contentDescription = row.lines.joinToString(". ") + ". Tap to rename or remove."
            devicesCard.addView(v, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        }
    }

    private companion object {
        const val PAIR_LABEL = "Pair a new device"
    }
}
