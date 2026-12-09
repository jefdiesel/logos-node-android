package io.github.jefdiesel.logosnode

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Where everything lives, all inside the app's own storage (files/node). */
class NodeFiles(context: Context) {
    val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
    val home = File(context.filesDir, "node")          // HOME and working directory
    val tmp = File(home, "tmp")                        // TMPDIR
    val state = File(home, "state")                    // the node's database
    val nodeLogs = File(home, "logs")                  // the node's own (rolling) log files
    val config = File(home, "user_config.yaml")
    val keystore = File(home, "keystore.yaml")
    val output = File(home, "output.log")              // the node's stdout and stderr, plus app events
    val importStatus = File(home, "import-status.txt")  // the last snapshot import or go-back, for the screen
    val previousState = File(home, "state.previous")    // kept by an import (see Snapshot.kt)
    val replayInfo = File(home, "replay-info.txt")      // how the last start replayed its stored blocks (ReplayInfo)
    val binaryRecord = File(home, "state-node.sha256")  // the node binary that last ran on the state (NodeBinaryRecord)
    val wanted = File(home, "node-wanted.txt")          // "on" after Start, "off" after Stop (AutoStart)
    /** files/node/api: the node API's Unix socket folder (0700; patch 0002, NodeApi), and the socket in it. */
    val apiDir = File(home, "api")
    val apiSocket = File(apiDir, "api.sock")

    /** Creates [apiDir] owner-only: the patched node refuses to start its API in a folder anyone else can enter. */
    fun privateApiDir() {
        apiDir.mkdirs()
        android.system.Os.chmod(apiDir.path, 448)                  // 0700
    }

    /**
     * files/node/logos-blockchain-node, a link to the bundled binary. Started through it, the node's
     * command line carries its usual name, which the web app looks for (pgrep -f logos-blockchain-node).
     */
    val link = File(home, LINK_NAME)

    /** What to run: the link when it works, else the binary itself. */
    val launcher: File get() = if (link.exists()) link else binary

    fun mkdirs() {
        listOf(home, tmp, state, nodeLogs).forEach { it.mkdirs() }
    }

    /**
     * (Re)creates the link when it doesn't point at this install's binary (its folder changes with
     * every install). The new link is made under a temporary name, checked by running it, and then
     * renamed into place, so the two processes of the app can both call this safely.
     */
    fun linkBinary() = synchronized(NodeFiles::class.java) {
        val current = try {
            android.system.Os.readlink(link.path)
        } catch (_: Exception) {
            null
        }
        if (current == binary.path) return@synchronized
        val tmp = File(home, "$LINK_NAME.tmp-${android.os.Process.myPid()}")
        try {
            tmp.delete()
            android.system.Os.symlink(binary.path, tmp.path)
            val p = ProcessBuilder(tmp.path, "--version").redirectErrorStream(true).start()
            p.inputStream.readBytes()
            if (p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0) {
                android.system.Os.rename(tmp.path, link.path)
            } else {
                p.destroyForcibly()
            }
        } catch (_: Exception) {
        } finally {
            tmp.delete()
        }
    }

    /** files/node/profile.txt: this phone's own values for the mobile-mode levers, for testing them (NodeProfileConfig). */
    val profileOverrides = File(home, "profile.txt")
    /** files/node/battery-stats.txt: the mobile-mode counters (BatteryStats). */
    val batteryStats = File(home, "battery-stats.txt")
    /** files/node/mobile-state.json: the mobile-mode setting and what it does now, written by the service for the wallet page. */
    val mobileState = File(home, "mobile-state.json")
    /** The light config is checked here (next to keystore.yaml, which it needs) before the node runs on it. */
    val checkConfig = File(home, "user_config.check.yaml")

    fun profileOverrideLines(): List<String> = try { profileOverrides.readLines() } catch (_: Exception) { emptyList() }

