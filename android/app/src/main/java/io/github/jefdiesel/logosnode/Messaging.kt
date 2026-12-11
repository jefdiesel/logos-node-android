package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// The Logos Messaging (Waku) node: a second child process of the node service, off by default.
// The runner and the library come from the waku-build workflow (messaging/README.md). Plain
// Kotlin and org.json only, so it is unit-tested on a computer.

/** Every value the messaging node runs with, in one place. */
object MessagingSettings {
    const val MODE = "Core"
    const val PRESET = "logos.test"
    const val TCP_PORT = 60000
    const val DISCV5_UDP_PORT = 9000
    /**
     * The library's REST API stays off ("rest": false): it is TCP only, and every app on a phone can reach
     * 127.0.0.1. The runner serves the wallet's calls on a Unix socket in files/waku/api instead
     * (--api-socket, messaging/runner/api_socket.h; android/LOCAL-APIS.md).
     */
    const val REST = false
    /** The library's network APIs, all written as false (REST included): the runner refuses any of them on. */
    val NETWORK_APIS_OFF = listOf("rest", "rest-admin", "metrics-server", "websocket-support", "websocket-secure-support")
    /** Seconds between the runner's status lines (traffic metrics come with every second one). */
    const val STATUS_EVERY_SECONDS = 15
    /** Stops the node for the rest of the day once its traffic (in + out) reaches this. */
    const val DAILY_CAP_BYTES = 2_000_000_000L
    /** Stop: SIGTERM, then SIGKILL after this many seconds (the library's stop takes about 20 s). */
    const val STOP_GRACE_SECONDS = 25L

    /**
     * More flat-shape options (top level, next to mode and preset), for a relay that costs less: one
     * shard instead of all eight, without the filter and lightpush services (about 0.5 MB/min each way
     * on the Mini with v0.40.0-rc.3, against about 35/32 for a full relay). They work only in the flat
     * shape: in the structured one rc3 relays every shard.
     */
    val ENTRY_NODES = listOf(
        "/dns4/node-01.do-ams3.logos.test.status.im/tcp/30303/p2p/16Uiu2HAmN2cCRGr3UWnuvrguHWGPbey2KjCwiCRHE1ELYiPob9uH",
        "/dns4/node-02.do-ams3.logos.test.status.im/tcp/30303/p2p/16Uiu2HAmPafWwkUdmfNmm9agyNaKhHPkwLKRJx2WzP4YxCtZpsGT",
        "/dns4/node-01.gc-us-central1-a.logos.test.status.im/tcp/30303/p2p/16Uiu2HAmF2zynDrd5N4C3feScpojZy7B7guRcqtVhvynTrmUWqcG",
        "/dns4/node-02.gc-us-central1-a.logos.test.status.im/tcp/30303/p2p/16Uiu2HAmNaXL7SXLyAyqAPxpBDayVnD9R9S5AyMZUhoK6C2L5uEc",
        "/dns4/node-01.ac-cn-hongkong-c.logos.test.status.im/tcp/30303/p2p/16Uiu2HAmLMrXFsmuf8vB9hffn9DuKmjeY1uTsCjZwDrVyBtcBB45",
        "/dns4/node-02.ac-cn-hongkong-c.logos.test.status.im/tcp/30303/p2p/16Uiu2HAmUZVardTBhqmmTK6wHUAm3SB66mEv5SdfoKwf2X77wTk9",
    )

    val EXTRA: Map<String, Any> = linkedMapOf(
        "shard" to listOf(7), "filter" to false, "lightpush" to false,
        // 0.5.46: the logos.test fleet's nodes as of their key rotation on 2026-11-27 (logos-delivery
        // networks_config.nim LogosTestConf, as vpavlin/loam pins them). The node's built-in preset predates it,
        // so it dialled old peer ids and every send ended "Unable to send within retry time window".
        "entryNodes" to ENTRY_NODES,  // camelCase: v0.40.0-rc.3 refuses "entry-nodes" (tested on the Pixel)
    )

}

