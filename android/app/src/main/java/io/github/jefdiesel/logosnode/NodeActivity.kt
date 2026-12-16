package io.github.jefdiesel.logosnode

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The Node screen, in the app's look (AppLook, like Connections): a top bar with Back; the height card (the block
 * number, or "Last known: block N" while the node's API answers nothing, and one plain status line); the stats card
 * (State, Nodes connected, New blocks a minute); Start or Stop; the Mobile mode row (back to the wallet's Settings >
 * Node); the Snapshot and Messaging node cards; then a closed "Details" (about the node, its process, the last start,
 * the log, the build). Only while the wallet is unlocked (NodeGate, asking the wallet server through WalletLock): it
 * closes when entered locked, drops to the read-only cards when the wallet locks while it shows, and asks again before
 * every action.
 */
class NodeActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var files: NodeFiles
    private lateinit var log: NodeLog
    private lateinit var lezReaderFiles: LezReaderFiles
    private lateinit var lezReaderDisk: LezReaderDiskTracker
    private lateinit var look: AppLook

    private lateinit var heightView: TextView
    private lateinit var heightSub: TextView
    private lateinit var statusLine: TextView
    private lateinit var stateValue: TextView
    private lateinit var peersValue: TextView
    private lateinit var rateValue: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var processView: TextView
    private lateinit var lastStartView: TextView
    private lateinit var logView: TextView
    private lateinit var snapshotView: TextView
    private lateinit var revertButton: Button
    private lateinit var messagingSwitch: Switch
    private lateinit var mobileSwitch: Switch
    private lateinit var messagingView: TextView
    private lateinit var lezReaderSwitch: Switch
    private lateinit var lezReaderStatusView: TextView
    private lateinit var lezReaderDiskView: TextView
    private lateinit var lezReaderDeleteButton: Button
    private lateinit var lezReaderLogView: TextView
    private lateinit var detailsButton: Button
    private lateinit var detailsBody: LinearLayout
    private var detailsOpen = false
    private var syncing = false
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var lockedNote: TextView
    /** Everything but the read-only cards and Details: hidden while locked (NodeGate.Screen.READ_ONLY). */
    private val controls = mutableListOf<View>()
    private var dialog: AlertDialog? = null
    private val gate = NodeGate { WalletLock.ask(this) }
    /** New blocks a minute, from the heights seen at each refresh (only touched on the io thread). */
    private val rate = BlockRate()
    /** A Start (true) or Stop (false) pressed and not yet seen in NodeService.active, and when (elapsedRealtime). */
    private var pending: Boolean? = null
    private var pendingAt = 0L

    /** Shows the screen as the gate says: everything, the read-only cards, or nothing (closes). On the main thread. */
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
                revertButton.visibility = View.GONE
                lezReaderDeleteButton.visibility = View.GONE
                logView.text = ""
                lezReaderLogView.text = ""
                lockedNote.visibility = View.VISIBLE
                content.visibility = View.VISIBLE
            }
            NodeGate.Screen.FULL -> {
                // the switches as stored (a press refused while locked left them as pressed)
                val prefs = NodeService.messagingPrefs(this)
                syncing = true
                messagingSwitch.isChecked = prefs.getBoolean("enabled", false)
                mobileSwitch.isChecked = prefs.getBoolean("mobile", false)
                lezReaderSwitch.isChecked = lezReaderSwitch.isEnabled && NodeService.lezReaderEnabled(this)
                syncing = false
                controls.forEach { it.visibility = View.VISIBLE }
                lockedNote.visibility = View.GONE
                content.visibility = View.VISIBLE
                renderStartStop()
            }
        }
    }

    /** Runs [action] on the main thread only if the wallet is unlocked right now (asked off the main thread). */
    private fun guarded(onDenied: () -> Unit = {}, action: () -> Unit) {
        io.execute {
            val ok = gate.allowed()
            main.post {
                if (ok && !isFinishing) action()
                else {
                    onDenied()
                    show(gate.screen)
                }
            }
        }
    }

    private fun setMessaging(key: String, on: Boolean) = guarded {
        NodeService.messagingPrefs(this).edit().putBoolean(key, on).apply()
        // the service re-checks the switches; it starts itself if needed (it stops again when nothing runs)
        if (NodeService.messagingPrefs(this).getBoolean("enabled", false) || NodeService.messaging?.running == true) {
            startForegroundService(Intent(this, NodeService::class.java).setAction(NodeService.ACTION_MESSAGING))
        }
        io.execute { update() }
    }

    private fun setLezReader(on: Boolean) = guarded {
        NodeService.lezReaderPrefs(this).edit().putBoolean(LezReaderSettings.PREF_ENABLED, on).apply()
        // the reader runs only while the node runs; wake the service only if the node or reader is active
        if (NodeService.active || NodeService.lezReader?.running == true) {
            startForegroundService(Intent(this, NodeService::class.java).setAction(NodeService.ACTION_LEZ_READER))
        }
        io.execute { update() }
    }

    /** The messaging node's state, memory and data use, for the screen. */
    private fun messagingText(): String {
        val enabled = NodeService.messagingPrefs(this).getBoolean("enabled", false)
        val m = NodeService.messaging
        val usage = NodeService.messagingUsage ?: DataUsage(MessagingFiles(java.io.File(filesDir, "waku")).usage)
        val today = "Today: ${MessagingPolicy.mb(usage.todayTotal())} of ${MessagingPolicy.mb(MessagingSettings.DAILY_CAP_BYTES)}" +
            " (${MessagingPolicy.mb(usage.todayIn)} in, ${MessagingPolicy.mb(usage.todayOut)} out)."
        if (m == null || (!m.running && !enabled)) return "Off. $today"
        val blocker = NodeService.messagingBlocker
        val state = if (!m.running && blocker != null && blocker != "off") "stopped: $blocker" else m.state
        val s = m.status
        val lines = mutableListOf("State: $state")
        if (m.running) {
            s.rssKb?.let { lines += "Memory: ${it / 1024} MB" }
            lines += "Since start: ${s.bytesIn?.let { MessagingPolicy.mb(it) } ?: "?"} in, ${s.bytesOut?.let { MessagingPolicy.mb(it) } ?: "?"} out"
            if (s.inPerMinute != null && s.outPerMinute != null) {
                lines += "Now: ${MessagingPolicy.mb(s.inPerMinute)}/min in, ${MessagingPolicy.mb(s.outPerMinute)}/min out"
            }
            lines += "API on its own socket in the app's files (no TCP port)"
        }
        lines += today
        return lines.joinToString("\n")
    }
    private var visible = false

    companion object {
        private const val PICK_SNAPSHOT = 7
        /** The result for WalletActivity: [OPEN_MOBILE_MODE] = open Settings > Node there, where Mobile mode lives. */
        const val RESULT_OPEN = "open"
        const val OPEN_MOBILE_MODE = "mobile_mode"
        /** How long "Starting…"/"Stopping…" waits for the service before the button is pressable again. */
        private const val PENDING_MS = 15_000L
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!visible) return
            io.execute {
                val screen = gate.refresh()                 // the wallet may have locked meanwhile
                // still in the app: the wallet's own screen went away (it reported "hidden"), this one is in front
                if (screen == NodeGate.Screen.FULL) WalletLock.report(this@NodeActivity, "visible")
                main.post { show(screen) }
                if (screen != NodeGate.Screen.CLOSE) update()
            }
            main.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rt = NodeService.mesh(this)
        files = rt.nodeFiles
        log = rt.nodeLog
        lezReaderFiles = LezReaderFiles(LezReaderFiles.defaultDir(filesDir))
        lezReaderDisk = LezReaderDiskTracker(lezReaderFiles)
        look = AppLook(this)
        root = layout()
        Insets.pad(root)
        look.applyWindow(root)
        content.visibility = View.INVISIBLE                 // nothing shows until the wallet says it is unlocked
        setContentView(root)
        io.execute { val screen = gate.enter(); main.post { show(screen) } }
        // an import cut short by the app being killed, while the node service isn't running: tidy it now
        if (!NodeService.active && !NodeService.importRunning) {
            io.execute {
                StateSwap(files.home).recover()?.let { msg ->
                    try { files.importStatus.writeText(msg) } catch (_: Exception) {}
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        // entered again (back from another app, the screen on, the file picker): locked means closed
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
        // left the app from here (Home, the screen off, another app): the wallet's minute starts. Not when going back
        // to the wallet's own screen (finishing): that screen reports for itself.
        if (!isFinishing && gate.screen == NodeGate.Screen.FULL) io.execute { WalletLock.report(this, "hidden") }
        super.onStop()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        main.removeCallbacks(refresh)
        super.onDestroy()
    }

    private fun switchView(label: String, on: Boolean, onChange: (Boolean) -> Unit): Switch {
        val p = look.p
        return Switch(this).apply {
            text = label
            isChecked = on
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            minHeight = look.dp(52)
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.fieldLine))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.line))
            setOnCheckedChangeListener { _, checked -> if (!syncing) onChange(checked) }
        }
    }

    /** One stat in the stats card: its name small and dim, its value under it. */
    private fun stat(card: LinearLayout, name: String, first: Boolean): TextView {
        if (!first) card.addView(look.divider(), look.dividerParams())
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, look.dp(10), 0, look.dp(10))
            isFocusable = true
        }
        box.addView(look.body(name, dim = true, size = 14f).apply { setPadding(0, 0, 0, look.dp(2)) })
        val value = TextView(this).apply {
            text = "…"
            setTextColor(look.p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        }
        box.addView(value)
        card.addView(box, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        return value
    }

    private fun layout(): LinearLayout {
        val p = look.p
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(look.bar("Node") { finish() }, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(look.dp(16), look.dp(12), look.dp(16), look.dp(32))
        }
        fun control(v: View, lp: LinearLayout.LayoutParams = LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) =
            v.also { controls += it; content.addView(it, lp) }

        lockedNote = look.body(
            "The wallet is locked, so the node's controls and its log are hidden. Go back and unlock the wallet to use them."
        ).apply { visibility = View.GONE }.also { content.addView(it, look.cardParams(bottomDp = 10)) }

        // 1. The height: the block number, or the last known one while the node's API answers nothing
        val heightCard = look.card().also { content.addView(it, look.cardParams()) }
        heightView = TextView(this).apply {
            visibility = View.GONE                          // until the first update: never a lone "Not known" number
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            setTextIsSelectable(true)
        }.also { heightCard.addView(it) }
        heightSub = look.body("blocks on this device", dim = true, size = 14f).apply { visibility = View.GONE }
            .also { heightCard.addView(it) }
        statusLine = look.live("Checking the node…").also { heightCard.addView(it) }

        // 2. The stats
        val statsCard = look.card().apply { setPadding(look.dp(16), look.dp(4), look.dp(16), look.dp(4)) }
            .also { content.addView(it, look.cardParams()) }
        stateValue = stat(statsCard, "State", first = true)
        peersValue = stat(statsCard, "Nodes connected", first = false)
        rateValue = stat(statsCard, "New blocks a minute", first = false)

        // 3. Start or Stop: one of the two shows, as the service is meant to run or not
        val startStop = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        startButton = look.primary("Start").apply {
            contentDescription = "Start the node"
            setOnClickListener { pressStartStop(start = true) }
        }.also { startStop.addView(it, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) }
        stopButton = look.secondary("Stop").apply {
            contentDescription = "Stop the node"
            visibility = View.GONE
            setOnClickListener { pressStartStop(start = false) }
        }.also { startStop.addView(it, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP)) }
        control(startStop, look.cardParams(topDp = 2, bottomDp = 14))

        // 4. Mobile mode lives in the wallet's Settings > Node: this goes back there (WalletActivity opened this screen)
        val mobileCard = look.card().apply { setPadding(look.dp(14), look.dp(2), look.dp(14), look.dp(2)) }
        val mobileRow = look.row {
            setResult(RESULT_OK, Intent().putExtra(RESULT_OPEN, OPEN_MOBILE_MODE))
            finish()
        }.apply { contentDescription = "Mobile mode: lighter on the network, for phones. Opens in the wallet's Settings" }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(TextView(this).apply {
            text = "Mobile mode"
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
        mobileRow.addView(head)
        mobileRow.addView(look.body("Lighter on the network, for phones. Set in the wallet's Settings.", dim = true, size = 14f))
        mobileCard.addView(mobileRow, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        control(mobileCard, look.cardParams())

        // 5. Snapshot: start from a synced node's database, or go back to the previous one
        control(look.section("Snapshot"))
        val snapshotCard = look.card().also { control(it, look.cardParams()) }
        snapshotView = look.body(size = 14f).apply { setTextIsSelectable(true) }.also { snapshotCard.addView(it) }
        snapshotCard.addView(look.secondary("Start from a snapshot").apply {
            setOnClickListener {
                if (NodeService.importRunning) return@setOnClickListener
                guarded {
                    val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*")                                   // Downloads often types a tar as octet-stream
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    @Suppress("DEPRECATION") startActivityForResult(pick, PICK_SNAPSHOT)
                }
            }
        }, look.buttonParams())
        // update() shows it only when there is a previous state, and READ_ONLY hides it there
        revertButton = look.secondary("Go back to the previous state").apply {
            visibility = View.GONE
            setOnClickListener { guarded { confirmRevert() } }
        }.also { snapshotCard.addView(it, look.buttonParams(10)) }

        // 6. The messaging node
        control(look.section("Messaging node"))
        val messagingCard = look.card().also { control(it, look.cardParams()) }
        messagingCard.addView(look.body(
            "Relays network messages, so it uses data. Runs on Wi-Fi unless mobile data is allowed, " +
                "and stops at ${MessagingPolicy.mb(MessagingSettings.DAILY_CAP_BYTES)} a day.",
            dim = true, size = 14f,
        ))
        val prefs = NodeService.messagingPrefs(this)
        messagingSwitch = switchView("Messaging node", prefs.getBoolean("enabled", false)) { setMessaging("enabled", it) }
            .also { messagingCard.addView(it, look.buttonParams(6)) }
        mobileSwitch = switchView("Also use mobile data", prefs.getBoolean("mobile", false)) { setMessaging("mobile", it) }
            .also { messagingCard.addView(it, look.buttonParams(2)) }
        messagingView = look.body(size = 14f).apply { setTextIsSelectable(true) }.also { messagingCard.addView(it) }

        // 7. LEZ reader: rebuilds LEZ balances on this phone from its own node (LezReader.kt)
        control(look.section("LEZ reader"))
        val lezReaderCard = look.card().also { control(it, look.cardParams()) }
        lezReaderCard.addView(look.body(
            "Rebuilds LEZ balances on this phone from your own node. Nothing is sent anywhere.",
            dim = true, size = 14f,
        ))
        lezReaderSwitch = switchView("LEZ reader", NodeService.lezReaderEnabled(this)) { setLezReader(it) }
            .also { lezReaderCard.addView(it, look.buttonParams(6)) }
        lezReaderStatusView = look.body(size = 14f).apply { setTextIsSelectable(true) }
            .also { lezReaderCard.addView(it) }
        lezReaderDiskView = look.body(size = 14f, dim = true).apply { setTextIsSelectable(true) }
            .also { lezReaderCard.addView(it) }
        lezReaderDeleteButton = look.secondary("Delete LEZ reader data").apply {
            visibility = View.GONE
            setOnClickListener { guarded { confirmDeleteLezReaderData() } }
        }.also { lezReaderCard.addView(it, look.buttonParams(10)) }

        // 8. Details, closed: about the node, its process, the last start, the logs, the build
        detailsButton = look.secondary("Details").apply {
            setOnClickListener {
                detailsOpen = !detailsOpen
                detailsBody.visibility = if (detailsOpen) View.VISIBLE else View.GONE
                text = if (detailsOpen) "Hide details" else "Details"
            }
        }.also { content.addView(it, look.buttonParams(4)) }
        detailsBody = look.card().apply { visibility = View.GONE }
            .also { content.addView(it, look.cardParams(topDp = 10)) }
        detailsBody.addView(look.body(
            "This app is Names Wallet. It runs a Logos blockchain node on this phone: version " +
                "${BuildConfig.NODE_VERSION}, built from the node's published source" +
                (when (BuildConfig.NODE_VARIANT) {
                    "api" -> " with one patch that keeps its API private to this app"
                    "gate" -> " with two patches: one keeps its API private to this app, one lets it talk only to the devices you pair"
                    "patched" -> " with this app's patches (a faster restart, its API private to this app)"
                    else -> ""
                }) +
                ". A fresh install " +
                "syncs the chain from its first block, and that cannot finish on a phone: the node's memory grows " +
                "with the chain during the first sync. Start it from a snapshot instead: a tar of a synced node's " +
                "database, made as the project's docs/start-from-a-synced-database.md describes.",
            size = 14f,
        ).apply { setTextIsSelectable(true) })
        detailsBody.addView(look.heading("Process").apply { setPadding(0, look.dp(12), 0, look.dp(2)) })
        processView = look.body(size = 14f).apply { setTextIsSelectable(true) }.also { detailsBody.addView(it) }
        lastStartView = look.body(size = 14f).apply { setTextIsSelectable(true); visibility = View.GONE }
            .also { detailsBody.addView(it) }
        val logHeading = look.heading("Log").apply { setPadding(0, look.dp(12), 0, look.dp(2)) }
        detailsBody.addView(logHeading)
        controls += logHeading
        val logNote = look.body("The last lines. Full log: files/node/output.log", dim = true, size = 13f)
        detailsBody.addView(logNote)
        controls += logNote
        logView = look.body(size = 12f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(look.dp(10), look.dp(8), look.dp(10), look.dp(8))
            background = look.shape(p.field, p.line, 8f)
        }
        detailsBody.addView(logView, look.buttonParams(6))
        controls += logView
        val lezLogHeading = look.heading("LEZ reader log").apply { setPadding(0, look.dp(12), 0, look.dp(2)) }
        detailsBody.addView(lezLogHeading)
        controls += lezLogHeading
        val lezLogNote = look.body("The last 40 lines. Full log: files/lez-reader/indexer.log", dim = true, size = 13f)
        detailsBody.addView(lezLogNote)
        controls += lezLogNote
        lezReaderLogView = look.body(size = 12f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(look.dp(10), look.dp(8), look.dp(10), look.dp(8))
            background = look.shape(p.field, p.line, 8f)
        }
        detailsBody.addView(lezReaderLogView, look.buttonParams(6))
        controls += lezReaderLogView
        detailsBody.addView(look.body(
            "Node binary: ${BuildConfig.NODE_VERSION} (${BuildConfig.NODE_VARIANT}), sha256 ${BuildConfig.NODE_SHA256}\n" +
                "App ${BuildConfig.VERSION_NAME}, wallet ${BuildConfig.WEB_APP_VERSION}. Node API " +
                (if (NodeApi.onSocket) "on its own socket in the app's files (no TCP port)" else "on 127.0.0.1:${NodeFiles.API_PORT}") +
                ", wallet on 127.0.0.1:${WalletServer.PORT}.",
            dim = true, size = 13f,
        ).apply { setTextIsSelectable(true); setPadding(0, look.dp(12), 0, 0) })

        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(content, LinearLayout.LayoutParams(AppLook.MATCH, AppLook.WRAP))
        }, LinearLayout.LayoutParams(AppLook.MATCH, 0, 1f))
        return root
    }

    /** Start or Stop pressed: says so on the button at once, then asks the wallet before doing it. */
    private fun pressStartStop(start: Boolean) {
        if (pending != null) return
        pending = start
        pendingAt = SystemClock.elapsedRealtime()
        renderStartStop()
        guarded(onDenied = { pending = null; renderStartStop() }) {
            if (start) {
                startForegroundService(Intent(this@NodeActivity, NodeService::class.java).setAction(NodeService.ACTION_START))
            } else if (NodeService.active) {
                startService(Intent(this@NodeActivity, NodeService::class.java).setAction(NodeService.ACTION_STOP))
            }
            io.execute { update() }
        }
    }

    /** The Start or Stop button as the service is meant to run (NodeService.active), or "Starting…"/"Stopping…". */
    private fun renderStartStop() {
        val want = pending
        if (want != null && (NodeService.active == want || SystemClock.elapsedRealtime() - pendingAt > PENDING_MS)) pending = null
        val active = NodeService.active
        when (pending) {
            true -> { startButton.visibility = View.VISIBLE; stopButton.visibility = View.GONE; startButton.text = "Starting…"; startButton.isEnabled = false }
            false -> { stopButton.visibility = View.VISIBLE; startButton.visibility = View.GONE; stopButton.text = "Stopping…"; stopButton.isEnabled = false }
            null -> {
                startButton.text = "Start"; startButton.isEnabled = true
                stopButton.text = "Stop"; stopButton.isEnabled = true
                startButton.visibility = if (active) View.GONE else View.VISIBLE
                stopButton.visibility = if (active) View.VISIBLE else View.GONE
            }
        }
    }

    /** Runs on the io thread; posts the result to the screen. */
    private fun update() {
        val pids = NodeProcesses.pids()
        val processText = if (pids.isEmpty()) {
            "Node process: not running (service: ${NodeService.status})"
        } else {
            "Node process: running, " + pids.joinToString { "pid $it, ${NodeProcesses.rssMb(it) ?: "?"} MB" } +
                " (service: ${NodeService.status})"
        }
        val replayLines = try { files.replayInfo.readLines().filter { it.isNotBlank() } } catch (_: Exception) { emptyList() }
        val replay = ReplayInfo.summary(replayLines, BuildConfig.NODE_VARIANT)
        val lastHeight = ReplayInfo.parseLastHeight(
            try { java.io.File(WalletServer.dataDir(this), "node-last-height.json").readText() } catch (_: Exception) { null }
        )
        val rechecking = if (pids.isEmpty()) null else ReplayInfo.recheckingCount(replayLines)
        val waiting = ReplayInfo.waitingStatus(lastHeight, processRunning = pids.isNotEmpty(), wanted = NodeService.active, rechecking = rechecking)
        val info = if (pids.isEmpty()) null else nodeInfo()
        val cards = if (info == null) {
            rate.reset()
            NodeScreenText.waiting(waiting)
        } else {
            info.height?.let { rate.add(SystemClock.elapsedRealtime(), it) }
            NodeScreenText.answering(info.height, info.state, info.peers, rate.perMinute())
        }
        val phase = info?.phase?.let { "\nPhase: $it" } ?: ""
        val lastStart = if (replay.isEmpty()) "" else "Last start:\n" + replay.joinToString("\n")
        val walletText = WalletServer.describe(this)
        val full = gate.screen == NodeGate.Screen.FULL
        val logText = if (full) log.tail(40) else ""             // never the log while locked
        val lezLogText = if (full) lezReaderFiles.tailLog(40) else ""
        val snapshotText = snapshotText()
        val messagingText = messagingText()
        val lezEnabled = NodeService.lezReaderEnabled(this)
        val lezSup = NodeService.lezReader
        val lezSnap = if (lezSup != null) {
            lezSup.snapshot(lezEnabled)
        } else {
            val reason = LezReaderConfig.unavailableReason(
                binaryPresent = LezReaderFiles.binary(applicationInfo.nativeLibraryDir).isFile,
                hasPrivateSocket = NodeApi.onSocket,
                channelId = LezReaderSupervisor.loadProfile(this).lezChannelId,
            )
            val (diskBytes, hasData) = lezReaderDisk.measure()
            LezReaderSnapshot(
                enabled = lezEnabled,
                unavailableReason = reason,
                nodeRunning = pids.isNotEmpty(),
                diskBytes = diskBytes,
                hasData = hasData,
            )
        }
        val lezStatusText = LezReaderStatusText.statusLine(lezSnap)
        val lezDiskText = LezReaderStatusText.diskLine(lezSnap.diskBytes)
        val lezDetailLine = LezReaderStatusText.detailsLine(lezSnap)
        val lezAvailable = lezSnap.unavailableReason == null
        val lezCanDelete = !lezEnabled && !lezSnap.processRunning && lezSnap.hasData
        val previous = files.previousState
        val previousLabel = if (previous.isDirectory && !NodeService.importRunning) {
            "Go back to the previous state (from " +
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(previous.lastModified())) + ")"
        } else null
        main.post {
            if (isFinishing || isDestroyed) return@post
            heightView.text = cards.big
            heightView.visibility = View.VISIBLE
            heightView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (cards.sub != null) 34f else 20f)
            heightSub.visibility = if (cards.sub != null) View.VISIBLE else View.GONE
            statusLine.setPadding(0, look.dp(8), 0, 0)
            cards.sub?.let { heightSub.text = it }
            if (statusLine.text.toString() != cards.status) statusLine.text = cards.status   // (read out only when it changes)
            stateValue.text = cards.state
            peersValue.text = cards.peers
            rateValue.text = cards.rate
            processView.text = processText + phase +
                (if (NodeService.mobileSummary.isEmpty()) "" else "\n" + NodeService.mobileSummary) +
                (if (lezDetailLine == null) "" else "\n" + lezDetailLine) + "\n" + walletText
            lastStartView.text = lastStart
            lastStartView.visibility = if (lastStart.isEmpty()) View.GONE else View.VISIBLE
            val fullNow = gate.screen == NodeGate.Screen.FULL
            logView.text = if (fullNow) logText else ""
            lezReaderLogView.text = if (fullNow) lezLogText else ""
            snapshotView.text = snapshotText
            messagingView.text = messagingText
            syncing = true
            lezReaderSwitch.isEnabled = lezAvailable
            lezReaderSwitch.alpha = if (lezAvailable) 1f else 0.5f
            lezReaderSwitch.isChecked = lezAvailable && lezEnabled
            syncing = false
            lezReaderStatusView.text = lezStatusText
            lezReaderDiskView.text = lezDiskText
            lezReaderDeleteButton.visibility = if (lezCanDelete && fullNow) View.VISIBLE else View.GONE
            revertButton.visibility = if (previousLabel != null && fullNow) View.VISIBLE else View.GONE
            if (previousLabel != null) revertButton.text = previousLabel
            if (fullNow) renderStartStop()
        }
    }

    /** The last import or go-back, and what the node is doing with the state now (from its log). */
    private fun snapshotText(): String {
        val last = try {
            files.importStatus.readText().trim()
        } catch (_: Exception) {
            ""
        }
        val tail = log.tail(400)
        val found = Regex("found (\\d+) stored blocks to replay").findAll(tail).lastOrNull()?.groupValues?.get(1)
        val replayed = Regex("(\\d+) blocks replayed").findAll(tail).lastOrNull()
        val replay = when {
            found == null -> ""
            replayed == null || replayed.range.first < tail.lastIndexOf("found $found stored blocks") -> "\nThe node is replaying $found saved blocks."
            else -> "\nThe node replayed ${replayed.groupValues[1]} saved blocks; its height is above."
        }
        return (if (NodeService.importRunning) "Running: " else "") +
            last.ifEmpty { "No snapshot imported yet. The node's state now: ${if (files.state.isDirectory) "present" else "none"}." } + replay
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != PICK_SNAPSHOT || resultCode != RESULT_OK || uri == null) return
        // the picker may have stayed open past a lock: ask again before offering the import
        guarded { confirmImport(uri) }
    }

    private fun confirmImport(uri: Uri) {
        val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment
        dialog?.dismiss()
        dialog = look.show(AlertDialog.Builder(this)
            .setCustomTitle(look.dialogTitle("Start from this snapshot?"))
            .setMessage(
                "$name\n\nThe node's database is replaced by the one in this file. The node is stopped for the swap " +
                    "and started again. Its keys and settings are not touched, and the current database is kept so you " +
                    "can go back. You trust whoever made the snapshot for the history up to it."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Import") { _, _ ->
                guarded {
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {
                    }
                    startForegroundService(
                        Intent(this, NodeService::class.java).setAction(NodeService.ACTION_IMPORT).setData(uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    )
                    io.execute { update() }
                }
            }
            .create())
    }

    private fun confirmRevert() {
        dialog?.dismiss()
        dialog = look.show(AlertDialog.Builder(this)
            .setCustomTitle(look.dialogTitle("Go back to the previous state?"))
            .setMessage(
                "The node is stopped, its current database and the previous one swap places, and it starts again. " +
                    "You can swap back the same way."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Go back") { _, _ ->
                guarded {
                    startForegroundService(Intent(this, NodeService::class.java).setAction(NodeService.ACTION_REVERT))
                    io.execute { update() }
                }
            }
            .create())
    }

    private fun confirmDeleteLezReaderData() {
        dialog?.dismiss()
        dialog = look.show(AlertDialog.Builder(this)
            .setCustomTitle(look.dialogTitle("Delete LEZ reader data?"))
            .setMessage(
                "This deletes the LEZ index stored on this phone. Turn the reader on again to rebuild it from your node."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                guarded {
                    io.execute {
                        NodeService.lezReader?.stop("data deleted")
                        lezReaderFiles.deleteData()
                        NodeService.lezReader?.invalidateDiskCache()
                        lezReaderDisk.invalidate()
                        update()
                    }
                }
            }
            .create())
    }

    /** What the node's API says: its height, state, phase and peers ("?" when its network info doesn't answer). */
    private class Info(val height: Long?, val state: String?, val phase: String?, val peers: String)

    /** The node's state from its API; null while that answers nothing (then ReplayInfo.waitingStatus shows). */
    private fun nodeInfo(): Info? = try {
        val info = JSONObject(get("/cryptarchia/info"))
        val c = info.optJSONObject("cryptarchia_info") ?: info
        val net = try {
            JSONObject(get("/network/info"))
        } catch (_: Exception) {
            null
        }
        val peers = net?.optJSONArray("connected_peers")?.length()?.toString()
            ?: net?.opt("n_peers")?.toString() ?: "?"
        val h = c.opt("height")
        Info(
            height = (h as? Number)?.toLong() ?: h?.toString()?.toLongOrNull(),
            state = c.opt("state")?.toString(),
            phase = info.opt("phase")?.toString()?.takeIf { it != "null" },
            peers = peers,
        )
    } catch (_: Exception) {
        null
    }

    /** GET on the node's API (its Unix socket with patch 0002, NodeApi); throws when it doesn't answer 200. */
    private fun get(path: String): String {
        val (code, body) = NodeApi.get(files, path, 3000) ?: throw java.io.IOException("no answer")
        if (code != 200) throw java.io.IOException("HTTP $code")
        return body
    }
}
