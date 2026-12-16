package io.github.jefdiesel.logosnode

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class LezReaderRelayTest {

    private class TcpUpstream(port: Int, timeoutMs: Int = 30_000) : LezReaderRelay.UpstreamConnection {
        private val sock = Socket("127.0.0.1", port).apply { soTimeout = timeoutMs }
        override val inputStream: InputStream get() = sock.getInputStream()
        override val outputStream: OutputStream get() = sock.getOutputStream()
        override fun close() = sock.close()
    }

    private fun basicHeader(user: String, pass: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))

    private fun sendRaw(port: Int, rawRequest: String): String {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().apply {
                write(rawRequest.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            val inp = s.getInputStream()
            try {
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            } catch (e: java.net.SocketException) {
                if (out.size() == 0) throw e
            }
            return String(out.toByteArray(), Charsets.ISO_8859_1)
        }
    }

    private fun statusOf(rawResponse: String): Int =
        rawResponse.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull() ?: -1

    private fun startEchoUpstream(captured: AtomicReference<String?>, body: String = "{\"ok\":true}"): ServerSocket {
        val srv = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        thread(name = "test-upstream", isDaemon = true) {
            while (!srv.isClosed) {
                val c = try { srv.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    c.use { sock ->
                        sock.soTimeout = 5_000
                        val head = LezReaderRelayPolicy.readHead(sock.getInputStream(), 16 * 1024)
                        if (head is LezReaderRelayPolicy.HeadRead.Ok) {
                            captured.set(String(head.bytes, Charsets.ISO_8859_1))
                        }
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        sock.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.ISO_8859_1))
                            flush()
                        }
                    }
                }
            }
        }
        return srv
    }

    // ---- Relay auth ----

    @Test
    fun authRejectsMissingWrongPasswordWrongUserAndJunkAndNeverLogsPassword() {
        val captured = AtomicReference<String?>(null)
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val upstream = startEchoUpstream(captured)
        val relay = LezReaderRelay(
            connectUpstream = { TcpUpstream(upstream.localPort) },
            log = { logs += it },
        )
        try {
            val port = relay.start()
            val pw = relay.password
            assertTrue("password should be 32 random bytes base64url (43 chars)", pw.length >= 43)

            // No Authorization header -> 401
            assertEquals(401, statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")))

            // Wrong password -> 401
            assertEquals(
                401,
                statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: ${basicHeader("lezreader", "wrong-$pw")}\r\n\r\n")),
            )

            // Wrong username -> 401
            assertEquals(
                401,
                statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: ${basicHeader("other", pw)}\r\n\r\n")),
            )

            // Basic with junk -> 401
            assertEquals(
                401,
                statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: Basic !!!not-base64!!!\r\n\r\n")),
            )

            // Duplicate Authorization headers -> 401
            val good = basicHeader("lezreader", pw)
            assertEquals(
                401,
                statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: $good\r\nAuthorization: $good\r\n\r\n")),
            )

            // Upstream was never reached for any refused request
            assertEquals(null, captured.get())

            // Valid auth -> 200, and Authorization is never forwarded upstream
            val okResp = sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: $good\r\nHost: 127.0.0.1\r\n\r\n")
            assertEquals(200, statusOf(okResp))
            assertTrue(okResp.endsWith("{\"ok\":true}"))

            val up = captured.get()
            assertNotNull(up)
            assertFalse("Authorization must never reach upstream", up!!.lowercase().contains("authorization"))
            assertFalse("Password must never reach upstream", up.contains(pw))

            // Even if someone puts the password in a refused path, it must never appear in logs
            assertEquals(
                403,
                statusOf(sendRaw(port, "GET /wallet/$pw/balance HTTP/1.1\r\nAuthorization: $good\r\n\r\n")),
            )
            assertTrue("refusals should be logged", logs.size >= 6)
            for (line in logs) {
                assertFalse("password leaked to log: $line", line.contains(pw))
                assertFalse("basic auth leaked to log: $line", line.contains(good))
            }

            val st = relay.stats()
            assertEquals(7L, st.requests)
            assertEquals(6L, st.refusals)
            assertTrue(st.bytes > 0L)
        } finally {
            relay.stop()
            upstream.close()
        }
    }

    // ---- Allowlist & refusals ----

    @Test
    fun everyAllowedPathPassesIncluding0xIds() {
        val hex64 = "0123456789abcdefABCDEF0123456789abcdef0123456789abcdef0123456789"
        val allowedTargets = listOf(
            "/version",
            "/chain/id",
            "/chain/fork",
            "/time/info",
            "/cryptarchia/info",
            "/cryptarchia/headers",
            "/cryptarchia/headers?from=0x$hex64&to=0x$hex64",
            "/cryptarchia/lib-stream",
            "/cryptarchia/blocks",
            "/cryptarchia/blocks_range?from_slot=1&to_slot=500",
            "/cryptarchia/events/blocks/stream",
            "/cryptarchia/blocks/$hex64",
            "/cryptarchia/blocks/0x$hex64",
            "/cryptarchia/blocks/$hex64/events",
            "/cryptarchia/blocks/0x$hex64/events",
            "/cryptarchia/transaction/$hex64",
            "/cryptarchia/transaction/0x$hex64",
            "/channel/$hex64",
            "/channel/0x$hex64",
            "/channel/$hex64?limit=10,20&filter=a:b-c_d.e%20",
        )
        val auth = LezReaderRelayPolicy.expectedAuthorization("test-secret")
        for (target in allowedTargets) {
            assertTrue("expected allowed target: $target", LezReaderRelayPolicy.isAllowedTarget(target))
            val head = "GET $target HTTP/1.1\r\nAuthorization: $auth\r\nAccept: application/json".toByteArray(Charsets.ISO_8859_1)
            val decision = LezReaderRelayPolicy.parseAndCheck(head, auth)
            assertTrue("expected Allow for $target, got $decision", decision is LezReaderRelayPolicy.Decision.Allow)
        }
    }

    @Test
    fun disallowedMethodsPathsQueriesCrlfAndOversizedHeadAreRefused() {
        val captured = AtomicReference<String?>(null)
        val upstream = startEchoUpstream(captured)
        val relay = LezReaderRelay(connectUpstream = { TcpUpstream(upstream.localPort) })
        val hex64 = "a".repeat(64)
        try {
            val port = relay.start()
            val good = basicHeader("lezreader", relay.password)

            // Methods other than GET -> 403
            assertEquals(403, statusOf(sendRaw(port, "POST /version HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))
            assertEquals(403, statusOf(sendRaw(port, "PUT /version HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))
            assertEquals(403, statusOf(sendRaw(port, "DELETE /version HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))
            assertEquals(403, statusOf(sendRaw(port, "HEAD /version HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))

            // Disallowed paths -> 403
            val blockedTargets = listOf(
                "/wallet/$hex64/balance",
                "/wallet/transactions/transfer-funds",
                "/pow/mining/stop",
                "/leader/claim",
                "/sdp/declarations",
                "/mempool/add/tx",
                "/network/info",
                "/admin/tracing/filter",
                "/blend/info",
                "/mantle/info",
                "/channel/deposit",
                "/cryptarchia/blocks/../wallet",
                "/cryptarchia/blocks/%2e%2e/wallet",
                "/cryptarchia/blocks/%2E%2E/wallet",
                "/version?x=%2e%2e",
                "/version?x=..",
                "/version?a=1;b=2",
                "/version?a=1+2",
                "/version?a=1\$2",
                "/cryptarchia/blocks/${"a".repeat(63)}",
                "/cryptarchia/blocks/${"a".repeat(65)}",
                "/cryptarchia/blocks/0X$hex64",
                "/cryptarchia/blocks/0x${"g".repeat(64)}",
            )
            for (target in blockedTargets) {
                val status = statusOf(sendRaw(port, "GET $target HTTP/1.1\r\nAuthorization: $good\r\n\r\n"))
                assertEquals("expected 403 for $target", 403, status)
            }

            // Space in target -> refused (403)
            assertEquals(403, statusOf(sendRaw(port, "GET /version /extra HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))

            // Bare CR and LF in target -> refused
            assertFalse(LezReaderRelayPolicy.isAllowedTarget("/version\rX"))
            assertFalse(LezReaderRelayPolicy.isAllowedTarget("/version\nX"))
            assertFalse(LezReaderRelayPolicy.isAllowedTarget("/version\r\nX-Inject: 1"))
            assertEquals(403, statusOf(sendRaw(port, "GET /version\rX HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))
            assertEquals(403, statusOf(sendRaw(port, "GET /version\nX HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))

            // Head over 8 KiB -> refused (431)
            val hugeHeader = "X-Pad: " + "z".repeat(LezReaderRelayPolicy.MAX_HEAD_BYTES + 256)
            assertEquals(
                431,
                statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: $good\r\n$hugeHeader\r\n\r\n")),
            )

            // Upstream must never have seen any of the refused requests
            assertEquals(null, captured.get())
        } finally {
            relay.stop()
            upstream.close()
        }
    }

    @Test
    fun rewrittenUpstreamRequestCarriesOnlySanitizedAccept() {
        val captured = AtomicReference<String?>(null)
        val upstream = startEchoUpstream(captured)
        val relay = LezReaderRelay(connectUpstream = { TcpUpstream(upstream.localPort) })
        try {
            val port = relay.start()
            val good = basicHeader("lezreader", relay.password)
            val req = "GET /cryptarchia/info HTTP/1.1\r\n" +
                "Host: evil.example\r\n" +
                "Authorization: $good\r\n" +
                "Accept: text/event-stream\r\n" +
                "Cookie: app_key=deadbeef\r\n" +
                "X-Custom: should-not-pass\r\n" +
                "Connection: keep-alive\r\n" +
                "\r\n"
            assertEquals(200, statusOf(sendRaw(port, req)))
            val up = captured.get()!!
            assertEquals(
                "GET /cryptarchia/info HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "Accept: text/event-stream\r\n" +
                    "Connection: close",
                up,
            )

            // Missing Accept defaults to */*
            captured.set(null)
            assertEquals(200, statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: $good\r\n\r\n")))
            assertEquals(
                "GET /version HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "Accept: */*\r\n" +
                    "Connection: close",
                captured.get()!!,
            )
        } finally {
            relay.stop()
            upstream.close()
        }
    }

    @Test
    fun concurrencyLimitRefusesNinthConnectionWith503() {
        val releaseUpstream = CountDownLatch(1)
        val activeUpstream = CountDownLatch(LezReaderRelay.MAX_CONCURRENT_CONNECTIONS)
        val upstream = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        thread(name = "test-slow-upstream", isDaemon = true) {
            while (!upstream.isClosed) {
                val c = try { upstream.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    c.use { sock ->
                        LezReaderRelayPolicy.readHead(sock.getInputStream(), 8192)
                        activeUpstream.countDown()
                        releaseUpstream.await(10, TimeUnit.SECONDS)
                        val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                        sock.getOutputStream().flush()
                    }
                }
            }
        }
        val relay = LezReaderRelay(connectUpstream = { TcpUpstream(upstream.localPort) })
        try {
            val port = relay.start()
            val good = basicHeader("lezreader", relay.password)
            val workers = (1..LezReaderRelay.MAX_CONCURRENT_CONNECTIONS).map {
                thread(isDaemon = true) {
                    sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: $good\r\n\r\n")
                }
            }
            assertTrue("all 8 connections should reach upstream", activeUpstream.await(5, TimeUnit.SECONDS))
            val ninthStatus = statusOf(sendRaw(port, "GET /version HTTP/1.1\r\nAuthorization: $good\r\n\r\n"))
            assertEquals(503, ninthStatus)
            releaseUpstream.countDown()
            workers.forEach { it.join(5_000) }
        } finally {
            releaseUpstream.countDown()
            relay.stop()
            upstream.close()
        }
    }

    // ---- Streaming 20 MB ----

    @Test
    fun streams20MbByteForByteWithoutBufferingWholeAnswer() {
        val totalBytes = 20L * 1024L * 1024L
        val chunkSize = 64 * 1024
        val firstChunkSeenByClient = CountDownLatch(1)
        val upstreamAllowRest = CountDownLatch(1)
        val expectedDigest = AtomicReference<ByteArray>()

        val upstream = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val upstreamThread = thread(name = "test-20mb-upstream", isDaemon = true) {
            upstream.accept().use { sock ->
                sock.soTimeout = 30_000
                LezReaderRelayPolicy.readHead(sock.getInputStream(), 8192)
                val out = sock.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Content-Length: $totalBytes\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(Charsets.ISO_8859_1))

                val sha = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(chunkSize)
                var remaining = totalBytes
                var seq = 0
                while (remaining > 0) {
                    val toWrite = minOf(remaining, chunkSize.toLong()).toInt()
                    for (i in 0 until toWrite) {
                        buf[i] = ((seq * 31 + i) and 0xFF).toByte()
                    }
                    out.write(buf, 0, toWrite)
                    sha.update(buf, 0, toWrite)
                    remaining -= toWrite
                    seq++
                    if (seq == 1) {
                        out.flush()
                        // Wait until the client has already received the first bytes before sending the rest:
                        // proves the relay streams incrementally instead of buffering the 20 MB response.
                        assertTrue("client should receive early chunks while upstream is still writing", upstreamAllowRest.await(10, TimeUnit.SECONDS))
                    }
                }
                out.flush()
                expectedDigest.set(sha.digest())
            }
        }

        val relay = LezReaderRelay(connectUpstream = { TcpUpstream(upstream.localPort, 30_000) })
        try {
            val port = relay.start()
            val good = basicHeader("lezreader", relay.password)
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 30_000
                client.getOutputStream().apply {
                    write("GET /cryptarchia/blocks HTTP/1.1\r\nAuthorization: $good\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
                val inp = client.getInputStream()
                // Read response headers byte-by-byte until \r\n\r\n
                val headBuf = ByteArrayOutputStream()
                var matched = 0
                val delim = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
                while (matched < 4) {
                    val b = inp.read()
                    assertTrue("unexpected EOF in headers", b >= 0)
                    headBuf.write(b)
                    if (b.toByte() == delim[matched]) matched++ else matched = if (b.toByte() == delim[0]) 1 else 0
                }
                val headerText = String(headBuf.toByteArray(), Charsets.ISO_8859_1)
                assertTrue(headerText.startsWith("HTTP/1.1 200 OK\r\n"))

                val gotSha = MessageDigest.getInstance("SHA-256")
                val readBuf = ByteArray(chunkSize)
                var gotBytes = 0L
                while (true) {
                    val n = inp.read(readBuf)
                    if (n < 0) break
                    gotSha.update(readBuf, 0, n)
                    gotBytes += n
                    if (gotBytes >= chunkSize && firstChunkSeenByClient.count > 0) {
                        firstChunkSeenByClient.countDown()
                        upstreamAllowRest.countDown()
                    }
                }

                upstreamThread.join(15_000)
                assertEquals(totalBytes, gotBytes)
                assertNotNull(expectedDigest.get())
                assertArrayEquals("20 MB streamed body must match byte-for-byte", expectedDigest.get(), gotSha.digest())
                assertTrue("relay should count streamed bytes", relay.stats().bytes >= totalBytes)
            }
        } finally {
            upstreamAllowRest.countDown()
            relay.stop()
            upstream.close()
        }
    }

    @Test
    fun relayRefusesToStartWithoutPrivateSocketVariant() {
        val relay = LezReaderRelay.forNodeSocket(
            apiSocket = java.io.File("/tmp/nonexistent.sock"),
            onSocketVariant = false,
        )
        assertEquals(null, relay)
    }
}