/** The messaging node's folder, files/waku: config.json and nodekey (owner-only), data/, output.log. */
class MessagingFiles(val dir: File) {
    val config = File(dir, "config.json")
    val nodekey = File(dir, "nodekey")
    val data = File(dir, "data")
    val output = File(dir, "output.log")
    val usage = File(dir, "usage.txt")
    /** "running" while the runner runs (its API socket is up then), else "stopped: <reason>"; read by the wallet process. */
    val state = File(dir, "state.txt")
    /** files/waku/api (0700) and the runner's API socket in it. */
    val apiDir = File(dir, "api")
    val apiSocket = File(apiDir, "api.sock")
    /** What server.py is told (set_waku_api) while the runner runs. */
    val wakuApi: String get() = "unix:${apiSocket.absolutePath}"

    fun mkdirs() {
        dir.mkdirs(); data.mkdirs()
    }

    /** Creates [apiDir] owner-only: the runner refuses to open its socket in a folder anyone else can enter. */
    fun privateApiDir() {
        apiDir.mkdirs()
        try {
            Files.setPosixFilePermissions(apiDir.toPath(), setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))
        } catch (_: Exception) {
            apiDir.setReadable(false, false); apiDir.setReadable(true, true)
            apiDir.setWritable(false, false); apiDir.setWritable(true, true)
            apiDir.setExecutable(false, false); apiDir.setExecutable(true, true)
        }
    }

    /** The node's private key: 32 random bytes, hex, made once and kept. */
    fun nodeKey(random: SecureRandom = SecureRandom()): String {
        val existing = try { nodekey.readText().trim() } catch (_: Exception) { "" }
        if (KEY.matches(existing)) return existing
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }
        writePrivate(nodekey, hex + "\n")
        return hex
    }

    /**
     * Writes config.json (the library's flat shape) and checks it by parsing it back, so the library
     * never gets a file it can't parse: when it can't, it logs the whole file, key included.
     * Returns null when the file is good, or the problem (never the contents).
     */
    fun writeConfig(
        key: String,
        meshMode: MeshMode = MeshMode.ONLINE,
        allowedPeers: List<String> = emptyList(),
        includePeerGate: Boolean = false,
    ): String? {
        val text = MessagingConfig.build(key, data.absolutePath, meshMode, allowedPeers, includePeerGate)
        writePrivate(config, text)
        return MessagingConfig.problem(config.readText(), key, meshMode, includePeerGate)
    }

    companion object {
        val KEY = Regex("^[0-9a-f]{64}$")

        /** Writes a file readable and writable by this app only (0600). */
        fun writePrivate(file: File, text: String) {
            val tmp = File(file.path + ".tmp")
            tmp.delete()
            tmp.createNewFile()
            try {
                Files.setPosixFilePermissions(tmp.toPath(), setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
            } catch (_: Exception) {
                tmp.setReadable(false, false); tmp.setReadable(true, true)
                tmp.setWritable(false, false); tmp.setWritable(true, true)
            }
            tmp.writeText(text)
            if (!tmp.renameTo(file)) throw IllegalStateException("couldn't write ${file.name}")
        }
    }
}

/** Start-time peer-gate configuration for the Waku runner's config.json. */
data class WakuStartGateConfig(
    val mode: MeshMode = MeshMode.ONLINE,
    val allowedPeers: List<String> = emptyList(),
    val includePeerGate: Boolean = false,
)

object MessagingConfig {
    fun build(
        key: String,
        dataPath: String,
        meshMode: MeshMode = MeshMode.ONLINE,
        allowedPeers: List<String> = emptyList(),
        includePeerGate: Boolean = false,
    ): String {
        val o = JSONObject()
        o.put("mode", MessagingSettings.MODE)
        o.put("preset", MessagingSettings.PRESET)
        o.put("nat", "none")                                        // never ask the router to open ports
        o.put("tcp-port", MessagingSettings.TCP_PORT)
        o.put("discv5-udp-port", MessagingSettings.DISCV5_UDP_PORT)
        for (k in MessagingSettings.NETWORK_APIS_OFF) o.put(k, false)
        o.put("local-storage-path", dataPath)
        o.put("nodekey", key)
        for ((k, v) in MessagingSettings.EXTRA) {
            // Note: logos-delivery treats an empty entryNodes list as unset, so the logos.test preset
            // still applies its own public entry nodes; peer-gate-mode "all" is what refuses them in Mesh only.
            val value = if (k == "entryNodes" && meshMode == MeshMode.MESH_ONLY) emptyList<String>() else v
            o.put(k, if (value is List<*>) JSONArray(value) else value)
        }
        if (includePeerGate && meshMode != MeshMode.ONLINE) {
            val clean = allowedPeers
                .map { it.trim() }
                .filter { MeshQr.isValidBase58PeerId(it) }
                .distinct()
            o.put("peer-gate-mode", meshMode.gateMode)
            o.put("allowed-peers", JSONArray(clean))
        }
        return o.toString(2) + "\n"
    }

