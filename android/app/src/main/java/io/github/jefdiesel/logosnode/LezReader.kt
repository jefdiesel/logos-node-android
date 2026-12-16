package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

// Local LEZ reader: runs the bundled LEZ indexer (liblezindexer.so) as a child process of
// NodeService, fed strictly by this phone's own blockchain node through LezReaderRelay.
// No outside network, no wallet keys, no PIN, no wallet endpoints.
//
// Known limit:
// - Other apps on the phone can still query the indexer's JSON-RPC on 127.0.0.1, which serves only
//   public chain data (though they could also make it do work).

/** Constants for the local LEZ reader process, polling, backoff and caps. */
object LezReaderSettings {
    const val BINARY_NAME = "liblezindexer.so"
    const val PREFS_NAME = "lez_reader"
    const val PREF_ENABLED = "enabled"

    /** Stop: destroy(), wait 10 s, then destroyForcibly(). */
    const val STOP_GRACE_SECONDS = 10L
    /** Restart with backoff if the indexer does not log its bound 127.0.0.1 RPC port within 60 s. */
    const val PORT_BIND_TIMEOUT_MS = 60_000L
    /** Status polling interval while the indexer runs. */
    const val POLL_INTERVAL_MS = 10_000L
    /** Per-call HTTP timeout for local 127.0.0.1 JSON-RPC status reads. */
    const val RPC_TIMEOUT_MS = 5_000
    /** Maximum bytes read from a local JSON-RPC status reply. */
    const val MAX_RPC_REPLY_BYTES = 64 * 1024
    /** Show "Starting…" while not answering during the first 2 minutes, then "Not answering." */
    const val NOT_ANSWERING_GRACE_MS = 2 * 60_000L
    /** Measure files/lez-reader/data disk usage at most once a minute. */
    const val DISK_MEASURE_INTERVAL_MS = 60_000L
    /** Keep at most the last 1 MiB of files/lez-reader/indexer.log. */
    const val MAX_LOG_BYTES = 1024L * 1024L
    /** Crash restart backoff: 10 s, 30 s, 60 s, then every 5 minutes. */
    val BACKOFF_SECONDS = longArrayOf(10L, 30L, 60L, 300L)
    /** Reset backoff after running cleanly for at least 10 minutes. */
    const val BACKOFF_RESET_AFTER_MS = 10 * 60_000L
    /** How often to check whether the node's private API socket answers while waiting to start. */
    const val NODE_WAIT_POLL_MS = 2_000L
}

/** Files owned by the local LEZ reader under files/lez-reader/. */
class LezReaderFiles(val dir: File) {
    val config = File(dir, "indexer.json")
    val data = File(dir, "data")
    val tmp = File(dir, "tmp")
    val logFile = File(dir, "indexer.log")

    private val ansi = Regex("\u001B\\[[0-9;?]*[A-Za-z]")

    fun mkdirs() {
        dir.mkdirs()
        data.mkdirs()
        tmp.mkdirs()
    }

    /** Writes indexer.json owner-only (0600) because it carries this start's relay secret. */
    fun writeConfig(relayPort: Int, password: String, channelId: String) {
        mkdirs()
        val json = LezReaderConfig.build(relayPort, password, channelId)
        MessagingFiles.writePrivate(config, json)
    }

    /**
     * Appends one line to [logFile], stripping ANSI escapes and redacting [secretToRedact] so the
     * relay password can never reach disk even if the indexer echoes its config. Keeps the last 1 MiB.
     */
    @Synchronized
    fun appendLog(line: String, secretToRedact: String? = null) {
        try {
            dir.mkdirs()
            var clean = ansi.replace(line, "")
            if (!secretToRedact.isNullOrEmpty()) {
                clean = clean.replace(secretToRedact, "<secret>")
            }
            logFile.appendText(clean + "\n", StandardCharsets.UTF_8)
            trimLogIfNeeded()
        } catch (_: Exception) {
        }
    }

    private fun trimLogIfNeeded() {
        val len = logFile.length()
        if (len <= LezReaderSettings.MAX_LOG_BYTES) return
        // Keep the tail half (~512 KiB) starting at a line boundary so tail(40) stays full and the file stays <= 1 MiB.
        val keep = LezReaderSettings.MAX_LOG_BYTES / 2L
        val start = maxOf(0L, len - keep)
        val tailBytes = RandomAccessFile(logFile, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            buf
        }
        var offset = 0
        if (start > 0L) {
            while (offset < tailBytes.size && tailBytes[offset] != '\n'.code.toByte()) offset++
            if (offset < tailBytes.size) offset++
        }
        val tmpFile = File(dir, "indexer.log.tmp")
        tmpFile.outputStream().use { out ->
            out.write(tailBytes, offset, tailBytes.size - offset)
        }
        if (!tmpFile.renameTo(logFile)) {
            tmpFile.delete()
        }
    }

