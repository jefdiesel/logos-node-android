package io.github.jefdiesel.logosnode

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Pure-JVM HTTP request parsing, authentication, allowlist and rewriting for [LezReaderRelay].
 *
 * Kept free of Android types so JVM unit tests can exercise every rule directly.
 *
 * Why this is strict (see android/LOCAL-APIS.md): any app on the phone can connect to 127.0.0.1,
 * while the blockchain node's private Unix socket exposes wallet and admin routes with no auth.
 * The relay therefore requires a fresh per-start Basic-auth secret, allows only read-only chain
 * GET routes, and constructs a brand-new HTTP/1.1 request upstream so client bytes and headers
 * (other than a sanitized Accept) never reach the node.
 */
object LezReaderRelayPolicy {
    const val USERNAME = "lezreader"
    const val MAX_HEAD_BYTES = 8 * 1024
    const val MAX_LOG_PATH_CHARS = 120
    private const val MAX_ACCEPT_CHARS = 256

    /** Exact static paths that the LEZ indexer reads from the Logos node. */
    private val EXACT_PATHS = setOf(
        "/version",
        "/chain/id",
        "/chain/fork",
        "/time/info",
        "/cryptarchia/info",
        "/cryptarchia/headers",
        "/cryptarchia/lib-stream",
        "/cryptarchia/blocks",
        "/cryptarchia/blocks_range",
        "/cryptarchia/events/blocks/stream",
    )

    /** Parameterized read-only paths; block/tx/channel ids may arrive with a 0x prefix. */
    private val PATTERN_PATHS = listOf(
        Regex("^/cryptarchia/blocks/(0x)?[0-9a-fA-F]{64}$"),
        Regex("^/cryptarchia/blocks/(0x)?[0-9a-fA-F]{64}/events$"),
        Regex("^/cryptarchia/transaction/(0x)?[0-9a-fA-F]{64}$"),
        Regex("^/channel/(0x)?[0-9a-fA-F]{64}$"),
    )

    /** Query string characters accepted after '?'. */
    private val ALLOWED_QUERY = Regex("^[A-Za-z0-9_.,=&%:-]*$")

    sealed class HeadRead {
        data class Ok(val bytes: ByteArray) : HeadRead()
        object TooLarge : HeadRead()
        object Malformed : HeadRead()
    }

    sealed class Decision {
        data class Allow(
            val target: String,
            val accept: String,
            val upstreamRequest: ByteArray,
        ) : Decision()

        data class Refuse(
            val status: Int,
            val reason: String,
            val logMethod: String,
            val logPath: String,
        ) : Decision()
    }

    /** Generates a 32-byte random base64url password (no padding) for one relay start. */
    fun generatePassword(random: SecureRandom = SecureRandom()): String {
        val raw = ByteArray(32)
        random.nextBytes(raw)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    /** Expected value of the HTTP Authorization header: `Basic base64(lezreader:<password>)`. */
    fun expectedAuthorization(password: String): String {
        val creds = "$USERNAME:$password".toByteArray(Charsets.UTF_8)
        return "Basic " + Base64.getEncoder().encodeToString(creds)
    }

    /** Constant-time check of the provided Authorization header against [expectedAuth]. */
    fun isAuthorized(providedAuth: String?, expectedAuth: String): Boolean {
        if (providedAuth == null) return false
        return MessageDigest.isEqual(
            providedAuth.toByteArray(Charsets.ISO_8859_1),
            expectedAuth.toByteArray(Charsets.ISO_8859_1),
        )
    }

    /** Whole-string check for the path portion (before '?'). */
    fun isAllowedPath(path: String): Boolean {
        if (path in EXACT_PATHS) return true
        return PATTERN_PATHS.any { it.matches(path) }
    }

    /**
     * Checks a raw request target (`<path>` or `<path>?<query>`).
     * Rejects control characters, whitespace, `..`, encoded dots (`%2e`), non-allowlisted paths,
     * and query characters outside `[A-Za-z0-9_.,=&%:-]`.
     */
    fun isAllowedTarget(target: String): Boolean {
        if (target.isEmpty() || !target.startsWith("/")) return false
        if (target.any { it.code < 0x21 || it.code >= 0x7F }) return false
        if (target.contains("..")) return false
        if (target.lowercase(Locale.ROOT).contains("%2e")) return false
        val qIdx = target.indexOf('?')
        val path = if (qIdx < 0) target else target.substring(0, qIdx)
        val query = if (qIdx < 0) null else target.substring(qIdx + 1)
        if (!isAllowedPath(path)) return false
        if (query != null && !ALLOWED_QUERY.matches(query)) return false
        return true
    }

    /** Sanitizes the client's Accept header; falls back to wildcard accept on missing or suspicious values. */
    fun sanitizeAccept(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_ACCEPT_CHARS) return "*/*"
        if (trimmed.any { it.code < 0x20 || it.code >= 0x7F }) return "*/*"
        return trimmed
    }