    /** Null if `text` parses and holds what the node needs (flat shape, our key), else what is wrong. */
    fun problem(
        text: String,
        key: String,
        meshMode: MeshMode = MeshMode.ONLINE,
        includePeerGate: Boolean = false,
    ): String? {
        val o = try { JSONObject(text) } catch (_: Exception) { return "the messaging config doesn't parse" }
        if (o.has("messagingOverrides")) return "the messaging config isn't in the flat shape"
        if (o.optString("mode") != MessagingSettings.MODE || o.optString("preset") != MessagingSettings.PRESET) return "the messaging config has the wrong mode or preset"
        if (o.optString("nodekey") != key || !MessagingFiles.KEY.matches(key)) return "the messaging config has no valid node key"
        if (MessagingSettings.NETWORK_APIS_OFF.any { !o.has(it) || o.opt(it) != false } || o.has("rest-address") || o.has("rest-port")) return "the messaging config must keep the library's network APIs off"
        if (o.optString("local-storage-path").isEmpty()) return "the messaging config has no storage path"
        for ((k, v) in MessagingSettings.EXTRA) {
            val expected = if (k == "entryNodes" && meshMode == MeshMode.MESH_ONLY) emptyList<String>() else v
            val want = if (expected is List<*>) JSONArray(expected).toString() else expected.toString()
            if (!o.has(k) || o.get(k).toString() != want) return "the messaging config's $k isn't as set"
        }
        if (includePeerGate && meshMode != MeshMode.ONLINE) {
            if (o.optString("peer-gate-mode") != meshMode.gateMode) return "the messaging config's peer-gate-mode isn't as set"
            if (o.opt("allowed-peers") !is JSONArray) return "the messaging config's allowed-peers isn't a list"
        } else {
            if (o.has("peer-gate-mode") || o.has("allowed-peers")) return "the messaging config shouldn't carry peer gate keys"
        }
        return null
    }
}

/** What the runner reports, from its status and metric lines. */
data class MessagingStatus(
    val connection: String? = null,
    val peers: Int? = null,
    val rssKb: Long? = null,
    val bytesIn: Long? = null,
    val bytesOut: Long? = null,
    /** Bytes a minute since the previous reading of the traffic counters. */
    val inPerMinute: Long? = null,
    val outPerMinute: Long? = null,
    /** This Waku node's own peer id and multiaddrs, from the runner's startup info lines. */
    val peerId: String? = null,
    val multiaddrs: List<String> = emptyList(),
)

/**
 * Reads the runner's lines with plain string handling, no regular expressions: Android's regex engine
 * (ICU) is stricter than Java's, and a pattern Java accepted stopped the supervisor on the phone.
 */
object RunnerLines {
    /** The status after `line`, or the same status if the line says nothing about it. */
    fun apply(status: MessagingStatus, line: String): MessagingStatus {
        val status_ = line.substringAfter("[runner] status ", "")
        if (status_.isNotEmpty()) {
            val f = fields(status_)
            val peers = f["connected_peers"]?.toIntOrNull()
            val rss = f["rss_kb"]?.toLongOrNull()
            val connection = f["connection"] ?: return status
            return status.copy(connection = connection, peers = peers ?: status.peers, rssKb = rss ?: status.rssKb)
        }
        val info = line.substringAfter("[runner] info ", "")
        if (info.isNotEmpty()) {
            if (info.startsWith("MyPeerId:")) {
                val id = info.removePrefix("MyPeerId:").trim().trim('"')
                if (id.isNotEmpty() && id != "?") return status.copy(peerId = id)
            } else if (info.startsWith("MyMultiaddresses:")) {
                val raw = info.removePrefix("MyMultiaddresses:").trim()
                val addrs = parseMultiaddrs(raw)
                if (addrs.isNotEmpty()) return status.copy(multiaddrs = addrs)
            }
        }
        val metric = line.substringAfter("[runner] metric ", "")
        if (metric.startsWith("libp2p_network_bytes_total{") || metric.startsWith("libp2p_network_bytes{")) {
            val labels = metric.substringAfter('{').substringBefore('}')
            val value = metric.substringAfter('}').trim().substringBefore(' ').toDoubleOrNull()?.toLong() ?: return status
            return when {
                labels.contains("direction=\"in\"") -> status.copy(bytesIn = value)
                labels.contains("direction=\"out\"") -> status.copy(bytesOut = value)
                else -> status
            }
        }
        return status
    }

