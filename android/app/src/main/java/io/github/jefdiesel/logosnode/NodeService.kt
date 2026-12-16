package io.github.jefdiesel.logosnode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs the node binary as a child process and keeps it running: restarts it with a backoff when
 * it exits, and stops it cleanly (SIGTERM, then SIGKILL after 20 s) when the user presses Stop.
 */
class NodeService : Service() {

    /** Process-wide local mesh singleton (one MeshController, one PairedDeviceStore, one coalesced sync queue). */
    class MeshRuntime(app: android.content.Context) {
        val appContext: android.content.Context = app.applicationContext
        val nodeFiles = NodeFiles(appContext)
        val nodeLog = NodeLog(nodeFiles.output)
        val meshFiles = MeshFiles(File(appContext.filesDir, "mesh")).apply { mkdirs() }
        val pairedStore = PairedDeviceStore(meshFiles.pairedFile)
        val meshNode = MeshNode(nodeFiles)
        val meshWaku = MeshWaku(MessagingFiles(File(appContext.filesDir, "waku"))) { wakuIdentity(appContext) }
        val keptHotspot = KeptHotspotTracker()
        @Volatile var onNodeRestart: ((String) -> Unit)? = null
        val controller = MeshController(
            modeStore = meshFiles,
            pairedStore = pairedStore,
            node = meshNode,
            waku = meshWaku,
            log = { nodeLog.app(it) },
            onNodeRestartRequired = { reason -> requestNodeRestart(reason) },
            gatewayIpv4 = { MeshWifi.joinedHotspotGatewayIpv4(appContext) },
        )
        @Volatile private var lastSyncAtMs: Long = 0L
        private val syncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "mesh-sync").apply { isDaemon = true }
        }
        val syncCoalescer = MeshSyncCoalescer(
            executor = syncExecutor,
            runSync = { reason ->
                val privateAllowed = MeshWifi.isPrivateMeshAllowed(appContext)
                val st = controller.sync(
                    reason = reason,
                    privateWifiAllowed = privateAllowed,
                    wakuRunning = messaging?.running == true,
                )
                lastSyncAtMs = System.currentTimeMillis()
                meshStatus = st
                publishLive(st)
                discovery.update("sync: $reason")
                st
            },
            onNewRequestWhileRunning = { controller.interruptBackoff() },
            lastState = { controller.state },
        )
        val discovery = MeshDiscovery(
            context = appContext,
            modeStore = meshFiles,
            pairedStore = pairedStore,
            node = meshNode,
            waku = meshWaku,
            isWakuRunning = { messaging?.running == true },
            isDeviceConnected = { d ->
                val st = controller.state
                MeshConnectionCheck.isConnected(
                    nodeId = d.nodeId,
                    wakuId = d.allowedWakuId,
                    connectedNodePeers = st.connectedNodePeers,
                    connectedWakuPeers = st.connectedWakuPeers,
                    requireWaku = messaging?.running == true,
                )
            },
            onPeerFound = { device, reason ->
                nodeLog.app("mesh: $reason")
                controller.noteDiscovered(device.nodeId)
                requestSync(reason)
            },
            log = { nodeLog.app(it) },
        )

        // ---- picking the mesh up again after the app restarts (MeshResume.kt) ----
        val resumeStore = MeshResumeStore(meshFiles.resumeFile)
        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        /** An automatic hotspot start or join is waiting for Android's answer: which one. */
        @Volatile private var resumeInFlight: MeshResumeRecord.Role? = null
        @Volatile private var resumeStartFailed = false
        private val resumeTimeout = Runnable { resumeInFlight = null }

        // ---- "Let nearby phones connect to this one" (Bridge): the host's one switch, owned here, not by a screen ----
        /** Turned on and Android hasn't answered yet. */
        @Volatile private var hostToggleInFlight = false
        /** Why the last turn-on was refused (shown on Connections); cleared when it starts or is turned off. */
        @Volatile var hostToggleError: String? = null
            private set
        val hostToggleStarting: Boolean get() = hostToggleInFlight
        private val hostToggleTimeout = Runnable {
            if (hostToggleInFlight && !MeshWifi.isHostingHotspot) hostToggleError = "Android didn't answer. Try again."
            hostToggleInFlight = false
        }

        init {
            MeshWifi.addStateListener {
                discovery.update("wifi state changed")
            }
            MeshWifi.addEventListener { ev ->
                when (ev) {
                    MeshWifi.WifiEvent.HotspotStopped -> {
                        keptHotspot.clear(hosted = true, joined = false)
                        discovery.update("hotspot stopped")
                    }
                    MeshWifi.WifiEvent.JoinLost -> {
                        val wasKept = keptHotspot.isKept(hosted = false)
                        keptHotspot.clear(hosted = false, joined = true)
                        discovery.update("joined hotspot lost")
                        // the kept hotspot went away without the person leaving it (leaving forgets the record first):
                        // try the saved details once more (the host may just have been out of reach)
                        if (wasKept) mainHandler.postDelayed({ resumeIfNeeded("joined hotspot lost") }, 5_000)
                    }
                    is MeshWifi.WifiEvent.HotspotReady -> {
                        // every hotspot start is the runtime's now (the switch or a resume; Connect to a phone never
                        // starts one): keep whatever came up
                        keepHostedNetwork()
                        discovery.update("hotspot ready")
                        if (resumeInFlight == MeshResumeRecord.Role.HOST) {
                            resumeDone()
                            keptHotspot.adopt(hosted = true, joined = false)
                            resumeStore.read()?.let { saveResume(MeshResumePlan.afterHotspotRestarted(it, System.currentTimeMillis())) }
                            nodeLog.app("mesh: hotspot started again after a restart (it has a new name: the other phone scans once)")
                            requestSync("hotspot started again")
                        }
                        if (hostToggleInFlight) {
                            hostToggleDone()
                            nodeLog.app("mesh: nearby phones can connect (hotspot started)")
                            requestSync("nearby phones can connect")
                        }
                    }
                    is MeshWifi.WifiEvent.HotspotError -> {
                        if (resumeInFlight == MeshResumeRecord.Role.HOST) {
                            resumeDone()
                            resumeStartFailed = true
                            nodeLog.app("mesh: couldn't start the hotspot again by itself: ${ev.message}")
                        }
                        if (hostToggleInFlight) {
                            hostToggleDone()
                            hostToggleError = ev.message
                            nodeLog.app("mesh: couldn't let nearby phones connect: ${ev.message}")
                        }
                    }
                    is MeshWifi.WifiEvent.JoinReady -> {
                        discovery.update("joined hotspot ready")
                        if (resumeInFlight == MeshResumeRecord.Role.JOINER) {
                            val rec = resumeStore.read()
                            if (rec?.wifi?.ssid == ev.wifi.ssid) {
                                resumeDone()
                                keptHotspot.adopt(hosted = false, joined = true)
                                nodeLog.app("mesh: joined the paired phone's hotspot again after a restart")
                                requestSync("joined hotspot again")
                            }
                        }
                    }
                    is MeshWifi.WifiEvent.JoinError -> if (resumeInFlight == MeshResumeRecord.Role.JOINER) {
                        resumeDone()
                        resumeStore.read()?.let { saveResume(MeshResumePlan.afterJoinFailed(it)) }
                        nodeLog.app("mesh: the saved hotspot didn't answer (its phone restarted it with a new name): a new scan is needed")
                        requestSync("saved hotspot gone")
                    }
                    else -> {}
                }
            }
        }

        private fun resumeDone() {
            resumeInFlight = null
            mainHandler.removeCallbacks(resumeTimeout)
        }

        private fun hostToggleDone() {
            hostToggleInFlight = false
            mainHandler.removeCallbacks(hostToggleTimeout)
        }

        /**
         * "Let nearby phones connect to this one": on starts this phone's hotspot and keeps it (past any screen, picked up
         * again after a restart, released after 30 min with no paired phone connected); off stops it and forgets it. The
         * answer comes as MeshWifi events; the switch reads [MeshWifi.isHostingHotspot], [hostToggleStarting] and
         * [hostToggleError]. The caller checked the hotspot permission.
         */
        fun letNearbyPhonesConnect(on: Boolean) {
            hostToggleError = null
            // set at once, so a screen reading [hostToggleStarting] right after the call already sees it
            if (on && !MeshWifi.isHostingHotspot) hostToggleInFlight = true
            mainHandler.post {
                if (on) {
                    if (MeshWifi.isHostingHotspot) {
                        hostToggleDone()
                        keepHostedNetwork()
                        return@post
                    }
                    mainHandler.removeCallbacks(hostToggleTimeout)
                    mainHandler.postDelayed(hostToggleTimeout, 60_000)
                    // a start after a restart is already waiting for Android: its answer settles the switch too
                    if (resumeInFlight == MeshResumeRecord.Role.HOST) return@post
                    nodeLog.app("mesh: letting nearby phones connect (starting the hotspot)")
                    MeshWifi.startHotspot(appContext)
                } else {
                    hostToggleDone()
                    if (resumeInFlight == MeshResumeRecord.Role.HOST) resumeDone()
                    forgetResume("nearby phones turned off by the person")
                    keptHotspot.clear(hosted = true, joined = false)
                    MeshWifi.cancelPendingHotspot()                 // stops it, or a start Android hasn't answered
                    nodeLog.app("mesh: nearby phones can no longer connect (hotspot stopped)")
                    requestSync("nearby phones turned off")
                }
            }
        }

        /** The hotspot is this phone's to keep: kept by the runtime, and remembered for a restart (no phone named yet). */
        private fun keepHostedNetwork() {
            keptHotspot.adopt(hosted = true, joined = false)
            if (resumeStore.read()?.role != MeshResumeRecord.Role.HOST) {
                saveResume(MeshResumeRecord(MeshResumeRecord.Role.HOST, peer = "", wifi = null, atMs = System.currentTimeMillis()))
            }
            resumeStartFailed = false
        }

        private fun saveResume(rec: MeshResumeRecord) {
            try { resumeStore.write(rec) } catch (e: Exception) { nodeLog.app("mesh: couldn't save the resume record: ${e.javaClass.simpleName}") }
        }

        /**
         * After a connection that kept a network (this phone's or the other's): remember it, so a restart of the app picks it up again. [peer]: the other
         * phone's name for the one line on screen. Never logs the hotspot's details.
         */
        fun rememberForResume(hosted: Boolean, peer: String, peerNode: String? = null) {
            val rec = MeshResumePlan.afterPairing(hosted, if (hosted) null else MeshWifi.joinedWifi, peer, System.currentTimeMillis(), peerNode) ?: return
            resumeStartFailed = false
            saveResume(rec)
        }

        /** The person stopped or left the hotspot, stopped the node, or chose Online: nothing to pick up again. */
        fun forgetResume(reason: String) {
            if (resumeStore.read() != null) nodeLog.app("mesh: not resuming the hotspot after a restart ($reason)")
            resumeStore.clear()
            resumeStartFailed = false
        }

        /**
         * Starts the hotspot again (host) or joins the saved one again (joiner) when the record says so and nothing is
         * up yet. Called when the node's service starts and when the app or Connections comes to the front, so a
         * start Android refused in the background is tried again then. Idempotent.
         */
        fun resumeIfNeeded(reason: String) {
            mainHandler.post {
                val rec = resumeStore.read()
                val action = MeshResumePlan.decide(
                    mode = meshFiles.readMode(),
                    record = rec,
                    hosting = MeshWifi.isHostingHotspot,
                    joined = MeshWifi.isJoinedHotspot,
                    hasHotspotPermission = MeshWifi.hasHotspotPermission(appContext),
                    inFlight = resumeInFlight != null,
                )
                when (action) {
                    MeshResumePlan.Action.None -> {}
                    MeshResumePlan.Action.Forget -> forgetResume("Online")
                    MeshResumePlan.Action.StartHotspot -> {
                        resumeInFlight = MeshResumeRecord.Role.HOST
                        resumeStartFailed = false
                        mainHandler.postDelayed(resumeTimeout, 60_000)
                        nodeLog.app("mesh: starting the hotspot again ($reason)")
                        MeshWifi.startHotspot(appContext)
                    }
                    is MeshResumePlan.Action.Join -> {
                        resumeInFlight = MeshResumeRecord.Role.JOINER
                        mainHandler.postDelayed(resumeTimeout, 60_000)
                        nodeLog.app("mesh: joining the paired phone's hotspot again ($reason)")
                        MeshWifi.joinHotspot(appContext, action.wifi, resumeRecordNamed()?.peer)
                    }
                }
            }
        }

        private fun peerConnected(st: MeshSyncState): Boolean = pairedStore.list().any { d ->
            d.nodeId in st.connectedNodePeers || (d.allowedWakuId?.let { it in st.connectedWakuPeers } == true)
        }

        /** The resume record with the other phone's current name (a rename after pairing shows at once). */
        fun resumeRecordNamed(): MeshResumeRecord? = resumeStore.read()?.let { MeshResumePlan.named(it, pairedStore.list()) }

        /** The one line about what is left after a restart, or null (Connections). */
        fun resumeLine(st: MeshSyncState): String? = MeshResumePlan.line(
            record = resumeRecordNamed(),
            mode = meshFiles.readMode(),
            hosting = MeshWifi.isHostingHotspot,
            joined = MeshWifi.isJoinedHotspot,
            peerConnected = peerConnected(st),
            hasHotspotPermission = MeshWifi.hasHotspotPermission(appContext),
            startFailed = resumeStartFailed,
            inFlight = resumeInFlight != null,
        )

        /** Which paired devices are connected now, for the wallet's Settings line (files/mesh/live.json). */
        fun publishLive(st: MeshSyncState) {
            MeshLive.write(meshFiles.liveFile, st, pairedStore.list(), System.currentTimeMillis())
            // the other phone scanned the restarted hotspot's new code and is back: the restart note is done
            val rec = resumeStore.read()
            if (rec != null && rec.restarted && peerConnected(st)) saveResume(rec.copy(restarted = false))
        }

        /** Plain one-line note for Connections when a paired phone was just found on this network, or null. */
        fun discoveryLine(st: MeshSyncState): String? = discovery.foundLine(pairedStore.list(), st)

        /** Re-reads the connected peers and publishes them (the node's service, once a minute in a mesh mode). */
        fun refreshLive() {
            val st = controller.refreshConnected(messaging?.running == true)
            meshStatus = st
            publishLive(st)
        }

        /**
         * Slow 60 s retry through the existing coalesced sync queue while a dialing mesh mode is on,
         * private mesh is allowed, and a paired device isn't connected yet.
         */
        fun maybeSlowRetry(nowMs: Long = System.currentTimeMillis()) {
            val mode = meshFiles.readMode()
            val privateAllowed = MeshWifi.isPrivateMeshAllowed(appContext)
            discovery.update("periodic check")
            val st = controller.state
            val devices = pairedStore.list()
            val wakuUp = messaging?.running == true
            if (!MeshDiscoveryLogic.shouldSlowRetry(
                    mode = mode,
                    privateMeshAllowed = privateAllowed,
                    devices = devices,
                    connectedNodePeers = st.connectedNodePeers,
                    connectedWakuPeers = st.connectedWakuPeers,
                    wakuRunning = wakuUp,
                )
            ) return
            if (nowMs - lastSyncAtMs < MeshDiscoveryLogic.RETRY_INTERVAL_MS - 5_000L) return
            requestSync("retry paired devices")
        }

        fun log(message: String) = nodeLog.app(message)

        fun requestNodeRestart(reason: String) {
            val cb = onNodeRestart
            if (cb != null) {
                cb(reason)
            } else if (active) {
                try {
                    appContext.startForegroundService(
                        Intent(appContext, NodeService::class.java)
                            .setAction(ACTION_MESH_SYNC)
                            .putExtra("reason", reason)
                            .putExtra("restart_node", true)
                    )
                } catch (e: Exception) {
                    nodeLog.app("mesh ($reason): could not ask service to restart node: $e")
                }
            }
        }

        fun adoptPairingNetwork(hosted: Boolean, joined: Boolean, peer: String = "", peerNode: String? = null) {
            keptHotspot.adopt(hosted = hosted, joined = joined)
            if (hosted || joined) {
                nodeLog.app("mesh: keeping pairing network (hosted=$hosted, joined=$joined; idle limit 30 min)")
                rememberForResume(hosted = hosted, peer = peer, peerNode = peerNode)
            }
        }

        fun clearKeptPairingNetwork(hosted: Boolean = true, joined: Boolean = true) {
            keptHotspot.clear(hosted = hosted, joined = joined)
        }

        fun releaseKeptPairingNetworks(reason: String) {
            applyReleaseAction(keptHotspot.releaseAll(), reason)
        }

        fun checkKeptHotspotIdle(nowMs: Long = System.currentTimeMillis()) {
            if (!keptHotspot.hasKeptNetwork) return
            val st = controller.refreshConnected(messaging?.running == true)
            meshStatus = st
            publishLive(st)
            val paired = pairedStore.list()
            val hasConnected = paired.any { d ->
                val w = d.allowedWakuId
                d.nodeId in st.connectedNodePeers || (w != null && w in st.connectedWakuPeers)
            }
            val action = keptHotspot.checkIdle(hasConnected, nowMs)
            if (action.any) {
                forgetResume("30 min with no paired phone connected")
                applyReleaseAction(action, "30 min with no paired peer connected")
            }
        }

        private fun applyReleaseAction(action: KeptHotspotTracker.ReleaseAction, reason: String) {
            if (!action.any) return
            if (action.stopHotspot) MeshWifi.stopHotspot()
            if (action.leaveHotspot) MeshWifi.leaveHotspot(appContext)
            nodeLog.app("mesh: released kept pairing network ($reason)")
            requestSync("hotspot released: $reason")
        }

        fun requestSync(reason: String, onDone: ((MeshSyncState) -> Unit)? = null) {
            syncCoalescer.request(reason, onDone)
        }

        /** Runs a coalesced sync and waits for its result (call off the main thread). */
        fun requestSyncBlocking(reason: String): MeshSyncState {
            val latch = java.util.concurrent.CountDownLatch(1)
            val out = java.util.concurrent.atomic.AtomicReference(controller.state)
            requestSync(reason) { st ->
                out.set(st)
                latch.countDown()
            }
            try {
                latch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return out.get()
        }
    }

    companion object {
        /** The signers' file names in the app's native library folder (lez-versions.json `signer.lib`). */
        private val SIGNER_LIB = Regex("/libnames0[0-9]*\\.so$")

        /** The TCP guard counts strikes from the node's "Running chain" line, or after this long without it. */
        const val SERVICES_START_LIMIT_MS = 10 * 60_000L
        const val ACTION_START = "io.github.jefdiesel.logosnode.START"
        const val ACTION_STOP = "io.github.jefdiesel.logosnode.STOP"
        /** Start the node from a snapshot: the intent's data is the tar's content URI (from the file picker). */
        const val ACTION_IMPORT = "io.github.jefdiesel.logosnode.IMPORT"
        /** Swap the node's state with state.previous. */
        const val ACTION_REVERT = "io.github.jefdiesel.logosnode.REVERT"
        /** Debug builds only: the import, against files/scratch-import, never the node's own state. */
        const val ACTION_TEST_IMPORT = "io.github.jefdiesel.logosnode.TEST_IMPORT"
        private const val CHANNEL = "node"
        private const val NOTIFICATION_ID = 1

        /** For the screen: is the service up, and what is it doing. */
        @Volatile var active = false
        @Volatile var status = "stopped"
        /** A snapshot import or a go-back is running in this process. */
        @Volatile var importRunning = false

        /** The messaging node switches changed (or the screen wants them re-checked). */
        const val ACTION_MESSAGING = "io.github.jefdiesel.logosnode.MESSAGING"
        /** The messaging node, for the Node screen; null while the service isn't running. */
        @Volatile var messaging: MessagingSupervisor? = null
        @Volatile var messagingBlocker: String? = "off"
        @Volatile var messagingUsage: DataUsage? = null

        fun messagingPrefs(context: android.content.Context) =
            context.getSharedPreferences("messaging", android.content.Context.MODE_PRIVATE)

        /** The local LEZ reader switch changed (or the screen wants it re-checked). */
        const val ACTION_LEZ_READER = "io.github.jefdiesel.logosnode.LEZ_READER"
        /** The local LEZ reader supervisor, for the Node screen; null until first configured. */
        @Volatile var lezReader: LezReaderSupervisor? = null

        fun lezReaderPrefs(context: android.content.Context) =
            context.getSharedPreferences(LezReaderSettings.PREFS_NAME, android.content.Context.MODE_PRIVATE)

        fun lezReaderEnabled(context: android.content.Context): Boolean =
            lezReaderPrefs(context).getBoolean(LezReaderSettings.PREF_ENABLED, false)

        /**
         * Mobile mode (android/BATTERY.md): --es mode on|off sets it (the wallet page's Settings > Node does the
         * same), --ez restart true is "Restart node now" (refused while the wallet is busy), and --ez reset true
         * clears the counters (files/node/battery-stats.txt) at the next minute, for a new measurement.
         */
        const val ACTION_MOBILE_MODE = "io.github.jefdiesel.logosnode.MOBILE_MODE"
        /** One line for the Node screen: the setting and what it does now. */
        @Volatile var mobileSummary = ""

        /** Kept by this (the main) process only; the wallet page reads files/node/mobile-state.json. */
        fun mobileMode(context: android.content.Context): MobileMode =
            MobileMode.parse(context.getSharedPreferences("battery", android.content.Context.MODE_PRIVATE).getString("mode", null))
                ?: MobileMode.DEFAULT

        /** Local mesh: re-apply peer gates to both nodes and dial paired devices (Mesh only / Bridge). */
        const val ACTION_MESH_SYNC = "io.github.jefdiesel.logosnode.MESH_SYNC"
        @Volatile var meshStatus: MeshSyncState = MeshSyncState()
        /** Shown on Connections when a mesh mode node restart is deferred while the wallet is busy. */
        @Volatile var meshRestartMessage: String? = null
        /** Network handle the currently running blockchain node process was launched with (null if unbound or stopped). */
        @Volatile var nodeBoundHandle: Long? = null
        /** Network handle the currently running messaging runner process was launched with (null if unbound or stopped). */
        @Volatile var wakuBoundHandle: Long? = null

        fun hasMeshBindLib(context: android.content.Context): Boolean =
            File(context.applicationInfo.nativeLibraryDir, MeshBindEnv.LIB_NAME).isFile

        /** Whether the messaging runner is running or expected to run once joined to an unmetered peer hotspot. */
        fun wakuExpectedOnHotspot(context: android.content.Context): Boolean {
            if (messaging?.running == true) return true
            if (!messagingPrefs(context).getBoolean("enabled", false)) return false
            return messagingUsage?.capReached() != true
        }

        private val meshLock = Object()
        @Volatile private var meshRuntimeInstance: MeshRuntime? = null

        fun mesh(context: android.content.Context): MeshRuntime =
            meshRuntimeInstance ?: synchronized(meshLock) {
                meshRuntimeInstance ?: MeshRuntime(context.applicationContext).also {
                    meshRuntimeInstance = it
                    meshStatus = it.controller.state
                }
            }

        fun requestMeshSync(
            context: android.content.Context,
            reason: String,
            onDone: ((MeshSyncState) -> Unit)? = null,
        ) {
            mesh(context).requestSync(reason, onDone)
        }

        fun meshFiles(context: android.content.Context): MeshFiles = mesh(context).meshFiles
        fun pairedStore(context: android.content.Context): PairedDeviceStore = mesh(context).pairedStore

        /** Waku's own peer id and multiaddrs from the live supervisor or its startup log. */
        fun wakuIdentity(context: android.content.Context): WakuIdentity? {
            val s = messaging?.status
            if (s != null && !s.peerId.isNullOrBlank()) {
                return WakuIdentity(s.peerId, s.multiaddrs)
            }
            return try {
                val logFile = MessagingFiles(File(context.filesDir, "waku")).output
                if (!logFile.isFile) return null
                var parsed = MessagingStatus()
                logFile.readLines().takeLast(200).forEach { parsed = RunnerLines.apply(parsed, it) }
                parsed.peerId?.let { WakuIdentity(it, parsed.multiaddrs) }
            } catch (_: Exception) {
                null
            }
        }
    }

    // ---- local mesh: peer gate and dialing for both nodes (MeshController.kt) ----

    private lateinit var meshRuntime: MeshRuntime
    private var meshNetworkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastMeshOnWifi: Boolean? = null
    @Volatile private var nodeGateRetryThread: Thread? = null
    @Volatile private var wakuGateRetryThread: Thread? = null
    private val meshRestartTracker = MeshNodeRestartTracker()
    @Volatile private var startingMeshMode: MeshMode = MeshMode.DEFAULT
    private var meshRestartCallback: ((String) -> Unit)? = null
    @Volatile private var lastObservedBindHandle: Long? = null
    private var meshHandleListener: ((Long?) -> Unit)? = null
    private val meshRestartRetry = Runnable {
        if (!serviceDestroyed) {
            batteryWork.execute {
                retryMeshNodeRestart()
                main.post { stopIfIdle() }
            }
        }
    }

    @Volatile private var serviceDestroyed = false

    private fun setUpMesh() {
        meshStatus = meshRuntime.controller.state
        meshRestartMessage = null
        val cb: (String) -> Unit = { reason ->
            if (!serviceDestroyed) {
                batteryWork.execute {
                    restartNodeForMesh(reason)
                    main.post { stopIfIdle() }
                }
            }
        }
        meshRestartCallback = cb
        meshRuntime.onNodeRestart = cb
        lastObservedBindHandle = effectiveBindHandle()
        val handleListener: (Long?) -> Unit = { rawHandle ->
            if (!serviceDestroyed) {
                onJoinedNetworkHandleChanged(rawHandle)
            }
        }
        meshHandleListener = handleListener
        MeshWifi.addNetworkHandleListener(handleListener)
        watchMeshNetwork()
        meshRuntime.discovery.setServiceActive(true, "service started")
    }

    private fun effectiveBindHandle(raw: Long? = MeshWifi.joinedNetworkHandle): Long? =
        if (raw != null && raw != 0L && hasMeshBindLib(this)) raw else null

    private fun onJoinedNetworkHandleChanged(rawHandle: Long?) {
        val effective = effectiveBindHandle(rawHandle)
        val prev = lastObservedBindHandle
        if (rawHandle != null && rawHandle != 0L && effective == null) {
            log.app("mesh: joined hotspot network handle ${java.lang.Long.toUnsignedString(rawHandle)}, but ${MeshBindEnv.LIB_NAME} is missing in ${applicationInfo.nativeLibraryDir}")
        }
        if (effective == prev) {
            // Re-evaluate messaging in case joinedHotspot changed the metered policy even without libmeshbind.so.
            if (messagingEnabled() || messagingRunning()) evaluateMessaging()
            return
        }
        lastObservedBindHandle = effective
        val prevStr = prev?.let { java.lang.Long.toUnsignedString(it) } ?: "none"
        val nextStr = effective?.let { java.lang.Long.toUnsignedString(it) } ?: "none"
        log.app("mesh: joined hotspot network handle changed ($prevStr -> $nextStr)")
        batteryWork.execute {
            restartNodeForMesh(MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED)
            main.post { stopIfIdle() }
        }
        updateMessagingForBindingChange()
    }

    private fun syncMeshAsync(reason: String, onDone: (() -> Unit)? = null) {
        meshRuntime.requestSync(reason) { onDone?.invoke() }
    }

    private fun scheduleMeshRestartRetry() {
        main.removeCallbacks(meshRestartRetry)
        main.postDelayed(meshRestartRetry, MeshNodeRestartTracker.RETRY_INTERVAL_MS)
    }

    private fun cancelMeshRestartRetry() {
        main.removeCallbacks(meshRestartRetry)
    }

    private fun retryMeshNodeRestart() {
        val reason = meshRestartTracker.pendingBusyReason ?: return
        restartNodeForMesh(reason)
    }

    /** Once [p] has started, checks whether mesh mode or network binding changed during startup. */
    private fun checkMeshRestartAfterStart(p: Process) {
        batteryWork.execute {
            if (p.isAlive && process === p) {
                val reason = meshRestartTracker.consumePostStartReason(
                    meshRuntime.meshFiles.readMode(),
                    effectiveBindHandle(),
                )
                if (reason != null) {
                    restartNodeForMesh(reason)
                }
            }
        }
    }

    /**
     * Restarts the running blockchain node using the planned-restart path so it reloads user_config.yaml
     * or picks up a changed joined-hotspot network binding.
     * Defers while the node is starting (restarts once up if mode or binding still differs) or while the
     * wallet is busy (keeps the mode saved, shows the reason on Connections, and retries every 30 s).
     */
    private fun restartNodeForMesh(reason: String) {
        val p = process
        val processRunning = p != null && p.isAlive
        val nodeStarting = !processRunning && supervisor?.isAlive == true
        val blocked = hold || importRunning || stopping || stopRequested || serviceDestroyed
        val currentMode = meshRuntime.meshFiles.readMode()
        val currentBind = effectiveBindHandle()
        val action = meshRestartTracker.requestRestart(
            reason = reason,
            processRunning = processRunning,
            nodeStarting = nodeStarting,
            blockedByLifecycle = blocked,
            currentMode = currentMode,
            walletBusyReason = { walletBusy(System.currentTimeMillis()) },
            currentBindHandle = currentBind,
        )
        meshRestartMessage = meshRestartTracker.message
        when (action) {
            is MeshNodeRestartTracker.Action.RestartNow -> {
                cancelMeshRestartRetry()
                val why = if (action.reason == MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED) {
                    val h = currentBind?.let { java.lang.Long.toUnsignedString(it) } ?: "none"
                    "restarting the node for network binding (handle $h)"
                } else {
                    "restarting the node to read the updated config"
                }
                log.app("mesh (${action.reason}): $why")
                plannedRestart = "mesh (${action.reason})"
                killNode()
            }
            is MeshNodeRestartTracker.Action.DeferredUntilStarted -> {
                cancelMeshRestartRetry()
                log.app("mesh (${action.reason}): node is starting; will restart once it is up if mode or binding still differs")
            }
            is MeshNodeRestartTracker.Action.DeferredWalletBusy -> {
                log.app("mesh (${action.reason}): not restarting now: ${action.busyReason} (retrying in ${MeshNodeRestartTracker.RETRY_INTERVAL_MS / 1000} s)")
                scheduleMeshRestartRetry()
            }
            is MeshNodeRestartTracker.Action.Skip -> {
                cancelMeshRestartRetry()
                log.app("mesh ($reason): skipping node restart (${action.why})")
            }
        }
    }

    /** Retries the runtime peer-gate POST after node start until applied/unsupported or the node exits. */
    private fun applyMeshAfterNodeStart(p: Process) {
        nodeGateRetryThread?.interrupt()
        nodeGateRetryThread = thread(name = "mesh-node-start", isDaemon = true) {
            try {
                val started = System.currentTimeMillis()
                var failedAttempts = 0
                while (p.isAlive && !stopRequested && !serviceDestroyed) {
                    if (NodeApi.get(files, MeshNode.PATH_NETWORK_INFO, 2000) != null) {
                        val st = meshRuntime.requestSyncBlocking("node started")
                        if (st.nodeGateApplied || !st.nodeGateSupported) return@thread
                        if (st.nodeGateFailed) failedAttempts++ else failedAttempts = 0
                    }
                    val delayMs = MeshGateRetry.nextDelayMs(System.currentTimeMillis() - started, failedAttempts)
                    Thread.sleep(delayMs)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
        }
    }

    /** Retries the runtime peer-gate POST after Waku start until applied/unsupported or the runner exits. */
    private fun applyMeshAfterWakuStart(mf: MessagingFiles, p: Process) {
        wakuGateRetryThread?.interrupt()
        wakuGateRetryThread = thread(name = "mesh-waku-start", isDaemon = true) {
            try {
                val started = System.currentTimeMillis()
                var failedAttempts = 0
                // Follow the messaging process's own lifetime, independent of blockchain node Stop.
                while (p.isAlive && messagingRunning() && !serviceDestroyed) {
                    if (NodeApi.getUnix(mf.apiSocket, "/health", 2000) != null) {
                        val st = meshRuntime.requestSyncBlocking("messaging started")
                        if (st.wakuGateApplied || !st.wakuGateSupported) return@thread
                        if (st.wakuGateFailed) failedAttempts++ else failedAttempts = 0
                    }
                    val delayMs = MeshGateRetry.nextDelayMs(System.currentTimeMillis() - started, failedAttempts)
                    Thread.sleep(delayMs)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
        }
    }

    private fun watchMeshNetwork() {
        if (meshNetworkCallback != null) return
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                MeshWifi.onDefaultNetworkAvailable(network)
                syncMeshAsync("network available")
            }

            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                val onWifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                MeshWifi.onDefaultCapabilitiesChanged(network, onWifi)
                if (onWifi != lastMeshOnWifi) {
                    lastMeshOnWifi = onWifi
                    syncMeshAsync("network changed")
                }
            }

            override fun onLost(network: android.net.Network) {
                lastMeshOnWifi = false
                MeshWifi.onDefaultNetworkLost(network)
                syncMeshAsync("network lost")
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            meshNetworkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unwatchMeshNetwork() {
        val cb = meshNetworkCallback ?: return
        meshNetworkCallback = null
        try {
            getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    // ---- mobile mode: the node's profile, applied at each node start (Battery.kt, BATTERY.md) ----

    private val batteryWork = java.util.concurrent.Executors.newSingleThreadExecutor()
    private lateinit var stats: BatteryStats
    @Volatile private var lightFailed = false
    @Volatile private var lightQuickExits = 0
    @Volatile private var lastCheckedLight: String? = null
    /** The profile of the node process now running (null when none runs), and the one the next start uses. */
    @Volatile private var runningProfile: NodeProfile? = null
    @Volatile private var startingProfile = NodeProfile.FULL
    @Volatile private var nodeStartedAt = 0L
    /** Set when the service stops the node for "Restart node now": no crash backoff then. */
    @Volatile private var plannedRestart: String? = null
    /** The answer to the last "Restart node now", for the page. */
    @Volatile private var restartAnswer = ""
    private val nodeLines = java.util.concurrent.atomic.AtomicLong()
    private val nodeBytes = java.util.concurrent.atomic.AtomicLong()

    /** For the counters only: is the phone plugged in, is the network unmetered (null: unknown). */
    private fun stickyPlugged(): Boolean? = try {
        registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it > 0 }
    } catch (_: Exception) {
        null
    }

    private fun unmeteredNow(): Boolean? =
        if (MeshWifi.isJoinedHotspot) true
        else try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (_: Exception) {
            null
        }

    private fun readOrNull(f: File): String? = try { if (f.isFile) f.readText() else null } catch (_: Exception) { null }

    /** A `names` signer (one per LEZ version: libnames04.so, libnames040.so, … per app/lez-versions.json) runs while a change is made. */
    private fun namesRunning(): Boolean =
        File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().any { dir ->
            try {
                val cmd = File(dir, "cmdline").readText().substringBefore('\u0000')
                SIGNER_LIB.containsMatchIn(cmd)
            } catch (_: Exception) { false }
        }

    private fun walletBusy(now: Long): String? {
        val w = WalletServer.dataDir(this)
        return WalletBusy.reason(readOrNull(File(w, "wallet-history.json")), namesRunning(), now)
    }

    /** GET on the node's API (its Unix socket with patch 0002, NodeApi), parsed; null when it doesn't answer. */
    private fun nodeJson(path: String): org.json.JSONObject? = NodeApi.json(files, path)

    private fun chainInfo(): org.json.JSONObject? = nodeJson("/cryptarchia/info")?.let { it.optJSONObject("cryptarchia_info") ?: it }

    /** When the node was first seen Online with no other state seen since (0: not Online now). */
    @Volatile private var onlineSince = 0L

    private fun noteState(state: String?, now: Long) {
        if (state == "Online") { if (onlineSince == 0L) onlineSince = now } else onlineSince = 0L
    }

    /** How long the node has been seen Online without a break, reading it now (-1: not Online). */
    private fun onlineFor(now: Long): Long {
        noteState(chainInfo()?.optString("state"), now)
        return if (onlineSince == 0L) -1L else now - onlineSince
    }

    /** The profile the setting asks for now. */
    private fun wantedProfile() = MobilePolicy.profile(mobileMode(this), lightFailed)

    /** "Restart node now", on the batteryWork thread: restarts the node on the new setting, or says why not. */
    private fun restartNow() {
        val now = System.currentTimeMillis()
        val running = process != null && runningProfile != null
        val pending = running && runningProfile != wantedProfile()
        val busy = if (running && pending) walletBusy(now) else null
        val onlineMs = if (running && pending && busy == null) onlineFor(now) else -1L
        val no = RestartNow.refusal(running, hold || importRunning || stopping || stopRequested, pending, busy, onlineMs)
        if (no != null) {
            restartAnswer = no
            log.app("mobile mode: restart refused: $no")
        } else {
            restartAnswer = "Restarting the node on the new setting; it is back online in about a minute."
            stats.add("restarts_user", 1)
            log.app("mobile mode: restarting the node on the ${wantedProfile().key} profile, as asked")
            plannedRestart = "mobile mode (asked for)"
            killNode()
        }
        publishMobileState()
    }

    /** files/node/mobile-state.json for the wallet page, and the Node screen's line. */
    private fun publishMobileState() {
        val mode = mobileMode(this)
        val running = runningProfile
        val wanted = wantedProfile()
        val pending = running != null && running != wanted
        val now = when {
            running == null -> "The node isn't running; it uses this setting when it starts."
            pending -> "The node runs the ${if (running == NodeProfile.LIGHT) "lighter" else "full"} profile. Applies the next time the node starts."
            else -> "The node runs the ${if (running == NodeProfile.LIGHT) "lighter" else "full"} profile (${MobilePolicy.why(mode, lightFailed)})."
        }
        mobileSummary = "Mobile mode: ${mode.key}. $now"
        try {
            val o = org.json.JSONObject().put("mode", mode.key).put("profile", running?.key ?: "")
                .put("pending", pending).put("now", now).put("restart", restartAnswer)
            files.mobileState.writeText(o.toString())
        } catch (_: Exception) {}
    }

    // ---- the counters (BatteryStats), once a minute from the monitor thread ----

    @Volatile private var resetRequested = false
    private var lastTickAt = 0L
    private val prevTicks = HashMap<Int, Long>()
    private var prevUid: Pair<Long, Long>? = null
    private var prevWaku: Pair<Long, Long>? = null
    private var prevLines = 0L
    private var prevBytes = 0L

    private fun cpuMs(pids: List<Int>, hz: Long): Long {
        var ms = 0L
        for (pid in pids) {
            val t = ProcCpu.ticksOf(pid) ?: continue
            val d = t - (prevTicks[pid] ?: 0L)
            prevTicks[pid] = t
            if (d > 0) ms += d * 1000 / hz
        }
        return ms
    }

    private fun statsTick() {
        try {
            val now = System.currentTimeMillis()
            val plugged = stickyPlugged(); val unmetered = unmeteredNow()
            val p = runningProfile?.key ?: "stopped"
            if (lastTickAt > 0) stats.add("seconds_$p", minOf(now - lastTickAt, 5 * 60_000L) / 1000)
            lastTickAt = now
            val hz = try { android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK).takeIf { it > 0 } ?: 100L } catch (_: Exception) { 100L }
            val live = (NodeProcesses.pids() + runnerPids() + android.os.Process.myPid()).toSet()
            prevTicks.keys.retainAll(live)
            val nodeCpu = cpuMs(NodeProcesses.pids(), hz)
            val wakuCpu = cpuMs(runnerPids(), hz)
            stats.add("node_cpu_ms_$p", nodeCpu)
            stats.add("waku_cpu_ms_$p", wakuCpu)
            stats.add("service_cpu_ms_$p", cpuMs(listOf(android.os.Process.myPid()), hz))
            val uid = android.os.Process.myUid()
            val rx = android.net.TrafficStats.getUidRxBytes(uid); val tx = android.net.TrafficStats.getUidTxBytes(uid)
            if (rx >= 0 && tx >= 0) {
                prevUid?.let { (r, t) -> stats.add("uid_rx_bytes_$p", rx - r); stats.add("uid_tx_bytes_$p", tx - t) }
                prevUid = rx to tx
            }
            messagingUsage?.let { u ->
                val w = u.todayIn to u.todayOut
                prevWaku?.let { (r, t) -> stats.add("waku_rx_bytes_$p", w.first - r); stats.add("waku_tx_bytes_$p", w.second - t) }
                prevWaku = w
            }
            val l = nodeLines.get(); val b = nodeBytes.get()
            stats.add("node_log_lines_$p", l - prevLines); stats.add("node_log_bytes_$p", b - prevBytes)
            prevLines = l; prevBytes = b
            // quality, next to the cost: the node's state, height and tip age each minute (battery-samples.csv
            // has one line a minute, to set against a reference node's height at the same times)
            var sample = listOf<Any?>(now / 1000, p, plugged, unmetered)
            if (runningProfile != null) {
                val net = nodeJson("/network/info")
                val c = chainInfo()
                val t = nodeJson("/time/info")
                val peers = net?.optInt("n_peers", -1)
                val tipSlot = c?.optLong("slot", -1L)?.takeIf { it >= 0 }
                val curSlot = t?.optLong("current_slot", -1L)?.takeIf { it >= 0 }
                val slotMs = t?.optLong("slot_duration_ms", 0L)?.takeIf { it > 0 } ?: 1000L
                val tipAgeS = if (tipSlot != null && curSlot != null) maxOf(0L, curSlot - tipSlot) * slotMs / 1000 else null
                stats.set("node_peers", peers); stats.set("node_connections", net?.optInt("n_connections", -1))
                stats.set("node_height", c?.opt("height")); stats.set("node_state", c?.optString("state"))
                if (c != null) noteState(c.optString("state"), now)
                if (tipAgeS != null && c?.optString("state") == "Online") {
                    stats.add("tip_age_samples_$p", 1); stats.add("tip_age_s_sum_$p", tipAgeS)
                    if (tipAgeS > stats.get("tip_age_s_max_$p")) stats.set("tip_age_s_max_$p", tipAgeS)
                }
                sample = sample + listOf(c?.optString("state"), c?.opt("height"), tipSlot, curSlot, tipAgeS, peers)
            } else sample = sample + listOf(null, null, null, null, null, null)
            sample = sample + listOf(nodeCpu, wakuCpu)
            try {
                val csv = File(files.home, "battery-samples.csv")
                if (csv.length() > 2L * 1024 * 1024) { File(csv.path + ".1").delete(); csv.renameTo(File(csv.path + ".1")) }
                if (!csv.exists()) csv.writeText("time,profile,plugged,unmetered,state,height,tip_slot,current_slot,tip_age_s,peers,node_cpu_ms,waku_cpu_ms\n")
                csv.appendText(sample.joinToString(",") { it?.toString() ?: "" } + "\n")
            } catch (_: Exception) {}
            val mode = mobileMode(this)
            stats.set("mode", mode.key); stats.set("profile", p)
            stats.set("plugged", plugged); stats.set("unmetered", unmetered)
            stats.set("light_failed", lightFailed)
            stats.set("why", MobilePolicy.why(mode, lightFailed))
            stats.set("wakelock_held", wakeLock?.isHeld == true)
            stats.set("updated", now)
            if (resetRequested) {
                // this minute's readings are the new starting point; everything counted so far goes
                resetRequested = false
                stats.reset()
                File(files.home, "battery-samples.csv").delete(); File(files.home, "open-times.txt").delete()
                log.app("mobile mode: counters reset")
            }
            stats.save()
        } catch (e: Exception) {
            log.app("mobile mode: counters: $e")
        }
    }

    /**
     * Runs the node binary's own config check (--check-config) on the light config, next to keystore.yaml.
     * The node refuses unknown keys, so a light config it can't read must never become the running one.
     */
    private fun lightConfigOk(swarm: List<String>, meshMode: MeshMode, allowedPeers: List<String>): Boolean {
        val key = "${meshMode.key}\n" + allowedPeers.joinToString(",") + "\n" + swarm.joinToString("\n")
        if (key == lastCheckedLight) return true
        return try {
            files.writeConfig(swarm, files.checkConfig, meshMode, allowedPeers)
            val p = processBuilder(listOf(files.binary.path, files.checkConfig.name, "--check-config")).start()
            val out = p.inputStream.bufferedReader().readText()
            val done = p.waitFor(60, TimeUnit.SECONDS)
            if (!done) p.destroyForcibly()
            val ok = done && p.exitValue() == 0
            // only the last line, cut short: an error message could quote config values
            if (!ok) log.app("mobile mode: the node refused the light config (${out.trim().lines().lastOrNull()?.take(200)})")
            if (ok) lastCheckedLight = key
            ok
        } catch (e: Exception) {
            log.app("mobile mode: couldn't check the light config: $e")
            false
        } finally {
            files.checkConfig.delete()
        }
    }

    // ---- the messaging (Waku) node: a second child, with its own supervisor (Messaging.kt) ----

    private val messagingWork = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var messagingController: MessagingController? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var metered: Boolean? = null
    @Volatile private var currentDefaultNetworkHandle: Long? = null
    @Volatile private var wakuDefaultNetworkHandle: Long? = null

    private fun messagingEnabled() = messagingPrefs(this).getBoolean("enabled", false)

    private fun replayPrefs() = getSharedPreferences("replay", MODE_PRIVATE)

    private fun setUpMessaging() {
        if (messagingController != null) return
        val mf = MessagingFiles(File(filesDir, "waku"))
        mf.mkdirs()
        // nothing of an earlier run survives the app's process, so a "running" left in the file is stale
        try { mf.state.writeText("stopped: off\n") } catch (_: Exception) {}
        val usage = DataUsage(mf.usage)
        val libDir = applicationInfo.nativeLibraryDir
        val sup = MessagingSupervisor(mf, usage,
            launch = { config ->
                // a runner left over from an earlier run of the app would hold the ports
                runnerPids().forEach { android.os.Process.sendSignal(it, 9) }
                // the wallet's calls on a Unix socket in a 0700 folder; the library's REST API is off
                mf.privateApiDir()
                val bindHandle = effectiveBindHandle()
                val defaultNetHandle = if (bindHandle == null) currentDefaultNetworkHandle else null
                val bindEnv = MeshBindEnv.build(bindHandle, libDir, File(libDir, MeshBindEnv.LIB_NAME).isFile)
                if (bindEnv.isNotEmpty()) {
                    log.app("messaging: binding runner to network handle ${bindEnv[MeshBindEnv.ENV_BIND_NETWORK]}")
                }
                ProcessBuilder(File(libDir, "libwakurunner.so").path, config.path,
                    "--status-every", MessagingSettings.STATUS_EVERY_SECONDS.toString(),
                    "--api-socket", mf.apiSocket.absolutePath)
                    .directory(mf.dir)
                    .redirectErrorStream(true)
                    .apply {
                        // librln.so has no SONAME, so the loader finds it only on the library path
                        environment()["LD_LIBRARY_PATH"] = libDir
                        environment()["HOME"] = mf.dir.path
                        environment()["TMPDIR"] = File(mf.dir, "tmp").apply { mkdirs() }.path
                        if (bindEnv.isNotEmpty()) environment().putAll(bindEnv)
                    }
                    .start().also {
                        wakuBoundHandle = bindHandle
                        wakuDefaultNetworkHandle = defaultNetHandle
                    }
            },
            log = { log.app(it) },
            onChange = { updateNotification() },
            onStarted = { p ->
                val restartReason = MessagingPolicy.networkRestartReason(
                    running = true,
                    blocker = null,
                    startedBindHandle = wakuBoundHandle,
                    currentBindHandle = effectiveBindHandle(),
                    meshMode = meshRuntime.meshFiles.readMode(),
                    startedDefaultNetwork = wakuDefaultNetworkHandle,
                    currentDefaultNetwork = currentDefaultNetworkHandle,
                )
                if (restartReason != null) {
                    main.post { updateMessagingForBindingChange() }
                } else {
                    applyMeshAfterWakuStart(mf, p)
                }
            },
            meshGateConfig = {
                val rt = Companion.mesh(this)
                val mode = rt.meshFiles.readMode()
                val peers = rt.pairedStore.list().mapNotNull { it.allowedWakuId }.distinct()
                val includeGate = MeshNetworkPolicy.writeWakuGateKeys(rt.controller.wakuGateDetected, BuildConfig.NODE_VARIANT)
                WakuStartGateConfig(mode = mode, allowedPeers = peers, includePeerGate = includeGate)
            },
            onStopped = {
                wakuBoundHandle = null
                wakuDefaultNetworkHandle = null
                meshRuntime.discovery.update("messaging stopped")
            })
        messaging = sup
        messagingUsage = usage
        messagingController = MessagingController(usage, { sup.running }, { sup.start() }, { sup.stop(it) })
        messagingWork.execute { killUnownedRunners() }               // nothing runs yet: anything found is an orphan
        guard = thread(name = "messaging-orphan-guard", isDaemon = true) {
            while (!serviceDestroyed) {
                try { Thread.sleep(60_000) } catch (_: InterruptedException) { return@thread }
                if (serviceDestroyed) return@thread
                // a stuck supervisor is restarted, orphans go, then the switches are checked again
                messagingWork.execute {
                    try {
                        val m = messaging
                        if (m != null && m.recoverIfStuck()) log.app("messaging: guard restarted a stuck supervisor")
                    } catch (e: Exception) {
                        log.app("messaging: guard: $e")
                    }
                    killUnownedRunners()
                    if (!serviceDestroyed && supervisor?.isAlive != true) {
                        try {
                            if (meshRuntime.meshFiles.readMode().dialsMesh) {
                                meshRuntime.refreshLive()
                                meshRuntime.maybeSlowRetry()
                            } else {
                                meshRuntime.discovery.update("periodic check")
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                main.post { if (messaging != null) evaluateMessaging() }
            }
        }
    }

    private var guard: Thread? = null

    private fun runnerPids(): List<Int> =
        File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            val argv0 = try { File(dir, "cmdline").readText().substringBefore('\u0000') } catch (_: Exception) { "" }
            if (argv0.endsWith("/libwakurunner.so")) dir.name.toInt() else null
        }

    /** Re-checks the switches, the network and the day's data use; starts, stops, or restarts the messaging node. */
    private fun evaluateMessaging() {
        setUpMessaging()
        val enabled = messagingEnabled()
        if (enabled) {
            watchNetwork()
            meshRuntime.discovery.setServiceActive(true, "messaging enabled")
        } else {
            unwatchNetwork()
        }
        runMessagingEvaluation(enabled, messagingPrefs(this).getBoolean("mobile", false))
    }

    /** Restarts a running messaging runner when the joined-hotspot binding or network changes, or re-evaluates policy. */
    private fun updateMessagingForBindingChange() {
        val enabled = messagingEnabled()
        if (!enabled && !messagingRunning()) return
        setUpMessaging()
        if (enabled) watchNetwork() else unwatchNetwork()
        runMessagingEvaluation(enabled, messagingPrefs(this).getBoolean("mobile", false))
    }

    private fun runMessagingEvaluation(enabled: Boolean, mobile: Boolean) {
        messagingWork.execute {
            try {
                val sup = messaging
                val joined = MeshWifi.isJoinedHotspot
                val currentHandle = effectiveBindHandle()
                val blocker = MessagingPolicy.blocker(enabled, metered, mobile, messagingUsage?.capReached() == true, joined)
                val restartReason = MessagingPolicy.networkRestartReason(
                    running = sup?.running == true,
                    blocker = blocker,
                    startedBindHandle = wakuBoundHandle,
                    currentBindHandle = currentHandle,
                    meshMode = meshRuntime.meshFiles.readMode(),
                    startedDefaultNetwork = wakuDefaultNetworkHandle,
                    currentDefaultNetwork = currentDefaultNetworkHandle,
                )
                if (sup != null && restartReason != null) {
                    val detail = if (restartReason == MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED) {
                        val prevStr = wakuBoundHandle?.let { java.lang.Long.toUnsignedString(it) } ?: "none"
                        val nextStr = currentHandle?.let { java.lang.Long.toUnsignedString(it) } ?: "none"
                        "$prevStr -> $nextStr"
                    } else {
                        val prevStr = wakuDefaultNetworkHandle?.let { java.lang.Long.toUnsignedString(it) } ?: "none"
                        val nextStr = currentDefaultNetworkHandle?.let { java.lang.Long.toUnsignedString(it) } ?: "none"
                        "$prevStr -> $nextStr"
                    }
                    log.app("messaging: restarting runner ($restartReason: $detail)")
                    sup.stop(restartReason)
                }
                messagingController?.update(enabled, metered, mobile, joined)
                messagingBlocker = messagingController?.blocker
            } catch (e: Exception) {
                log.app("messaging: $e")
            }
            killUnownedRunners()
            main.post { stopIfIdle() }
        }
    }

    /**
     * The orphan guard: a runner nothing watches costs gigabytes an hour. Whenever the supervisor isn't
     * running (switched off, stopped for a reason, or broken), every messaging runner process is killed:
     * SIGTERM, then SIGKILL after a few seconds. Called at service start, on every switch change, and
     * once a minute.
     */
    private fun killUnownedRunners() {
        // owned = being launched, or the supervisor's handle is of a live process (not just "its thread is alive")
        // only the runners found at the start of this pass: one a new supervisor starts meanwhile is never touched
        val signalled = OrphanGuard.pass(
            owned = { messaging?.ownsRunner == true },
            runnerPids = { runnerPids() },
            signal = { pid, sig -> android.os.Process.sendSignal(pid, sig) },
        )
        if (signalled.isNotEmpty()) log.app("messaging: stopped ${signalled.size} runner process(es) that nothing supervised: $signalled")
    }

    private fun watchNetwork() {
        if (networkCallback != null) return
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val h = network.networkHandle
                if (h != currentDefaultNetworkHandle) {
                    currentDefaultNetworkHandle = h
                    main.post { evaluateMessaging() }
                }
            }

            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                val h = network.networkHandle
                val m = !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                if (m != metered || h != currentDefaultNetworkHandle) {
                    metered = m
                    currentDefaultNetworkHandle = h
                    main.post { evaluateMessaging() }
                }
            }

            override fun onLost(network: android.net.Network) {
                if (currentDefaultNetworkHandle == null || currentDefaultNetworkHandle == network.networkHandle) {
                    metered = null
                    currentDefaultNetworkHandle = null
                    main.post { evaluateMessaging() }
                }
            }
        }
        // the current state first, then changes
        val activeNet = cm.activeNetwork
        currentDefaultNetworkHandle = activeNet?.networkHandle
        metered = activeNet?.let { cm.getNetworkCapabilities(it) }
            ?.let { !it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
        cm.registerDefaultNetworkCallback(cb)
        networkCallback = cb
    }

    private fun unwatchNetwork() {
        val cb = networkCallback ?: return
        try { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(cb) } catch (_: Exception) {}
        networkCallback = null
        currentDefaultNetworkHandle = null
    }

    private fun messagingRunning() = messaging?.running == true

    // ---- the local LEZ reader: runs liblezindexer.so while switched on and the node answers (LezReader.kt) ----

    private val lezReaderWork = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun setUpLezReader(): LezReaderSupervisor {
        lezReader?.let { return it }
        val lf = LezReaderFiles(LezReaderFiles.defaultDir(filesDir))
        val sup = LezReaderSupervisor(
            files = lf,
            channelIdProvider = { LezReaderSupervisor.loadProfile(this).lezChannelId },
            binaryPresent = { LezReaderFiles.binary(applicationInfo.nativeLibraryDir).isFile },
            hasPrivateSocket = { NodeApi.onSocket },
            nodeRunning = { process?.isAlive == true && !stopRequested && !hold && !serviceDestroyed },
            nodeApiAnswers = { NodeApi.onSocket && NodeApi.getUnix(files.apiSocket, "/cryptarchia/info", 3000) != null },
            nodeLogosHeight = {
                chainInfo()?.opt("height")?.let { h ->
                    (h as? Number)?.toLong() ?: h.toString().toLongOrNull()
                }
            },
            createRelay = { relayLog -> LezReaderRelay.forNodeSocket(files.apiSocket, relayLog) },
            launch = { cfg, rpcPort, dataDir ->
                val libDir = applicationInfo.nativeLibraryDir
                val bin = LezReaderFiles.binary(libDir)
                ProcessBuilder(bin.path, cfg.path, "--port", rpcPort.toString(), "--data-dir", dataDir.path)
                    .directory(lf.dir)
                    .redirectErrorStream(true)
                    .apply {
                        environment()["RUST_LOG"] = "info"
                        environment()["HOME"] = lf.dir.path
                        environment()["TMPDIR"] = lf.tmp.apply { mkdirs() }.path
                        environment()["LD_LIBRARY_PATH"] = libDir
                    }
                    .start()
            },
            killOrphans = { LezReaderSupervisor.indexerPids().forEach { android.os.Process.sendSignal(it, 9) } },
            log = { log.app(it) },
        )
        lezReader = sup
        return sup
    }

    private fun evaluateLezReader() {
        lezReaderWork.execute {
            try {
                val want = lezReaderEnabled(this) && process?.isAlive == true && !stopRequested && !hold && !serviceDestroyed
                if (want) {
                    setUpLezReader().start()
                } else {
                    lezReader?.stop(if (!lezReaderEnabled(this)) "off" else "node stopped")
                }
            } catch (e: Exception) {
                log.app("lez-reader: $e")
            }
        }
    }

    private fun stopLezReader(reason: String) {
        lezReaderWork.execute {
            try {
                lezReader?.stop(reason)
            } catch (_: Exception) {
            }
        }
    }

    /** The service stays up while the blockchain node or the messaging node is wanted. */
    private fun stopIfIdle() {
        if (supervisor?.isAlive == true || importRunning || stopping || messagingEnabled() || messagingRunning()) {
            updateNotification()
            return
        }
        active = false
        status = "stopped"
        meshRuntime.discovery.setServiceActive(false, "service stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateNotification() {
        val node = if (supervisor?.isAlive == true) status else "node stopped"
        val msg = messaging?.state?.takeIf { messagingEnabled() || messagingRunning() }
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(if (msg != null) "$node · messaging: $msg" else node))
        } catch (_: Exception) {
        }
    }

    private val startLock = Object()
    @Volatile private var hold = false
    @Volatile private var importCancel = false

    private lateinit var files: NodeFiles
    private lateinit var log: NodeLog
    private val main = Handler(Looper.getMainLooper())
    private var supervisor: Thread? = null
    private var monitor: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile private var process: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceDestroyed = false
        meshRuntime = Companion.mesh(this)
        files = meshRuntime.nodeFiles
        log = meshRuntime.nodeLog
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Node", NotificationManager.IMPORTANCE_LOW)
        )
        files.mkdirs()
        stats = BatteryStats(files.batteryStats)
        setUpMesh()
        publishMobileState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                meshRuntime.forgetResume("node stopped by the person")
                if (importRunning) {
                    importCancel = true
                    log.app("stop requested during a snapshot import: cancelling it")
                }
                AutoStart.record(files.wanted, on = false)  // the person stopped it: not started again by itself
                stopEverything()
                return START_NOT_STICKY
            }
            ACTION_IMPORT, ACTION_REVERT -> {
                AutoStart.record(files.wanted, on = true)   // these start the node when done, even after a Stop
                goForeground(if (intent.action == ACTION_IMPORT) "Starting from a snapshot" else "Going back to the previous state")
                startStateJob(intent)
                return START_STICKY
            }
            ACTION_MESSAGING -> {
                // debug builds: the switches can be set from adb (--ez enabled true|false, --ez mobile true|false),
                // and --ez break true makes the supervisor get stuck on purpose, leaving its runner unwatched
                // (orphan-guard test: the minute guard should kill the runner and restart the supervisor)
                if (BuildConfig.DEBUG) {
                    val edit = messagingPrefs(this).edit()
                    for (key in listOf("enabled", "mobile")) if (intent.hasExtra(key)) edit.putBoolean(key, intent.getBooleanExtra(key, false))
                    edit.commit()
                    if (intent.getBooleanExtra("break", false)) {
                        messaging?.debugAbandon = true
                        log.app("messaging: debug: supervisor will break at the runner's next line")
                        return START_STICKY
                    }
                }
                goForeground(if (supervisor?.isAlive == true) status else "Messaging node")
                evaluateMessaging()
                return START_STICKY
            }
            ACTION_LEZ_READER -> {
                if (BuildConfig.DEBUG && intent.hasExtra(LezReaderSettings.PREF_ENABLED)) {
                    lezReaderPrefs(this).edit()
                        .putBoolean(LezReaderSettings.PREF_ENABLED, intent.getBooleanExtra(LezReaderSettings.PREF_ENABLED, false))
                        .commit()
                }
                goForeground(if (supervisor?.isAlive == true) status else "LEZ reader")
                evaluateLezReader()
                main.post { stopIfIdle() }
                return START_STICKY
            }
            ACTION_MOBILE_MODE -> {
                goForeground(if (supervisor?.isAlive == true) status else "Mobile mode")
                if (intent.getBooleanExtra("reset", false)) {
                    resetRequested = true                    // done by the next minute's count, on its thread
                    log.app("mobile mode: counters reset at the next minute")
                }
                val m = MobileMode.parse(intent.getStringExtra("mode"))
                if (m != null && m != mobileMode(this)) {
                    getSharedPreferences("battery", MODE_PRIVATE).edit().putString("mode", m.key).commit()
                    lightFailed = false; lightQuickExits = 0; lastCheckedLight = null
                    restartAnswer = ""
                    log.app("mobile mode set to ${m.key}; it applies the next time the node starts")
                }
                publishMobileState()
                if (intent.getBooleanExtra("restart", false)) batteryWork.execute { restartNow() }
                main.post { stopIfIdle() }
                return START_STICKY
            }
            ACTION_MESH_SYNC -> {
                goForeground(if (supervisor?.isAlive == true) status else "Connections")
                val reason = intent.getStringExtra("reason") ?: "connections"
                if (intent.getBooleanExtra("restart_node", false)) {
                    batteryWork.execute {
                        restartNodeForMesh(reason)
                        main.post { stopIfIdle() }
                    }
                }
                syncMeshAsync(reason) { main.post { stopIfIdle() } }
                return START_STICKY
            }
            ACTION_TEST_IMPORT -> {
                goForeground("Test import")
                if (BuildConfig.DEBUG && !importRunning) thread(name = "test-import") { testImport() }
                return START_NOT_STICKY
            }
        }
        // ACTION_START, or a null intent when Android restarts this sticky service
        meshRuntime.resumeIfNeeded(intent?.getStringExtra(AutoStart.EXTRA_AUTO) ?: "service started")
        val auto = intent?.getStringExtra(AutoStart.EXTRA_AUTO)
        if (auto != null) {
            // started by itself (AutoStart: app updated, phone started, app opened): nothing to do if it already
            // runs or a Stop is finishing (that Stop wins), and the notification's text stays as it is
            if (supervisor?.isAlive == true || stopping || importRunning) {
                goForeground(status)                     // (startForegroundService needs it, whatever happens next)
                main.post { stopIfIdle() }               // ends this start if nothing is left to run
                return START_STICKY
            }
            log.app("starting the node by itself: $auto")
        } else if (intent != null) {
            AutoStart.record(files.wanted, on = true)   // Start pressed: started again after an update or a restart
        }
        if (BuildConfig.DEBUG && intent?.getBooleanExtra("fullreplay", false) == true) {
            replayPrefs().edit().putBoolean("full_next", true).commit()     // the next node start replays in full
        }
        goForeground(if (intent == null) "Restarted by Android" else "Starting the node")
        if (intent == null) log.app("service restarted by Android")
        if (stopping) {
            // a Stop is still finishing: start again once it has, instead of being cut off by it
            startAfterStop = true
            log.app("start requested while stopping: starting again once stopped")
            return START_STICKY
        }
        stopRequested = false
        ensureSupervisor()
        if (messagingEnabled()) evaluateMessaging()
        return START_STICKY
    }

    @Volatile private var stopping = false
    @Volatile private var startAfterStop = false

    private fun ensureSupervisor() = synchronized(startLock) {
        if (stopRequested || supervisor?.isAlive == true) return@synchronized
        active = true
        meshRuntime.discovery.setServiceActive(true, "node starting")
        supervisor = thread(name = "node-supervisor") { supervise() }
        if (monitor?.isAlive != true) monitor = thread(name = "node-monitor", isDaemon = true) { monitorMemory() }
    }

    // ---- snapshot import and going back (Snapshot.kt does the work) ----

    private fun saveImportStatus(text: String) {
        val line = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date()) + " " + text
        log.app("snapshot: $text")
        try {
            files.importStatus.writeText(line)
        } catch (_: Exception) {
        }
    }

    /** Pauses the supervisor and stops the node, and waits until no node process is left. */
    private fun holdNode() {
        synchronized(startLock) { hold = true }
        killNode()
        val until = System.currentTimeMillis() + 30_000
        while (NodeProcesses.pids().isNotEmpty() && System.currentTimeMillis() < until) {
            NodeProcesses.pids().forEach { android.os.Process.sendSignal(it, 15) }
            Thread.sleep(500)
        }
        NodeProcesses.pids().forEach { android.os.Process.sendSignal(it, 9) }
    }

    private fun releaseNode() {
        synchronized(startLock) { hold = false }
        ensureSupervisor()
    }

    private fun startStateJob(intent: Intent) {
        if (importRunning) {
            log.app("snapshot: refused, one is already running")
            return
        }
        importRunning = true
        importCancel = false
        stopRequested = false
        val uri = intent.data
        val action = intent.action
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "logosnode:import").apply { acquire(3 * 60 * 60_000L) }
        thread(name = "node-import") {
            try {
                val home = files.home
                val message = if (action == ACTION_REVERT) {
                    saveImportStatus("Going back to the previous state")
                    holdNode()
                    try {
                        StateSwap(home).revert()
                    } finally {
                        releaseNode()
                    }
                    "Went back to the previous state. The state it replaced is kept as state.previous."
                } else {
                    if (uri == null) throw SnapshotError("No file was chosen.")
                    val size = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
                    }
                    val available = android.os.StatFs(home.path).availableBytes
                    saveImportStatus("Importing a snapshot" + (size?.let { " (${SnapshotImporter.mb(it)} MB)" } ?: ""))
                    SnapshotImporter(home, status = { setStatus(it); files.importStatus.writeText(it) }, cancelled = { importCancel })
                        .run(
                            open = { contentResolver.openInputStream(uri) ?: throw SnapshotError("The chosen file can't be opened.") },
                            size = size, available = available,
                            stopNode = { holdNode() }, startNode = { releaseNode() },
                        )
                }
                saveImportStatus("Done: $message")
            } catch (e: SnapshotError) {
                saveImportStatus("Failed: ${e.message}")
            } catch (e: Exception) {
                saveImportStatus("Failed: $e")
            } finally {
                synchronized(startLock) { hold = false }
                importRunning = false
                if (lock.isHeld) lock.release()
                if (uri != null) try {
                    contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                if (!stopRequested) ensureSupervisor()
            }
        }
    }

    /**
     * Debug builds: the same import code against files/scratch-import (a fake state folder there and
     * the tar at scratch-import/in.tar), with no node stopped or started. Writes scratch-import/result.txt.
     */
    private fun testImport() {
        val root = File(filesDir, "scratch-import")
        val result = File(root, "result.txt")
        importRunning = true
        try {
            File(root, "state").mkdirs()
            File(root, "state/marker").writeText("the scratch state before the test import")
            val tar = File(root, "in.tar")
            val text = try {
                "OK: " + SnapshotImporter(root, status = { log.app("[test import] $it") }).run(
                    open = { tar.inputStream() }, size = tar.length(), available = android.os.StatFs(root.path).availableBytes,
                    stopNode = { log.app("[test import] here the node would stop") },
                    startNode = { log.app("[test import] here the node would start") },
                )
            } catch (e: Exception) {
                "FAILED: ${e.message}"
            }
            val tree = root.walkTopDown().filter { it.isFile }.joinToString("\n") { "${it.relativeTo(root)} ${it.length()}" }
            result.writeText("$text\n$tree\n")
            log.app("[test import] $text")
        } finally {
            importRunning = false
            if (!active) main.post { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
    }

    override fun onDestroy() {
        log.app("service destroyed")
        serviceDestroyed = true
        stopRequested = true
        cancelMeshRestartRetry()
        if (meshRuntime.onNodeRestart === meshRestartCallback) meshRuntime.onNodeRestart = null
        meshHandleListener?.let { MeshWifi.removeNetworkHandleListener(it) }
        meshHandleListener = null
        meshRestartTracker.onSupervisorStopped()
        meshRestartMessage = null
        nodeGateRetryThread?.interrupt()
        wakuGateRetryThread?.interrupt()
        meshRuntime.discovery.setServiceActive(false, "service destroyed")
        meshRuntime.releaseKeptPairingNetworks("service destroyed")
        MeshWifi.stopHotspot()
        MeshWifi.leaveHotspot(this)
        thread(name = "node-stop-on-destroy") { killNode() }
        unwatchNetwork()
        unwatchMeshNetwork()
        messaging?.let { m -> if (m.running) thread(name = "messaging-stop-on-destroy") { m.stop("the app's service stopped") } }
        messaging = null
        lezReader?.let { r -> if (r.running) thread(name = "lez-reader-stop-on-destroy") { r.stop("the app's service stopped") } }
        lezReader = null
        wakuBoundHandle = null
        wakuDefaultNetworkHandle = null
        active = false
        status = "stopped"
        super.onDestroy()
    }

    private fun goForeground(text: String) {
        val n = notification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, WalletActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, NodeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_names)                     // the eta mark
            .setColor(getColor(R.color.icon_orange))                    // its orange, never the system's accent
            .setContentTitle("Names Wallet")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", stop
                ).build()
            )
            .build()
    }

    private fun setStatus(text: String) {
        status = text
        if (!stopRequested) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
        }
    }

    private fun stopEverything() {
        log.app("stop requested")
        if (stopping) return
        stopping = true
        stopRequested = true
        cancelMeshRestartRetry()
        meshRestartTracker.onSupervisorStopped()
        meshRestartMessage = null
        meshRuntime.releaseKeptPairingNetworks("node stopped")
        setStatus("stopping")
        thread(name = "node-stop") {
            killNode()
            supervisor?.interrupt()
            supervisor?.join(30_000)
            main.post {
                stopping = false
                if (startAfterStop) {                        // Start was pressed while this Stop ran
                    startAfterStop = false
                    stopRequested = false
                    log.app("starting again, as requested during the stop")
                    goForeground("Starting the node")
                    ensureSupervisor()
                    return@post
                }
                active = false
                status = "stopped"
                stopIfIdle()                                 // stays up for the messaging node if that's on
            }
        }
    }

    private fun supervise() {
        // the wake lock is held while the supervisor runs the node, including its config check, a profile
        // restart and a crash restart's wait (a phone asleep there could keep the node down past its grace
        // period); it is let go only while a snapshot import holds the node, the import keeping its own lock
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "logosnode:node").apply { setReferenceCounted(false); acquire() }
        var backoffSeconds = 5L
        try {
            while (!stopRequested) {
                if (hold) {                                  // a snapshot import or go-back has the state
                    wakeLock?.let { if (it.isHeld) it.release() }
                    if (status != "paused for the snapshot") setStatus("paused for the snapshot")
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                        if (stopRequested) break
                    }
                    backoffSeconds = 5
                    continue
                }
                wakeLock?.let { if (!it.isHeld) it.acquire() }
                val started = System.currentTimeMillis()
                var reprepare = false
                val exit = try {
                    prepare()                                // also stops a node left over from an earlier run
                    val modeAfterPrepare = meshRuntime.meshFiles.readMode()
                    if (!stopRequested && !hold && meshRestartTracker.needsReprepareBeforeStart(modeAfterPrepare)) {
                        log.app("mesh: mode changed during prepare (${startingMeshMode.key} -> ${modeAfterPrepare.key}); rewriting config before start")
                        reprepare = true
                        0
                    } else {
                        // only a note: before the start nothing of ours can answer, and any app may hold that port; the
                        // node's API goes to its socket, so whoever is there gets nothing from us (watchTcp, review S1)
                        if (NodeApi.onSocket && NodeApi.tcpAnswers()) {
                            log.app("another program answers on 127.0.0.1:${NodeFiles.API_PORT}; the node's API is on its socket, starting anyway")
                        }
                        runNode()
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    log.app("could not run the node: $e")
                    null
                }
                if (stopRequested) break
                if (hold) continue                           // stopped on purpose for the import
                if (reprepare) {
                    backoffSeconds = 5
                    continue
                }
                val ranMs = System.currentTimeMillis() - started
                val planned = plannedRestart
                if (planned != null) {                       // mobile mode stopped it for another profile: start at once
                    plannedRestart = null
                    log.app("node stopped for $planned; starting it again now")
                    backoffSeconds = 5
                    continue
                }
                if (lastRunProfile == NodeProfile.LIGHT && ranMs < 90_000) {
                    // a light config that passed the check but stops the node anyway: after two quick exits, full
                    lightQuickExits++
                    if (lightQuickExits >= 2 && !lightFailed) {
                        lightFailed = true
                        stats.set("light_failed", true); stats.save()
                        log.app("mobile mode: the node stopped twice within 90 s on the light profile; using the full profile until the setting changes")
                    }
                } else if (ranMs > 10 * 60_000) lightQuickExits = 0
                if (ranMs > 10 * 60_000) backoffSeconds = 5
                log.app("node exited (exit code $exit); restarting in $backoffSeconds s")
                setStatus("node exited (code $exit), restarting in $backoffSeconds s")
                try {
                    Thread.sleep(backoffSeconds * 1000)
                } catch (_: InterruptedException) {
                    break
                }
                backoffSeconds = minOf(backoffSeconds * 2, 300)
            }
        } finally {
            cancelMeshRestartRetry()
            meshRestartTracker.onSupervisorStopped()
            meshRestartMessage = null
            wakeLock?.let { if (it.isHeld) it.release() }
            meshRuntime.releaseKeptPairingNetworks("node stopped")
            log.app("supervisor stopped")
        }
    }

    /** Folders, fresh keys on the first start, and the config (rewritten each start). */
    private fun prepare() {
        files.mkdirs()
        // an import or go-back cut short when the app was killed: undo or finish it before the node opens the state
        if (!importRunning) StateSwap(files.home).recover()?.let { saveImportStatus(it) }
        // a different node binary than the one that last ran on this state: its first start replays in full
        try {
            val sha = NodeBinaryRecord.sha256(files.binary)
            if (NodeBinaryRecord.check(files.binaryRecord, files.state, sha)) {
                log.app("another node binary ran on this state before (now sha256 ${sha.take(16)}…): replay marker dropped, this start replays in full")
            }
        } catch (e: Exception) {
            // if this can't be checked, don't trust the marker either
            File(files.state, REPLAY_MARKER).delete()
            log.app("couldn't check which node binary ran on this state ($e): replay marker dropped")
        }
        val bin = files.binary
        if (!bin.exists()) throw IllegalStateException("node binary missing at ${bin.path}")
        if (!files.keystore.exists()) {
            log.app("first start: creating fresh keys with init-config")
            setStatus("creating keys")
            val p = processBuilder(listOf(bin.path, "init-config", "-o", files.config.path)).start()
            p.inputStream.bufferedReader().forEachLine { log.node(it) }
            val code = p.waitFor()
            log.app("init-config exited with code $code")
            if (code != 0 || !files.keystore.exists()) throw IllegalStateException("init-config failed (code $code)")
        }
        // mobile mode: this start's profile, from the setting, the charger and the network (BATTERY.md)
        val mode = mobileMode(this)
        var profile = MobilePolicy.profile(mode, lightFailed)
        val overrides = files.profileOverrideLines()
        fun swarmFor(p: NodeProfile): List<String> {
            val v = NodeProfileConfig.values(p, overrides) ?: run {
                log.app("mobile mode: profile.txt gives gossipsub values the node would refuse; using the ${p.key} defaults")
                NodeProfileConfig.values(p) ?: emptyMap()
            }
            return NodeProfileConfig.swarmLines(v)
        }
        val meshMode = meshRuntime.meshFiles.readMode()
        val allowedNodePeers = meshRuntime.pairedStore.list().map { it.nodeId }.filter { it.isNotBlank() }.distinct()
        var swarm = swarmFor(profile)
        if (profile == NodeProfile.LIGHT && !lightConfigOk(swarm, meshMode, allowedNodePeers)) {
            lightFailed = true
            stats.set("light_failed", true); stats.save()
            profile = NodeProfile.FULL
            swarm = swarmFor(profile)
        }
        files.writeConfig(swarm, meshMode = meshMode, allowedPeers = allowedNodePeers)
        startingProfile = profile
        startingMeshMode = meshMode
        meshRestartTracker.onConfigWritten(meshMode)
        files.linkBinary()
        // a node left over from an earlier run of the app would hold the database lock and the ports
        for (pid in NodeProcesses.pids()) {
            log.app("stopping a leftover node process $pid")
            android.os.Process.sendSignal(pid, 15)
            Thread.sleep(5000)
            if (NodeProcesses.pids().contains(pid)) android.os.Process.sendSignal(pid, 9)
        }
    }

    private fun processBuilder(command: List<String>, bindNetworkHandle: Long? = null) = ProcessBuilder(command)
        .directory(files.home)
        .redirectErrorStream(true)
        .apply {
            environment()["HOME"] = files.home.path
            environment()["TMPDIR"] = files.tmp.path
            environment()["RUST_BACKTRACE"] = "1"
            val libDir = applicationInfo.nativeLibraryDir
            val bindEnv = MeshBindEnv.build(bindNetworkHandle, libDir, File(libDir, MeshBindEnv.LIB_NAME).isFile)
            if (bindEnv.isNotEmpty()) environment().putAll(bindEnv)
        }

    private fun runNode(): Int {
        val launcher = files.launcher
        log.app("starting ${launcher.path} (node ${BuildConfig.NODE_VERSION}, ${BuildConfig.NODE_VARIANT}, sha256 ${BuildConfig.NODE_SHA256})")
        // debug builds: a full replay for this one start, asked for from adb (--ez fullreplay true on START)
        val forceFull = BuildConfig.DEBUG && replayPrefs().getBoolean("full_next", false)
        if (forceFull) {
            replayPrefs().edit().putBoolean("full_next", false).commit()
            log.app("this start replays in full: LOGOS_REPLAY_VERIFY=full (asked for from adb)")
        }
        val started = System.currentTimeMillis()
        try { files.replayInfo.delete() } catch (_: Exception) {}
        onlineSince = 0L
        try {
            var launchedBindHandle: Long? = null
            val p = synchronized(startLock) {
                if (hold || stopRequested) return -1                    // an import took the state meanwhile
                val bindHandle = effectiveBindHandle()
                launchedBindHandle = bindHandle
                meshRestartTracker.onProcessStarted(startingMeshMode, bindHandle)
                processBuilder(listOf(launcher.path, files.config.name), bindNetworkHandle = bindHandle)
                    .apply { if (forceFull) environment()["LOGOS_REPLAY_VERIFY"] = "full" }
                    .apply {
                        // patch 0002: the API on a Unix socket in a 0700 folder, no TCP port; the node stops
                        // rather than open TCP if anything about the socket is wrong
                        if (NodeApi.onSocket) {
                            files.privateApiDir()
                            environment()["LOGOS_API_UNIX_SOCKET"] = files.apiSocket.path
                        }
                    }
                    .start().also {
                        process = it
                        nodeBoundHandle = bindHandle
                    }
            }
            servicesStarted = false
            if (NodeApi.onSocket) watchTcp(p)
            applyMeshAfterNodeStart(p)
            evaluateLezReader()
            runningProfile = startingProfile
            lastRunProfile = startingProfile
            nodeStartedAt = System.currentTimeMillis()
            val bindNote = launchedBindHandle?.let { ", bind handle ${java.lang.Long.toUnsignedString(it)}" } ?: ""
            log.app("node started on the ${startingProfile.key} profile (mobile mode ${mobileMode(this).key}, mesh mode ${startingMeshMode.key}$bindNote)")
            publishMobileState()
            setStatus(if (startingProfile == NodeProfile.LIGHT) "node running (light)" else "node running")
            checkMeshRestartAfterStart(p)
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (!servicesStarted && line.contains("Running chain ")) servicesStarted = true
                    nodeLines.incrementAndGet(); nodeBytes.addAndGet(line.length + 1L)
                    log.node(line)
                    ReplayInfo.fromLine(line, System.currentTimeMillis() - started)?.let { note ->
                        try { files.replayInfo.appendText(note + "\n") } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
            val code = p.waitFor()
            process = null
            return code
        } finally {
            stopLezReader("node stopped")
            process = null
            nodeBoundHandle = null
            runningProfile = null
            onlineSince = 0L
            cancelMeshRestartRetry()
            meshRestartTracker.onProcessStopped()
            meshRestartMessage = meshRestartTracker.message
            publishMobileState()
        }
    }

    @Volatile private var lastRunProfile: NodeProfile? = null

    /**
     * While [p] runs: 10 s after the start and then every 15 s, NodeApi.TcpGuard. Nothing is read from TCP: if
     * something accepts on 127.0.0.1:18180, the node's own socket is tried; only if it accepts nothing, four checks
     * in a row, is the node stopped (it may be running without its socket). Another program on that port while
     * the socket accepts is noted once and ignored. Nothing on this thread may take the process down.
     */
    private fun watchTcp(p: Process) = thread(name = "node-tcp-guard", isDaemon = true) {
        val guard = NodeApi.TcpGuard()
        val started = System.currentTimeMillis()
        var noted = false
        try {
            Thread.sleep(10_000)
            while (p.isAlive && !stopRequested) {
                // strikes count only once the node has started its services (review E1)
                val counting = servicesStarted || System.currentTimeMillis() - started > SERVICES_START_LIMIT_MS
                when (val verdict = NodeApi.guardRound(guard, counting, { NodeApi.socketAccepts(files) })) {
                    NodeApi.TcpGuard.Verdict.STOP -> { blockApi("while it ran"); return@thread }
                    NodeApi.TcpGuard.Verdict.STRANGER_IGNORED -> if (!noted) {
                        noted = true
                        log.app("another program holds 127.0.0.1:${NodeFiles.API_PORT}; ignored (the node's API is on its socket)")
                    }
                    NodeApi.TcpGuard.Verdict.SUSPECT -> log.app("something accepts on 127.0.0.1:${NodeFiles.API_PORT} and the node's socket doesn't (${guard.strikes}/${NodeApi.TcpGuard.STRIKES})")
                    NodeApi.TcpGuard.Verdict.WAITING, NodeApi.TcpGuard.Verdict.FINE -> {}
                }
                Thread.sleep(15_000)
            }
        } catch (_: Throwable) {
        }
    }

    /** The node printed "Running chain" (its services have started, its API with them) in this run. */
    @Volatile private var servicesStarted = false

    /** Something accepts on 127.0.0.1:18180 and the node's socket doesn't: stop the node, say so in one line, don't restart it. */
    private fun blockApi(moment: String) {
        log.app("something accepts on 127.0.0.1:${NodeFiles.API_PORT} and the node's socket doesn't ($moment); the node is stopped and not restarted")
        setStatus(NodeApi.TCP_BLOCK_LINE)
        stopRequested = true
        killNode()
    }

    private fun killNode() {
        stopLezReader("node stopped")
        val p = process ?: return
        log.app("stopping the node (SIGTERM)")
        p.destroy()
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            log.app("node did not stop within 20 s, killing it")
            p.destroyForcibly()
            p.waitFor(5, TimeUnit.SECONDS)
        }
        log.app("node stopped")
    }

    /** One line a minute with the node's memory, so the log shows how it grows. */
    private fun monitorMemory() {
        while (!stopRequested) {
            try {
                Thread.sleep(60_000)
            } catch (_: InterruptedException) {
                return
            }
            val pids = NodeProcesses.pids()
            if (pids.isNotEmpty()) log.app("node memory: " + pids.joinToString { "pid $it ${NodeProcesses.rssMb(it)} MB" })
            statsTick()
            try {
                meshRuntime.checkKeptHotspotIdle()
                if (meshRuntime.meshFiles.readMode().dialsMesh) {
                    meshRuntime.refreshLive()
                    meshRuntime.maybeSlowRetry()
                } else {
                    meshRuntime.discovery.update("periodic check")
                }
            } catch (_: Exception) {
            }
        }
    }
}