    /** Builds a clean HTTP/1.1 GET request from scratch — never forwards raw client bytes or headers. */
    fun buildUpstreamRequest(target: String, accept: String): ByteArray {
        require(isAllowedTarget(target)) { "disallowed target" }
        val safeAccept = sanitizeAccept(accept)
        return ("GET $target HTTP/1.1\r\n" +
            "Host: localhost\r\n" +
            "Accept: $safeAccept\r\n" +
            "Connection: close\r\n" +
            "\r\n").toByteArray(Charsets.ISO_8859_1)
    }

    /**
     * Reads up to [maxBytes] of an HTTP request head (ending in `\r\n\r\n`).
     * Never allocates more than `maxBytes + 1` bytes.
     */
    fun readHead(input: InputStream, maxBytes: Int = MAX_HEAD_BYTES): HeadRead {
        val buf = ByteArray(maxBytes + 1)
        var len = 0
        while (len <= maxBytes) {
            val want = minOf(1024, buf.size - len)
            val n = input.read(buf, len, want)
            if (n < 0) return HeadRead.Malformed
            val scanStart = maxOf(0, len - 3)
            len += n
            val end = findCrlfCrlf(buf, scanStart, len)
            if (end >= 0) {
                return if (end + 4 > maxBytes) HeadRead.TooLarge else HeadRead.Ok(buf.copyOfRange(0, end))
            }
            if (len > maxBytes) return HeadRead.TooLarge
        }
        return HeadRead.TooLarge
    }

    private fun findCrlfCrlf(buf: ByteArray, from: Int, len: Int): Int {
        var i = from
        while (i + 3 < len) {
            if (buf[i] == '\r'.code.toByte() &&
                buf[i + 1] == '\n'.code.toByte() &&
                buf[i + 2] == '\r'.code.toByte() &&
                buf[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
            i++
        }
        return -1
    }

    /**
     * Parses a raw request head (bytes before `\r\n\r\n`), verifies Basic auth in constant time,
     * checks GET-only and the target allowlist, and returns either a rewritten upstream request or
     * a refusal with safe log fields.
     */
    fun parseAndCheck(headBytes: ByteArray, expectedAuth: String): Decision {
        if (headBytes.isEmpty()) {
            return Decision.Refuse(400, "Bad Request", "?", "")
        }
        val text = String(headBytes, Charsets.ISO_8859_1)
        val lines = text.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty()
        val parts = requestLine.split(' ')
        if (parts.size != 3) {
            val m = sanitizeForLog(parts.getOrNull(0).orEmpty(), 16).ifEmpty { "?" }
            val p = safePathForLog(parts.getOrNull(1).orEmpty())
            return Decision.Refuse(403, "Forbidden", m, p)
        }
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        val logMethod = sanitizeForLog(method, 16).ifEmpty { "?" }
        val logPath = safePathForLog(target)

        if (version != "HTTP/1.1" && version != "HTTP/1.0") {
            return Decision.Refuse(400, "Bad Request", logMethod, logPath)
        }
        if (method.any { it == '\r' || it == '\n' } || version.any { it == '\r' || it == '\n' }) {
            return Decision.Refuse(400, "Bad Request", logMethod, logPath)
        }

        val authHeaders = mutableListOf<String>()
        var acceptHeader: String? = null
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.any { it == '\r' || it == '\n' }) {
                return Decision.Refuse(400, "Bad Request", logMethod, logPath)
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                return Decision.Refuse(400, "Bad Request", logMethod, logPath)
            }
            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            when (name) {
                "authorization" -> authHeaders += value
                "accept" -> if (acceptHeader == null) acceptHeader = value
            }
        }

        // Authenticate before revealing whether a route is allowed or forbidden.
        if (authHeaders.size != 1 || !isAuthorized(authHeaders[0], expectedAuth)) {
            return Decision.Refuse(401, "Unauthorized", logMethod, logPath)
        }

        if (method != "GET") {
            return Decision.Refuse(403, "Forbidden", logMethod, logPath)
        }

        if (!isAllowedTarget(target)) {
            return Decision.Refuse(403, "Forbidden", logMethod, logPath)
        }

        val accept = sanitizeAccept(acceptHeader)
        return Decision.Allow(
            target = target,
            accept = accept,
            upstreamRequest = buildUpstreamRequest(target, accept),
        )
    }