    /** Parses MyMultiaddresses as either a JSON array or a comma/space-separated list. */
    internal fun parseMultiaddrs(raw: String): List<String> {
        if (raw.isEmpty() || raw == "?") return emptyList()
        if (raw.startsWith("[")) {
            try {
                val arr = JSONArray(raw)
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val s = (arr.opt(i) as? String)?.trim()?.takeIf { it.startsWith("/") }
                    if (s != null) out += s
                }
                return out
            } catch (_: Exception) {
            }
        }
        return raw.split(',', ' ').map { it.trim().trim('"') }.filter { it.startsWith("/") }
    }

    /** "a=1 b=2" as a map. */
    private fun fields(text: String): Map<String, String> =
        text.split(' ').mapNotNull { p -> p.indexOf('=').takeIf { it > 0 }?.let { p.substring(0, it) to p.substring(it + 1) } }.toMap()

    /** The line with the node key replaced, so it can't reach the log even if the library prints it. */
    fun redact(line: String, key: String?) = if (key != null && key.isNotEmpty()) line.replace(key, "<nodekey>") else line
}

/**
 * The messaging node's traffic today (local date), across runs, kept in usage.txt. The runner's
 * counters start at zero with each run; [record] adds what grew since the last reading.
 */
class DataUsage(private val file: File, private val today: () -> String = { LocalDate.now().toString() }) {
    var day = ""; private set
    var todayIn = 0L; private set
    var todayOut = 0L; private set
    private var lastIn = 0L
    private var lastOut = 0L

    init { load() }

    private fun load() {
        try {
            val m = file.readLines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            day = m["day"] ?: ""; todayIn = m["in"]?.toLong() ?: 0; todayOut = m["out"]?.toLong() ?: 0
        } catch (_: Exception) {
        }
        rollDay()
    }

    private fun rollDay() {
        val d = today()
        if (d != day) { day = d; todayIn = 0; todayOut = 0 }
    }

    /** A new run of the runner: its counters start again from zero. */
    fun newRun() { lastIn = 0; lastOut = 0 }

    @Synchronized
    fun record(totalIn: Long?, totalOut: Long?) {
        rollDay()
        if (totalIn != null) { todayIn += if (totalIn >= lastIn) totalIn - lastIn else totalIn; lastIn = totalIn }
        if (totalOut != null) { todayOut += if (totalOut >= lastOut) totalOut - lastOut else totalOut; lastOut = totalOut }
        try { file.writeText("day=$day\nin=$todayIn\nout=$todayOut\n") } catch (_: Exception) {}
    }

    fun todayTotal(): Long { rollDay(); return todayIn + todayOut }
    fun capReached(cap: Long = MessagingSettings.DAILY_CAP_BYTES) = todayTotal() >= cap
}

/** Whether the messaging node may run now, and if not, why (in words for the screen). */
object MessagingPolicy {
    fun blocker(
        enabled: Boolean,
        metered: Boolean?,
        allowMobile: Boolean,
        capReached: Boolean,
        joinedHotspot: Boolean = false,
    ): String? {
        // A joined peer hotspot is local and costs no mobile data (even though its DHCP marks itself metered
        // and Android reports no default network while joined).
        val effectiveMetered = if (joinedHotspot) false else metered
        return when {
            !enabled -> "off"
            capReached -> "today's data cap of ${mb(MessagingSettings.DAILY_CAP_BYTES)} is reached; it starts again tomorrow"
            effectiveMetered == null -> "there is no network"
            effectiveMetered && !allowMobile -> "the phone is on a metered network (mobile data); turn on \"Also use mobile data\" to run it there"
            else -> null
        }
    }

    fun mb(bytes: Long): String = if (bytes >= 1_000_000_000) "%.2f GB".format(bytes / 1e9) else "%.1f MB".format(bytes / 1e6)