    /** Returns the last [lines] lines of [logFile], or empty string if absent. */
    @Synchronized
    fun tailLog(lines: Int = 40): String {
        if (!logFile.isFile || lines <= 0) return ""
        return try {
            RandomAccessFile(logFile, "r").use { f ->
                val len = f.length()
                if (len == 0L) return ""
                // Read up to 256 KiB from the end (file itself is capped at 1 MiB) so long Rust log lines still yield 40 lines.
                val window = minOf(len, 256L * 1024L)
                val start = len - window
                f.seek(start)
                val bytes = ByteArray(window.toInt())
                f.readFully(bytes)
                val text = String(bytes, StandardCharsets.UTF_8).trimEnd('\n')
                if (text.isEmpty()) "" else text.split('\n').takeLast(lines).joinToString("\n")
            }
        } catch (e: Exception) {
            "(cannot read the log: ${e.message})"
        }
    }

    /** Total size in bytes of all files under [data]. */
    fun dataBytes(): Long {
        if (!data.exists()) return 0L
        return try {
            var total = 0L
            data.walkTopDown().forEach { f ->
                if (f.isFile) total += f.length()
            }
            total
        } catch (_: Exception) {
            0L
        }
    }

    /** True if [data] contains at least one file (an empty folder does not count as data). */
    fun hasData(): Boolean {
        if (!data.exists()) return false
        return try {
            data.walkTopDown().any { it.isFile }
        } catch (_: Exception) {
            false
        }
    }

    /** Deletes files/lez-reader/data recursively. Caller must stop the indexer first. */
    fun deleteData(): Boolean {
        if (!data.exists()) return true
        return try {
            data.deleteRecursively()
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        fun defaultDir(filesDir: File): File = File(filesDir, "lez-reader")
        fun binary(nativeLibDir: String): File = File(nativeLibDir, LezReaderSettings.BINARY_NAME)
    }
}

/** Caches disk size measurements of files/lez-reader/data so the directory is walked at most once a minute. */
class LezReaderDiskTracker(
    private val files: LezReaderFiles,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private var lastMeasuredAtMs: Long = Long.MIN_VALUE
    private var cachedBytes: Long = 0L
    private var cachedHasData: Boolean = false

    @Synchronized
    fun measure(force: Boolean = false): Pair<Long, Boolean> {
        val now = clockMs()
        if (force || lastMeasuredAtMs == Long.MIN_VALUE || now - lastMeasuredAtMs >= LezReaderSettings.DISK_MEASURE_INTERVAL_MS) {
            cachedBytes = files.dataBytes()
            cachedHasData = files.hasData()
            lastMeasuredAtMs = now
        }
        return cachedBytes to cachedHasData
    }

    @Synchronized
    fun invalidate() {
        lastMeasuredAtMs = Long.MIN_VALUE
    }
}

/** Config builder and availability checks for the local LEZ indexer. */
object LezReaderConfig {
    /** Slots of Logos chain history per read from the node (the indexer's own default is 10,000). */
    const val BACKFILL_BATCH_SLOTS = 500
    const val UNAVAILABLE_NO_BINARY = "Not in this build."
    const val UNAVAILABLE_NO_SOCKET = "Needs a node build with a private socket."
    const val UNAVAILABLE_NO_CHANNEL = "This network doesn't name its LEZ channel."

    /** Validates a LEZ channel id (64 hex chars). */
    fun isValidChannelId(channelId: String?): Boolean = LnsNameResolver.isValidLezChannelId(channelId)

    /** Returns why the LEZ reader cannot run on this device/profile, or null when it can. */
    fun unavailableReason(
        binaryPresent: Boolean,
        hasPrivateSocket: Boolean,
        channelId: String?,
    ): String? = when {
        !binaryPresent -> UNAVAILABLE_NO_BINARY
        !hasPrivateSocket -> UNAVAILABLE_NO_SOCKET
        !isValidChannelId(channelId) -> UNAVAILABLE_NO_CHANNEL
        else -> null
    }

