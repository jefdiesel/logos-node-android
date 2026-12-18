package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MeshDiscoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    companion object {
        private const val NODE_ME = "12D3KooWTestNodePeerM0000000000000000000000000000000"
        private const val NODE_A = "12D3KooWTestNodePeerA1111111111111111111111111111111"
        private const val NODE_B = "12D3KooWTestNodePeerB2222222222222222222222222222222"
        private const val WAKU_ME = "16Uiu2HAmTestWakuPeerM0000000000000000000000000000000"
        private const val WAKU_A = "16Uiu2HAmTestWakuPeerA1111111111111111111111111111111"
        private const val WAKU_B = "16Uiu2HAmTestWakuPeerB2222222222222222222222222222222"
        private const val QR_NODE_ADDR = "/ip4/192.168.43.1/udp/3000/quic-v1"
        private const val QR_WAKU_ADDR = "/ip4/192.168.43.1/tcp/60000"
        private const val HOME_NODE_ADDR = "/ip4/192.168.1.42/udp/3000/quic-v1"
        private const val HOME_WAKU_ADDR = "/ip4/192.168.1.42/tcp/60000"
    }

    private fun txt(vararg entries: Pair<String, String?>): Map<String, ByteArray?> =
        entries.associate { (k, v) -> k to v?.toByteArray(Charsets.UTF_8) }

    // ---- TXT build / parse / validation ----

    @Test fun txtParseGoodFullAndWithoutWaku() {
        val full = MeshDiscoveryLogic.Announcement(
            nodeId = NODE_A,
            wakuId = WAKU_A,
            nodePort = 3000,
            wakuPort = 60000,
        )
        val built = MeshDiscoveryLogic.buildTxt(full)
        assertNotNull(built)
        assertEquals("1", built!!["v"])
        assertEquals(NODE_A, built["n"])
        assertEquals(WAKU_A, built["w"])
        assertEquals("3000", built["np"])
        assertEquals("60000", built["wp"])

        val rawFull = built.mapValues { it.value.toByteArray(Charsets.UTF_8) }
        assertEquals(full, MeshDiscoveryLogic.parseTxt(rawFull))

        // Without messaging running (w and wp omitted)
        val nodeOnly = MeshDiscoveryLogic.Announcement(
            nodeId = NODE_A,
            wakuId = null,
            nodePort = 3123,
            wakuPort = null,
        )
        val builtNodeOnly = MeshDiscoveryLogic.buildTxt(nodeOnly)!!
        assertFalse(builtNodeOnly.containsKey("w"))
        assertFalse(builtNodeOnly.containsKey("wp"))
        val rawNodeOnly = builtNodeOnly.mapValues { it.value.toByteArray(Charsets.UTF_8) }
        assertEquals(nodeOnly, MeshDiscoveryLogic.parseTxt(rawNodeOnly))

        // Extra unknown keys within 1 KB are ignored safely
        val withExtra = txt("v" to "1", "n" to NODE_A, "np" to "3000", "extra" to "ignored")
        assertEquals(
            MeshDiscoveryLogic.Announcement(nodeId = NODE_A, nodePort = 3000),
            MeshDiscoveryLogic.parseTxt(withExtra),
        )

        // Random service names don't identify the user and vary across calls
        val s1 = MeshDiscoveryLogic.randomServiceName()
        val s2 = MeshDiscoveryLogic.randomServiceName()
        assertTrue(s1.startsWith("lm-"))
        assertNotEquals(s1, s2)
        assertTrue(MeshDiscoveryLogic.isMatchingServiceType("_logosmesh._udp"))
        assertTrue(MeshDiscoveryLogic.isMatchingServiceType("_logosmesh._udp."))
        assertTrue(MeshDiscoveryLogic.isMatchingServiceType("._logosmesh._udp."))
        assertFalse(MeshDiscoveryLogic.isMatchingServiceType("_http._tcp."))
    }

    @Test fun txtParseRejectsMissingFieldsBadPeerIdsBadPortsAndOversized() {
        assertNull(MeshDiscoveryLogic.parseTxt(null))
        assertNull(MeshDiscoveryLogic.parseTxt(emptyMap()))

        // Missing required fields or wrong version
        assertNull(MeshDiscoveryLogic.parseTxt(txt("n" to NODE_A, "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "2", "n" to NODE_A, "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "0", "n" to NODE_A, "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to null, "n" to NODE_A, "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A)))

        // Bad peer ids
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to "not-a-peer-id", "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to "", "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to null, "np" to "3000")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A, "np" to "3000", "w" to "bad-waku")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A, "np" to "3000", "w" to "")))
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A, "np" to "3000", "w" to null)))
        // Waku requires strict base58 (CIDv1 refused)
        val cidv1 = "bafzbeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi"
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A, "np" to "3000", "w" to cidv1)))

        // Bad ports
        for (badPort in listOf("0", "65536", "99999", "-1", "03000", "3000 ", "abc", "")) {
            assertNull("bad np '$badPort'", MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A, "np" to badPort)))
            assertNull(
                "bad wp '$badPort'",
                MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A, "np" to "3000", "w" to WAKU_A, "wp" to badPort)),
            )
        }
        assertNull(MeshDiscoveryLogic.parseTxt(txt("v" to "1", "n" to NODE_A, "np" to "3000", "wp" to null)))

        // Oversized (> 1 KB): single huge field and many small fields
        val bigSingle = mapOf<String, ByteArray?>(
            "v" to "1".toByteArray(),
            "n" to NODE_A.toByteArray(),
            "np" to "3000".toByteArray(),
            "pad" to ByteArray(MeshDiscoveryLogic.MAX_TXT_BYTES) { 'a'.code.toByte() },
        )
        assertNull(MeshDiscoveryLogic.parseTxt(bigSingle))

        val manySmall = LinkedHashMap<String, ByteArray?>()
        manySmall["v"] = "1".toByteArray()
        manySmall["n"] = NODE_A.toByteArray()
        manySmall["np"] = "3000".toByteArray()
        for (i in 1..60) {
            manySmall["k$i"] = "0123456789abcdef".toByteArray()
        }
        assertNull(MeshDiscoveryLogic.parseTxt(manySmall))

        // Foreign service TXT never crashes and returns null
        assertNull(MeshDiscoveryLogic.parseTxt(txt("txtvers" to "1", "path" to "/index.html", "flag" to null)))
    }

    // ---- Matching paired devices & self-ignore ----

    @Test fun matchingPairedNodeOrWakuIdAndIgnoringUnknownOrOwn() {
        val paired = listOf(
            PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, label = "Pixel8", nodeAddrs = listOf(QR_NODE_ADDR)),
        )

        // Matches by node id
        val byNode = MeshDiscoveryLogic.Announcement(nodeId = NODE_A, wakuId = null, nodePort = 3000)
        assertEquals(NODE_A, MeshDiscoveryLogic.matchPairedDevice(byNode, paired, NODE_ME, WAKU_ME)?.nodeId)

        // Matches by Waku id even if node id differs
        val byWaku = MeshDiscoveryLogic.Announcement(nodeId = NODE_B, wakuId = WAKU_A, nodePort = 3000, wakuPort = 60000)
        assertEquals(NODE_A, MeshDiscoveryLogic.matchPairedDevice(byWaku, paired, NODE_ME, WAKU_ME)?.nodeId)

        // Unknown device is ignored
        val stranger = MeshDiscoveryLogic.Announcement(nodeId = NODE_B, wakuId = WAKU_B, nodePort = 3000, wakuPort = 60000)
        assertNull(MeshDiscoveryLogic.matchPairedDevice(stranger, paired, NODE_ME, WAKU_ME))

        // This phone's own announcement is always ignored (by node id or Waku id), even if somehow in paired list
        val pairedWithSelf = paired + PairedDevice(nodeId = NODE_ME, wakuId = WAKU_ME)
        val ownByNode = MeshDiscoveryLogic.Announcement(nodeId = NODE_ME, wakuId = WAKU_B, nodePort = 3000, wakuPort = 60000)
        val ownByWaku = MeshDiscoveryLogic.Announcement(nodeId = NODE_A, wakuId = WAKU_ME, nodePort = 3000, wakuPort = 60000)
        assertNull(MeshDiscoveryLogic.matchPairedDevice(ownByNode, pairedWithSelf, NODE_ME, WAKU_ME))
        assertNull(MeshDiscoveryLogic.matchPairedDevice(ownByWaku, pairedWithSelf, NODE_ME, WAKU_ME))
    }

    // ---- Multiaddr build matches QR format exactly ----

    @Test fun buildMultiaddrsMatchesQrFormatAndValidatesPrivateIpv4() {
        val built = MeshDiscoveryLogic.buildMultiaddrs("192.168.1.42", 3000, 60000)
        assertNotNull(built)
        assertEquals(listOf("/ip4/192.168.1.42/udp/3000/quic-v1"), built!!.nodeAddrs)
        assertEquals(listOf("/ip4/192.168.1.42/tcp/60000"), built.wakuAddrs)

        // Built addresses pass MeshQr encode/decode and MeshWaku dial validation identically to QR addresses
        val qr = MeshQr.Payload(
            nodeId = NODE_A,
            wakuId = WAKU_A,
            nodeAddrs = built.nodeAddrs,
            wakuAddrs = built.wakuAddrs,
        )
        val decoded = MeshQr.decode(MeshQr.encode(qr))
        assertTrue(decoded is MeshQr.ParseResult.Ok)
        assertEquals(built.nodeAddrs, (decoded as MeshQr.ParseResult.Ok).payload.nodeAddrs)
        assertEquals(built.wakuAddrs, decoded.payload.wakuAddrs)
        assertNotNull(MeshWaku.buildDialBody(built.wakuAddrs.map { MeshConnectionCheck.withPeerId(it, WAKU_A) }))

        // No Waku port -> empty wakuAddrs
        val nodeOnly = MeshDiscoveryLogic.buildMultiaddrs("10.0.0.5", 4001, null)
        assertEquals(listOf("/ip4/10.0.0.5/udp/4001/quic-v1"), nodeOnly!!.nodeAddrs)
        assertTrue(nodeOnly.wakuAddrs.isEmpty())

        // Rejects public, loopback, IPv6, and invalid ports
        assertNull(MeshDiscoveryLogic.buildMultiaddrs("8.8.8.8", 3000, 60000))
        assertNull(MeshDiscoveryLogic.buildMultiaddrs("127.0.0.1", 3000, 60000))
        assertNull(MeshDiscoveryLogic.buildMultiaddrs("fe80::1", 3000, 60000))
        assertNull(MeshDiscoveryLogic.buildMultiaddrs("192.168.1.42", 0, 60000))
        assertNull(MeshDiscoveryLogic.buildMultiaddrs("192.168.1.42", 3000, 70000))

        // pickPrivateIpv4 skips IPv6, loopback, public IPs
        assertEquals(
            "192.168.1.42",
            MeshDiscoveryLogic.pickPrivateIpv4(listOf("fe80::1", "127.0.0.1", "8.8.8.8", "192.168.1.42", "10.0.0.1")),
        )
        assertNull(MeshDiscoveryLogic.pickPrivateIpv4(listOf("fe80::1", "127.0.0.1", "8.8.8.8")))

        // extractPort uses real listen port when present, else default
        assertEquals(3456, MeshDiscoveryLogic.extractPort(listOf("/ip4/0.0.0.0/udp/3456/quic-v1"), "udp", 3000))
        assertEquals(3000, MeshDiscoveryLogic.extractPort(emptyList(), "udp", 3000))
        assertEquals(60123, MeshDiscoveryLogic.extractPort(listOf("/ip4/192.168.1.42/tcp/60123/p2p/$WAKU_A"), "tcp", 60000))
        assertEquals(60000, MeshDiscoveryLogic.extractPort(emptyList(), "tcp", 60000))
    }

    // ---- Gateway IPv4 swap ----

    @Test fun gatewaySwapReplacesIpv4AndDropsIpv6AndNonIp4() {
        assertEquals(
            listOf("/ip4/10.1.2.1/udp/3000/quic-v1"),
            MeshDiscoveryLogic.swapIpv4(listOf("/ip4/192.168.43.1/udp/3000/quic-v1"), "10.1.2.1"),
        )
        assertEquals(
            listOf("/ip4/10.1.2.1/tcp/60000"),
            MeshDiscoveryLogic.swapIpv4(listOf("/ip4/192.168.43.1/tcp/60000"), "10.1.2.1"),
        )

        // Leaves out IPv6, DNS, invalid multiaddrs, and deduplicates multiple IPv4s on the same port
        val mixed = listOf(
            "/ip6/fe80::1/udp/3000/quic-v1",
            "/ip6/fd00::1/tcp/60000",
            "/dns4/peer.local/tcp/60000",
            "/ip4/192.168.43.1/udp/3000/quic-v1",
            "/ip4/192.168.1.9/udp/3000/quic-v1",
            "not-a-multiaddr",
        )
        assertEquals(
            listOf("/ip4/10.1.2.1/udp/3000/quic-v1"),
            MeshDiscoveryLogic.swapIpv4(mixed, "10.1.2.1"),
        )

        // Public, loopback, IPv6, or null gateway yields empty list
        assertTrue(MeshDiscoveryLogic.swapIpv4(listOf(QR_NODE_ADDR), "8.8.8.8").isEmpty())
        assertTrue(MeshDiscoveryLogic.swapIpv4(listOf(QR_NODE_ADDR), "127.0.0.1").isEmpty())
        assertTrue(MeshDiscoveryLogic.swapIpv4(listOf(QR_NODE_ADDR), "fe80::1").isEmpty())
        assertTrue(MeshDiscoveryLogic.swapIpv4(listOf(QR_NODE_ADDR), null).isEmpty())
    }

    // ---- Dial order: current (fresh <= 10 min) -> gateway -> QR, deduplicated ----

    @Test fun dialOrderCurrentFreshThenGatewayThenQrAndSkipsStaleCurrent() {
        val seenAt = 1_000_000L
        val gw = "10.1.2.1"
        val gwAddr = "/ip4/10.1.2.1/udp/3000/quic-v1"

        // Fresh current (5 min old): current -> gateway -> QR
        assertEquals(
            listOf(HOME_NODE_ADDR, gwAddr, QR_NODE_ADDR),
            MeshDiscoveryLogic.dialOrder(
                qrAddrs = listOf(QR_NODE_ADDR),
                currentAddrs = listOf(HOME_NODE_ADDR),
                currentSeenMs = seenAt,
                nowMs = seenAt + 5L * 60_000L,
                gatewayIpv4 = gw,
            ),
        )

        // Boundary: exactly 10 min old is still fresh
        assertEquals(
            listOf(HOME_NODE_ADDR, gwAddr, QR_NODE_ADDR),
            MeshDiscoveryLogic.dialOrder(
                qrAddrs = listOf(QR_NODE_ADDR),
                currentAddrs = listOf(HOME_NODE_ADDR),
                currentSeenMs = seenAt,
                nowMs = seenAt + 10L * 60_000L,
                gatewayIpv4 = gw,
            ),
        )

        // Older than 10 min (10 min + 1 ms): current skipped -> gateway -> QR
        assertEquals(
            listOf(gwAddr, QR_NODE_ADDR),
            MeshDiscoveryLogic.dialOrder(
                qrAddrs = listOf(QR_NODE_ADDR),
                currentAddrs = listOf(HOME_NODE_ADDR),
                currentSeenMs = seenAt,
                nowMs = seenAt + 10L * 60_000L + 1L,
                gatewayIpv4 = gw,
            ),
        )

        // Duplicates removed while preserving first occurrence order
        assertEquals(
            listOf(gwAddr, QR_NODE_ADDR),
            MeshDiscoveryLogic.dialOrder(
                qrAddrs = listOf(QR_NODE_ADDR, gwAddr),
                currentAddrs = listOf(gwAddr),
                currentSeenMs = seenAt,
                nowMs = seenAt + 1_000L,
                gatewayIpv4 = gw,
            ),
        )
    }

    @Test fun controllerDialsInCurrentGatewayQrOrderAndUpdatesLastSeen() {
        val files = MeshFiles(tmp.newFolder("mesh-dial-order"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        val seenAt = 2_000_000L
        store.addOrUpdate(
            PairedDevice(
                nodeId = NODE_A,
                wakuId = WAKU_A,
                label = "Pixel8",
                nodeAddrs = listOf(QR_NODE_ADDR),
                wakuAddrs = listOf(QR_WAKU_ADDR),
                currentNodeAddrs = listOf(HOME_NODE_ADDR),
                currentWakuAddrs = listOf(HOME_WAKU_ADDR),
                currentSeenMs = seenAt,
                wakuVerified = true,
            )
        )

        var now = seenAt + 60_000L
        var gateway: String? = "10.1.2.1"
        val connectedNodes = mutableSetOf<String>()
        val connectedWaku = mutableSetOf<String>()
        val nodeDials = mutableListOf<String>()
        val wakuDials = mutableListOf<List<String>>()

        val node = MeshNode(
            get = {
                val items = connectedNodes.joinToString(",") { "\"$it\"" }
                200 to """{"connected_peers":[$items]}"""
            },
            post = { path, body ->
                if (path == MeshNode.PATH_DIAL_PEER) nodeDials += JSONObject(body).getString("addr")
                200 to """{"mode":"all","peers":["$NODE_A"],"disconnected":[]}"""
            },
        )
        val waku = MeshWaku(
            get = {
                val items = connectedWaku.joinToString(",") { """{"peerId":"$it","connected":"Connected"}""" }
                200 to "[$items]"
            },
            post = { path, body ->
                if (path == MeshWaku.PATH_PEERS) {
                    val arr = JSONArray(body)
                    wakuDials += (0 until arr.length()).map { arr.getString(it) }
                }
                200 to ""
            },
        )

        val ctrl = MeshController(
            modeStore = files,
            pairedStore = store,
            node = node,
            waku = waku,
            nowMs = { now },
            dialRunner = { it() },
            gatewayIpv4 = { gateway },
        )

        // Fresh current + gateway + QR -> dialed in exact order without duplicates
        ctrl.sync("fresh", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(
            listOf(
                "$HOME_NODE_ADDR/p2p/$NODE_A",
                "/ip4/10.1.2.1/udp/3000/quic-v1/p2p/$NODE_A",
                "$QR_NODE_ADDR/p2p/$NODE_A",
            ),
            nodeDials,
        )
        assertEquals(
            listOf(
                "$HOME_WAKU_ADDR/p2p/$WAKU_A",
                "/ip4/10.1.2.1/tcp/60000/p2p/$WAKU_A",
                "$QR_WAKU_ADDR/p2p/$WAKU_A",
            ),
            wakuDials.single(),
        )

        // Current older than 10 min -> skipped; gateway -> QR dialed
        nodeDials.clear()
        wakuDials.clear()
        now = seenAt + 11L * 60_000L
        ctrl.sync("stale", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(
            listOf(
                "/ip4/10.1.2.1/udp/3000/quic-v1/p2p/$NODE_A",
                "$QR_NODE_ADDR/p2p/$NODE_A",
            ),
            nodeDials,
        )
        assertEquals(
            listOf(
                "/ip4/10.1.2.1/tcp/60000/p2p/$WAKU_A",
                "$QR_WAKU_ADDR/p2p/$WAKU_A",
            ),
            wakuDials.single(),
        )

        // When a dial connects, lastSeenMs is updated
        connectedNodes += NODE_A
        connectedWaku += WAKU_A
        ctrl.sync("connected", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(now, store.list().single().lastSeenMs)

        // pairAndVerify also tries gateway candidate before QR address when joined to a hotspot
        nodeDials.clear()
        gateway = "10.9.8.1"
        val qr = MeshQr.Payload(nodeId = NODE_B, nodeAddrs = listOf(QR_NODE_ADDR))
        ctrl.pairAndVerify(qr, wakuRunning = false, timeoutMs = 10L, pollIntervalMs = 50L, sleep = { now += it })
        assertEquals(
            listOf(
                "/ip4/10.9.8.1/udp/3000/quic-v1/p2p/$NODE_B",
                "$QR_NODE_ADDR/p2p/$NODE_B",
            ),
            nodeDials,
        )
    }

    // ---- MeshStore: round-trip with current addresses & backwards-compatible load ----

    @Test fun pairedStoreRoundTripsCurrentAddrsAndLoadsOldJsonWithoutThem() {
        val dir = tmp.newFolder("mesh-store-current")
        val file = File(dir, "paired-devices.json")

        // Old JSON without current_node_addrs, current_waku_addrs, or current_seen still loads cleanly
        file.writeText(
            """
            {
              "v": 1,
              "devices": [
                {
                  "node": "$NODE_A",
                  "waku": "$WAKU_A",
                  "waku_verified": true,
                  "label": "Pixel8",
                  "node_addrs": ["$QR_NODE_ADDR"],
                  "waku_addrs": ["$QR_WAKU_ADDR"],
                  "paired_at": 1700000000000,
                  "last_seen": 1700000005000,
                  "name_status": "none",
                  "device": "Pixel 8"
                }
              ]
            }
            """.trimIndent()
        )
        val store = PairedDeviceStore(file)
        val legacy = store.list().single()
        assertEquals(NODE_A, legacy.nodeId)
        assertEquals(listOf(QR_NODE_ADDR), legacy.nodeAddrs)
        assertEquals(listOf(QR_WAKU_ADDR), legacy.wakuAddrs)
        assertTrue(legacy.currentNodeAddrs.isEmpty())
        assertTrue(legacy.currentWakuAddrs.isEmpty())
        assertNull(legacy.currentSeenMs)

        // Saving discovered current addresses keeps QR addresses intact and round-trips through JSON
        val update = store.updateCurrentAddrs(
            nodeId = NODE_A,
            wakuId = WAKU_A,
            currentNodeAddrs = listOf(HOME_NODE_ADDR),
            currentWakuAddrs = listOf(HOME_WAKU_ADDR),
            seenMs = 1_700_000_100_000L,
        )
        assertNotNull(update)
        assertTrue(update!!.changed)

        val reloaded = PairedDeviceStore(file).list().single()
        assertEquals(listOf(QR_NODE_ADDR), reloaded.nodeAddrs)
        assertEquals(listOf(QR_WAKU_ADDR), reloaded.wakuAddrs)
        assertEquals(listOf(HOME_NODE_ADDR), reloaded.currentNodeAddrs)
        assertEquals(listOf(HOME_WAKU_ADDR), reloaded.currentWakuAddrs)
        assertEquals(1_700_000_100_000L, reloaded.currentSeenMs)

        // Updating by Waku id alone when node id differs still finds the paired device
        val updateByWaku = store.updateCurrentAddrs(
            nodeId = NODE_B,
            wakuId = WAKU_A,
            currentNodeAddrs = listOf("/ip4/10.0.0.9/udp/3000/quic-v1"),
            currentWakuAddrs = listOf("/ip4/10.0.0.9/tcp/60000"),
            seenMs = 1_700_000_200_000L,
        )
        assertNotNull(updateByWaku)
        assertEquals(NODE_A, updateByWaku!!.device.nodeId)
        assertEquals(listOf("/ip4/10.0.0.9/udp/3000/quic-v1"), PairedDeviceStore(file).list().single().currentNodeAddrs)

        // Unpaired device returns null
        assertNull(
            store.updateCurrentAddrs(
                nodeId = NODE_B,
                wakuId = WAKU_B,
                currentNodeAddrs = listOf(HOME_NODE_ADDR),
                currentWakuAddrs = emptyList(),
                seenMs = 1_700_000_300_000L,
            )
        )
    }

    // ---- Discovery gate ----

    @Test fun discoveryGateOffOnUnmarkedWifiAndOnlineModeOnForPrivateMesh() {
        // Off on unmarked Wi-Fi in every mode (peer ids never broadcast on a café Wi-Fi)
        for (mode in MeshMode.entries) {
            assertFalse(
                "unmarked wifi must be off in $mode",
                MeshDiscoveryLogic.shouldRun(mode, hostingHotspot = false, joinedHotspot = false, onWifi = true, wifiMarkedPrivate = false),
            )
            assertFalse(
                "no network must be off in $mode",
                MeshDiscoveryLogic.shouldRun(mode, hostingHotspot = false, joinedHotspot = false, onWifi = false, wifiMarkedPrivate = false),
            )
        }

        // Off in Online mode even on a hotspot or marked-private Wi-Fi
        assertFalse(MeshDiscoveryLogic.shouldRun(MeshMode.ONLINE, hostingHotspot = true, joinedHotspot = false, onWifi = false, wifiMarkedPrivate = false))
        assertFalse(MeshDiscoveryLogic.shouldRun(MeshMode.ONLINE, hostingHotspot = false, joinedHotspot = true, onWifi = true, wifiMarkedPrivate = false))
        assertFalse(MeshDiscoveryLogic.shouldRun(MeshMode.ONLINE, hostingHotspot = false, joinedHotspot = false, onWifi = true, wifiMarkedPrivate = true))

        // On for hosted hotspot, joined hotspot, or private Wi-Fi in Mesh only and Bridge
        for (mode in listOf(MeshMode.MESH_ONLY, MeshMode.BRIDGE)) {
            assertTrue(MeshDiscoveryLogic.shouldRun(mode, hostingHotspot = true, joinedHotspot = false, onWifi = false, wifiMarkedPrivate = false))
            assertTrue(MeshDiscoveryLogic.shouldRun(mode, hostingHotspot = false, joinedHotspot = true, onWifi = true, wifiMarkedPrivate = false))
            assertTrue(MeshDiscoveryLogic.shouldRun(mode, hostingHotspot = false, joinedHotspot = false, onWifi = true, wifiMarkedPrivate = true))
        }
    }

    // ---- Slow retry gate & plain user-facing found line ----

    @Test fun slowRetryGateAndPlainFoundLine() {
        val pixel8 = PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, label = "Pixel8", nodeAddrs = listOf(QR_NODE_ADDR))
        val devices = listOf(pixel8)

        assertFalse(MeshDiscoveryLogic.shouldSlowRetry(MeshMode.ONLINE, true, devices, emptySet(), emptySet(), true))
        assertFalse(MeshDiscoveryLogic.shouldSlowRetry(MeshMode.MESH_ONLY, false, devices, emptySet(), emptySet(), true))
        assertFalse(MeshDiscoveryLogic.shouldSlowRetry(MeshMode.MESH_ONLY, true, emptyList(), emptySet(), emptySet(), true))

        // Neither connected -> retry
        assertTrue(MeshDiscoveryLogic.shouldSlowRetry(MeshMode.MESH_ONLY, true, devices, emptySet(), emptySet(), true))
        // Node connected, Waku running but not connected -> retry
        assertTrue(MeshDiscoveryLogic.shouldSlowRetry(MeshMode.MESH_ONLY, true, devices, setOf(NODE_A), emptySet(), true))
        // Node connected, Waku NOT running -> connected, no retry
        assertFalse(MeshDiscoveryLogic.shouldSlowRetry(MeshMode.MESH_ONLY, true, devices, setOf(NODE_A), emptySet(), false))
        // Both connected -> no retry
        assertFalse(MeshDiscoveryLogic.shouldSlowRetry(MeshMode.BRIDGE, true, devices, setOf(NODE_A), setOf(WAKU_A), true))

        // Plain found line on Connections: no jargon, disappears once connected or expired
        val linking = MeshSyncState(mode = MeshMode.MESH_ONLY, wakuRunning = true)
        val found = MeshDiscoveryLogic.foundLine(NODE_A, 1_000L, 10_000L, devices, linking)
        assertEquals("Found Pixel8 on this network", found)
        for (jargon in listOf("NSD", "mDNS", "multiaddr")) {
            assertFalse(found!!.contains(jargon, ignoreCase = true))
        }
        val status = MeshStatusText.statusLines(linking, devices, discoveryLine = found)
        assertTrue(status.contains("Found Pixel8 on this network"))

        // Gone once both node and messaging are connected
        val connected = linking.copy(connectedNodePeers = setOf(NODE_A), connectedWakuPeers = setOf(WAKU_A))
        assertNull(MeshDiscoveryLogic.foundLine(NODE_A, 1_000L, 10_000L, devices, connected))
        // Gone once expired
        assertNull(MeshDiscoveryLogic.foundLine(NODE_A, 1_000L, 1_000L + MeshDiscoveryLogic.FOUND_NOTE_TTL_MS + 1L, devices, linking))
        // Gone in Online mode
        assertNull(MeshDiscoveryLogic.foundLine(NODE_A, 1_000L, 10_000L, devices, linking.copy(mode = MeshMode.ONLINE)))
    }

    // ---- Fresh discovered dials never wait behind hung stale Waku dials ----

    @Test fun hungStaleWakuDialDoesNotBlockFreshDiscoveredDial() {
        val files = MeshFiles(tmp.newFolder("mesh-stale-waku"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(
            PairedDevice(
                nodeId = NODE_A,
                wakuId = WAKU_A,
                label = "Pixel8",
                nodeAddrs = listOf(QR_NODE_ADDR),
                wakuAddrs = listOf(QR_WAKU_ADDR),
                wakuVerified = true,
            )
        )

        var now = 3_000_000L
        val connectedNodes = ConcurrentHashMap.newKeySet<String>()
        val connectedWaku = ConcurrentHashMap.newKeySet<String>()
        val staleDialStarted = CountDownLatch(1)
        val releaseStaleDial = CountDownLatch(1)
        val freshDialed = CountDownLatch(1)
        val freshDialBodies = Collections.synchronizedList(mutableListOf<List<String>>())
        val dialPool = Executors.newCachedThreadPool()

        try {
            val node = MeshNode(
                get = {
                    val items = connectedNodes.joinToString(",") { "\"$it\"" }
                    200 to """{"connected_peers":[$items]}"""
                },
                post = { _, _ -> 200 to """{"mode":"all","peers":["$NODE_A"],"disconnected":[]}""" },
            )
            val waku = MeshWaku(
                get = {
                    val items = connectedWaku.joinToString(",") { """{"peerId":"$it","connected":"Connected"}""" }
                    200 to "[$items]"
                },
                post = { path, body ->
                    if (path == MeshWaku.PATH_PEERS) {
                        val arr = JSONArray(body)
                        val addrs = (0 until arr.length()).map { arr.getString(it) }
                        if (addrs.any { it.contains(QR_WAKU_ADDR) } && addrs.none { it.contains(HOME_WAKU_ADDR) }) {
                            // Simulates waku_connect hanging for 30+ s on the dead hotspot/QR address
                            staleDialStarted.countDown()
                            releaseStaleDial.await(10, TimeUnit.SECONDS)
                        } else if (addrs.any { it.contains(HOME_WAKU_ADDR) }) {
                            freshDialBodies += addrs
                            connectedWaku += WAKU_A
                            freshDialed.countDown()
                        }
                    }
                    200 to ""
                },
            )

            val ctrl = MeshController(
                modeStore = files,
                pairedStore = store,
                node = node,
                waku = waku,
                nowMs = { now },
                dialRunner = { dialPool.execute(it) },
            )

            // Sync 1: starts a stale dial to QR_WAKU_ADDR that hangs in flight
            ctrl.sync("private wifi changed", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L), dialWaitMs = 50L)
            assertTrue("stale dial must be in flight", staleDialStarted.await(5, TimeUnit.SECONDS))

            // Discovery finds Pixel 8 on home Wi-Fi while the stale dial is still hung
            now += 2_000L
            store.updateCurrentAddrs(
                nodeId = NODE_A,
                wakuId = WAKU_A,
                currentNodeAddrs = listOf(HOME_NODE_ADDR),
                currentWakuAddrs = listOf(HOME_WAKU_ADDR),
                seenMs = now,
            )
            ctrl.noteDiscovered(NODE_A)

            // Sync 2: dials the fresh address alone immediately without waiting for the hung stale dial
            val st = ctrl.sync("found Pixel8", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L, 50L), dialWaitMs = 500L)
            assertTrue("fresh dial must start without waiting for hung stale dial", freshDialed.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("$HOME_WAKU_ADDR/p2p/$WAKU_A"), freshDialBodies.single())
            assertTrue("Waku peer must be connected after fresh dial", WAKU_A in st.connectedWakuPeers)
        } finally {
            releaseStaleDial.countDown()
            dialPool.shutdownNow()
        }
    }

    @Test fun midBackoffDiscoveredAddressStartsWithinOneRetryTickDespiteHungStaleDial() {
        val files = MeshFiles(tmp.newFolder("mesh-mid-backoff"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(
            PairedDevice(
                nodeId = NODE_A,
                wakuId = WAKU_A,
                label = "Pixel8",
                nodeAddrs = listOf(QR_NODE_ADDR),
                wakuAddrs = listOf(QR_WAKU_ADDR),
                wakuVerified = true,
            )
        )

        var now = 4_000_000L
        val staleStarted = CountDownLatch(1)
        val releaseStale = CountDownLatch(1)
        val freshStarted = CountDownLatch(1)
        val staleCount = AtomicInteger(0)
        val freshBodies = Collections.synchronizedList(mutableListOf<List<String>>())
        val dialPool = Executors.newCachedThreadPool()

        try {
            val node = MeshNode(
                get = { 200 to """{"connected_peers":["$NODE_A"]}""" },
                post = { _, _ -> 200 to """{"mode":"all","peers":["$NODE_A"],"disconnected":[]}""" },
            )
            val waku = MeshWaku(
                get = { 200 to "[]" },
                post = { path, body ->
                    if (path == MeshWaku.PATH_PEERS) {
                        val arr = JSONArray(body)
                        val addrs = (0 until arr.length()).map { arr.getString(it) }
                        if (addrs.none { it.contains(HOME_WAKU_ADDR) }) {
                            staleCount.incrementAndGet()
                            staleStarted.countDown()
                            releaseStale.await(10, TimeUnit.SECONDS)
                        } else {
                            freshBodies += addrs
                            freshStarted.countDown()
                        }
                    }
                    200 to ""
                },
            )

            val ctrl = MeshController(
                modeStore = files,
                pairedStore = store,
                node = node,
                waku = waku,
                nowMs = { now },
                dialRunner = { dialPool.execute(it) },
            )

            // Tick 0: stale dial hangs. Tick 1: unchanged addresses stay deduplicated (still 1 stale dial).
            // Before Tick 2: discovery saves HOME_WAKU_ADDR -> Tick 2 immediately dials fresh address.
            var sleepCall = 0
            ctrl.sync(
                reason = "backoff-discovery",
                privateWifiAllowed = true,
                wakuRunning = true,
                backoffMs = listOf(0L, 10L, 10L),
                sleep = {
                    sleepCall++
                    assertTrue(staleStarted.await(5, TimeUnit.SECONDS))
                    if (sleepCall == 2) {
                        now += 1_000L
                        store.updateCurrentAddrs(
                            nodeId = NODE_A,
                            wakuId = WAKU_A,
                            currentNodeAddrs = listOf(HOME_NODE_ADDR),
                            currentWakuAddrs = listOf(HOME_WAKU_ADDR),
                            seenMs = now,
                        )
                    }
                },
                dialWaitMs = 50L,
            )

            assertTrue("fresh dial must launch on next retry tick", freshStarted.await(5, TimeUnit.SECONDS))
            assertEquals("unchanged stale dial must not duplicate on tick 1", 1, staleCount.get())
            assertEquals("$HOME_WAKU_ADDR/p2p/$WAKU_A", freshBodies.single().first())
        } finally {
            releaseStale.countDown()
            dialPool.shutdownNow()
        }
    }

    @Test fun noteDiscoveredTriesFreshAloneFirstThenFallsBackAndWaitsForWaku() {
        val files = MeshFiles(tmp.newFolder("mesh-fresh-only"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        val seenAt = 5_000_000L
        store.addOrUpdate(
            PairedDevice(
                nodeId = NODE_A,
                wakuId = WAKU_A,
                label = "Pixel8",
                nodeAddrs = listOf(QR_NODE_ADDR),
                wakuAddrs = listOf(QR_WAKU_ADDR),
                currentNodeAddrs = listOf(HOME_NODE_ADDR),
                currentWakuAddrs = listOf(HOME_WAKU_ADDR),
                currentSeenMs = seenAt,
                wakuVerified = true,
            )
        )

        val now = seenAt + 5_000L
        val nodeDials = mutableListOf<String>()
        val wakuDials = mutableListOf<List<String>>()
        val node = MeshNode(
            get = { 200 to """{"connected_peers":[]}""" },
            post = { path, body ->
                if (path == MeshNode.PATH_DIAL_PEER) nodeDials += JSONObject(body).getString("addr")
                200 to """{"mode":"all","peers":["$NODE_A"],"disconnected":[]}"""
            },
        )
        val waku = MeshWaku(
            get = { 200 to "[]" },
            post = { path, body ->
                if (path == MeshWaku.PATH_PEERS) {
                    val arr = JSONArray(body)
                    wakuDials += (0 until arr.length()).map { arr.getString(it) }
                }
                200 to ""
            },
        )
        val ctrl = MeshController(
            modeStore = files,
            pairedStore = store,
            node = node,
            waku = waku,
            nowMs = { now },
            dialRunner = { it() },
            gatewayIpv4 = { "10.1.2.1" },
        )

        // Sync while Waku is still restarting: node dials fresh alone; Waku fresh-only flag stays pending
        ctrl.noteDiscovered(NODE_A)
        ctrl.sync("found while waku restarting", privateWifiAllowed = true, wakuRunning = false, backoffMs = listOf(0L))
        assertEquals(listOf("$HOME_NODE_ADDR/p2p/$NODE_A"), nodeDials)
        assertTrue(wakuDials.isEmpty())

        // Once Waku starts: tick 0 dials ONLY fresh HOME_WAKU_ADDR; tick 1 falls back to current -> gateway -> QR
        ctrl.sync("messaging started", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L, 10L), sleep = {})
        assertEquals(2, wakuDials.size)
        assertEquals(listOf("$HOME_WAKU_ADDR/p2p/$WAKU_A"), wakuDials[0])
        assertEquals(
            listOf(
                "$HOME_WAKU_ADDR/p2p/$WAKU_A",
                "/ip4/10.1.2.1/tcp/60000/p2p/$WAKU_A",
                "$QR_WAKU_ADDR/p2p/$WAKU_A",
            ),
            wakuDials[1],
        )
    }
}