    /**
     * Whether a running messaging runner must restart because its hotspot binding or underlying
     * default network changed (so sockets bound to a dead network and stale startup multiaddrs clear).
     * Returns a plain log reason, or null when no restart is needed.
     */
    fun networkRestartReason(
        running: Boolean,
        blocker: String?,
        startedBindHandle: Long?,
        currentBindHandle: Long?,
        meshMode: MeshMode = MeshMode.ONLINE,
        startedDefaultNetwork: Long? = null,
        currentDefaultNetwork: Long? = null,
    ): String? {
        if (!running || blocker != null) return null
        if (startedBindHandle != currentBindHandle) {
            return MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED
        }
        if (currentBindHandle == null &&
            meshMode.dialsMesh &&
            startedDefaultNetwork != null &&
            currentDefaultNetwork != null &&
            startedDefaultNetwork != currentDefaultNetwork
        ) {
            return "default network changed"
        }
        return null
    }

    /**
     * Plain status line for the notification and Node screen from the runner's connection status and
     * connected-peer count. Always starts with "running" once the runner reports a status so
     * files/waku/state.txt records "running". On liblogosdelivery v0.40, connectionStatus reflects the
     * thinnest gossipsub shard mesh and can report "Disconnected" or "PartiallyConnected" while a
     * paired phone is connected (peers >= 1); never show "Disconnected" while peers are connected.
     */
    fun stateLine(connection: String?, peers: Int?): String {
        if (connection == null) return "starting"
        val n = peers ?: 0
        val unit = if (n == 1) "peer" else "peers"
        return when {
            connection == "Connected" -> "running: Connected, $n $unit"
            n > 0 -> "running: $n $unit"
            else -> "running: no peers yet"
        }
    }
}

/**
 * One pass of the orphan guard: the runner processes found at the start of the pass, unless the
 * supervisor owns its runner, get SIGTERM, and those of them still there after [graceMs] get SIGKILL.
 * A runner that appears during the pass (a supervisor just started one) is never touched.
 * Returns the pids it signalled.
 */
object OrphanGuard {
    fun pass(
        owned: () -> Boolean,
        runnerPids: () -> List<Int>,
        signal: (pid: Int, sig: Int) -> Unit,
        graceMs: Long = 5_000,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): List<Int> {
        if (owned()) return emptyList()
        val found = runnerPids()
        if (found.isEmpty()) return emptyList()
        found.forEach { signal(it, 15) }
        var waited = 0L
        while (runnerPids().any { it in found } && waited < graceMs) { sleep(250); waited += 250 }
        runnerPids().filter { it in found }.forEach { signal(it, 9) }
        return found
    }
}

/**
 * Starts or stops the messaging node when the switch, the network or the day's data use changes.
 * The service calls [update]; [startRunner] and [stopRunner] are the supervisor's.
 */
class MessagingController(
    private val usage: DataUsage,
    private val isRunning: () -> Boolean,
    private val startRunner: () -> Unit,
    private val stopRunner: (reason: String) -> Unit,
) {
    /** Why it isn't running (null while it may run). */
    @Volatile var blocker: String? = "off"; private set

    @Synchronized
    fun update(enabled: Boolean, metered: Boolean?, allowMobile: Boolean, joinedHotspot: Boolean = false) {
        val b = MessagingPolicy.blocker(enabled, metered, allowMobile, usage.capReached(), joinedHotspot)
        blocker = b
        if (b == null) {
            if (!isRunning()) startRunner()
        } else if (isRunning()) {
            stopRunner(b)
        }
    }
}

/**
 * Runs the messaging runner as a child process and keeps it running (restart with a backoff), with
 * its own state, apart from the blockchain node. [launch] starts the runner on the config file.
 * Whatever happens here is caught here: it never reaches the node's supervisor or the wallet.
 */