    /**
     * The user config, in the same shape as install.sh writes it, plus [swarm]: the profile's lines under
     * `network: backend:` (NodeProfileConfig.swarmLines; none for the node's defaults). Written to [target].
     * In [MeshMode.ONLINE], output is byte-identical to the legacy config (no peer_gate, default initial_peers).
     * In [MeshMode.MESH_ONLY], initial_peers is empty so public bootstrap peers are not dialed, and peer_gate
     * starts in mode "all". In [MeshMode.BRIDGE], initial_peers stays and peer_gate starts in mode "local".
     */
    fun writeConfig(
        swarm: List<String> = emptyList(),
        target: File = config,
        meshMode: MeshMode = MeshMode.ONLINE,
        allowedPeers: List<String> = emptyList(),
        includePeerGate: Boolean = supportsPeerGate,
    ) {
        val overrides = try {
            bootstrapOverrides.readLines()
        } catch (_: Exception) {
            emptyList()
        }
        target.writeText(
            buildConfig(
                nodeLogsPath = nodeLogs.absolutePath,
                statePath = state.absolutePath,
                swarm = swarm,
                meshMode = meshMode,
                allowedPeers = allowedPeers,
                bootstrapOverrideLines = overrides,
                includePeerGate = includePeerGate,
            )
        )
    }

    /** files/node/bootstrap.txt: this phone's own values for the two settings below, for testing them. */
    val bootstrapOverrides = File(home, "bootstrap.txt")

    companion object {
        const val BINARY_NAME = "liblogosnode.so"
        const val LINK_NAME = "logos-blockchain-node"
        const val API_PORT = 18180

        /** The app's defaults for the node's bootstrap wait and offline grace (null: the node's own). */
        val PROLONGED_BOOTSTRAP_PERIOD: String? = null
        val GRACE_PERIOD: String? = null
        /** Longer offline grace used in Mesh only and Bridge modes, unless bootstrap.txt overrides it. */
        const val MESH_GRACE_PERIOD = "24h"
        private val DURATION = Regex("^\\d{1,6}(s|m|h)$")
        private val YAML_PEER_ID = Regex("^[A-Za-z0-9]+$")

        /** Only the "gate" node binary knows network.backend.peer_gate (patch 0004). */
        val supportsPeerGate: Boolean get() = BuildConfig.NODE_VARIANT == "gate"

        fun gracePeriodFor(mode: MeshMode): String? = when (mode) {
            MeshMode.ONLINE -> GRACE_PERIOD
            MeshMode.MESH_ONLY, MeshMode.BRIDGE -> MESH_GRACE_PERIOD
        }

        fun initialPeersLines(mode: MeshMode): List<String> =
            if (mode == MeshMode.MESH_ONLY) {
                listOf("    initial_peers: []")
            } else {
                listOf("    initial_peers:") + INITIAL_PEERS.map { "    - $it" }
            }

        fun peerGateLines(
            mode: MeshMode,
            allowedPeers: List<String> = emptyList(),
            includePeerGate: Boolean = supportsPeerGate,
        ): List<String> {
            if (!includePeerGate || mode == MeshMode.ONLINE) return emptyList()
            val clean = allowedPeers.map { it.trim() }.filter { YAML_PEER_ID.matches(it) }.distinct()
            val out = mutableListOf(
                "    peer_gate:",
                "      mode: ${mode.gateMode}",
            )
            if (clean.isEmpty()) {
                out += "      peers: []"
            } else {
                out += "      peers:"
                for (p in clean) out += "      - $p"
            }
            return out
        }

        fun buildConfig(
            nodeLogsPath: String,
            statePath: String,
            swarm: List<String> = emptyList(),
            meshMode: MeshMode = MeshMode.ONLINE,
            allowedPeers: List<String> = emptyList(),
            bootstrapOverrideLines: List<String> = emptyList(),
            includePeerGate: Boolean = supportsPeerGate,
        ): String {
            val lines = listOf("network:", "  backend:") +
                initialPeersLines(meshMode) +
                peerGateLines(meshMode, allowedPeers, includePeerGate) +
                swarm +
                listOf(
                    "api:",
                    "  backend:",
                    "    listen_address: 127.0.0.1:$API_PORT",
                    // with no origin listed the node answers CORS with "*", so any website open in the phone's
                    // browser could send JSON to the wallet endpoints; this lets only the wallet's page origin in, as
                    // install.sh's --http-cors-origin does. Other apps are not browsers: see android/LOCAL-APIS.md.
                    "    cors_origins:",
                    "    - http://127.0.0.1:${WalletServer.PORT}",
                    "tracing:",
                    "  logger:",
                    "    file:",
                    "      directory: $nodeLogsPath",
                    "      prefix: node",
                    "state:",
                    "  base_folder: $statePath",
                ) + bootstrapLines(meshMode, bootstrapOverrideLines)
            return lines.joinToString("\n", postfix = "\n")
        }

        fun bootstrapLines(mode: MeshMode = MeshMode.ONLINE, overrideLines: List<String> = emptyList()): List<String> {
            val override = overrideLines.mapNotNull { line ->
                val (k, v) = line.split('=', limit = 2).map { it.trim() }.takeIf { it.size == 2 } ?: return@mapNotNull null
                if (DURATION.matches(v)) k to v else null
            }.toMap()
            val pbp = override["prolonged_bootstrap_period"] ?: PROLONGED_BOOTSTRAP_PERIOD
            val grace = override["grace_period"] ?: gracePeriodFor(mode)
            if (pbp == null && grace == null) return emptyList()
            return listOf("cryptarchia:", "  service:", "    bootstrap:") +
                listOfNotNull(pbp?.let { "      prolonged_bootstrap_period: $it" }) +
                (grace?.let { listOf("      offline_grace_period:", "        grace_period: $it") } ?: emptyList())
        }
        val INITIAL_PEERS = listOf(
            "/ip4/65.109.51.37/udp/3000/quic-v1/p2p/12D3KooWFrouXfmrR4nsLMtE7wu15DoMJ6VtoUtHinREZCvbWHar",
            "/ip4/65.109.51.37/udp/3001/quic-v1/p2p/12D3KooWJRGau8M1rjT7R5e4YYsgdFhsMX35nRDtMwCDjxQkXAHz",
            "/ip4/65.109.51.37/udp/3002/quic-v1/p2p/12D3KooWQXJavMDTRscjauFSgVAB1VLB6Rzpy2uY5SU9Tk7927tb",
            "/ip4/65.109.51.37/udp/50001/quic-v1/p2p/12D3KooWSQc7CcGtvWDPF1yCbBthFnQjprfCVHmfmNDUrSmqQsU1",
        )
    }
}

