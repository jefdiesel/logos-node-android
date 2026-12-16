package io.github.jefdiesel.logosnode

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class LezReaderTest {

    @get:Rule val tmp = TemporaryFolder()

    private val shippedProfile = File("../../app/lez04.json")

    // ---- Profile & Config JSON ----

    @Test
    fun shippedProfileCarriesValidChannelIdAtTopLevelAndOfficialPreset() {
        val raw = shippedProfile.readText()
        val json = JSONObject(raw)
        val topId = json.getString("lez_channel_id")
        assertTrue("top-level lez_channel_id must be 64 hex chars", LezReaderConfig.isValidChannelId(topId))

        val presets = json.getJSONArray("presets")
        var foundOfficial = false
        for (i in 0 until presets.length()) {
            val p = presets.getJSONObject(i)
            if (p.optString("id") == "official") {
                foundOfficial = true
                assertEquals(topId, p.getString("lez_channel_id"))
            }
        }
        assertTrue("official preset must exist", foundOfficial)

        val loaded = LnsNameResolver.loadConfig(null, null, raw)
        assertEquals(topId, loaded.lezChannelId)
    }

    @Test
    fun configJsonUsesProfileChannelIdRelayPortAndAllowChainResetFalse() {
        val profile = LnsNameResolver.loadConfig(null, null, shippedProfile.readText())
        val pw = LezReaderRelayPolicy.generatePassword()
        val built = LezReaderConfig.buildForProfile(profile, relayPort = 43210, password = pw)
        assertNotNull(built)

        val o = JSONObject(built!!)
        assertEquals("5s", o.getString("consensus_info_polling_interval"))
        assertEquals(profile.lezChannelId, o.getString("channel_id"))
        assertEquals(false, o.getBoolean("allow_chain_reset"))
        assertEquals("archival", o.getString("event_filter"))

        val bedrock = o.getJSONObject("bedrock_config")
        assertEquals("http://127.0.0.1:43210", bedrock.getString("addr"))
        val auth = bedrock.getJSONObject("auth")
        assertEquals("lezreader", auth.getString("username"))
        assertEquals(pw, auth.getString("password"))
    }

    @Test
    fun missingOrBadChannelIdReportsUnavailable() {
        // Profile without lez_channel_id
        val noChannel = LnsNameResolver.loadConfig(null, null, """{"rpc_url":"https://lez.example/"}""")
        assertNull(noChannel.lezChannelId)
        assertNull(LezReaderConfig.buildForProfile(noChannel, 12345, "secret"))
        assertEquals(
            "This network doesn't name its LEZ channel.",
            LezReaderConfig.unavailableReason(binaryPresent = true, hasPrivateSocket = true, channelId = noChannel.lezChannelId),
        )

        // Profile with invalid channel id (wrong length, non-hex, 0x prefix)
        for (bad in listOf("1234", "g".repeat(64), "0x" + "a".repeat(64), "a".repeat(63), "a".repeat(65), "")) {
            val badProfile = LnsNameResolver.loadConfig(null, null, """{"rpc_url":"https://lez.example/","lez_channel_id":"$bad"}""")
            assertNull("bad channel id '$bad' must be rejected", badProfile.lezChannelId)
            assertEquals(
                "This network doesn't name its LEZ channel.",
                LezReaderConfig.unavailableReason(binaryPresent = true, hasPrivateSocket = true, channelId = bad),
            )
        }

        // Switching to another RPC without its own lez_channel_id drops the shipped channel id
        val dataDir = tmp.newFolder("wallet-data")
        File(dataDir, "wallet-net04-config.json").writeText("""{"rpc_url":"https://other.example/"}""")
        val switched = LnsNameResolver.loadConfig(null, dataDir, shippedProfile.readText())
        assertNull(switched.lezChannelId)

        // Binary missing or no private socket
        val validHex = "ab".repeat(32)
        assertEquals(
            "Not in this build.",
            LezReaderConfig.unavailableReason(binaryPresent = false, hasPrivateSocket = true, channelId = validHex),
        )
        assertEquals(
            "Needs a node build with a private socket.",
            LezReaderConfig.unavailableReason(binaryPresent = true, hasPrivateSocket = false, channelId = validHex),
        )
        assertNull(LezReaderConfig.unavailableReason(binaryPresent = true, hasPrivateSocket = true, channelId = validHex))
    }

    // ---- Status text ----

    @Test
    fun statusTextMatchesExactWordsForEveryState() {
        val now = 1_000_000L

        // Off
        assertEquals("Off.", LezReaderStatusText.statusLine(LezReaderSnapshot(enabled = false), now))

        // Unavailable overrides enabled
        assertEquals(
            "Not in this build.",
            LezReaderStatusText.statusLine(LezReaderSnapshot(enabled = true, unavailableReason = "Not in this build."), now),
        )
        assertEquals(
            "This network doesn't name its LEZ channel.",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(enabled = false, unavailableReason = "This network doesn't name its LEZ channel."),
                now,
            ),
        )

        // Starting (answered with Starting)
        assertEquals(
            "Starting…",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(
                    enabled = true,
                    nodeRunning = true,
                    processRunning = true,
                    processStartedAtMs = now - 5_000L,
                    answering = true,
                    indexerState = "Starting",
                ),
                now,
            ),
        )

        // Syncing (with thousands separator via NodeScreenText.number)
        assertEquals(
            "Reading the chain: LEZ block 12,345.",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(
                    enabled = true,
                    nodeRunning = true,
                    processRunning = true,
                    answering = true,
                    indexerState = "Syncing",
                    indexedBlockId = 12_345L,
                ),
                now,
            ),
        )

        // CaughtUp
        assertEquals(
            "Up to date: LEZ block 1,234,567.",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(
                    enabled = true,
                    nodeRunning = true,
                    processRunning = true,
                    answering = true,
                    indexerState = "CaughtUp",
                    indexedBlockId = 1_234_567L,
                ),
                now,
            ),
        )

        // Error with >120 character message -> truncated to 120 chars, "Trying again."
        val longErr = "E".repeat(160)
        assertEquals(
            "Stopped: ${"E".repeat(120)}. Trying again.",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(
                    enabled = true,
                    nodeRunning = true,
                    processRunning = true,
                    answering = true,
                    indexerState = "Error",
                    lastError = longErr,
                    retryDelaySeconds = 30L,
                ),
                now,
            ),
        )

        // Stalled with 5-minute backoff -> "Trying again in 5 minutes."
        assertEquals(
            "Stopped: database busy. Trying again in 5 minutes.",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(
                    enabled = true,
                    nodeRunning = true,
                    processRunning = true,
                    answering = true,
                    indexerState = "Stalled",
                    lastError = "database busy",
                    retryDelaySeconds = 300L,
                ),
                now,
            ),
        )

        // Not answering while process runs: < 2 minutes -> "Starting…"; >= 2 minutes -> "Not answering."
        val started = 100_000L
        assertEquals(
            "Starting…",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(
                    enabled = true,
                    nodeRunning = true,
                    processRunning = true,
                    processStartedAtMs = started,
                    answering = false,
                ),
                nowMs = started + 119_999L,
            ),
        )
        assertEquals(
            "Not answering.",
            LezReaderStatusText.statusLine(
                LezReaderSnapshot(
                    enabled = true,
                    nodeRunning = true,
                    processRunning = true,
                    processStartedAtMs = started,
                    answering = false,
                ),
                nowMs = started + 120_000L,
            ),
        )

        // Disk line
        assertEquals("Uses 0 MB on this phone.", LezReaderStatusText.diskLine(0L))
        assertEquals("Uses 42 MB on this phone.", LezReaderStatusText.diskLine(42_500_000L))
        assertEquals("Uses 1,250 MB on this phone.", LezReaderStatusText.diskLine(1_250_000_000L))
    }

    // ---- Files, log capping, redaction & disk tracking ----

    @Test
    fun logRedactsSecretCapsAt1MiBAndTailsLast40Lines() {
        val dir = tmp.newFolder("lez-reader")
        val files = LezReaderFiles(dir)
        val secret = "super-secret-relay-password-xyz"
        files.appendLog("config loaded with $secret ok", secretToRedact = secret)
        val logged = files.logFile.readText()
        assertFalse("secret must be redacted from indexer.log", logged.contains(secret))
        assertTrue(logged.contains("<secret>"))

        // Exceed 1 MiB and confirm file stays bounded <= 1 MiB and tail(40) returns last 40 lines
        val pad = "x".repeat(2000)
        for (i in 1..650) {
            files.appendLog("line-$i $pad")
        }
        assertTrue("log file must stay <= 1 MiB, was ${files.logFile.length()}", files.logFile.length() <= LezReaderSettings.MAX_LOG_BYTES)
        val tailLines = files.tailLog(40).lines()
        assertEquals(40, tailLines.size)
        assertTrue(tailLines.last().startsWith("line-650 "))
    }

    @Test
    fun diskTrackerCachesForOneMinuteAndDeleteDataClearsIt() {
        val dir = tmp.newFolder("lez-reader-disk")
        val files = LezReaderFiles(dir)
        files.mkdirs()
        var now = 10_000L
        val tracker = LezReaderDiskTracker(files) { now }

        assertEquals(0L to false, tracker.measure())

        File(files.data, "chunk.db").writeBytes(ByteArray(2_500_000))
        // Within 1 minute: cached value stays
        now += 30_000L
        assertEquals(0L to false, tracker.measure())
        // After 1 minute: re-measured
        now += 30_000L
        assertEquals(2_500_000L to true, tracker.measure())

        // Delete data and invalidate
        assertTrue(files.deleteData())
        tracker.invalidate()
        assertEquals(0L to false, tracker.measure())
    }

    // ---- Local JSON-RPC parsing over loopback ----

    @Test
    fun rpcClientParsesGetStatusAndGetLastFinalizedBlockId() {
        val srv = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val t = thread(name = "test-indexer-rpc", isDaemon = true) {
            repeat(2) {
                srv.accept().use { s ->
                    val raw = s.getInputStream()
                    // Read HTTP headers byte-by-byte until \r\n\r\n so we never over-read the JSON POST body.
                    val headBuf = java.io.ByteArrayOutputStream()
                    val delim = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
                    var matched = 0
                    while (matched < 4) {
                        val b = raw.read()
                        if (b < 0) break
                        headBuf.write(b)
                        if (b.toByte() == delim[matched]) matched++ else matched = if (b.toByte() == delim[0]) 1 else 0
                    }
                    val headText = String(headBuf.toByteArray(), Charsets.ISO_8859_1)
                    val len = headText.lines()
                        .firstOrNull { it.lowercase().startsWith("content-length:") }
                        ?.substringAfter(':')
                        ?.trim()
                        ?.toInt() ?: 0
                    val body = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = raw.read(body, read, len - read)
                        if (n < 0) break
                        read += n
                    }
                    val method = JSONObject(String(body, Charsets.UTF_8)).getString("method")
                    val jsonReply = when (method) {
                        "getStatus" -> """{"jsonrpc":"2.0","id":1,"result":{"state":"Syncing","last_error":null,"indexed_block_id":9876,"stall_reason":null}}"""
                        "getLastFinalizedBlockId" -> """{"jsonrpc":"2.0","id":1,"result":9870}"""
                        else -> """{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"not found"}}"""
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${jsonReply.length}\r\nConnection: close\r\n\r\n$jsonReply"
                    s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
        }
        try {
            val status = LezReaderRpc.getStatus(srv.localPort)
            assertNotNull(status)
            assertEquals("Syncing", status!!.state)
            assertNull(status.lastError)
            assertEquals(9876L, status.indexedBlockId)
            assertNull(status.stallReason)

            val finalized = LezReaderRpc.getLastFinalizedBlockId(srv.localPort)
            assertEquals(9870L, finalized)
            t.join(5_000)
        } finally {
            srv.close()
        }
    }

    private class FakeIndexerProcess : Process() {
        private val pipeIn = java.io.PipedInputStream()
        private val pipeOut = java.io.PipedOutputStream(pipeIn)
        private val exitLatch = java.util.concurrent.CountDownLatch(1)
        val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun emitLine(line: String) {
            pipeOut.write((line + "\n").toByteArray(Charsets.UTF_8))
            pipeOut.flush()
        }

        override fun getOutputStream(): java.io.OutputStream = java.io.ByteArrayOutputStream()
        override fun getInputStream(): java.io.InputStream = pipeIn
        override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            exitLatch.await()
            return 0
        }
        override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean =
            exitLatch.await(timeout, unit)
        override fun exitValue(): Int {
            if (exitLatch.count > 0) throw IllegalThreadStateException("still running")
            return 0
        }
        override fun isAlive(): Boolean = exitLatch.count > 0
        override fun destroy() {
            destroyed.set(true)
            try { pipeOut.close() } catch (_: Exception) {}
            exitLatch.countDown()
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    // ---- Port parsing from indexer log ----

    @Test
    fun parseRpcPortAcceptsRealFormatAndRefusesJunkOtherHostsAndBadPorts() {
        // Real tracing format
        assertEquals(
            8779,
            LezReaderSupervisor.parseRpcPort(
                "2026-12-16T16:13:17.000710Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:8779"
            ),
        )
        // ANSI escapes stripped cleanly
        assertEquals(
            8779,
            LezReaderSupervisor.parseRpcPort(
                "2026-12-16T16:13:17.000710Z \u001B[32m INFO\u001B[0m \u001B[2mindexer_service\u001B[0m: Starting Indexer Service RPC server \u001B[3maddr\u001B[0m=127.0.0.1:8779"
            ),
        )
        // Boundary valid ports
        assertEquals(1, LezReaderSupervisor.parseRpcPort("INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:1"))
        assertEquals(65535, LezReaderSupervisor.parseRpcPort("INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:65535"))

        // Junk, wrong prefix, other hosts, port 0, > 65535, trailing garbage -> refused
        val refused = listOf(
            "",
            "random log line",
            "bedrock_config addr=127.0.0.1:43210",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=0.0.0.0:8779",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.2:8779",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=192.168.1.10:8779",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=localhost:8779",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=[::1]:8779",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:0",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:08779",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:65536",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:99999999999999999",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:-1",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:abc",
            "2026-12-16T16:13:17Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:8779extra",
        )
        for (line in refused) {
            assertNull("expected null for: $line", LezReaderSupervisor.parseRpcPort(line))
        }
    }

    @Test
    fun supervisorWritesPrivateConfigReadsPortFromLateLogLinePollsAndStopsCleanly() {
        val dir = tmp.newFolder("lez-reader-sup")
        val files = LezReaderFiles(dir)
        val channelId = "ab".repeat(32)
        val launchedLatch = java.util.concurrent.CountDownLatch(1)
        val polledLatch = java.util.concurrent.CountDownLatch(1)
        var capturedRelay: LezReaderRelay? = null
        val polledPort = java.util.concurrent.atomic.AtomicInteger(0)
        val fakeProcess = FakeIndexerProcess()

        val sup = LezReaderSupervisor(
            files = files,
            channelIdProvider = { channelId },
            binaryPresent = { true },
            hasPrivateSocket = { true },
            nodeRunning = { true },
            nodeApiAnswers = { true },
            nodeLogosHeight = { 55_000L },
            createRelay = { log ->
                LezReaderRelay(connectUpstream = { throw java.io.IOException("unused") }, log = log)
                    .also { capturedRelay = it }
            },
            launch = { _, _ ->
                launchedLatch.countDown()
                fakeProcess
            },
            rpcStatus = { port ->
                polledPort.set(port)
                polledLatch.countDown()
                LezReaderRpc.IndexerStatus("Syncing", null, 4_200L, null)
            },
            rpcFinalized = { 4_190L },
            initialPollDelayMs = 20L,
        )

        try {
            sup.start()
            assertTrue("supervisor should launch indexer", launchedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Before the port line arrives (junk / other host lines only): stays "Starting…", port still 0, no polling.
            fakeProcess.emitLine("2026-12-16T16:13:15.000000Z  INFO indexer_service: Opening RocksDB")
            fakeProcess.emitLine("2026-12-16T16:13:16.000000Z  INFO indexer_service: Starting Indexer Service RPC server addr=0.0.0.0:1234")
            Thread.sleep(80)
            val beforeSnap = sup.snapshot(enabled = true)
            assertEquals("Starting…", LezReaderStatusText.statusLine(beforeSnap))
            assertEquals(0, beforeSnap.rpcPort)
            assertEquals(0, polledPort.get())

            // Now the real line arrives late; a second port line later is ignored.
            fakeProcess.emitLine("2026-12-16T16:13:17.000710Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:8779")
            fakeProcess.emitLine("2026-12-16T16:13:18.000000Z  INFO indexer_service: Starting Indexer Service RPC server addr=127.0.0.1:9999")
            assertTrue("poller should query RPC once port arrives", polledLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(50)

            // Config file must be owner-only (0600) and match live relay port + password + channelId
            val perms = java.nio.file.attribute.PosixFilePermissions.toString(
                java.nio.file.Files.getPosixFilePermissions(files.config.toPath())
            )
            assertEquals("rw-------", perms)
            val cfg = JSONObject(files.config.readText())
            assertEquals(channelId, cfg.getString("channel_id"))
            assertEquals(false, cfg.getBoolean("allow_chain_reset"))
            assertEquals("http://127.0.0.1:${capturedRelay!!.port}", cfg.getJSONObject("bedrock_config").getString("addr"))
            assertEquals(capturedRelay!!.password, cfg.getJSONObject("bedrock_config").getJSONObject("auth").getString("password"))
            assertEquals(8779, polledPort.get())
            assertTrue(capturedRelay!!.running)

            val snap = sup.snapshot(enabled = true)
            assertEquals(8779, snap.rpcPort)
            assertEquals("Reading the chain: LEZ block 4,200.", LezReaderStatusText.statusLine(snap))
            assertEquals(4_190L, snap.lastFinalizedBlockId)
            assertEquals(55_000L, snap.logosHeight)

            sup.stop("test stop")
            assertTrue("child process must be destroyed on stop", fakeProcess.destroyed.get())
            assertFalse("relay must stop with indexer", capturedRelay!!.running)
            assertFalse(sup.running)
        } finally {
            sup.stop("cleanup")
        }
    }

    @Test
    fun supervisorRestartsWithBackoffWhenPortLineNeverArrives() {
        val dir = tmp.newFolder("lez-reader-timeout")
        val files = LezReaderFiles(dir)
        val channelId = "cd".repeat(32)
        val launchCount = java.util.concurrent.atomic.AtomicInteger(0)
        val secondLaunchLatch = java.util.concurrent.CountDownLatch(1)
        val backoffDelays = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val firstProc = FakeIndexerProcess()
        val secondProc = FakeIndexerProcess()

        val sup = LezReaderSupervisor(
            files = files,
            channelIdProvider = { channelId },
            binaryPresent = { true },
            hasPrivateSocket = { true },
            nodeRunning = { true },
            nodeApiAnswers = { true },
            nodeLogosHeight = { null },
            createRelay = { log ->
                LezReaderRelay(connectUpstream = { throw java.io.IOException("unused") }, log = log)
            },
            launch = { _, _ ->
                if (launchCount.incrementAndGet() == 1) {
                    firstProc
                } else {
                    secondLaunchLatch.countDown()
                    secondProc
                }
            },
            portBindTimeoutMs = 150L,
            sleepMs = { ms -> backoffDelays += ms },
        )

        try {
            sup.start()
            assertTrue(
                "supervisor should restart after port bind timeout",
                secondLaunchLatch.await(5, java.util.concurrent.TimeUnit.SECONDS),
            )
            assertTrue("hung first process must be destroyed", firstProc.destroyed.get())
            assertTrue("backoff should use initial 10 s delay", backoffDelays.contains(10_000L))
        } finally {
            sup.stop("cleanup")
        }
    }
}