class MessagingSupervisor(
    private val files: MessagingFiles,
    private val usage: DataUsage,
    private val launch: (config: File) -> Process,
    private val log: (String) -> Unit,
    private val onChange: () -> Unit = {},
    private val random: SecureRandom = SecureRandom(),
    private val onStarted: (Process) -> Unit = {},
    private val meshGateConfig: () -> WakuStartGateConfig = { WakuStartGateConfig() },
    private val onStopped: () -> Unit = {},
) {
    @Volatile var status = MessagingStatus(); private set
    /** "starting", "connected, N peers", "stopped: <reason>" ... for the screen. */
    @Volatile var state = "stopped: off"; private set
    @Volatile private var stopRequested = false
    @Volatile private var process: Process? = null
    private var worker: Thread? = null
    private var key: String? = null

    @Volatile private var launching = false
    /** Set while the runner should be running under this supervisor (after launch, until it exits). */
    @Volatile private var watching = false

    /** The supervisor's thread is alive (running the runner, or waiting to restart it). */
    val running get() = worker?.isAlive == true

    /**
     * Whether a runner process belongs to this supervisor right now: only while it is being launched,
     * or while the handle the supervisor holds is of a live process. Any runner beyond that is an orphan.
     */
    val ownsRunner get() = launching || process?.isAlive == true

    /**
     * The supervisor's thread is alive and believes it watches a runner, but holds no live one: it is
     * stuck (the case that left a runner unwatched on the phone). Not while launching or waiting to restart.
     */
    val stuck get() = running && watching && !launching && process?.isAlive != true

    /** Restarts a stuck supervisor: its thread is interrupted and a fresh one started. True if it was stuck. */
    @Synchronized
    fun recoverIfStuck(): Boolean {
        if (!stuck) return false
        log("messaging: the supervisor was stuck without its runner; starting it again")
        val w = worker
        w?.interrupt()
        w?.join(10_000)
        process = null
        watching = false
        worker = null
        start()
        return true
    }

    @Synchronized
    fun start() {
        if (worker?.isAlive == true) return
        stopRequested = false
        debugAbandon = false
        // counts as launching from this moment, so a guard pass meanwhile never takes the new runner for an orphan
        launching = true
        worker = thread(name = "messaging-supervisor", isDaemon = true) {
            try {
                loop()
            } catch (e: Throwable) {
                launching = false
                // never leave a runner behind that nothing watches or can stop
                process?.let { p -> p.destroy(); if (!p.waitFor(MessagingSettings.STOP_GRACE_SECONDS, TimeUnit.SECONDS)) p.destroyForcibly() }
                process = null
                try { onStopped() } catch (_: Exception) {}
                log("messaging: supervisor error: ${e.javaClass.simpleName}: ${e.message}")
                setState("stopped: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                launching = false                          // the thread is over (e.g. config problem, cap): nothing launches
            }
        }
    }

    /** Stops the runner (SIGTERM, then SIGKILL after STOP_GRACE_SECONDS) and the restarts. Blocks until done. */
    fun stop(reason: String) {
        stopRequested = true
        val p = process
        if (p != null) {
            log("messaging: stopping ($reason)")
            p.destroy()
            if (!p.waitFor(MessagingSettings.STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                log("messaging: didn't stop in ${MessagingSettings.STOP_GRACE_SECONDS} s, killing it")
                p.destroyForcibly()
                p.waitFor(5, TimeUnit.SECONDS)
            }
        }
        worker?.interrupt()
        worker?.join(10_000)
        setState("stopped: $reason")
    }

    private fun setState(s: String) {
        state = s
        try { files.state.writeText(if (s == "starting" || s.startsWith("connected") || s.startsWith("running")) "running\n" else "$s\n") } catch (_: Exception) {}
        onChange()
    }

    private fun loop() {
        var backoff = 10L
        while (!stopRequested) {
            files.mkdirs()
            val k = files.nodeKey(random).also { key = it }
            val gateCfg = meshGateConfig()
            files.writeConfig(k, gateCfg.mode, gateCfg.allowedPeers, gateCfg.includePeerGate)?.let { problem ->
                log("messaging: not started, $problem")
                setState("stopped: $problem")
                return
            }
            if (usage.capReached()) {
                setState("stopped: today's data cap of ${MessagingPolicy.mb(MessagingSettings.DAILY_CAP_BYTES)} is reached")
                return
            }
            usage.newRun(); lastIn = null; lastOut = null
            status = MessagingStatus()
            setState("starting")
            val started = System.currentTimeMillis()
            if (stopRequested) {
                launching = false
                return
            }
            launching = true
            val p = try { launch(files.config) } catch (e: Exception) {
                launching = false
                log("messaging: couldn't start the runner: $e")
                setState("stopped: couldn't start the runner")
                return
            }
            if (stopRequested) {
                launching = false
                Thread.interrupted()
                p.destroy()
                if (!p.waitFor(MessagingSettings.STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    p.waitFor(5, TimeUnit.SECONDS)
                }
                try { onStopped() } catch (_: Exception) {}
                return
            }
            process = p
            watching = true
            launching = false
            log("messaging: started")
            try { onStarted(p) } catch (_: Exception) {}
            try {
                p.inputStream.bufferedReader().forEachLine { raw -> onLine(raw) }
            } catch (_: java.io.IOException) {
                // the runner's output closed under us (it was stopped): fall through to waitFor
            }
            // anything else thrown while reading goes up to start()'s catch, which stops the runner
            val code = p.waitFor()
            watching = false
            process = null
            try { onStopped() } catch (_: Exception) {}
            if (stopRequested) return
            if (System.currentTimeMillis() - started > 10 * 60_000) backoff = 10
            log("messaging: the runner exited (code $code); restarting in $backoff s")
            setState("stopped: exited (code $code), restarting in $backoff s")
            try { Thread.sleep(backoff * 1000) } catch (_: InterruptedException) { return }
            backoff = minOf(backoff * 2, 300)
        }
    }

    /**
     * Debug builds and tests, for the orphan guard: at the runner's next line the supervisor loses its
     * runner and gets stuck (it drops the handle and stops reading), leaving the runner unwatched.
     */
    @Volatile var debugAbandon = false

    private fun onLine(raw: String) {
        if (debugAbandon) {
            process = null
            Thread.sleep(Long.MAX_VALUE)                   // stuck until recoverIfStuck() interrupts it
        }
        val line = RunnerLines.redact(raw, key)
        appendCapped(line)
        var next = RunnerLines.apply(status, line)
        if (next == status) return
        next = withRates(status, next, System.currentTimeMillis())
        status = next
        if (next.bytesIn != null || next.bytesOut != null) usage.record(next.bytesIn, next.bytesOut)
        // on v0.40 connectionStatus is the thinnest mesh among subscribed shards, so it can report
        // "Disconnected" or "PartiallyConnected" while connected to a paired peer (MessagingPolicy.stateLine)
        setState(MessagingPolicy.stateLine(next.connection, next.peers))
        if (usage.capReached() && !stopRequested) {
            // stop from another thread: this one is reading the runner's output
            thread(name = "messaging-cap") { stop("today's data cap of ${MessagingPolicy.mb(MessagingSettings.DAILY_CAP_BYTES)} is reached") }
        }
    }

    private var lastIn: Pair<Long, Long>? = null       // (time ms, bytes) of the previous reading
    private var lastOut: Pair<Long, Long>? = null

    /** Adds the bytes-a-minute rates since the previous counter readings (logged once per pair, for the record). */
    private fun withRates(old: MessagingStatus, new: MessagingStatus, now: Long): MessagingStatus {
        var s = new
        if (new.bytesIn != null && new.bytesIn != old.bytesIn) {
            lastIn?.let { (t, b) -> if (now > t && new.bytesIn >= b) s = s.copy(inPerMinute = (new.bytesIn - b) * 60_000 / (now - t)) }
            lastIn = now to new.bytesIn
        }
        if (new.bytesOut != null && new.bytesOut != old.bytesOut) {
            lastOut?.let { (t, b) -> if (now > t && new.bytesOut >= b) s = s.copy(outPerMinute = (new.bytesOut - b) * 60_000 / (now - t)) }
            lastOut = now to new.bytesOut
            if (s.inPerMinute != null && s.outPerMinute != null) {
                log("messaging: traffic ${MessagingPolicy.mb(s.inPerMinute!!)}/min in, ${MessagingPolicy.mb(s.outPerMinute!!)}/min out; " +
                    "since start ${MessagingPolicy.mb(new.bytesIn ?: 0)} in, ${MessagingPolicy.mb(new.bytesOut)} out")
            }
        }
        return s
    }

    private fun appendCapped(line: String) {
        try {
            if (files.output.length() > 2L * 1024 * 1024) {
                val old = File(files.output.path + ".1"); old.delete(); files.output.renameTo(old)
            }
            files.output.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }
}