/** The capped log file: output.log up to 4 MB, then it moves to output.log.1 (one old file kept). */
class NodeLog(private val file: File) {
    private val ansi = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
    private val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /** A line from the app itself, marked [app]. */
    fun app(message: String) = write("${time.format(Date())} [app] $message")

    /** A line the node printed. */
    fun node(line: String) = write(ansi.replace(line, ""))

    @Synchronized
    private fun write(line: String) {
        try {
            file.parentFile?.mkdirs()
            if (file.length() > MAX_BYTES) {
                val old = File(file.path + ".1")
                old.delete()
                file.renameTo(old)
            }
            file.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }

    /** The last [lines] lines, read from the end of the file. */
    fun tail(lines: Int): String {
        if (!file.exists()) return ""
        return try {
            RandomAccessFile(file, "r").use { f ->
                val start = maxOf(0L, f.length() - 64 * 1024)
                f.seek(start)
                val bytes = ByteArray((f.length() - start).toInt())
                f.readFully(bytes)
                String(bytes).trimEnd('\n').split('\n').takeLast(lines).joinToString("\n")
            }
        } catch (e: Exception) {
            "(cannot read the log: ${e.message})"
        }
    }

    companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
    }
}

/**
 * Running nodes of this app, found in /proc (an app only sees its own processes there): the binary or
 * its link, started with the config file. Short calls such as --show-config are not counted.
 */
object NodeProcesses {
    fun pids(): List<Int> =
        File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            val argv = try {
                File(dir, "cmdline").readText().split('\u0000')
            } catch (_: Exception) {
                emptyList()
            }
            val name = argv.firstOrNull().orEmpty().substringAfterLast('/')
            val isNode = name == NodeFiles.BINARY_NAME || name == NodeFiles.LINK_NAME
            if (isNode && argv.getOrNull(1) == "user_config.yaml") dir.name.toInt() else null
        }

    /** Resident memory of a process in MB, from /proc/<pid>/status. */
    fun rssMb(pid: Int): Long? = try {
        File("/proc/$pid/status").readLines().firstOrNull { it.startsWith("VmRSS:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toLong()?.div(1024)
    } catch (_: Exception) {
        null
    }
}