    /**
     * Builds the fresh JSON config written to `files/lez-reader/indexer.json` before each start.
     * Always points at the local relay on 127.0.0.1 with this start's Basic-auth secret and keeps
     * `allow_chain_reset` false.
     */
    fun build(relayPort: Int, password: String, channelId: String): String {
        require(relayPort in 1..65535) { "bad relay port" }
        require(password.isNotEmpty()) { "empty relay password" }
        require(isValidChannelId(channelId)) { "invalid LEZ channel id" }
        val auth = JSONObject()
            .put("username", LezReaderRelayPolicy.USERNAME)
            .put("password", password)
        val bedrock = JSONObject()
            .put("addr", "http://127.0.0.1:$relayPort")
            .put("auth", auth)
        val root = JSONObject()
            .put("consensus_info_polling_interval", "5s")
            .put("bedrock_config", bedrock)
            .put("channel_id", channelId)
            .put("allow_chain_reset", false)
            .put("event_filter", "archival")
            // The indexer gives up on any node request after 30 s. Its default of 10,000 slots per read came to
            // 45-58 MB near the chain's tip in a desktop run and never finished; 500 slots keeps each read a few MB,
            // well inside that limit even with the phone's node doing the work.
            .put("backfill_batch_slots", BACKFILL_BATCH_SLOTS)
        return root.toString(2) + "\n"
    }

    /** Builds config JSON from a loaded network profile, or returns null when the profile has no valid channel id. */
    fun buildForProfile(profile: LnsNameResolver.Lez04Config, relayPort: Int, password: String): String? {
        val ch = profile.lezChannelId?.takeIf { isValidChannelId(it) } ?: return null
        return build(relayPort, password, ch)
    }
}

/**
 * Local-only JSON-RPC client for the indexer's status endpoints (`getStatus`, `getLastFinalizedBlockId`).
 * Connects strictly to `http://127.0.0.1:<port>` with no redirects, a 5 s timeout and a 64 KiB cap.
 */
object LezReaderRpc {
    data class IndexerStatus(
        val state: String,
        val lastError: String?,
        val indexedBlockId: Long?,
        val stallReason: String?,
    )

    fun getStatus(port: Int, timeoutMs: Int = LezReaderSettings.RPC_TIMEOUT_MS): IndexerStatus? {
        val result = rpcCall(port, "getStatus", timeoutMs) ?: return null
        return parseStatus(result)
    }

    fun getLastFinalizedBlockId(port: Int, timeoutMs: Int = LezReaderSettings.RPC_TIMEOUT_MS): Long? {
        val result = rpcCall(port, "getLastFinalizedBlockId", timeoutMs) ?: return null
        return parseBlockId(result)
    }

    internal fun parseStatus(result: Any?): IndexerStatus? {
        val obj = result as? JSONObject ?: return null
        if (!obj.has("state") || obj.isNull("state")) return null
        val state = obj.optString("state", "").trim().takeIf { it.isNotEmpty() } ?: return null
        val lastError = if (!obj.has("last_error") || obj.isNull("last_error")) null
        else obj.optString("last_error", "").trim().takeIf { it.isNotEmpty() }
        val indexedBlockId = if (!obj.has("indexed_block_id") || obj.isNull("indexed_block_id")) null
        else parseBlockId(obj.opt("indexed_block_id"))
        val stallReason = if (!obj.has("stall_reason") || obj.isNull("stall_reason")) null
        else obj.opt("stall_reason")?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        return IndexerStatus(
            state = state,
            lastError = lastError,
            indexedBlockId = indexedBlockId,
            stallReason = stallReason,
        )
    }

    internal fun parseBlockId(value: Any?): Long? = when (value) {
        null, JSONObject.NULL -> null
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }

    /** Returns a [WatchRpcCaller] bound strictly to this phone's local indexer on `127.0.0.1:<port>`. */
    fun watchCaller(port: Int, timeoutMs: Int = LezReaderSettings.RPC_TIMEOUT_MS): WatchRpcCaller =
        object : WatchRpcCaller {
            override fun call(method: String, params: JSONArray, maxReplyBytes: Int): Any? =
                rpcCallStrict(port, method, params, maxReplyBytes, timeoutMs)
        }

    internal fun rpcCall(port: Int, method: String, timeoutMs: Int = LezReaderSettings.RPC_TIMEOUT_MS): Any? = try {
        rpcCallStrict(port, method, JSONArray(), LezReaderSettings.MAX_RPC_REPLY_BYTES, timeoutMs)
    } catch (_: Exception) {
        null
    }