    /** Formats a refusal log line with method + path cut to 120 chars; never includes secrets or body bytes. */
    fun formatRefusalLog(status: Int, method: String, path: String, passwordToRedact: String? = null): String {
        val raw = "lez-reader relay: refused $status ${sanitizeForLog(method, 16)} ${safePathForLog(path)}"
        return if (!passwordToRedact.isNullOrEmpty()) raw.replace(passwordToRedact, "<secret>") else raw
    }

    /** Path portion (before '?'), printable ASCII only, cut to [MAX_LOG_PATH_CHARS]. */
    fun safePathForLog(target: String): String =
        sanitizeForLog(target.substringBefore('?'), MAX_LOG_PATH_CHARS)

    private fun sanitizeForLog(text: String, maxLen: Int): String {
        val sb = StringBuilder(minOf(text.length, maxLen))
        for (c in text) {
            if (sb.length >= maxLen) break
            sb.append(if (c.code in 0x20..0x7E) c else '?')
        }
        return sb.toString()
    }
}

/**
 * Read-only HTTP relay on 127.0.0.1:<ephemeral> in front of the node's private Unix socket.
 *
 * Streams answers straight through in 64 KiB chunks (never buffering a whole block response) so
 * multi-megabyte `/cryptarchia/blocks` responses and multi-gigabyte catch-ups stay flat in memory.
 */
