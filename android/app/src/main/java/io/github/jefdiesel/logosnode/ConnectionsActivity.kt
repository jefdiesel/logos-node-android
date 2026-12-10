package io.github.jefdiesel.logosnode

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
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
 * connected now or not, each node's state; tap for Rename, Remove and the peer ids); "This phone's name" (what other
 * phones see, PhoneName); the cards for where this phone is (MeshCards: under Bridge the one switch "Let nearby phones
 * connect to this one", the other phone's network with Leave, a private Wi-Fi); the one "Connect to a phone" button
 * (Jef 2026-12-09: "make one connect button for all"); the status last.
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
    private lateinit var nameText: TextView
    private lateinit var nameButton: Button
    private lateinit var hostCard: LinearLayout
    private lateinit var hostSwitch: Switch
    private lateinit var hostText: TextView
    private lateinit var hostDetails: TextView
    private lateinit var joinCard: LinearLayout
    private lateinit var joinText: TextView
    private lateinit var joinDetails: TextView
    private lateinit var joinButton: Button
    private lateinit var wifiCard: LinearLayout
    private lateinit var wifiText: TextView
    private lateinit var privateWifiSwitch: Switch
    private lateinit var connectButton: Button
    private lateinit var statusView: TextView

    private var syncingUi = false
    /** The mode card shown as chosen. */
    private var shownMode = MeshMode.DEFAULT
    private var busy = false
    /** What the refresh drew last, so a tick that changes nothing redraws nothing (it rebuilt the list every 3 s). */
    private var lastShownScreen: NodeGate.Screen? = null
    private var lastDevicesKey: String? = null

    /** Sets a text only when it differs: setText on an unchanged view still relayouts the screen. */
    private fun TextView.put(t: CharSequence) { if (text.toString() != t.toString()) text = t }
    private fun View.shown(on: Boolean) { val v = if (on) View.VISIBLE else View.GONE; if (visibility != v) visibility = v }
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

    /** The switch's answer: on (its network is up) or why Android refused. */
    private val wifiEventListener: (MeshWifi.WifiEvent) -> Unit = { ev ->
        if (!isFinishing && !isDestroyed && hostSwitchPending) {
            when (ev) {
                is MeshWifi.WifiEvent.HotspotReady -> {
                    hostSwitchPending = false
                    setBusy(false, "Nearby phones can connect to this one now.")
                    renderCards()
                }
                is MeshWifi.WifiEvent.HotspotError -> {
                    hostSwitchPending = false
                    setBusy(false, ev.message)
                    renderCards()
                }
                else -> {}
            }
        }
    }
    /** "Let nearby phones connect" was turned on here and Android hasn't answered yet. */
    private var hostSwitchPending = false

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
        if (::connectButton.isInitialized) {
            connectButton.isEnabled = !busy
            connectButton.put(if (MeshWifi.hotspotWifi != null) MeshPairActivity.HOST_TITLE else CONNECT_LABEL)
            joinButton.isEnabled = !busy                   // back from Connect to a phone: renderCards sets the words
        }
        MeshWifi.addStateListener(wifiStateListener)
        MeshWifi.addEventListener(wifiEventListener)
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
        MeshWifi.removeEventListener(wifiEventListener)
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
        MeshWifi.removeEventListener(wifiEventListener)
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
                lastShownScreen = screen
                dialog?.dismiss(); dialog = null
                controls.forEach { it.visibility = View.GONE }
                lockedNote.visibility = View.VISIBLE
                content.visibility = View.VISIBLE
            }
            NodeGate.Screen.FULL -> {
                if (lastShownScreen != NodeGate.Screen.FULL) {      // only on the switch from locked: each tick re-showed every card
                    controls.forEach { it.visibility = View.VISIBLE }
                    lockedNote.visibility = View.GONE
                    content.visibility = View.VISIBLE
                }
                lastShownScreen = screen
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

        // 3. This phone's name: what other phones see for it and for its network (PhoneName)
        val nameCard = look.card().also { control(it, look.cardParams()) }
        nameCard.addView(look.heading("This phone's name"))
        nameText = look.body().also { nameCard.addView(it) }
        nameButton = look.secondary("Change name").apply { setOnClickListener { editPhoneName() } }
            .also { nameCard.addView(it, look.buttonParams()) }

        // 4. Where this phone is (MeshCards): its own network (the one switch, Bridge), another phone's, a private Wi-Fi
        hostCard = look.card().also { control(it, look.cardParams()) }
        hostCard.addView(look.heading("Nearby phones"))
        hostSwitch = Switch(this).apply {
            text = ConnectPlan.LET_NEARBY
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            minHeight = look.dp(52)
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.fieldLine))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.line))
            setOnCheckedChangeListener { _, on -> if (!syncingUi) toggleNearby(on) }
        }.also { hostCard.addView(it, look.buttonParams(4)) }
        hostText = look.body(dim = true, size = 14f).also { hostCard.addView(it) }
        hostDetails = detailsUnder(hostCard)

        joinCard = look.card().also { control(it, look.cardParams()) }
        joinCard.addView(look.heading("Network"))
        joinText = look.body().also { joinCard.addView(it) }
        joinButton = look.secondary("Leave").apply { setOnClickListener { leaveNetwork() } }
            .also { joinCard.addView(it, look.buttonParams()) }
        joinDetails = detailsUnder(joinCard)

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

        // 5. The one way to connect: pairing, joining a phone's network and reconnecting are all this
        connectButton = look.primary(CONNECT_LABEL).apply {
            setOnClickListener { openConnect() }
        }.also { control(it, look.buttonParams(4)) }

        // 6. Status, last
        control(look.section("Status"), LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP).apply { topMargin = look.dp(14) })
        val statusCard = look.card().also { control(it, look.cardParams()) }
        statusView = look.live().also { statusCard.addView(it) }
        statusCard.addView(look.body(
            "Paired phones reconnect by themselves on your own Wi-Fi, or while the phone in Bridge still lets nearby " +
                "phones connect. When it turns that on again, Android gives its network new details, so scan its new " +
                "code once ($CONNECT_LABEL).",
            dim = true, size = 13f,
        ))

        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(content, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        }, LinearLayout.LayoutParams(AppLook.MATCH, 0, 1f))
        return root
    }

    /** A closed "Details" under a card: the Wi-Fi name Android gave a phone's network, and nothing else. */
    private fun detailsUnder(card: LinearLayout): TextView {
        val details = look.body(dim = true, size = 13f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        val button = look.secondary("Details").also { card.addView(it, look.buttonParams(10)) }
        card.addView(details)
        button.setOnClickListener {
            val open = details.visibility != View.VISIBLE
            details.visibility = if (open) View.VISIBLE else View.GONE
            button.text = if (open) "Hide details" else "Details"
        }
        return details
    }

    private fun modeLine(mode: MeshMode): String = when (mode) {
        MeshMode.ONLINE -> "The internet only, like any app."
        MeshMode.MESH_ONLY -> "No internet: only your paired phones, nearby."
        MeshMode.BRIDGE -> "The internet, and nearby phones can connect to this one."
    }

    /** Opens Connect to a phone: the one way to pair, join a phone's network or reconnect. */
    private fun openConnect() {
        if (busy) return
        connectButton.isEnabled = false
        connectButton.text = "Opening…"
        guarded(
            onDenied = {
                connectButton.isEnabled = !busy
                connectButton.put(if (MeshWifi.hotspotWifi != null) MeshPairActivity.HOST_TITLE else CONNECT_LABEL)
            },
        ) {
            launchingChild = true
            startActivity(Intent(this, MeshPairActivity::class.java))
        }
    }

    /** This phone's name: what other phones show for it and its network. Empty: its model. */
    private fun editPhoneName() {
        if (busy) return
        guarded {
            val model = MeshQr.cleanDevice(android.os.Build.MODEL)
            val input = look.field(model ?: "Pixel 8").apply {
                setText(meshFiles.readPhoneName().orEmpty())
                setSelection(text.length)
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(look.dp(22), look.dp(8), look.dp(22), look.dp(4))
                addView(input, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
                addView(look.body(
                    "Other phones see this when they connect, and as \"${PhoneName.network("Name")}\" when this phone " +
                        "lets nearby phones connect. Letters, digits, spaces and - _ . ( ) +. Empty: " +
                        (model ?: "the phone's model") + ". A nickname they gave this phone on theirs still wins.",
                    dim = true, size = 13f,
                ))
            }
            dialog?.dismiss()
            dialog = look.show(AlertDialog.Builder(this)
                .setCustomTitle(look.dialogTitle("This phone's name"))
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ ->
                    val raw = input.text.toString()
                    guarded {
                        runAction {
                            val msg = try {
                                val saved = meshFiles.writePhoneName(raw)
                                when {
                                    saved == null -> "Saved: other phones see this phone's model" + (model?.let { ", \"$it\"" } ?: "") + "."
                                    saved != raw.trim() -> "Saved as \"$saved\" (other characters can't go in the code)."
                                    else -> "Saved. Other phones see \"$saved\" from the next scan of your code."
                                }
                            } catch (e: Exception) {
                                "Couldn't save the name: ${e.message ?: e.javaClass.simpleName}."
                            }
                            main.post {
                                if (isFinishing || isDestroyed) return@post
                                setBusy(false, msg)
                                renderCards()
                            }
                        }
                    }
                }
                .create())
        }
    }

    /** "Let nearby phones connect to this one": the service starts or stops this phone's network and keeps it. */
    private fun toggleNearby(on: Boolean) {
        fun showActual() {
            syncingUi = true
            hostSwitch.isChecked = MeshWifi.isHostingHotspot || mesh.hostToggleStarting
            syncingUi = false
        }
        if (busy) {
            showActual()
            return
        }
        guarded(onDenied = { showActual() }) {
            if (!on) {
                hostSwitchPending = false
                setBusy(true, "Turning it off…")
                mesh.letNearbyPhonesConnect(false)
                requestServiceSync("nearby phones turned off") { st ->
                    val list = pairedStore.list()
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setBusy(false, "Nearby phones can no longer connect to this one.")
                        renderAll(st, list)
                    }
                }
            } else if (!NodeService.active) {
                // the network would serve no node (and nothing would release it): refuse, plainly
                showActual()
                setBusy(false, "Start the node first: nearby phones connect to this phone's node.")
            } else if (MeshWifi.hasHotspotPermission(this)) {
                startNearby()
            } else {
                showActual()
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

    private fun startNearby() {
        if (isFinishing || isDestroyed) return
        hostSwitchPending = true
        syncingUi = true
        hostSwitch.isChecked = true
        syncingUi = false
        setBusy(true, "Starting this phone's network…")
        mesh.letNearbyPhonesConnect(true)
        if (MeshWifi.isHostingHotspot) {                   // already up: no event will come
            hostSwitchPending = false
            setBusy(false, "Nearby phones can connect to this one.")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        launchingChild = false
        if (isFinishing || isDestroyed || requestCode != REQ_HOTSPOT_PERM) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startNearby()
        else setBusy(false, "Permission was refused, so nearby phones can't connect. Allow it in Android settings to turn this on.")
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

    /** Leaves the other phone's network (this phone's own is the switch). */
    private fun leaveNetwork() {
        if (busy || !MeshWifi.isJoinedHotspot) return
        joinButton.isEnabled = false
        joinButton.text = "Leaving…"
        setBusy(true, "Leaving the network…")
        guarded(
            onDenied = {
                setBusy(false, null)
                renderCards()
            },
        ) {
            runAction {
                val left = joinedName()
                mesh.forgetResume("network left by the person")
                mesh.clearKeptPairingNetwork(hosted = false, joined = true)
                MeshWifi.leaveHotspot(this)
                requestServiceSync("network left") { st ->
                    val list = pairedStore.list()
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        setBusy(false, "Left ${PhoneName.network(left)}.")
                        renderAll(st, list)
                    }
                }
            }
        }
    }

    /** The phone whose network this one is on: its nickname here (resume record, kept current), else the name it sent. */
    private fun joinedName(): String {
        val rec = mesh.resumeRecordNamed()?.takeIf { it.role == MeshResumeRecord.Role.JOINER && it.wifi?.ssid == MeshWifi.joinedWifi?.ssid }
        return PhoneName.pick(rec?.peer, MeshWifi.joinedHostName)
    }

    /** Tap on a device: its state, Rename, Remove, and its peer ids behind "Details". */
    private fun openDevice(device: PairedDevice) {
        if (busy) return
        guarded {
            val st = currentState()
            val row = MeshStatusText.deviceRow(device, st, onItsNetwork = device.nodeId == networkHostNode())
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
        connectButton.isEnabled = !isBusy
        nameButton.isEnabled = !isBusy
        hostSwitch.isEnabled = !isBusy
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
            modeNoteView.put(unsupported.joinToString("\n") + "\nMesh only and Bridge are off.")
            modeNoteView.shown(true)
        } else {
            modeNoteView.shown(false)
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
        val model = MeshQr.cleanDevice(android.os.Build.MODEL)
        val ownName = meshFiles.phoneName(android.os.Build.MODEL)

        val chosen = meshFiles.readPhoneName()
        nameText.put((ownName ?: "Not set") + if (chosen == null && model != null) " (the phone's model)" else "")

        // this phone's own network: the one switch (on while up, or while Android is starting it)
        hostCard.shown(v.hostCard)
        val starting = mesh.hostToggleStarting && hosting == null
        // the answer to the switch may have come while this screen was away (its listener is off then): settle it
        if (hostSwitchPending && !starting) {
            hostSwitchPending = false
            setBusy(false, if (hosting != null) "Nearby phones can connect to this one now." else mesh.hostToggleError)
        }
        if (hostSwitch.isChecked != (hosting != null || starting)) {
            syncingUi = true
            hostSwitch.isChecked = hosting != null || starting
            syncingUi = false
        }
        val hostResume = resumeLine?.takeIf { resume?.role == MeshResumeRecord.Role.HOST }
        hostText.put(listOfNotNull(
            hostResume,
            when {
                hosting != null -> "On. Tap ${MeshPairActivity.HOST_TITLE} and let the other phone scan the code; it joins this network, which " +
                    "they see as \"${PhoneName.network(ownName ?: "this phone")}\"."
                starting -> "Starting this phone's network…"
                else -> "Off. Turn it on so a phone with no Wi-Fi can connect to this one."
            },
            mesh.hostToggleError?.takeIf { hosting == null && !starting },
        ).joinToString("\n"))
        hostDetails.put(hosting?.let { "Wi-Fi name: ${it.ssid}\nAndroid picks the name and password; a new pair each time it starts." }
            ?: "Not on.")

        // another phone's network: named by that phone, never by its Wi-Fi name (that is under Details)
        joinCard.shown(v.joinCard)
        if (joined != null) {
            val name = joinedName()
            joinText.put("Connected to ${PhoneName.network(name)}." +
                (resumeLine?.takeIf { resume?.role == MeshResumeRecord.Role.JOINER }?.let { "\n$it" } ?: ""))
            restyle(joinButton, primary = false, label = "Leave ${PhoneName.network(name)}")
            joinDetails.put("Wi-Fi name: ${joined.ssid}")
        }

        wifiCard.shown(v.privateWifi)
        if (v.privateWifi) {
            val ssid = MeshWifi.currentWifiSsid(this)
            wifiText.put((if (ssid != null) "On Wi-Fi \"$ssid\". " else "On Wi-Fi. ") +
                "Mesh works here only if this Wi-Fi is private (your own, not a café's). $CONNECT_LABEL asks too.")
            val marked = MeshWifi.isCurrentWifiMarkedPrivate(this)
            if (privateWifiSwitch.isChecked != marked) {
                syncingUi = true
                privateWifiSwitch.isChecked = marked
                syncingUi = false
            }
        }
        // a phone to scan again after a restart: the one button says so
        if (!busy) connectButton.put(when {
            hosting != null -> MeshPairActivity.HOST_TITLE           // phones connect TO this one: "Connect to a phone" read backwards
            resume?.role == MeshResumeRecord.Role.JOINER && resume.needsScan -> "$CONNECT_LABEL (scan its new code)"
            else -> CONNECT_LABEL
        })
    }

    private fun restyle(b: Button, primary: Boolean, label: String) {
        if (b.text.toString().endsWith("…") && busy) return   // a press in progress keeps its own words
        val key = "$primary|$label"
        if (b.tag == key) return                                 // same look already: a new background each tick flickered
        b.tag = key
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
        statusView.put(MeshStatusText.statusLines(
            st, devices, restartMessage = restartMsg, storeError = pairedStore.lastError, resumeLine = resumeLine,
            discoveryLine = mesh.discoveryLine(st),
        ).joinToString("\n"))

        renderDevices(devices, st)
    }

    /** The paired phone whose own network this phone is on now (joined its hotspot), if any. */
    private fun networkHostNode(): String? {
        val joined = MeshWifi.joinedWifi ?: return null
        return mesh.resumeRecordNamed()?.takeIf { it.role == MeshResumeRecord.Role.JOINER && it.wifi?.ssid == joined.ssid }?.peerNode
    }

    private fun renderDevices(devices: List<PairedDevice>, st: MeshSyncState) {
        val p = look.p
        val hostNode = networkHostNode()
        val key = if (devices.isEmpty()) "" else devices.joinToString("\u0001") { d ->
            MeshStatusText.deviceRow(d, st, onItsNetwork = d.nodeId == hostNode).let { r -> "${d.nodeId}|${r.name}|${r.connection}|${r.connectedNow}|${r.node}|${r.messaging}|${if (r.connectedNow) "" else d.lastSeenMs}" }
        }
        if (key == lastDevicesKey && devicesCard.childCount > 0) return   // nothing new: keep the rows (and any press on them)
        lastDevicesKey = key
        devicesCard.removeAllViews()
        if (devices.isEmpty()) {
            devicesCard.addView(look.body("No paired devices yet. Connect one below ($CONNECT_LABEL).", dim = true).apply {
                setPadding(0, look.dp(14), 0, look.dp(14))
            })
            return
        }
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.US)
        devices.forEachIndexed { i, d ->
            if (i > 0) devicesCard.addView(look.divider(), look.dividerParams())
            val row = MeshStatusText.deviceRow(d, st, onItsNetwork = d.nodeId == hostNode)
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
        const val CONNECT_LABEL = MeshPairActivity.TITLE
        const val REQ_HOTSPOT_PERM = 43
    }
}