    /**
     * Strict local JSON-RPC call to `http://127.0.0.1:<port>` (no redirects, bounded read).
     * Returns `null` only when the JSON-RPC reply explicitly has `"result": null`; throws
     * [WatchRpcException] on bad port, transport error, non-200 status, oversize reply, invalid JSON,
     * or a JSON-RPC error object.
     */
    @Throws(WatchRpcException::class)
    internal fun rpcCallStrict(
        port: Int,
        method: String,
        params: JSONArray,
        maxReplyBytes: Int = LezReaderSettings.MAX_RPC_REPLY_BYTES,
        timeoutMs: Int = LezReaderSettings.RPC_TIMEOUT_MS,
    ): Any? {
        if (port !in 1..65535) {
            throw WatchRpcException(WatchRpcException.Kind.UNREACHABLE, WatchReader.ERR_UNREACHABLE)
        }
        val reqBody = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .put("params", params)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        var conn: HttpURLConnection? = null
        return try {
            // Proxy.NO_PROXY: a proxy set on the phone must never see these local reads.
            conn = (URL("http://127.0.0.1:$port").openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                doOutput = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { it.write(reqBody) }
            if (conn.responseCode != 200) {
                throw WatchRpcException(WatchRpcException.Kind.UNREACHABLE, WatchReader.ERR_UNREACHABLE)
            }
            if (conn.contentLengthLong > maxReplyBytes.toLong()) {
                throw WatchRpcException(WatchRpcException.Kind.TOO_LARGE, WatchReader.ERR_BAD_REPLY)
            }
            val raw = readCapped(conn.inputStream, maxReplyBytes)
            val reply = try {
                JSONObject(String(raw, StandardCharsets.UTF_8))
            } catch (e: Exception) {
                throw WatchRpcException(WatchRpcException.Kind.BAD_REPLY, WatchReader.ERR_BAD_REPLY, e)
            }
            if (reply.has("error") && !reply.isNull("error")) {
                throw WatchRpcException(WatchRpcException.Kind.RPC_ERROR, WatchReader.ERR_BAD_REPLY)
            }
            if (!reply.has("result")) {
                throw WatchRpcException(WatchRpcException.Kind.BAD_REPLY, WatchReader.ERR_BAD_REPLY)
            }
            if (reply.isNull("result")) null else reply.get("result")
        } catch (e: WatchRpcException) {
            throw e
        } catch (e: ReplyTooLargeException) {
            throw WatchRpcException(WatchRpcException.Kind.TOO_LARGE, WatchReader.ERR_BAD_REPLY, e)
        } catch (e: IOException) {
            throw WatchRpcException(WatchRpcException.Kind.UNREACHABLE, WatchReader.ERR_UNREACHABLE, e)
        } catch (e: Exception) {
            throw WatchRpcException(WatchRpcException.Kind.BAD_REPLY, WatchReader.ERR_BAD_REPLY, e)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private class ReplyTooLargeException(message: String) : IOException(message)

    private fun readCapped(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw ReplyTooLargeException("RPC reply exceeded $maxBytes bytes")
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }
}

/** Snapshot of the LEZ reader's state for the Node screen and Details. */
data class LezReaderSnapshot(
    val enabled: Boolean = false,
    val unavailableReason: String? = null,
    val nodeRunning: Boolean = false,
    val processRunning: Boolean = false,
    val processStartedAtMs: Long = 0L,
    val answering: Boolean = false,
    val indexerState: String? = null,
    val lastError: String? = null,
    val stallReason: String? = null,
    val indexedBlockId: Long? = null,
    val lastFinalizedBlockId: Long? = null,
    val logosHeight: Long? = null,
    val retryDelaySeconds: Long? = null,
    val crashError: String? = null,
    val relayRequests: Long = 0L,
    val relayRefusals: Long = 0L,
    val relayBytes: Long = 0L,
    val diskBytes: Long = 0L,
    val hasData: Boolean = false,
    val rpcPort: Int = 0,
)

/** Plain user-facing lines for the Node screen's LEZ reader card. */
object LezReaderStatusText {
    const val MAX_ERROR_CHARS = 120

    /**
     * Exact status line for the LEZ reader card:
     * - Off: "Off."
     * - Starting: "Starting…"
     * - Syncing: "Reading the chain: LEZ block N."
     * - CaughtUp: "Up to date: LEZ block N."
     * - Error/Stalled: "Stopped: <last_error, first 120 chars>. Trying again." (or "…in 5 minutes.")
     * - Not answering while process runs: "Starting…" for the first 2 minutes, then "Not answering."
     */
    fun statusLine(s: LezReaderSnapshot, nowMs: Long = System.currentTimeMillis()): String {
        if (s.unavailableReason != null) return s.unavailableReason
        if (!s.enabled) return "Off."
        if (!s.nodeRunning) return "Waiting for the node."
        if (!s.processRunning) {
            if (s.retryDelaySeconds != null) {
                val err = s.crashError ?: s.lastError ?: s.stallReason ?: "stopped unexpectedly"
                return stoppedLine(err, s.retryDelaySeconds)
            }
            return "Starting…"
        }
        if (!s.answering) {
            val elapsed = if (s.processStartedAtMs > 0L) nowMs - s.processStartedAtMs else 0L
            return if (elapsed >= LezReaderSettings.NOT_ANSWERING_GRACE_MS) "Not answering." else "Starting…"
        }
        return when (s.indexerState) {
            "Starting" -> "Starting…"
            "Syncing" -> {
                val n = s.indexedBlockId
                if (n != null) "Reading the chain: LEZ block ${NodeScreenText.number(n)}." else "Reading the chain…"
            }
            "CaughtUp" -> {
                val n = s.indexedBlockId
                if (n != null) "Up to date: LEZ block ${NodeScreenText.number(n)}." else "Up to date."
            }
            "Error", "Stalled" -> {
                val err = s.lastError?.trim()?.takeIf { it.isNotEmpty() }
                    ?: s.stallReason?.trim()?.takeIf { it.isNotEmpty() }
                    ?: if (s.indexerState == "Stalled") "stalled" else "unknown error"
                stoppedLine(err, s.retryDelaySeconds)
            }
            else -> "Starting…"
        }
    }

    internal fun stoppedLine(rawError: String, retryDelaySeconds: Long?): String {
        val clean = rawError.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
            .trim()
            .ifEmpty { "unknown error" }
            .take(MAX_ERROR_CHARS)
        return if (retryDelaySeconds != null && retryDelaySeconds >= 300L) {
            "Stopped: $clean. Trying again in 5 minutes."
        } else {
            "Stopped: $clean. Trying again."
        }
    }

    /** Second line of the card: "Uses N MB on this phone." */
    fun diskLine(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / 1_000_000L
        return "Uses ${NodeScreenText.number(mb)} MB on this phone."
    }

    /** Technical one-liner for the closed Details section when the reader has live or relay metrics. */
    fun detailsLine(s: LezReaderSnapshot): String? {
        if (!s.processRunning && s.relayRequests == 0L) return null
        val parts = mutableListOf<String>()
        s.lastFinalizedBlockId?.let { parts += "finalized LEZ block ${NodeScreenText.number(it)}" }
        s.logosHeight?.let { parts += "Logos block ${NodeScreenText.number(it)}" }
        parts += "relay ${NodeScreenText.number(s.relayRequests)} requests (${NodeScreenText.number(s.relayRefusals)} refused, ${MessagingPolicy.mb(s.relayBytes)})"
        return "LEZ reader: " + parts.joinToString(", ") + "."
    }
}

/**
 * Supervises the LEZ indexer process and its local [LezReaderRelay], modeled on [MessagingSupervisor].
 *
 * Runs only while the switch is on, the blockchain node is running, and the node's private API
 * socket answers. Stops cleanly with the node (`destroy()`, wait 10 s, then `destroyForcibly()`).
 */
class LezReaderSupervisor(
    private val files: LezReaderFiles,
    private val diskTracker: LezReaderDiskTracker = LezReaderDiskTracker(files),
    private val channelIdProvider: () -> String?,
    private val binaryPresent: () -> Boolean,
    private val hasPrivateSocket: () -> Boolean,
    private val nodeRunning: () -> Boolean,
    private val nodeApiAnswers: () -> Boolean,
    private val nodeLogosHeight: () -> Long?,
    private val createRelay: (log: (String) -> Unit) -> LezReaderRelay?,
    private val launch: (configFile: File, dataDir: File) -> Process,
    private val killOrphans: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val rpcStatus: (Int) -> LezReaderRpc.IndexerStatus? = { LezReaderRpc.getStatus(it) },
    private val rpcFinalized: (Int) -> Long? = { LezReaderRpc.getLastFinalizedBlockId(it) },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val initialPollDelayMs: Long = 2_000L,
    private val portBindTimeoutMs: Long = LezReaderSettings.PORT_BIND_TIMEOUT_MS,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
) {
    @Volatile private var stopRequested = false
    @Volatile private var process: Process? = null
    @Volatile private var activeRelay: LezReaderRelay? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var poller: Thread? = null
    @Volatile private var portWatchdog: Thread? = null

    @Volatile private var currentSnapshot = LezReaderSnapshot()

    val running: Boolean get() = worker?.isAlive == true
    val processRunning: Boolean get() = process?.isAlive == true

    /** Latest snapshot enriched with live disk usage (measured at most once a minute) and relay counters. */
    fun snapshot(enabled: Boolean): LezReaderSnapshot {
        val reason = LezReaderConfig.unavailableReason(binaryPresent(), hasPrivateSocket(), channelIdProvider())
        val (diskBytes, hasData) = diskTracker.measure()
        val relayStats = activeRelay?.stats()
        val s = currentSnapshot
        return s.copy(
            enabled = enabled,
            unavailableReason = reason,
            nodeRunning = nodeRunning(),
            processRunning = process?.isAlive == true,
            relayRequests = relayStats?.requests ?: s.relayRequests,
            relayRefusals = relayStats?.refusals ?: s.relayRefusals,
            relayBytes = relayStats?.bytes ?: s.relayBytes,
            diskBytes = diskBytes,
            hasData = hasData,
        )
    }

    /** Refreshes the cached disk usage immediately (called after deleting data). */
    fun invalidateDiskCache() {
        diskTracker.invalidate()
    }

    @Synchronized
    fun start() {
        if (worker?.isAlive == true) return
        val reason = LezReaderConfig.unavailableReason(binaryPresent(), hasPrivateSocket(), channelIdProvider())
        if (reason != null) {
            currentSnapshot = currentSnapshot.copy(unavailableReason = reason, processRunning = false)
            log("lez-reader: not started ($reason)")
            return
        }
        stopRequested = false
        worker = thread(name = "lez-reader-supervisor", isDaemon = true) {
            try {
                loop()
            } catch (e: Throwable) {
                stopChildAndRelay("supervisor error: ${e.javaClass.simpleName}")
                log("lez-reader: supervisor error: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                stopChildAndRelay(null)
            }
        }
    }

    /** Stops the indexer (destroy, wait 10 s, destroyForcibly) and the relay. Blocks until done. */
    fun stop(reason: String) {
        stopRequested = true
        stopChildAndRelay(reason)
        val w = worker
        w?.interrupt()
        try { w?.join(12_000) } catch (_: InterruptedException) {}
        worker = null
        currentSnapshot = currentSnapshot.copy(
            processRunning = false,
            answering = false,
            retryDelaySeconds = null,
            crashError = null,
            rpcPort = 0,
        )
    }

    private fun stopChildAndRelay(reason: String?) {
        val watch = portWatchdog
        portWatchdog = null
        watch?.interrupt()

        val poll = poller
        poller = null
        poll?.interrupt()

        val p = process
        process = null
        if (p != null) {
            if (reason != null) log("lez-reader: stopping ($reason)")
            p.destroy()
            if (!p.waitFor(LezReaderSettings.STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                log("lez-reader: didn't stop in ${LezReaderSettings.STOP_GRACE_SECONDS} s, killing it")
                p.destroyForcibly()
                p.waitFor(5, TimeUnit.SECONDS)
            }
        }

        val r = activeRelay
        activeRelay = null
        if (r != null) {
            val st = r.stats()
            currentSnapshot = currentSnapshot.copy(
                relayRequests = st.requests,
                relayRefusals = st.refusals,
                relayBytes = st.bytes,
            )
            r.stop()
        }
    }

    private fun loop() {
        var backoffIdx = 0
        while (!stopRequested) {
            if (!nodeRunning()) return

            val channelId = channelIdProvider()
            val unavailable = LezReaderConfig.unavailableReason(binaryPresent(), hasPrivateSocket(), channelId)
            if (unavailable != null || channelId == null) {
                currentSnapshot = currentSnapshot.copy(unavailableReason = unavailable, processRunning = false)
                log("lez-reader: unavailable ($unavailable)")
                return
            }

            // Wait for the node's private API socket to answer before starting the relay and indexer.
            while (!stopRequested && nodeRunning() && !nodeApiAnswers()) {
                currentSnapshot = currentSnapshot.copy(
                    unavailableReason = null,
                    nodeRunning = true,
                    processRunning = false,
                    answering = false,
                )
                try {
                    Thread.sleep(LezReaderSettings.NODE_WAIT_POLL_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
            if (stopRequested || !nodeRunning()) return

            val relay = createRelay(log)
            if (relay == null) {
                currentSnapshot = currentSnapshot.copy(
                    unavailableReason = LezReaderConfig.UNAVAILABLE_NO_SOCKET,
                    processRunning = false,
                )
                log("lez-reader: relay refused to start (node build has no private socket)")
                return
            }

            val relayPort: Int
            try {
                relayPort = relay.start()
            } catch (e: Exception) {
                relay.stop()
                log("lez-reader: couldn't bind relay port: ${e.javaClass.simpleName}: ${e.message}")
                if (!sleepBackoff(backoffIdx, "couldn't bind local port")) return
                backoffIdx = minOf(backoffIdx + 1, LezReaderSettings.BACKOFF_SECONDS.lastIndex)
                continue
            }
            activeRelay = relay

            try {
                files.writeConfig(relayPort, relay.password, channelId)
            } catch (e: Exception) {
                relay.stop()
                activeRelay = null
                log("lez-reader: couldn't write indexer.json: ${e.javaClass.simpleName}")
                if (!sleepBackoff(backoffIdx, "couldn't write config")) return
                backoffIdx = minOf(backoffIdx + 1, LezReaderSettings.BACKOFF_SECONDS.lastIndex)
                continue
            }

            killOrphans()
            if (stopRequested || !nodeRunning()) {
                stopChildAndRelay(null)
                return
            }

            val startedMs = clockMs()
            val p = try {
                launch(files.config, files.data)
            } catch (e: Exception) {
                stopChildAndRelay(null)
                log("lez-reader: couldn't start indexer: ${e.javaClass.simpleName}: ${e.message}")
                if (!sleepBackoff(backoffIdx, "couldn't start indexer")) return
                backoffIdx = minOf(backoffIdx + 1, LezReaderSettings.BACKOFF_SECONDS.lastIndex)
                continue
            }

            if (stopRequested || !nodeRunning()) {
                process = p
                stopChildAndRelay("node stopped during start")
                return
            }

            process = p
            currentSnapshot = currentSnapshot.copy(
                unavailableReason = null,
                nodeRunning = true,
                processRunning = true,
                processStartedAtMs = startedMs,
                answering = false,
                indexerState = null,
                lastError = null,
                stallReason = null,
                retryDelaySeconds = null,
                crashError = null,
                rpcPort = 0,
            )
            log("lez-reader: started (waiting for RPC port, relay 127.0.0.1:$relayPort)")

            val boundPort = AtomicInteger(0)
            val portTimedOut = AtomicBoolean(false)
            val watchThread = thread(name = "lez-reader-port-watch", isDaemon = true) {
                try {
                    Thread.sleep(portBindTimeoutMs)
                    if (boundPort.get() == 0 && !stopRequested && process === p && p.isAlive) {
                        portTimedOut.set(true)
                        log("lez-reader: didn't report its RPC port in ${portBindTimeoutMs / 1000L} s; restarting")
                        p.destroy()
                        if (!p.waitFor(LezReaderSettings.STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                            p.destroyForcibly()
                        }
                    }
                } catch (_: InterruptedException) {
                }
            }
            portWatchdog = watchThread

            val secret = relay.password
            try {
                p.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                    files.appendLog(line, secret)
                    if (boundPort.get() == 0) {
                        val parsed = parseRpcPort(line)
                        if (parsed != null && boundPort.compareAndSet(0, parsed)) {
                            watchThread.interrupt()
                            currentSnapshot = currentSnapshot.copy(rpcPort = parsed)
                            log("lez-reader: RPC listening on 127.0.0.1:$parsed")
                            startPoller(p, parsed, relay)
                        }
                    }
                }
            } catch (_: IOException) {
                // Stream closed when stopped.
            } finally {
                watchThread.interrupt()
                if (portWatchdog === watchThread) portWatchdog = null
            }

            val code = try { p.waitFor() } catch (_: InterruptedException) { -1 }
            val lastErr = currentSnapshot.lastError ?: currentSnapshot.stallReason
            stopChildAndRelay(null)

            if (stopRequested || !nodeRunning()) return

            if (boundPort.get() != 0 && clockMs() - startedMs >= LezReaderSettings.BACKOFF_RESET_AFTER_MS) {
                backoffIdx = 0
            }
            val errMsg = when {
                portTimedOut.get() -> "didn't report its RPC port in time"
                lastErr != null -> lastErr
                else -> "exited (code $code)"
            }
            if (!sleepBackoff(backoffIdx, errMsg)) return
            backoffIdx = minOf(backoffIdx + 1, LezReaderSettings.BACKOFF_SECONDS.lastIndex)
        }
    }

    private fun sleepBackoff(backoffIdx: Int, errorMessage: String): Boolean {
        val waitSec = LezReaderSettings.BACKOFF_SECONDS[minOf(backoffIdx, LezReaderSettings.BACKOFF_SECONDS.lastIndex)]
        log("lez-reader: $errorMessage; restarting in $waitSec s")
        currentSnapshot = currentSnapshot.copy(
            processRunning = false,
            answering = false,
            retryDelaySeconds = waitSec,
            crashError = errorMessage,
            rpcPort = 0,
        )
        return try {
            sleepMs(waitSec * 1000L)
            true
        } catch (_: InterruptedException) {
            false
        }
    }

    private fun startPoller(p: Process, rpcPort: Int, relay: LezReaderRelay) {
        poller?.interrupt()
        poller = thread(name = "lez-reader-poll", isDaemon = true) {
            try {
                // Small initial pause so the indexer has a moment to bind its RPC before the first poll.
                if (initialPollDelayMs > 0L) Thread.sleep(initialPollDelayMs)
                while (!stopRequested && p.isAlive && process === p) {
                    val status = try { rpcStatus(rpcPort) } catch (_: Exception) { null }
                    val finalized = if (status != null) {
                        try { rpcFinalized(rpcPort) } catch (_: Exception) { null }
                    } else null
                    val logos = try { nodeLogosHeight() } catch (_: Exception) { null }
                    val (diskBytes, hasData) = diskTracker.measure()
                    val rStats = relay.stats()
                    currentSnapshot = currentSnapshot.copy(
                        processRunning = p.isAlive,
                        answering = status != null,
                        indexerState = status?.state ?: currentSnapshot.indexerState,
                        lastError = status?.lastError,
                        stallReason = status?.stallReason,
                        indexedBlockId = status?.indexedBlockId ?: currentSnapshot.indexedBlockId,
                        lastFinalizedBlockId = finalized ?: currentSnapshot.lastFinalizedBlockId,
                        logosHeight = logos ?: currentSnapshot.logosHeight,
                        relayRequests = rStats.requests,
                        relayRefusals = rStats.refusals,
                        relayBytes = rStats.bytes,
                        diskBytes = diskBytes,
                        hasData = hasData,
                    )
                    Thread.sleep(LezReaderSettings.POLL_INTERVAL_MS)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
        private val RPC_PORT_LINE = Regex("Starting Indexer Service RPC server\\s+addr=127\\.0\\.0\\.1:(\\d+)(?:\\s|$)")

        /**
         * Parses `addr=127.0.0.1:<port>` from the indexer's startup log line:
         * `... INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:8779`.
         * Accepts only `127.0.0.1` and ports in `1..65535` (no leading zero); returns null otherwise.
         */
        fun parseRpcPort(line: String): Int? {
            val clean = ANSI_ESCAPE.replace(line, "")
            val m = RPC_PORT_LINE.find(clean) ?: return null
            val digits = m.groupValues[1]
            if (digits.startsWith("0")) return null
            val port = digits.toIntOrNull() ?: return null
            return port.takeIf { it in 1..65535 }
        }

        /** Finds running liblezindexer.so processes of this app in /proc. */
        fun indexerPids(): List<Int> =
            File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
                val argv0 = try { File(dir, "cmdline").readText().substringBefore('\u0000') } catch (_: Exception) { "" }
                if (argv0.endsWith("/${LezReaderSettings.BINARY_NAME}")) dir.name.toInt() else null
            }

        /** Loads the current network profile (lez04.json + wallet-net04-config.json) for its lez_channel_id. */
        fun loadProfile(context: android.content.Context): LnsNameResolver.Lez04Config {
            val shipped = try {
                context.assets.open("webapp/lez04.json").use { it.readBytes().toString(StandardCharsets.UTF_8) }
            } catch (_: Exception) {
                null
            }
            return LnsNameResolver.loadConfig(
                File(context.filesDir, "webapp"),
                WalletServer.dataDir(context),
                shipped,
            )
        }
    }
}