class LezReaderRelay(
    private val connectUpstream: () -> UpstreamConnection,
    private val log: (String) -> Unit = {},
    private val random: SecureRandom = SecureRandom(),
    private val headTimeoutMs: Int = HEAD_TIMEOUT_MS,
    private val upstreamTimeoutMs: Int = UPSTREAM_TIMEOUT_MS,
    private val maxConnections: Int = MAX_CONCURRENT_CONNECTIONS,
) {
    interface UpstreamConnection : Closeable {
        val inputStream: InputStream
        val outputStream: OutputStream
    }

    data class Stats(
        val requests: Long,
        val refusals: Long,
        val bytes: Long,
    )

    @Volatile private var server: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var runningFlag = false
    @Volatile private var currentPassword = ""
    @Volatile private var expectedAuth = ""

    private val permits = Semaphore(maxConnections)
    private val activeClosables: MutableSet<Closeable> = Collections.synchronizedSet(HashSet())

    private val requestsCounter = AtomicLong(0L)
    private val refusalsCounter = AtomicLong(0L)
    private val bytesCounter = AtomicLong(0L)

    /** Ephemeral 127.0.0.1 port chosen at [start], or 0 when stopped. */
    val port: Int get() = server?.localPort ?: 0

    /** This start's random password; write only into app-private indexer.json, never into logs. */
    val password: String get() = currentPassword

    val running: Boolean get() = runningFlag

    fun stats(): Stats = Stats(
        requests = requestsCounter.get(),
        refusals = refusalsCounter.get(),
        bytes = bytesCounter.get(),
    )

    /** Binds 127.0.0.1:0 with a fresh per-start password and begins accepting connections. */
    @Synchronized
    fun start(): Int {
        if (runningFlag) return port
        val pw = LezReaderRelayPolicy.generatePassword(random)
        val auth = LezReaderRelayPolicy.expectedAuthorization(pw)
        val srv = ServerSocket(0, maxConnections * 2, InetAddress.getByName("127.0.0.1"))
        currentPassword = pw
        expectedAuth = auth
        server = srv
        runningFlag = true
        acceptThread = thread(name = "lez-reader-relay", isDaemon = true) { acceptLoop(srv, auth, pw) }
        return srv.localPort
    }

    /** Stops accepting new connections and closes any in-flight client/upstream streams. */
    @Synchronized
    fun stop() {
        runningFlag = false
        val srv = server
        server = null
        try { srv?.close() } catch (_: Exception) {}
        val toClose = synchronized(activeClosables) { activeClosables.toList() }
        for (c in toClose) {
            try { c.close() } catch (_: Exception) {}
        }
        val t = acceptThread
        acceptThread = null
        t?.interrupt()
        try { t?.join(3_000) } catch (_: InterruptedException) {}
    }

    private fun acceptLoop(srv: ServerSocket, auth: String, pw: String) {
        while (runningFlag && !srv.isClosed) {
            val client = try {
                srv.accept()
            } catch (_: IOException) {
                break
            }
            if (!permits.tryAcquire()) {
                requestsCounter.incrementAndGet()
                refusalsCounter.incrementAndGet()
                log(LezReaderRelayPolicy.formatRefusalLog(503, "BUSY", "", pw))
                try {
                    client.soTimeout = 1_000
                    writeSimpleResponse(client.getOutputStream(), 503, "Service Unavailable")
                    finishEarlyClose(client)
                } catch (_: Exception) {
                } finally {
                    try { client.close() } catch (_: Exception) {}
                }
                continue
            }
            activeClosables.add(client)
            thread(name = "lez-reader-relay-conn", isDaemon = true) {
                try {
                    handleClient(client, auth, pw)
                } finally {
                    activeClosables.remove(client)
                    try { client.close() } catch (_: Exception) {}
                    permits.release()
                }
            }
        }
    }

    private fun handleClient(client: Socket, auth: String, pw: String) {
        requestsCounter.incrementAndGet()
        try {
            client.soTimeout = headTimeoutMs
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val head = LezReaderRelayPolicy.readHead(clientIn, LezReaderRelayPolicy.MAX_HEAD_BYTES)
            val headBytes = when (head) {
                is LezReaderRelayPolicy.HeadRead.Ok -> head.bytes
                LezReaderRelayPolicy.HeadRead.TooLarge -> {
                    refusalsCounter.incrementAndGet()
                    log(LezReaderRelayPolicy.formatRefusalLog(431, "?", "<head-too-large>", pw))
                    writeSimpleResponse(clientOut, 431, "Request Header Fields Too Large")
                    finishEarlyClose(client)
                    return
                }
                LezReaderRelayPolicy.HeadRead.Malformed -> {
                    refusalsCounter.incrementAndGet()
                    log(LezReaderRelayPolicy.formatRefusalLog(400, "?", "<malformed>", pw))
                    writeSimpleResponse(clientOut, 400, "Bad Request")
                    finishEarlyClose(client)
                    return
                }
            }

            when (val decision = LezReaderRelayPolicy.parseAndCheck(headBytes, auth)) {
                is LezReaderRelayPolicy.Decision.Refuse -> {
                    refusalsCounter.incrementAndGet()
                    log(LezReaderRelayPolicy.formatRefusalLog(decision.status, decision.logMethod, decision.logPath, pw))
                    writeSimpleResponse(clientOut, decision.status, decision.reason)
                    finishEarlyClose(client)
                    return
                }
                is LezReaderRelayPolicy.Decision.Allow -> {
                    relayUpstream(clientOut, decision.upstreamRequest)
                }
            }
        } catch (_: Exception) {
            // Client closed early, timed out, or relay stopped: close cleanly.
        }
    }

    private fun relayUpstream(clientOut: OutputStream, upstreamRequest: ByteArray) {
        val upstream = try {
            connectUpstream()
        } catch (_: Exception) {
            try { writeSimpleResponse(clientOut, 502, "Bad Gateway") } catch (_: Exception) {}
            return
        }
        activeClosables.add(upstream)
        try {
            upstream.outputStream.write(upstreamRequest)
            upstream.outputStream.flush()
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            val upstreamIn = upstream.inputStream
            while (runningFlag) {
                val n = upstreamIn.read(buf)
                if (n < 0) break
                clientOut.write(buf, 0, n)
                clientOut.flush()
                bytesCounter.addAndGet(n.toLong())
            }
        } catch (_: Exception) {
            // Upstream or client closed mid-stream, or timed out after 5 minutes of silence.
        } finally {
            activeClosables.remove(upstream)
            try { upstream.close() } catch (_: Exception) {}
        }
    }

    private fun writeSimpleResponse(out: OutputStream, status: Int, reason: String) {
        val extra = if (status == 401) "WWW-Authenticate: Basic realm=\"lez-reader\"\r\n" else ""
        val resp = "HTTP/1.1 $status $reason\r\n${extra}Connection: close\r\nContent-Length: 0\r\n\r\n"
        out.write(resp.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    /**
     * Half-closes output and drains already-buffered bytes (bounded) so closing an early-refused
     * connection sends FIN instead of TCP RST on loopback before the client reads the 4xx/5xx line.
     */
    private fun finishEarlyClose(client: Socket) {
        try {
            client.shutdownOutput()
            val inp = client.getInputStream()
            val drain = ByteArray(1024)
            var drained = 0
            while (drained < 16 * 1024 && inp.available() > 0) {
                val n = inp.read(drain, 0, minOf(drain.size, inp.available()))
                if (n <= 0) break
                drained += n
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val STREAM_CHUNK_BYTES = 64 * 1024
        const val HEAD_TIMEOUT_MS = 10_000
        const val UPSTREAM_TIMEOUT_MS = 5 * 60 * 1000
        const val MAX_CONCURRENT_CONNECTIONS = 8

        /**
         * Creates a relay wired to the blockchain node's private Unix socket (filesystem namespace).
         * Refuses to start on node variants that do not serve their API on the private socket.
         */
        fun forNodeSocket(
            apiSocket: File,
            log: (String) -> Unit = {},
            onSocketVariant: Boolean = NodeApi.onSocket,
            upstreamTimeoutMs: Int = UPSTREAM_TIMEOUT_MS,
        ): LezReaderRelay? {
            if (!onSocketVariant) return null
            return LezReaderRelay(
                connectUpstream = { LocalSocketUpstream(apiSocket, upstreamTimeoutMs) },
                log = log,
                upstreamTimeoutMs = upstreamTimeoutMs,
            )
        }

        /** Connects to [socket] using Android's LocalSocket in the filesystem namespace (never abstract). */
        private class LocalSocketUpstream(socket: File, timeoutMs: Int) : UpstreamConnection {
            private val sock = android.net.LocalSocket().apply {
                connect(
                    android.net.LocalSocketAddress(
                        socket.path,
                        android.net.LocalSocketAddress.Namespace.FILESYSTEM,
                    )
                )
                soTimeout = timeoutMs
            }

            override val inputStream: InputStream get() = sock.inputStream
            override val outputStream: OutputStream get() = sock.outputStream
            override fun close() {
                try { sock.shutdownInput() } catch (_: Exception) {}
                try { sock.shutdownOutput() } catch (_: Exception) {}
                sock.close()
            }
        }
    }
}
