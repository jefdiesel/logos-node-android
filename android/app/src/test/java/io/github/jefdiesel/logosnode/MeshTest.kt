package io.github.jefdiesel.logosnode

import org.json.JSONArray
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
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MeshTest {
    @get:Rule val tmp = TemporaryFolder()

    companion object {
        private const val NODE_A = "12D3KooWTestNodePeerA1111111111111111111111111111111"
        private const val NODE_B = "12D3KooWTestNodePeerB2222222222222222222222222222222"
        private const val WAKU_A = "16Uiu2HAmTestWakuPeerA1111111111111111111111111111111"
        private const val WAKU_B = "16Uiu2HAmTestWakuPeerB2222222222222222222222222222222"
        private const val NODE_ADDR_A = "/ip4/192.168.43.1/udp/3000/quic-v1"
        private const val NODE_ADDR_B = "/ip4/10.0.0.2/udp/3000/quic-v1"
        private const val WAKU_ADDR_A = "/ip4/192.168.43.1/tcp/60000"
        private const val WAKU_ADDR_B = "/ip4/10.0.0.2/tcp/60000"
    }

    // ---- QR payload encode / decode / limits / rejects ----

    @Test fun qrRoundTripFullAndMinimal() {
        val full = MeshQr.Payload(
            nodeId = NODE_A,
            wakuId = WAKU_A,
            nodeAddrs = listOf(NODE_ADDR_A),
            wakuAddrs = listOf(WAKU_ADDR_A),
            wifi = MeshQr.WifiInfo("MeshSpot-1234", "passphrase123"),
            name = "alice",
        )
        val encoded = MeshQr.encode(full)
        val decoded = MeshQr.decode(encoded)
        assertTrue(decoded is MeshQr.ParseResult.Ok)
        assertEquals(full, (decoded as MeshQr.ParseResult.Ok).payload)

        // Optional wifi, waku, and name omitted
        val minimal = MeshQr.Payload(
            nodeId = NODE_B,
            nodeAddrs = listOf(NODE_ADDR_B),
        )
        val minDecoded = MeshQr.decode(MeshQr.encode(minimal))
        assertTrue(minDecoded is MeshQr.ParseResult.Ok)
        val got = (minDecoded as MeshQr.ParseResult.Ok).payload
        assertEquals(NODE_B, got.nodeId)
        assertNull(got.wakuId)
        assertNull(got.wifi)
        assertNull(got.name)
    }

    @Test fun qrRejectsBadVersionsLimitsAndFormats() {
        fun assertRejected(raw: String, why: String) {
            val res = MeshQr.decode(raw)
            assertTrue("should reject $why: $res", res is MeshQr.ParseResult.Error)
        }

        assertRejected("", "empty")
        assertRejected("not json", "plain text")
        assertRejected("[]", "json array")
        assertRejected("""{"v":2,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]}}""", "unknown version 2")
        assertRejected("""{"v":0,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]}}""", "version 0")
        assertRejected("""{"v":"1","node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]}}""", "string version")
        assertRejected("""{"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]}}""", "missing version")
        assertRejected("""{"v":1,"node":"bad-id","addrs":{"node":["$NODE_ADDR_A"]}}""", "invalid node peer id")
        assertRejected("""{"v":1,"node":"$NODE_A","waku":"bad","addrs":{"node":["$NODE_ADDR_A"]}}""", "invalid waku peer id")
        assertRejected("""{"v":1,"node":"$NODE_A","waku":"","addrs":{"node":["$NODE_ADDR_A"]}}""", "empty waku peer id")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":[]}}""", "empty node addrs")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["http://192.168.43.1"]}}""", "non-multiaddr")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["/ip4/999.168.43.1/udp/3000/quic-v1"]}}""", "bad ipv4")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["/ip4/192.168.43.1/udp/70000/quic-v1"]}}""", "bad port")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["/ip4/192.168.43.1"]}}""", "missing transport")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"extra":1}""", "unknown top key")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"name":"Alice"}""", "uppercase LNS name")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"name":"alice\u202E"}""", "bidi char in name")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"wifi":{"ssid":"net"}}""", "wifi missing pass")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"wifi":{"ssid":"","pass":"12345678"}}""", "empty ssid")

        // Too many addresses (> MAX_ADDRS_PER_NODE)
        val tooMany = (1..MeshQr.MAX_ADDRS_PER_NODE + 1).joinToString(",") { "\"/ip4/192.168.43.$it/udp/3000/quic-v1\"" }
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":[$tooMany]}}""", "too many addrs")

        // Exceeds MAX_BYTES
        val big = """{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]}}""" + " ".repeat(MeshQr.MAX_BYTES)
        assertRejected(big, "over MAX_BYTES")
    }

    @Test fun qrWifiSsidUtf8ByteLimitAndPasswordAsciiLimits() {
        fun decodeWifi(ssid: String, pass: String): MeshQr.ParseResult {
            val json = JSONObject()
                .put("v", 1)
                .put("node", NODE_A)
                .put("addrs", JSONObject().put("node", JSONArray(listOf(NODE_ADDR_A))))
                .put("wifi", JSONObject().put("ssid", ssid).put("pass", pass))
                .toString()
            return MeshQr.decode(json)
        }

        // SSID: 1..32 bytes UTF-8
        assertTrue(MeshQr.isValidSsid("a".repeat(32)))
        assertFalse(MeshQr.isValidSsid("a".repeat(33)))
        assertTrue(MeshQr.isValidSsid("é".repeat(16)))  // 16 * 2 = 32 bytes UTF-8
        assertFalse(MeshQr.isValidSsid("é".repeat(17))) // 17 * 2 = 34 bytes UTF-8
        assertTrue(MeshQr.isValidSsid("あ".repeat(10))) // 10 * 3 = 30 bytes UTF-8
        assertFalse(MeshQr.isValidSsid("あ".repeat(11))) // 11 * 3 = 33 bytes UTF-8 (even though length == 11)
        assertFalse(MeshQr.isValidSsid(""))
        assertFalse(MeshQr.isValidSsid("net\nname"))

        // Password: 8..63 printable ASCII (0x20..0x7E)
        assertFalse(MeshQr.isValidWifiPass("1234567"))
        assertTrue(MeshQr.isValidWifiPass("12345678"))
        assertTrue(MeshQr.isValidWifiPass("a".repeat(63)))
        assertFalse(MeshQr.isValidWifiPass("a".repeat(64)))
        assertTrue(MeshQr.isValidWifiPass("a B!@#12~"))
        assertFalse(MeshQr.isValidWifiPass("passwörd1")) // non-ASCII
        assertFalse(MeshQr.isValidWifiPass("pass\tword")) // control char
        assertFalse(MeshQr.isValidWifiPass("pass\u007Fword")) // DEL

        // Decode & encode enforce limits
        assertTrue(decodeWifi("é".repeat(16), "a".repeat(63)) is MeshQr.ParseResult.Ok)
        assertTrue(decodeWifi("a".repeat(33), "12345678") is MeshQr.ParseResult.Error)
        assertTrue(decodeWifi("あ".repeat(11), "12345678") is MeshQr.ParseResult.Error)
        assertTrue(decodeWifi("MeshSpot", "1234567") is MeshQr.ParseResult.Error)
        assertTrue(decodeWifi("MeshSpot", "a".repeat(64)) is MeshQr.ParseResult.Error)
        assertTrue(decodeWifi("MeshSpot", "passwörd1") is MeshQr.ParseResult.Error)

        for (bad in listOf(
            MeshQr.WifiInfo("a".repeat(33), "12345678"),
            MeshQr.WifiInfo("MeshSpot", "short77"),
            MeshQr.WifiInfo("MeshSpot", "a".repeat(64)),
            MeshQr.WifiInfo("MeshSpot", "nonasciié"),
        )) {
            val threw = try {
                MeshQr.encode(MeshQr.Payload(nodeId = NODE_A, nodeAddrs = listOf(NODE_ADDR_A), wifi = bad))
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("encode should reject $bad", threw)
        }
    }

    @Test fun qrMultiaddrsAcceptOnlyPrivateOrLinkLocalIp4AndIp6() {
        val valid = listOf(
            "/ip4/10.0.0.1/udp/3000/quic-v1",
            "/ip4/10.255.255.254/tcp/60000",
            "/ip4/172.16.0.1/udp/3000/quic-v1",
            "/ip4/172.31.255.254/tcp/60000",
            "/ip4/192.168.0.1/udp/3000/quic-v1",
            "/ip4/192.168.43.1/tcp/60000/p2p/$WAKU_A",
            "/ip4/169.254.1.2/udp/3000/quic-v1",
            "/ip6/fc00::1/udp/3000/quic-v1",
            "/ip6/fd12:3456:789a::1/tcp/60000",
            "/ip6/fe80::1/tcp/60000/p2p/$WAKU_A",
            "/ip6/febf:ffff::1/udp/3000/quic-v1",
            "/ip6/fe80:0:0:0:1:2:3:4/tcp/60000",
        )
        for (addr in valid) {
            assertTrue("should accept $addr", MeshQr.isValidMultiaddr(addr))
        }

        val rejected = listOf(
            // Public IPv4 and boundary misses
            "/ip4/8.8.8.8/udp/3000/quic-v1",
            "/ip4/65.109.51.37/udp/3000/quic-v1",
            "/ip4/192.0.2.1/udp/3000/quic-v1",
            "/ip4/198.51.100.2/tcp/60000",
            "/ip4/172.15.255.255/tcp/60000",
            "/ip4/172.32.0.1/tcp/60000",
            "/ip4/192.169.0.1/tcp/60000",
            "/ip4/169.253.1.1/tcp/60000",
            "/ip4/100.64.0.1/tcp/60000",
            "/ip4/127.0.0.1/tcp/60000",
            // Public / loopback / boundary / malformed IPv6
            "/ip6/::1/tcp/60000",
            "/ip6/::/tcp/60000",
            "/ip6/2001:db8::1/tcp/60000",
            "/ip6/fbff::1/tcp/60000",
            "/ip6/fe00::1/tcp/60000",
            "/ip6/fec0::1/tcp/60000",
            "/ip6/fe80::1::2/tcp/60000",
            "/ip6/:fe80::1/tcp/60000",
            "/ip6/fe80::1:/tcp/60000",
            "/ip6/fe80:1:2:3:4:5:6:7:8/tcp/60000",
            // DNS protocols must all be refused
            "/dns/peer.local/tcp/60000",
            "/dns4/example.com/tcp/60000",
            "/dns6/example.com/udp/3000/quic-v1",
            "/dnsaddr/example.com/tcp/60000",
        )
        for (addr in rejected) {
            assertFalse("should reject $addr", MeshQr.isValidMultiaddr(addr))
        }
    }

    // ---- Waku dial JSON body (hand-built, no backslash, <=16 in one POST) & parser ----

    @Test fun wakuDialBodyHasNoBackslashSendsAllAddrsInOnePostAndCapsAt16() {
        val a1 = "$WAKU_ADDR_A/p2p/$WAKU_A"
        val a2 = "$WAKU_ADDR_B/p2p/$WAKU_A"
        val body = MeshWaku.buildDialBody(listOf(a1, a2, a1))
        assertNotNull(body)
        assertEquals("""["$a1","$a2"]""", body)
        val bytes = body!!.toByteArray(Charsets.UTF_8)
        assertTrue("dial body bytes must contain no backslash", bytes.none { it == '\\'.code.toByte() })

        // Cap at 16 multiaddrs in one POST
        val twenty = (1..20).map { "/ip4/192.168.43.$it/tcp/60000/p2p/$WAKU_A" }
        val sentBodies = mutableListOf<String>()
        val waku = MeshWaku(
            get = { 200 to "[]" },
            post = { path, b ->
                assertEquals(MeshWaku.PATH_PEERS, path)
                sentBodies += b
                200 to ""
            },
        )
        assertEquals(DialResult.Sent, waku.connect(twenty))
        assertEquals(1, sentBodies.size)
        val singleBody = sentBodies.single()
        assertFalse("exact POST bytes must contain no backslash", singleBody.contains('\\'))
        assertEquals(16, JSONArray(singleBody).length())

        // Invalid / public / DNS addresses refused
        assertNull(MeshWaku.buildDialBody(listOf("/ip4/8.8.8.8/tcp/60000/p2p/$WAKU_A", "/dns4/example.com/tcp/60000")))
        assertTrue(waku.connect(listOf("/ip4/8.8.8.8/tcp/60000/p2p/$WAKU_A")) is DialResult.Failed)

        // Peer-gate body also contains no backslash
        val gateBody = MeshGate.body(MeshMode.MESH_ONLY, listOf(WAKU_A, WAKU_B))
        assertFalse(gateBody.contains('\\'))
    }

    @Test fun wakuPeersParserRequiresConnectedState() {
        val body = """[
            {"multiaddr":"$WAKU_ADDR_A/p2p/$WAKU_A","protocols":["/vac/waku/relay/2.0.0"],"connected":"Connected","peerId":"$WAKU_A"},
            {"multiaddr":"$WAKU_ADDR_B/p2p/$WAKU_B","protocols":[],"connected":"NotConnected","peerId":"$WAKU_B"},
            {"multiaddr":"/ip4/172.16.0.5/tcp/60000/p2p/$NODE_A","protocols":[],"connected":"CannotConnect","peerId":"$NODE_A"},
            {"peerId":"$NODE_B"}
        ]"""
        assertEquals(setOf(WAKU_A), MeshWaku.parsePeers(body))

        // Bare strings without "connected":"Connected" are ignored
        assertEquals(emptySet<String>(), MeshWaku.parsePeers("""["$WAKU_A","$WAKU_ADDR_A/p2p/$WAKU_A"]"""))
        // Connected boolean instead of "Connected" string is ignored
        assertEquals(emptySet<String>(), MeshWaku.parsePeers("""[{"peerId":"$WAKU_A","connected":true}]"""))
        // Multiaddr fallback works when "connected":"Connected" is present
        assertEquals(
            setOf(WAKU_B),
            MeshWaku.parsePeers("""[{"multiaddr":"$WAKU_ADDR_B/p2p/$WAKU_B","connected":"Connected"}]"""),
        )
    }

    // ---- Paired-device store (add, rename, remove, atomic write, bad file) ----

    @Test fun pairedStoreAddRenameRemoveAndAtomicWrite() {
        val dir = tmp.newFolder("mesh-store")
        val file = File(dir, "paired-devices.json")
        val store = PairedDeviceStore(file)
        assertTrue(store.list().isEmpty())

        val alice = PairedDevice(
            nodeId = NODE_A,
            wakuId = WAKU_A,
            label = "alice",
            claimedName = "alice",
            nodeAddrs = listOf(NODE_ADDR_A),
            wakuAddrs = listOf(WAKU_ADDR_A),
            pairedAtMs = 1_700_000_000_000L,
            nameStatus = NameCheck.check("alice", NODE_A, WAKU_A),
        )
        store.addOrUpdate(alice)
        assertEquals("alice (not checked yet)", alice.displayLabel())
        assertEquals(NameCheck.Status.NOT_CHECKED, alice.nameStatus)

        // Atomic write: no .tmp left behind and file is owner-only (0600)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
        assertEquals("rw-------", perms)

        // Second device without a claimed name
        val unnamed = PairedDevice(
            nodeId = NODE_B,
            nodeAddrs = listOf(NODE_ADDR_B),
            pairedAtMs = 1_700_000_001_000L,
        )
        store.addOrUpdate(unnamed)
        assertEquals("Unnamed phone", unnamed.displayLabel())   // no peer ids in names (0.5.57); they are under Details

        // Reload from disk
        val reloaded = PairedDeviceStore(file).list()
        assertEquals(2, reloaded.size)
        assertEquals(NODE_A, reloaded[0].nodeId)
        assertEquals(WAKU_A, reloaded[0].wakuId)
        assertEquals(listOf(NODE_ADDR_A), reloaded[0].nodeAddrs)

        // Rename preserves peer-id key and persists
        assertTrue(store.rename(NODE_A, WAKU_A, "Alice phone"))
        val afterRename = PairedDeviceStore(file).list()
        assertEquals("Alice phone", afterRename[0].label)
        assertEquals("Alice phone (alice, not checked yet)", afterRename[0].displayLabel())

        // Re-adding same peer updates addresses without duplicating or losing the custom label
        store.addOrUpdate(alice.copy(nodeAddrs = listOf("/ip4/172.16.0.5/udp/3000/quic-v1")))
        val afterUpdate = PairedDeviceStore(file).list()
        assertEquals(2, afterUpdate.size)
        assertEquals("Alice phone", afterUpdate[0].label)
        assertEquals(listOf("/ip4/172.16.0.5/udp/3000/quic-v1"), afterUpdate[0].nodeAddrs)

        // Remove
        assertTrue(store.remove(NODE_A, WAKU_A))
        assertFalse(store.remove(NODE_A, WAKU_A))
        val afterRemove = PairedDeviceStore(file).list()
        assertEquals(1, afterRemove.size)
        assertEquals(NODE_B, afterRemove[0].nodeId)
    }

    @Test fun atomicFilesUniqueTempNamesUnderConcurrentWrites() {
        val dir = tmp.newFolder("mesh-atomic-conc")
        val target = File(dir, "mode.txt")
        val pool = Executors.newFixedThreadPool(4)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val latch = CountDownLatch(4)
        try {
            for (t in 0 until 4) {
                pool.execute {
                    try {
                        repeat(25) { i ->
                            AtomicFiles.writePrivate(target, "thread-$t-iter-$i\n")
                        }
                    } catch (e: Throwable) {
                        errors += e
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(15, TimeUnit.SECONDS))
            assertTrue("unexpected errors: $errors", errors.isEmpty())
            assertTrue(target.isFile)
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun pairedStoreHandlesBadFileWithoutCrashing() {
        val file = File(tmp.newFolder("mesh-bad"), "paired-devices.json")
        file.writeText("{not valid json")
        val store = PairedDeviceStore(file)
        assertTrue(store.list().isEmpty())
        assertNotNull(store.lastError)

        file.writeText("""{"v":1}""") // missing devices array
        assertTrue(store.list().isEmpty())
        assertNotNull(store.lastError)
    }

    // ---- Gate body per mode ----

    @Test fun gateBodyPerModeAndEmptyMeshRefusesEveryone() {
        val meshEmpty = JSONObject(MeshGate.body(MeshMode.MESH_ONLY, emptyList()))
        assertEquals("all", meshEmpty.getString("mode"))
        assertEquals(0, meshEmpty.getJSONArray("peers").length())

        val meshPaired = JSONObject(MeshGate.body(MeshMode.MESH_ONLY, listOf(NODE_A, " ", NODE_A, NODE_B)))
        assertEquals("all", meshPaired.getString("mode"))
        assertEquals(2, meshPaired.getJSONArray("peers").length())
        assertEquals(NODE_A, meshPaired.getJSONArray("peers").getString(0))
        assertEquals(NODE_B, meshPaired.getJSONArray("peers").getString(1))

        val bridge = JSONObject(MeshGate.body(MeshMode.BRIDGE, listOf(NODE_A)))
        assertEquals("local", bridge.getString("mode"))
        assertEquals(1, bridge.getJSONArray("peers").length())

        val online = JSONObject(MeshGate.body(MeshMode.ONLINE, listOf(NODE_A)))
        assertEquals("off", online.getString("mode"))
    }

    // ---- Connected only when ids appear (pure rule) ----

    @Test fun connectedOnlyWhenScannedIdsAppearInConnectedLists() {
        assertFalse(MeshConnectionCheck.isConnected(NODE_A, WAKU_A, emptySet(), emptySet(), requireWaku = true))
        assertFalse(MeshConnectionCheck.isConnected(NODE_A, WAKU_A, setOf(NODE_B), setOf(WAKU_A), requireWaku = true))
        assertFalse(MeshConnectionCheck.isConnected(NODE_A, WAKU_A, setOf(NODE_A), emptySet(), requireWaku = true))
        assertTrue(MeshConnectionCheck.isConnected(NODE_A, WAKU_A, setOf(NODE_A), setOf(WAKU_A), requireWaku = true))

        // When Waku is not running/required, blockchain peer id alone suffices
        assertTrue(MeshConnectionCheck.isConnected(NODE_A, WAKU_A, setOf(NODE_A), emptySet(), requireWaku = false))
        assertTrue(MeshConnectionCheck.isConnected(NODE_A, null, setOf(NODE_A), emptySet(), requireWaku = true))

        assertEquals("Connected to alice", MeshConnectionCheck.connectedBanner("alice", NODE_A))
        assertEquals("Connected to device ${MeshConnectionCheck.shortId(NODE_A)}", MeshConnectionCheck.connectedBanner(null, NODE_A))
    }

    // ---- 404 handling (node and Waku) + reverting unsupported saved mode to ONLINE ----

    @Test fun nodeAndWaku404HandlingDisablesMeshModesAndRevertsToOnline() {
        val files = MeshFiles(tmp.newFolder("mesh-404"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        val dialed = mutableListOf<String>()

        val oldNode = MeshNode(
            get = { 200 to """{"connected_peers":[]}""" },
            post = { path, _ ->
                if (path == MeshNode.PATH_DIAL_PEER) dialed += path
                404 to "Not Found"
            },
        )
        val oldWaku = MeshWaku(
            get = { 404 to "Not Found" },
            post = { _, _ -> 404 to "Not Found" },
        )

        val nodeGate = oldNode.setAllowedPeers(MeshMode.MESH_ONLY, emptyList())
        assertTrue(nodeGate is GateResult.Unsupported)
        assertEquals("This node build can't limit peers", (nodeGate as GateResult.Unsupported).message)

        val wakuGate = oldWaku.setGate(MeshMode.MESH_ONLY, emptyList())
        assertTrue(wakuGate is GateResult.Unsupported)
        assertEquals("This messaging build can't limit peers", (wakuGate as GateResult.Unsupported).message)

        val ctrl = MeshController(files, store, oldNode, oldWaku, dialRunner = { it() })
        val st = ctrl.sync(reason = "test", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertFalse(st.nodeGateSupported)
        assertFalse(st.wakuGateSupported)
        assertFalse(st.meshModesAllowed)
        assertEquals(MeshMode.ONLINE, st.mode)
        assertEquals(MeshMode.ONLINE, files.readMode())
        assertNull(NodeFiles.gracePeriodFor(files.readMode()))
        assertEquals("This node build can't limit peers", st.nodeMessage)
        assertEquals("This messaging build can't limit peers", st.wakuMessage)
        assertTrue(dialed.isEmpty())
    }

    @Test fun unsupportedWakuGateRevertsSavedModeToOnlineAndTurnsNodeGateOff() {
        val files = MeshFiles(tmp.newFolder("mesh-waku-404"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        val nodeGateModes = mutableListOf<String>()

        val okNode = MeshNode(
            get = { 200 to """{"connected_peers":[]}""" },
            post = { path, body ->
                if (path == MeshNode.PATH_ALLOWED_PEERS) nodeGateModes += JSONObject(body).getString("mode")
                200 to """{"mode":"off","peers":[],"disconnected":[]}"""
            },
        )
        val oldWaku = MeshWaku(
            get = { 404 to "Not Found" },
            post = { _, _ -> 404 to "Not Found" },
        )

        val ctrl = MeshController(files, store, okNode, oldWaku, dialRunner = { it() })
        val st = ctrl.sync(reason = "waku-unsupported", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertFalse(st.meshModesAllowed)
        assertEquals(MeshMode.ONLINE, st.mode)
        assertEquals(MeshMode.ONLINE, files.readMode())
        assertEquals(listOf("all", "off"), nodeGateModes)
        assertNull(NodeFiles.gracePeriodFor(files.readMode()))
        assertTrue(NodeFiles.bootstrapLines(files.readMode()).isEmpty())
    }

    // ---- Pairing: verified-only save, 90 s window, pending ids in concurrent sync, single in-flight dial ----

    @Test fun pairAndVerifySavesOnlyWhenIdsAppearConnected() {
        assertEquals(90_000L, MeshController.DEFAULT_PAIR_TIMEOUT_MS)
        assertEquals(35_000, MeshWaku.DEFAULT_TIMEOUT_MS)

        val files = MeshFiles(tmp.newFolder("mesh-pair"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)

        val gateBodies = mutableListOf<String>()
        val connectedNodePeers = mutableSetOf<String>()
        var time = 1_000L

        val node = MeshNode(
            get = { 200 to """{"connected_peers":[${connectedNodePeers.joinToString(",") { "\"$it\"" }}]}""" },
            post = { path, body ->
                if (path == MeshNode.PATH_ALLOWED_PEERS) gateBodies += body
                200 to """{"mode":"all","peers":[],"disconnected":[]}"""
            },
        )
        val waku = MeshWaku(get = { null }, post = { _, _ -> null })
        val ctrl = MeshController(files, store, node, waku, nowMs = { time }, dialRunner = { it() })
        val qr = MeshQr.Payload(nodeId = NODE_A, nodeAddrs = listOf(NODE_ADDR_A), name = "alice")

        // Case 1: dial replies 200, but NODE_A never appears in connected_peers -> MUST NOT save
        val failed = ctrl.pairAndVerify(
            payload = qr,
            wakuRunning = false,
            timeoutMs = 100L,
            pollIntervalMs = 50L,
            sleep = { time += it },
        )
        assertTrue(failed is PairConnectResult.Failed)
        assertTrue(store.list().isEmpty())
        // Gate was restored to empty list after failure
        assertEquals(0, JSONObject(gateBodies.last()).getJSONArray("peers").length())

        // Case 2: NODE_A appears in connected_peers -> saves pair and shows "Connected to alice"
        connectedNodePeers += NODE_A
        val ok = ctrl.pairAndVerify(
            payload = qr,
            wakuRunning = false,
            timeoutMs = 100L,
            pollIntervalMs = 50L,
            sleep = { time += it },
        )
        assertTrue(ok is PairConnectResult.Connected)
        val res = ok as PairConnectResult.Connected
        assertEquals("Connected to alice", res.banner)
        assertEquals(NameCheck.Status.NOT_CHECKED, res.device.nameStatus)
        assertEquals(1, store.list().size)
        assertEquals("alice (not checked yet)", store.list().single().displayLabel())
    }

    @Test fun concurrentSyncIncludesPendingPairIdsAndOneInFlightDialPerPeer() {
        val files = MeshFiles(tmp.newFolder("mesh-pair-race"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, nodeAddrs = listOf(NODE_ADDR_A), wakuAddrs = listOf(WAKU_ADDR_A), wakuVerified = true))

        val nodeDialStarted = CountDownLatch(1)
        val wakuDialStarted = CountDownLatch(1)
        val releaseDials = CountDownLatch(1)
        val nodeDialCount = AtomicInteger(0)
        val wakuDialCount = AtomicInteger(0)
        val nodeGatePeersSeen = Collections.synchronizedList(mutableListOf<List<String>>())
        val wakuGatePeersSeen = Collections.synchronizedList(mutableListOf<List<String>>())

        val node = MeshNode(
            get = { 200 to """{"connected_peers":[]}""" },
            post = { path, body ->
                when (path) {
                    MeshNode.PATH_ALLOWED_PEERS -> {
                        val arr = JSONObject(body).getJSONArray("peers")
                        nodeGatePeersSeen += (0 until arr.length()).map { arr.getString(it) }
                    }
                    MeshNode.PATH_DIAL_PEER -> {
                        if (body.contains(NODE_B)) {
                            nodeDialCount.incrementAndGet()
                            nodeDialStarted.countDown()
                            releaseDials.await(5, TimeUnit.SECONDS)
                        }
                    }
                }
                200 to """{"mode":"all","peers":[],"disconnected":[]}"""
            },
        )
        val waku = MeshWaku(
            get = { 200 to "[]" },
            post = { path, body ->
                when (path) {
                    MeshWaku.PATH_PEER_GATE -> {
                        val arr = JSONObject(body).getJSONArray("peers")
                        wakuGatePeersSeen += (0 until arr.length()).map { arr.getString(it) }
                    }
                    MeshWaku.PATH_PEERS -> {
                        if (body.contains(WAKU_B)) {
                            wakuDialCount.incrementAndGet()
                            wakuDialStarted.countDown()
                            releaseDials.await(5, TimeUnit.SECONDS)
                        }
                    }
                }
                200 to ""
            },
        )

        var fakeTime = 1_000L
        val pollReached = CountDownLatch(4)
        val allowPairToFinish = CountDownLatch(1)
        val ctrl = MeshController(files, store, node, waku, nowMs = { fakeTime })
        val qr = MeshQr.Payload(
            nodeId = NODE_B,
            wakuId = WAKU_B,
            nodeAddrs = listOf(NODE_ADDR_B),
            wakuAddrs = listOf(WAKU_ADDR_B, "/ip4/172.16.0.5/tcp/60000"),
        )

        val pairDone = CountDownLatch(1)
        val pairThread = Thread {
            ctrl.pairAndVerify(
                payload = qr,
                wakuRunning = true,
                timeoutMs = 10_000L,
                pollIntervalMs = 1_500L,
                sleep = { step ->
                    fakeTime += step
                    pollReached.countDown()
                    if (pollReached.count == 0L) {
                        allowPairToFinish.await(5, TimeUnit.SECONDS)
                    }
                },
            )
            pairDone.countDown()
        }.apply { isDaemon = true; start() }

        assertTrue(nodeDialStarted.await(5, TimeUnit.SECONDS))
        assertTrue(wakuDialStarted.await(5, TimeUnit.SECONDS))
        assertTrue(pollReached.await(5, TimeUnit.SECONDS))

        // Even after multiple redial ticks while dials are in flight, only ONE dial per peer was launched
        assertEquals(1, nodeDialCount.get())
        assertEquals(1, wakuDialCount.get())

        // Concurrent sync while pairing is in progress MUST keep pending NODE_B & WAKU_B in both gates
        nodeGatePeersSeen.clear()
        wakuGatePeersSeen.clear()
        ctrl.sync("network-change-during-pairing", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertTrue(nodeGatePeersSeen.any { NODE_A in it && NODE_B in it })
        assertTrue(wakuGatePeersSeen.any { WAKU_A in it && WAKU_B in it })

        releaseDials.countDown()
        allowPairToFinish.countDown()
        assertTrue(pairDone.await(5, TimeUnit.SECONDS))
        pairThread.join(2000)

        // After pairing fails and finishes, sync no longer includes NODE_B / WAKU_B
        nodeGatePeersSeen.clear()
        wakuGatePeersSeen.clear()
        ctrl.sync("after-failed-pair", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(listOf(NODE_A), nodeGatePeersSeen.last())
        assertEquals(listOf(WAKU_A), wakuGatePeersSeen.last())
    }

    @Test fun syncPausesDialingOnPublicWifiAndDialsOnPrivateWifi() {
        val files = MeshFiles(tmp.newFolder("mesh-dial"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(
            PairedDevice(
                nodeId = NODE_A,
                wakuId = WAKU_A,
                nodeAddrs = listOf(NODE_ADDR_A),
                wakuAddrs = listOf(WAKU_ADDR_A, "/ip4/172.16.0.5/tcp/60000"),
                wakuVerified = true,
            )
        )

        val nodeDials = mutableListOf<String>()
        val wakuDials = mutableListOf<String>()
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
                if (path == MeshWaku.PATH_PEERS) wakuDials += body
                200 to ""
            },
        )
        val ctrl = MeshController(files, store, node, waku, dialRunner = { it() })

        // Public / unmarked Wi-Fi: gate sent, dialing paused
        val paused = ctrl.sync("public", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertTrue(nodeDials.isEmpty())
        assertTrue(wakuDials.isEmpty())
        assertNotNull(paused.dialMessage)

        // Private Wi-Fi: dials node and sends ALL Waku addrs for the peer in ONE POST without backslashes
        ctrl.sync("private", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(listOf("$NODE_ADDR_A/p2p/$NODE_A"), nodeDials)
        assertEquals(1, wakuDials.size)
        assertFalse(wakuDials.single().contains('\\'))
        val wakuArr = JSONArray(wakuDials.single())
        assertEquals(2, wakuArr.length())
        assertEquals("$WAKU_ADDR_A/p2p/$WAKU_A", wakuArr.getString(0))
        assertEquals("/ip4/172.16.0.5/tcp/60000/p2p/$WAKU_A", wakuArr.getString(1))
    }

    // ---- Sync coalescer (newer replaces queued older) ----

    @Test fun syncCoalescerReplacesQueuedOlderRequestAndNotifiesAllCallbacks() {
        val exec = Executors.newSingleThreadExecutor()
        val startedFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val ranReasons = Collections.synchronizedList(mutableListOf<String>())
        val interrupts = AtomicInteger(0)
        val callbacksDone = CountDownLatch(4)
        val callbackReasons = Collections.synchronizedList(mutableListOf<String?>())

        val coalescer = MeshSyncCoalescer(
            executor = exec,
            runSync = { reason ->
                ranReasons += reason
                if (reason == "r1") {
                    startedFirst.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
                MeshSyncState(nodeMessage = reason)
            },
            onNewRequestWhileRunning = { interrupts.incrementAndGet() },
        )

        try {
            coalescer.request("r1") { st -> callbackReasons += st.nodeMessage; callbacksDone.countDown() }
            assertTrue(startedFirst.await(5, TimeUnit.SECONDS))

            // Queue r2, then r3, then r4 while r1 is running -> r4 replaces r2 and r3
            coalescer.request("r2") { st -> callbackReasons += st.nodeMessage; callbacksDone.countDown() }
            coalescer.request("r3") { st -> callbackReasons += st.nodeMessage; callbacksDone.countDown() }
            coalescer.request("r4") { st -> callbackReasons += st.nodeMessage; callbacksDone.countDown() }

            releaseFirst.countDown()
            assertTrue(callbacksDone.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("r1", "r4"), ranReasons)
            assertEquals(3, interrupts.get())
            assertEquals(listOf("r1", "r4", "r4", "r4"), callbackReasons)
        } finally {
            exec.shutdownNow()
        }
    }

    // ---- Start configs (node YAML & Waku JSON): Online byte-identical; node Mesh only omits initial_peers; Waku relies on peer-gate ----

    @Test fun nodeStartConfigOnlineByteIdenticalAndMeshBridgeGate() {
        val expectedOnline = (
            listOf("network:", "  backend:", "    initial_peers:") +
                NodeFiles.INITIAL_PEERS.map { "    - $it" } +
                listOf(
                    "api:",
                    "  backend:",
                    "    listen_address: 127.0.0.1:${NodeFiles.API_PORT}",
                    "    cors_origins:",
                    "    - http://127.0.0.1:${WalletServer.PORT}",
                    "tracing:",
                    "  logger:",
                    "    file:",
                    "      directory: /logs",
                    "      prefix: node",
                    "state:",
                    "  base_folder: /state",
                )
            ).joinToString("\n", postfix = "\n")

        val actualOnline = NodeFiles.buildConfig(
            nodeLogsPath = "/logs",
            statePath = "/state",
            meshMode = MeshMode.ONLINE,
            allowedPeers = listOf(NODE_A),
            includePeerGate = true,
        )
        assertEquals(expectedOnline, actualOnline)

        // Mesh only (gate variant): no public bootstrap peers, peer_gate mode=all, 24h grace
        val meshCfg = NodeFiles.buildConfig(
            nodeLogsPath = "/logs",
            statePath = "/state",
            meshMode = MeshMode.MESH_ONLY,
            allowedPeers = listOf(NODE_A, NODE_B),
            includePeerGate = true,
        )
        assertTrue(meshCfg.contains("    initial_peers: []\n"))
        assertFalse(meshCfg.contains(NodeFiles.INITIAL_PEERS.first()))
        assertTrue(meshCfg.contains("    peer_gate:\n      mode: all\n      peers:\n      - $NODE_A\n      - $NODE_B\n"))
        assertTrue(meshCfg.contains("        grace_period: 24h\n"))

        val meshEmptyCfg = NodeFiles.buildConfig(
            nodeLogsPath = "/logs",
            statePath = "/state",
            meshMode = MeshMode.MESH_ONLY,
            allowedPeers = emptyList(),
            includePeerGate = true,
        )
        assertTrue(meshEmptyCfg.contains("    peer_gate:\n      mode: all\n      peers: []\n"))

        // Bridge (gate variant): keeps public bootstrap peers, peer_gate mode=local, 24h grace
        val bridgeCfg = NodeFiles.buildConfig(
            nodeLogsPath = "/logs",
            statePath = "/state",
            meshMode = MeshMode.BRIDGE,
            allowedPeers = listOf(NODE_A),
            includePeerGate = true,
        )
        assertTrue(bridgeCfg.contains(NodeFiles.INITIAL_PEERS.first()))
        assertTrue(bridgeCfg.contains("    peer_gate:\n      mode: local\n      peers:\n      - $NODE_A\n"))
        assertTrue(bridgeCfg.contains("        grace_period: 24h\n"))

        // Non-gate variant (includePeerGate = false): peer_gate is NEVER written into YAML
        val nonGateMesh = NodeFiles.buildConfig(
            nodeLogsPath = "/logs",
            statePath = "/state",
            meshMode = MeshMode.MESH_ONLY,
            allowedPeers = listOf(NODE_A),
            includePeerGate = false,
        )
        assertFalse(nonGateMesh.contains("peer_gate"))
        val nonGateBridge = NodeFiles.buildConfig(
            nodeLogsPath = "/logs",
            statePath = "/state",
            meshMode = MeshMode.BRIDGE,
            allowedPeers = listOf(NODE_A),
            includePeerGate = false,
        )
        assertFalse(nonGateBridge.contains("peer_gate"))
    }

    @Test fun wakuStartConfigOnlineByteIdenticalAndMeshBridgeGate() {
        val key = "ab".repeat(32)
        val onlineDefault = MessagingConfig.build(key, "/data")
        val onlineExplicit = MessagingConfig.build(key, "/data", MeshMode.ONLINE, listOf(WAKU_A), includePeerGate = true)
        assertEquals(onlineDefault, onlineExplicit)
        val onlineObj = JSONObject(onlineExplicit)
        assertFalse(onlineObj.has("peer-gate-mode"))
        assertFalse(onlineObj.has("allowed-peers"))
        assertEquals(6, onlineObj.getJSONArray("entryNodes").length())
        assertNull(MessagingConfig.problem(onlineExplicit, key, MeshMode.ONLINE, includePeerGate = true))

        // Mesh only (gated runner): writes peer-gate-mode=all and allowed-peers.
        // Note: JSON writes "entryNodes": [], which does NOT drop the logos.test preset's own entry
        // nodes (logos-delivery treats an empty list as unset and applies the preset's entry nodes);
        // peer-gate-mode "all" is what refuses them.
        val meshJson = MessagingConfig.build(key, "/data", MeshMode.MESH_ONLY, listOf(WAKU_A, WAKU_B), includePeerGate = true)
        val meshObj = JSONObject(meshJson)
        assertEquals("all", meshObj.getString("peer-gate-mode"))
        assertEquals(2, meshObj.getJSONArray("allowed-peers").length())
        assertEquals(WAKU_A, meshObj.getJSONArray("allowed-peers").getString(0))
        assertEquals(0, meshObj.getJSONArray("entryNodes").length())
        assertNull(MessagingConfig.problem(meshJson, key, MeshMode.MESH_ONLY, includePeerGate = true))

        // Bridge (gated runner): keeps fleet entryNodes, peer-gate-mode=local, allowed-peers
        val bridgeJson = MessagingConfig.build(key, "/data", MeshMode.BRIDGE, listOf(WAKU_A), includePeerGate = true)
        val bridgeObj = JSONObject(bridgeJson)
        assertEquals("local", bridgeObj.getString("peer-gate-mode"))
        assertEquals(1, bridgeObj.getJSONArray("allowed-peers").length())
        assertEquals(6, bridgeObj.getJSONArray("entryNodes").length())
        assertNull(MessagingConfig.problem(bridgeJson, key, MeshMode.BRIDGE, includePeerGate = true))

        // Non-gated runner (includePeerGate = false): omits peer-gate-mode and allowed-peers
        val ungatedMesh = MessagingConfig.build(key, "/data", MeshMode.MESH_ONLY, listOf(WAKU_A), includePeerGate = false)
        val ungatedObj = JSONObject(ungatedMesh)
        assertFalse(ungatedObj.has("peer-gate-mode"))
        assertFalse(ungatedObj.has("allowed-peers"))
        assertNull(MessagingConfig.problem(ungatedMesh, key, MeshMode.MESH_ONLY, includePeerGate = false))
    }

    // ---- grace_period choice per mode ----

    @Test fun gracePeriodChoicePerModeAndBootstrapOverride() {
        // Online keeps today's value (GRACE_PERIOD = null -> no bootstrap block written)
        assertNull(NodeFiles.gracePeriodFor(MeshMode.ONLINE))
        assertTrue(NodeFiles.bootstrapLines(MeshMode.ONLINE).isEmpty())

        // Mesh only and Bridge use grace_period=24h
        assertEquals("24h", NodeFiles.gracePeriodFor(MeshMode.MESH_ONLY))
        assertEquals("24h", NodeFiles.gracePeriodFor(MeshMode.BRIDGE))
        val meshLines = NodeFiles.bootstrapLines(MeshMode.MESH_ONLY)
        assertTrue(meshLines.contains("        grace_period: 24h"))
        val bridgeLines = NodeFiles.bootstrapLines(MeshMode.BRIDGE)
        assertTrue(bridgeLines.contains("        grace_period: 24h"))

        // bootstrap.txt overrides the mode default
        val overridden = NodeFiles.bootstrapLines(MeshMode.MESH_ONLY, listOf("grace_period=6h"))
        assertTrue(overridden.contains("        grace_period: 6h"))
        assertFalse(overridden.contains("        grace_period: 24h"))

        // bootstrap.txt also still works in Online mode
        val onlineOverride = NodeFiles.bootstrapLines(MeshMode.ONLINE, listOf("grace_period=2h"))
        assertTrue(onlineOverride.contains("        grace_period: 2h"))
    }

    // ---- Private Wi-Fi mark keyed on Network & Network policy & Waku runner info lines ----

    @Test fun privateWifiMarkKeyedOnNetworkAndClearedOnDefaultChange() {
        val mark = PrivateWifiMark<String>()
        assertFalse(mark.isMarked("net1"))

        mark.mark("net1", true)
        assertTrue(mark.isMarked("net1"))
        assertFalse(mark.isMarked("net2"))
        assertFalse(mark.isMarked(null))

        // Switching default network clears the mark so even returning to net1 requires re-marking
        mark.onDefaultAvailable("net2")
        assertFalse(mark.isMarked("net2"))
        assertFalse(mark.isMarked("net1"))

        // Losing default network clears the mark
        mark.mark("net2", true)
        assertTrue(mark.isMarked("net2"))
        mark.onDefaultLost("net2")
        assertFalse(mark.isMarked("net2"))

        // Switching capabilities to non-Wi-Fi clears the mark
        mark.mark("net3", true)
        assertTrue(mark.isMarked("net3"))
        mark.onDefaultCapabilitiesChanged("net3", isWifi = false)
        assertFalse(mark.isMarked("net3"))
    }

    @Test fun privateMeshPolicyAndRunnerIdentityLines() {
        assertTrue(MeshNetworkPolicy.isPrivateMeshAllowed(hostingHotspot = true, joinedHotspot = false, onWifi = false, wifiMarkedPrivate = false))
        assertTrue(MeshNetworkPolicy.isPrivateMeshAllowed(hostingHotspot = false, joinedHotspot = true, onWifi = true, wifiMarkedPrivate = false))
        assertTrue(MeshNetworkPolicy.isPrivateMeshAllowed(hostingHotspot = false, joinedHotspot = false, onWifi = true, wifiMarkedPrivate = true))
        assertFalse(MeshNetworkPolicy.isPrivateMeshAllowed(hostingHotspot = false, joinedHotspot = false, onWifi = true, wifiMarkedPrivate = false))
        assertFalse(MeshNetworkPolicy.isPrivateMeshAllowed(hostingHotspot = false, joinedHotspot = false, onWifi = false, wifiMarkedPrivate = true))

        var s = MessagingStatus()
        s = RunnerLines.apply(s, "2026-12-08T10:00:00Z [runner] info MyPeerId: $WAKU_A")
        s = RunnerLines.apply(s, "2026-12-08T10:00:00Z [runner] info MyMultiaddresses: [\"$WAKU_ADDR_A/p2p/$WAKU_A\"]")
        assertEquals(WAKU_A, s.peerId)
        assertEquals(listOf("$WAKU_ADDR_A/p2p/$WAKU_A"), s.multiaddrs)
    }

    // ---- Round 2 fixes: A (interrupt), B (restart), D (30 min idle), E (retry backoff), F (gate policy & verified base58 Waku ids), G (coalescer fallback & same-sync dial errors), I (gate POST serialization) ----

    @Test fun interruptingPairingReturnsCancelledRestoresGateAndLeavesNoPendingIds() {
        val files = MeshFiles(tmp.newFolder("mesh-interrupt"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, nodeAddrs = listOf(NODE_ADDR_A), wakuAddrs = listOf(WAKU_ADDR_A), wakuVerified = true))

        val nodeGatePosts = Collections.synchronizedList(mutableListOf<List<String>>())
        val wakuGatePosts = Collections.synchronizedList(mutableListOf<List<String>>())
        val enteredSleep = CountDownLatch(1)

        val node = MeshNode(
            get = { 200 to """{"connected_peers":[]}""" },
            post = { path, body ->
                if (path == MeshNode.PATH_ALLOWED_PEERS) {
                    val arr = JSONObject(body).getJSONArray("peers")
                    nodeGatePosts += (0 until arr.length()).map { arr.getString(it) }
                }
                200 to """{"mode":"all","peers":[],"disconnected":[]}"""
            },
        )
        val waku = MeshWaku(
            get = { 200 to "[]" },
            post = { path, body ->
                if (path == MeshWaku.PATH_PEER_GATE) {
                    val arr = JSONObject(body).getJSONArray("peers")
                    wakuGatePosts += (0 until arr.length()).map { arr.getString(it) }
                }
                200 to ""
            },
        )

        val ctrl = MeshController(files, store, node, waku, dialRunner = { it() })
        val qr = MeshQr.Payload(nodeId = NODE_B, wakuId = WAKU_B, nodeAddrs = listOf(NODE_ADDR_B), wakuAddrs = listOf(WAKU_ADDR_B))

        val resultRef = AtomicReference<PairConnectResult?>()
        val interruptedFlagPreserved = AtomicBoolean(false)
        val uncaught = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)

        val worker = Thread {
            try {
                val res = ctrl.pairAndVerify(
                    payload = qr,
                    wakuRunning = true,
                    timeoutMs = 60_000L,
                    pollIntervalMs = 5_000L,
                    sleep = { ms ->
                        enteredSleep.countDown()
                        Thread.sleep(ms)
                    },
                )
                resultRef.set(res)
                interruptedFlagPreserved.set(Thread.currentThread().isInterrupted)
            } catch (t: Throwable) {
                uncaught.set(t)
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true; start() }

        assertTrue(enteredSleep.await(5, TimeUnit.SECONDS))
        worker.interrupt()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        worker.join(2000)

        assertNull("interrupt must never throw out of pairAndVerify", uncaught.get())
        assertEquals(PairConnectResult.Cancelled, resultRef.get())
        assertTrue("interrupt flag must be re-set before returning", interruptedFlagPreserved.get())
        assertEquals(listOf(NODE_A), store.list().map { it.nodeId })
        // Gate was restored to saved list only (pending NODE_B / WAKU_B removed)
        assertEquals(listOf(NODE_A), nodeGatePosts.last())
        assertEquals(listOf(WAKU_A), wakuGatePosts.last())

        // Subsequent sync sees no lingering pending ids
        nodeGatePosts.clear()
        wakuGatePosts.clear()
        ctrl.sync("after-interrupt", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(listOf(NODE_A), nodeGatePosts.last())
        assertEquals(listOf(WAKU_A), wakuGatePosts.last())
    }

    @Test fun modeChangeToOrFromMeshOnlyRequiresNodeRestart() {
        assertTrue(MeshMode.requiresNodeRestart(MeshMode.ONLINE, MeshMode.MESH_ONLY))
        assertTrue(MeshMode.requiresNodeRestart(MeshMode.MESH_ONLY, MeshMode.ONLINE))
        assertTrue(MeshMode.requiresNodeRestart(MeshMode.BRIDGE, MeshMode.MESH_ONLY))
        assertTrue(MeshMode.requiresNodeRestart(MeshMode.MESH_ONLY, MeshMode.BRIDGE))
        assertFalse(MeshMode.requiresNodeRestart(MeshMode.ONLINE, MeshMode.BRIDGE))
        assertFalse(MeshMode.requiresNodeRestart(MeshMode.BRIDGE, MeshMode.ONLINE))
        assertFalse(MeshMode.requiresNodeRestart(MeshMode.ONLINE, MeshMode.ONLINE))
        assertFalse(MeshMode.requiresNodeRestart(MeshMode.MESH_ONLY, MeshMode.MESH_ONLY))
    }

    @Test fun keptHotspotTrackerReleasesOnStopOrAfter30MinIdle() {
        assertEquals(30L * 60_000L, KeptHotspotTracker.DEFAULT_IDLE_TIMEOUT_MS)
        val tracker = KeptHotspotTracker(idleTimeoutMs = 30L * 60_000L)
        assertFalse(tracker.hasKeptNetwork)

        tracker.adopt(hosted = true, joined = false)
        assertTrue(tracker.hasKeptNetwork)

        // Connected paired peer never triggers idle release
        var t = 1_000_000L
        assertFalse(tracker.checkIdle(hasConnectedPairedPeer = true, nowMs = t).any)
        t += 60L * 60_000L
        assertFalse(tracker.checkIdle(hasConnectedPairedPeer = true, nowMs = t).any)

        // Disconnect starts the 30 min clock; reconnecting resets it
        val tDrop1 = t
        assertFalse(tracker.checkIdle(hasConnectedPairedPeer = false, nowMs = tDrop1).any)
        assertFalse(tracker.checkIdle(hasConnectedPairedPeer = false, nowMs = tDrop1 + 29L * 60_000L).any)
        assertFalse(tracker.checkIdle(hasConnectedPairedPeer = true, nowMs = tDrop1 + 29L * 60_000L + 30_000L).any)

        // Continuous 30 min disconnect releases hosted hotspot once
        val tDrop2 = tDrop1 + 35L * 60_000L
        assertFalse(tracker.checkIdle(hasConnectedPairedPeer = false, nowMs = tDrop2).any)
        assertFalse(tracker.checkIdle(hasConnectedPairedPeer = false, nowMs = tDrop2 + 30L * 60_000L - 1L).any)
        val released = tracker.checkIdle(hasConnectedPairedPeer = false, nowMs = tDrop2 + 30L * 60_000L)
        assertTrue(released.stopHotspot)
        assertFalse(released.leaveHotspot)
        assertFalse(tracker.hasKeptNetwork)

        // Node stop releases immediately via releaseAll()
        tracker.adopt(hosted = false, joined = true)
        val onStop = tracker.releaseAll()
        assertFalse(onStop.stopHotspot)
        assertTrue(onStop.leaveHotspot)
        assertFalse(tracker.hasKeptNetwork)
    }

    @Test fun gateRetryBackoffOnPersistentFailures() {
        assertEquals(2_000L, MeshGateRetry.nextDelayMs(elapsedMs = 10_000L, failedAttempts = 0))
        assertEquals(5_000L, MeshGateRetry.nextDelayMs(elapsedMs = 61_000L, failedAttempts = 0))
        assertEquals(5_000L, MeshGateRetry.nextDelayMs(elapsedMs = 1_000L, failedAttempts = 1))
        assertEquals(10_000L, MeshGateRetry.nextDelayMs(elapsedMs = 1_000L, failedAttempts = 2))
        assertEquals(30_000L, MeshGateRetry.nextDelayMs(elapsedMs = 1_000L, failedAttempts = 3))
        assertEquals(60_000L, MeshGateRetry.nextDelayMs(elapsedMs = 1_000L, failedAttempts = 4))
        assertEquals(60_000L, MeshGateRetry.nextDelayMs(elapsedMs = 1_000L, failedAttempts = 9))

        // Controller distinguishes HTTP 500 Failed (wakuGateFailed = true) from Offline (false)
        val files = MeshFiles(tmp.newFolder("mesh-retry-flag"))
        val store = PairedDeviceStore(files.pairedFile)
        val okNode = MeshNode(get = { 200 to """{"connected_peers":[]}""" }, post = { _, _ -> 200 to "{}" })
        val failingWaku = MeshWaku(get = { 200 to "[]" }, post = { _, _ -> 500 to "err" })
        val stFail = MeshController(files, store, okNode, failingWaku, dialRunner = { it() })
            .sync("fail", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertTrue(stFail.wakuGateFailed)
        assertFalse(stFail.wakuGateApplied)

        val offlineWaku = MeshWaku(get = { null }, post = { _, _ -> null })
        val stOff = MeshController(files, store, okNode, offlineWaku, dialRunner = { it() })
            .sync("off", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertFalse(stOff.wakuGateFailed)
        assertFalse(stOff.wakuGateApplied)
    }

    @Test fun wakuGateKeysPolicyAndStrictBase58VerifiedAllowedPeers() {
        // Policy for writing Waku gate keys in config.json
        assertTrue(MeshNetworkPolicy.writeWakuGateKeys(detectedSupport = true, nodeVariant = "api"))
        assertFalse(MeshNetworkPolicy.writeWakuGateKeys(detectedSupport = false, nodeVariant = "gate"))
        assertTrue(MeshNetworkPolicy.writeWakuGateKeys(detectedSupport = null, nodeVariant = "gate"))
        assertFalse(MeshNetworkPolicy.writeWakuGateKeys(detectedSupport = null, nodeVariant = "api"))

        // Non-base58 ids (CIDv1, bad chars 0/O/I/l, garbage) are dropped by MessagingConfig, MeshWaku, and MeshQr
        val cidv1 = "bafzbeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi"
        val badChar = "16Uiu2HAm0OIlBadBase58Chars11111111111111111111111111"
        assertFalse(MeshQr.isValidBase58PeerId(cidv1))
        assertFalse(MeshQr.isValidBase58PeerId(badChar))
        assertTrue(MeshQr.isValidBase58PeerId(WAKU_A))
        assertTrue(
            MeshQr.decode("""{"v":1,"node":"$NODE_A","waku":"$cidv1","addrs":{"node":["$NODE_ADDR_A"]}}""")
                is MeshQr.ParseResult.Error
        )

        val key = "ab".repeat(32)
        val cfgObj = JSONObject(
            MessagingConfig.build(key, "/data", MeshMode.MESH_ONLY, listOf(WAKU_A, cidv1, badChar, "junk"), includePeerGate = true)
        )
        val cfgPeers = cfgObj.getJSONArray("allowed-peers")
        assertEquals(1, cfgPeers.length())
        assertEquals(WAKU_A, cfgPeers.getString(0))

        val postedGateBodies = mutableListOf<String>()
        val waku = MeshWaku(
            get = { 200 to "[]" },
            post = { path, body ->
                if (path == MeshWaku.PATH_PEER_GATE) postedGateBodies += body
                200 to "{}"
            },
        )
        waku.setGate(MeshMode.MESH_ONLY, listOf(WAKU_A, cidv1, badChar, "junk"))
        val sentPeers = JSONObject(postedGateBodies.single()).getJSONArray("peers")
        assertEquals(1, sentPeers.length())
        assertEquals(WAKU_A, sentPeers.getString(0))

        // Paired device's valid base58 Waku id goes into allowed-peers right away (even while wakuVerified == false),
        // while wakuVerified stays false ("(not checked)" label) until seen connected.
        val files = MeshFiles(tmp.newFolder("mesh-waku-verified"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(
            PairedDevice(
                nodeId = NODE_A,
                wakuId = WAKU_A,
                nodeAddrs = listOf(NODE_ADDR_A),
                wakuAddrs = listOf(WAKU_ADDR_A),
                wakuVerified = false,
            )
        )
        val connectedWaku = mutableSetOf<String>()
        val gatePeersPerSync = mutableListOf<List<String>>()
        val node = MeshNode(get = { 200 to """{"connected_peers":[]}""" }, post = { _, _ -> 200 to "{}" })
        val trackedWaku = MeshWaku(
            get = {
                val items = connectedWaku.joinToString(",") { """{"peerId":"$it","connected":"Connected"}""" }
                200 to "[$items]"
            },
            post = { path, body ->
                if (path == MeshWaku.PATH_PEER_GATE) {
                    val arr = JSONObject(body).getJSONArray("peers")
                    gatePeersPerSync += (0 until arr.length()).map { arr.getString(it) }
                }
                200 to "{}"
            },
        )
        val ctrl = MeshController(files, store, node, trackedWaku, dialRunner = { it() })

        // Sync 1: not seen connected yet -> valid paired WAKU_A is STILL included in allowed-peers so it can connect,
        // while wakuVerified stays false until seen connected.
        ctrl.sync("before-seen", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(listOf(WAKU_A), gatePeersPerSync.last())
        assertFalse(store.list().single().wakuVerified)
        assertTrue(store.list().single().peerSummary().contains("(not checked)"))

        // Peer connects -> markSeen flips wakuVerified to true and clears the "(not checked)" display label
        connectedWaku += WAKU_A
        ctrl.sync("seen-now", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertTrue(store.list().single().wakuVerified)
        assertFalse(store.list().single().peerSummary().contains("(not checked)"))
        ctrl.sync("after-seen", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(listOf(WAKU_A), gatePeersPerSync.last())
    }

    @Test fun coalescerFallbackReportsLastKnownStateWithErrorNotOnline() {
        val exec = Executors.newSingleThreadExecutor()
        val lastKnown = MeshSyncState(mode = MeshMode.MESH_ONLY, nodeGateApplied = true)
        val errResult = AtomicReference<MeshSyncState?>()
        val errDone = CountDownLatch(1)
        val coalescer = MeshSyncCoalescer(
            executor = exec,
            runSync = { throw IllegalStateException("boom") },
            lastState = { lastKnown },
        )
        try {
            coalescer.request("failing") { st ->
                errResult.set(st)
                errDone.countDown()
            }
            assertTrue(errDone.await(5, TimeUnit.SECONDS))
            val got = errResult.get()!!
            assertEquals("fallback must preserve last mode, not ONLINE", MeshMode.MESH_ONLY, got.mode)
            assertNotNull(got.nodeMessage)
            assertTrue(got.nodeMessage!!.contains("boom"))

            // After shutdown, request also preserves last mode with an error
            coalescer.shutdown()
            val afterShutdown = AtomicReference<MeshSyncState?>()
            coalescer.request("after-shutdown") { st -> afterShutdown.set(st) }
            val sd = afterShutdown.get()!!
            assertEquals(MeshMode.MESH_ONLY, sd.mode)
            assertNotNull(sd.nodeMessage)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test fun syncWaitsForLaunchedDialErrorsAndReportsConnectingWhenSlow() {
        val files = MeshFiles(tmp.newFolder("mesh-dial-wait"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(PairedDevice(nodeId = NODE_A, nodeAddrs = listOf(NODE_ADDR_A)))

        val dialPool = Executors.newCachedThreadPool()
        try {
            // Fast async failure (~30 ms) is awaited and reported in the SAME sync
            val failingNode = MeshNode(
                get = { 200 to """{"connected_peers":[]}""" },
                post = { path, _ ->
                    if (path == MeshNode.PATH_DIAL_PEER) {
                        Thread.sleep(30)
                        500 to "dial refused"
                    } else {
                        200 to """{"mode":"all","peers":["$NODE_A"],"disconnected":[]}"""
                    }
                },
            )
            val waku = MeshWaku(get = { 200 to "[]" }, post = { _, _ -> 200 to "{}" })
            val ctrlFail = MeshController(files, store, failingNode, waku, dialRunner = { dialPool.execute(it) })
            val stFail = ctrlFail.sync(
                reason = "fast-fail",
                privateWifiAllowed = true,
                wakuRunning = false,
                backoffMs = listOf(0L),
                dialWaitMs = 1_000L,
            )
            assertNotNull(stFail.dialMessage)
            assertTrue("expected dial error from same sync, got: ${stFail.dialMessage}", stFail.dialMessage!!.contains("500"))

            // Slow async dial that exceeds dialWaitMs reports "Connecting…" rather than null or stale error
            val releaseSlow = CountDownLatch(1)
            val slowNode = MeshNode(
                get = { 200 to """{"connected_peers":[]}""" },
                post = { path, _ ->
                    if (path == MeshNode.PATH_DIAL_PEER) {
                        releaseSlow.await(5, TimeUnit.SECONDS)
                        200 to "{}"
                    } else {
                        200 to """{"mode":"all","peers":["$NODE_A"],"disconnected":[]}"""
                    }
                },
            )
            val ctrlSlow = MeshController(files, store, slowNode, waku, dialRunner = { dialPool.execute(it) })
            val stSlow = ctrlSlow.sync(
                reason = "slow-dial",
                privateWifiAllowed = true,
                wakuRunning = false,
                backoffMs = listOf(0L),
                dialWaitMs = 50L,
            )
            releaseSlow.countDown()
            assertEquals("Connecting to paired devices…", stSlow.dialMessage)
        } finally {
            dialPool.shutdownNow()
        }
    }

    @Test fun gatePostSerializationPreventsSyncFromDroppingPendingPair() {
        val files = MeshFiles(tmp.newFolder("mesh-gate-race"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, nodeAddrs = listOf(NODE_ADDR_A), wakuAddrs = listOf(WAKU_ADDR_A)))

        val firstSyncEnteredGatePost = CountDownLatch(1)
        val releaseFirstSyncGatePost = CountDownLatch(1)
        val nodeGatePosts = Collections.synchronizedList(mutableListOf<List<String>>())
        val firstPostFlag = AtomicBoolean(true)

        val node = MeshNode(
            get = { 200 to """{"connected_peers":["$NODE_B"]}""" },
            post = { path, body ->
                if (path == MeshNode.PATH_ALLOWED_PEERS) {
                    val arr = JSONObject(body).getJSONArray("peers")
                    val peers = (0 until arr.length()).map { arr.getString(it) }
                    if (firstPostFlag.compareAndSet(true, false)) {
                        firstSyncEnteredGatePost.countDown()
                        releaseFirstSyncGatePost.await(5, TimeUnit.SECONDS)
                    }
                    nodeGatePosts += peers
                }
                200 to """{"mode":"all","peers":[],"disconnected":[]}"""
            },
        )
        val waku = MeshWaku(get = { 200 to "[]" }, post = { _, _ -> 200 to "{}" })
        val ctrl = MeshController(files, store, node, waku, dialRunner = { it() })

        // Thread 1: sync starts and blocks inside its gate POST with only [NODE_A]
        val syncDone = CountDownLatch(1)
        val syncThread = Thread {
            ctrl.sync("racing-sync", privateWifiAllowed = false, wakuRunning = false, backoffMs = listOf(0L))
            syncDone.countDown()
        }.apply { isDaemon = true; start() }

        assertTrue(firstSyncEnteredGatePost.await(5, TimeUnit.SECONDS))

        // Thread 2: pairing begins while sync's gate POST is in flight; gate lock serializes it AFTER sync's POST
        val pairResult = AtomicReference<PairConnectResult?>()
        val pairDone = CountDownLatch(1)
        val pairThread = Thread {
            val qr = MeshQr.Payload(nodeId = NODE_B, nodeAddrs = listOf(NODE_ADDR_B))
            pairResult.set(ctrl.pairAndVerify(qr, wakuRunning = false, timeoutMs = 5_000L, pollIntervalMs = 50L))
            pairDone.countDown()
        }.apply { isDaemon = true; start() }

        // Give pairThread a moment to add NODE_B to pendingPairs and block on nodeGateLock, then release sync
        Thread.sleep(100)
        releaseFirstSyncGatePost.countDown()

        assertTrue(syncDone.await(5, TimeUnit.SECONDS))
        assertTrue(pairDone.await(5, TimeUnit.SECONDS))
        syncThread.join(2000)
        pairThread.join(2000)

        assertTrue(pairResult.get() is PairConnectResult.Connected)
        assertTrue("at least two gate POSTs must have occurred", nodeGatePosts.size >= 2)
        assertEquals(listOf(NODE_A), nodeGatePosts.first())
        assertTrue("final gate POST must include scanned NODE_B, got: ${nodeGatePosts.last()}", NODE_B in nodeGatePosts.last())
    }

    // ---- Round 3 fixes: 1 (prepare/startup mode change), 2 (auto-switch Online restart), 3 (walletBusy + 30s retry), 4 (wakuVerified default false) ----

    @Test fun meshRestartTrackerDefersWhileStartingAndDetectsPrepareModeChange() {
        val tracker = MeshNodeRestartTracker()
        var busyChecks = 0

        // prepare() writes ONLINE; changing mode to MESH_ONLY during prepare() flags reprepare,
        // while ONLINE/BRIDGE share the same MESH_ONLY-ness and do not.
        tracker.onConfigWritten(MeshMode.ONLINE)
        assertFalse(tracker.needsReprepareBeforeStart(MeshMode.ONLINE))
        assertFalse(tracker.needsReprepareBeforeStart(MeshMode.BRIDGE))
        assertTrue(tracker.needsReprepareBeforeStart(MeshMode.MESH_ONLY))

        // restartNodeForMesh called while node is starting (process == null, supervisor alive)
        // sets the pending flag without consulting walletBusy.
        val deferred = tracker.requestRestart(
            reason = "mode changed to mesh",
            processRunning = false,
            nodeStarting = true,
            blockedByLifecycle = false,
            currentMode = MeshMode.MESH_ONLY,
            walletBusyReason = { busyChecks++; null },
        )
        assertEquals(MeshNodeRestartTracker.Action.DeferredUntilStarted("mode changed to mesh"), deferred)
        assertTrue(tracker.hasPendingStartRestart)
        assertEquals(0, busyChecks)

        // Once the process starts on the stale ONLINE config, post-start check returns the deferred reason.
        tracker.onProcessStarted(MeshMode.ONLINE)
        val postStart = tracker.consumePostStartReason(MeshMode.MESH_ONLY)
        assertEquals("mode changed to mesh", postStart)
        assertFalse(tracker.hasPendingStartRestart)
        val restartNow = tracker.requestRestart(
            reason = postStart!!,
            processRunning = true,
            nodeStarting = false,
            blockedByLifecycle = false,
            currentMode = MeshMode.MESH_ONLY,
            walletBusyReason = { busyChecks++; null },
        )
        assertEquals(MeshNodeRestartTracker.Action.RestartNow("mode changed to mesh"), restartNow)
        assertEquals(1, busyChecks)

        // Pure mode change between prepare() and process start (no prior restartNodeForMesh call):
        // post-start check still detects MESH_ONLY-ness mismatch.
        val tracker2 = MeshNodeRestartTracker()
        tracker2.onConfigWritten(MeshMode.MESH_ONLY)
        tracker2.onProcessStarted(MeshMode.MESH_ONLY)
        assertNull(tracker2.consumePostStartReason(MeshMode.MESH_ONLY))
        assertNotNull(tracker2.consumePostStartReason(MeshMode.ONLINE))

        // If prepare() already picked up the new mode after DeferredUntilStarted, no extra restart runs.
        val tracker3 = MeshNodeRestartTracker()
        tracker3.requestRestart(
            reason = "mode changed to mesh",
            processRunning = false,
            nodeStarting = true,
            blockedByLifecycle = false,
            currentMode = MeshMode.MESH_ONLY,
            walletBusyReason = { null },
        )
        assertTrue(tracker3.hasPendingStartRestart)
        tracker3.onConfigWritten(MeshMode.MESH_ONLY)
        tracker3.onProcessStarted(MeshMode.MESH_ONLY)
        assertNull(tracker3.consumePostStartReason(MeshMode.MESH_ONLY))
        assertFalse(tracker3.hasPendingStartRestart)
    }

    @Test fun autoSwitchToOnlineRestartsNodeOnlyWhenLeavingMeshOnly() {
        val okNode = MeshNode(
            get = { 200 to """{"connected_peers":[]}""" },
            post = { _, _ -> 200 to """{"mode":"off","peers":[],"disconnected":[]}""" },
        )
        val unsupportedNode = MeshNode(
            get = { 200 to """{"connected_peers":[]}""" },
            post = { _, _ -> 404 to "Not Found" },
        )
        val okWaku = MeshWaku(get = { 200 to "[]" }, post = { _, _ -> 200 to "{}" })
        val unsupportedWaku = MeshWaku(get = { 404 to "Not Found" }, post = { _, _ -> 404 to "Not Found" })
        val qr = MeshQr.Payload(nodeId = NODE_A, wakuId = WAKU_A, nodeAddrs = listOf(NODE_ADDR_A), wakuAddrs = listOf(WAKU_ADDR_A))

        // 1) sync(): unsupported node gate from MESH_ONLY -> switches to ONLINE and asks for node restart
        val f1 = MeshFiles(tmp.newFolder("mesh-auto-sync-node"))
        f1.writeMode(MeshMode.MESH_ONLY)
        val r1 = mutableListOf<String>()
        MeshController(f1, PairedDeviceStore(f1.pairedFile), unsupportedNode, okWaku, dialRunner = { it() }, onNodeRestartRequired = { r1 += it })
            .sync("startup", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(MeshMode.ONLINE, f1.readMode())
        assertEquals(1, r1.size)

        // 2) sync(): unsupported Waku gate from MESH_ONLY -> switches to ONLINE and asks for node restart
        val f2 = MeshFiles(tmp.newFolder("mesh-auto-sync-waku"))
        f2.writeMode(MeshMode.MESH_ONLY)
        val r2 = mutableListOf<String>()
        MeshController(f2, PairedDeviceStore(f2.pairedFile), okNode, unsupportedWaku, dialRunner = { it() }, onNodeRestartRequired = { r2 += it })
            .sync("waku-404", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(MeshMode.ONLINE, f2.readMode())
        assertEquals(1, r2.size)

        // 3) sync(): unsupported gate from BRIDGE -> switches to ONLINE, NO node restart
        val f3 = MeshFiles(tmp.newFolder("mesh-auto-sync-bridge"))
        f3.writeMode(MeshMode.BRIDGE)
        val r3 = mutableListOf<String>()
        MeshController(f3, PairedDeviceStore(f3.pairedFile), unsupportedNode, okWaku, dialRunner = { it() }, onNodeRestartRequired = { r3 += it })
            .sync("bridge-404", privateWifiAllowed = false, wakuRunning = false, backoffMs = listOf(0L))
        assertEquals(MeshMode.ONLINE, f3.readMode())
        assertTrue("leaving BRIDGE must not restart node: $r3", r3.isEmpty())

        // 4) pairAndVerify(): unsupported node gate from MESH_ONLY -> asks for node restart
        val f4 = MeshFiles(tmp.newFolder("mesh-auto-pair-node"))
        f4.writeMode(MeshMode.MESH_ONLY)
        val r4 = mutableListOf<String>()
        val res4 = MeshController(f4, PairedDeviceStore(f4.pairedFile), unsupportedNode, okWaku, dialRunner = { it() }, onNodeRestartRequired = { r4 += it })
            .pairAndVerify(qr, wakuRunning = true, timeoutMs = 100L, pollIntervalMs = 50L)
        assertTrue(res4 is PairConnectResult.Failed)
        assertEquals(MeshMode.ONLINE, f4.readMode())
        assertEquals(1, r4.size)

        // 5) pairAndVerify(): unsupported Waku gate from MESH_ONLY -> asks for node restart
        val f5 = MeshFiles(tmp.newFolder("mesh-auto-pair-waku"))
        f5.writeMode(MeshMode.MESH_ONLY)
        val r5 = mutableListOf<String>()
        val res5 = MeshController(f5, PairedDeviceStore(f5.pairedFile), okNode, unsupportedWaku, dialRunner = { it() }, onNodeRestartRequired = { r5 += it })
            .pairAndVerify(qr, wakuRunning = true, timeoutMs = 100L, pollIntervalMs = 50L)
        assertTrue(res5 is PairConnectResult.Failed)
        assertEquals(MeshMode.ONLINE, f5.readMode())
        assertEquals(1, r5.size)

        // 6) pairAndVerify(): unsupported gate from BRIDGE -> switches to ONLINE, NO node restart
        val f6 = MeshFiles(tmp.newFolder("mesh-auto-pair-bridge"))
        f6.writeMode(MeshMode.BRIDGE)
        val r6 = mutableListOf<String>()
        val res6 = MeshController(f6, PairedDeviceStore(f6.pairedFile), okNode, unsupportedWaku, dialRunner = { it() }, onNodeRestartRequired = { r6 += it })
            .pairAndVerify(qr, wakuRunning = true, timeoutMs = 100L, pollIntervalMs = 50L)
        assertTrue(res6 is PairConnectResult.Failed)
        assertEquals(MeshMode.ONLINE, f6.readMode())
        assertTrue("leaving BRIDGE during pairing must not restart node: $r6", r6.isEmpty())
    }

    @Test fun meshRestartTrackerDefersWhenWalletBusyAndRetriesUntilFreeStoppedOrReverted() {
        assertEquals(30_000L, MeshNodeRestartTracker.RETRY_INTERVAL_MS)

        val tracker = MeshNodeRestartTracker()
        tracker.onConfigWritten(MeshMode.ONLINE)
        tracker.onProcessStarted(MeshMode.ONLINE)

        // Wallet busy -> do not kill; expose Connections message and keep pending retry reason.
        val busyAction = tracker.requestRestart(
            reason = "mode changed to mesh",
            processRunning = true,
            nodeStarting = false,
            blockedByLifecycle = false,
            currentMode = MeshMode.MESH_ONLY,
            walletBusyReason = { "a send is waiting for its block" },
        )
        val expectedMsg = "Not restarting now: a send is waiting for its block. It restarts when the wallet is done."
        assertEquals(
            MeshNodeRestartTracker.Action.DeferredWalletBusy("mode changed to mesh", "a send is waiting for its block", expectedMsg),
            busyAction,
        )
        assertEquals(expectedMsg, tracker.message)
        assertTrue(tracker.hasPendingBusyRetry)
        assertEquals("mode changed to mesh", tracker.pendingBusyReason)

        // Retry once wallet is free -> RestartNow and message cleared.
        val freeAction = tracker.requestRestart(
            reason = tracker.pendingBusyReason!!,
            processRunning = true,
            nodeStarting = false,
            blockedByLifecycle = false,
            currentMode = MeshMode.MESH_ONLY,
            walletBusyReason = { null },
        )
        assertEquals(MeshNodeRestartTracker.Action.RestartNow("mode changed to mesh"), freeAction)
        assertNull(tracker.message)
        assertFalse(tracker.hasPendingBusyRetry)

        // If saved mode goes back to what the node runs with (ONLINE or BRIDGE), retry stops and clears message.
        tracker.requestRestart(
            reason = "mode changed to mesh",
            processRunning = true,
            nodeStarting = false,
            blockedByLifecycle = false,
            currentMode = MeshMode.MESH_ONLY,
            walletBusyReason = { "a name change is running" },
        )
        assertEquals(
            "Not restarting now: a name change is running. It restarts when the wallet is done.",
            tracker.message,
        )
        var busyCheckedAfterRevert = false
        val reverted = tracker.requestRestart(
            reason = tracker.pendingBusyReason!!,
            processRunning = true,
            nodeStarting = false,
            blockedByLifecycle = false,
            currentMode = MeshMode.ONLINE,
            walletBusyReason = { busyCheckedAfterRevert = true; "a name change is running" },
        )
        assertTrue(reverted is MeshNodeRestartTracker.Action.Skip)
        assertFalse(busyCheckedAfterRevert)
        assertNull(tracker.message)
        assertFalse(tracker.hasPendingBusyRetry)

        // If the node stops while waiting on walletBusy, pending retry and message clear.
        tracker.requestRestart(
            reason = "mode changed to mesh",
            processRunning = true,
            nodeStarting = false,
            blockedByLifecycle = false,
            currentMode = MeshMode.MESH_ONLY,
            walletBusyReason = { "a name change is running" },
        )
        assertTrue(tracker.hasPendingBusyRetry)
        tracker.onProcessStopped()
        assertNull(tracker.message)
        assertFalse(tracker.hasPendingBusyRetry)
    }

    @Test fun qrDeviceDefaultsWakuUnverifiedInPendingGateAndVerifiedOnlyWhenSeenConnected() {
        val qr = MeshQr.Payload(
            nodeId = NODE_B,
            wakuId = WAKU_B,
            nodeAddrs = listOf(NODE_ADDR_B),
            wakuAddrs = listOf(WAKU_ADDR_B),
            name = "bob",
        )

        // Default PairedDevice and QR-built PairedDevice both have wakuVerified = false and show "(not checked)",
        // while any valid base58 Waku id of a paired device goes into allowed-peers immediately.
        val direct = PairedDevice(nodeId = NODE_B, wakuId = WAKU_B)
        assertFalse(direct.wakuVerified)
        assertEquals(WAKU_B, direct.allowedWakuId)
        assertTrue(direct.peerSummary().contains("(not checked)"))

        // Invalid base58 Waku id is still rejected from allowedWakuId
        val badWaku = PairedDevice(nodeId = NODE_B, wakuId = "bafzbeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi")
        assertNull(badWaku.allowedWakuId)

        val fromQr = PairedDevice.fromQr(qr)
        assertFalse(fromQr.wakuVerified)
        assertEquals(WAKU_B, fromQr.allowedWakuId)
        assertTrue(fromQr.peerSummary().contains("(not checked)"))

        // JSON entry missing waku_verified loads as unverified (false) for display, but stays allowed for the gate
        val jsonDir = tmp.newFolder("mesh-waku-legacy-json")
        val jsonFile = File(jsonDir, "paired-devices.json")
        jsonFile.writeText("""{"v":1,"devices":[{"node":"$NODE_A","waku":"$WAKU_A"}]}""")
        val loaded = PairedDeviceStore(jsonFile).list().single()
        assertEquals(WAKU_A, loaded.wakuId)
        assertFalse(loaded.wakuVerified)
        assertEquals(WAKU_A, loaded.allowedWakuId)
        assertTrue(loaded.peerSummary().contains("(not checked)"))

        // Pairing while Waku is off saves the scanned Waku id as unverified (display label "(not checked)")
        // while still allowing it in allowed-peers so Waku can connect later when turned on.
        val filesOff = MeshFiles(tmp.newFolder("mesh-waku-pair-off"))
        filesOff.writeMode(MeshMode.MESH_ONLY)
        val storeOff = PairedDeviceStore(filesOff.pairedFile)
        val nodeConnectedB = MeshNode(
            get = { 200 to """{"connected_peers":["$NODE_B"]}""" },
            post = { _, _ -> 200 to """{"mode":"all","peers":[],"disconnected":[]}""" },
        )
        val unusedWaku = MeshWaku(get = { 200 to "[]" }, post = { _, _ -> 200 to "{}" })
        var now = 5_000L
        val resOff = MeshController(filesOff, storeOff, nodeConnectedB, unusedWaku, nowMs = { now }, dialRunner = { it() })
            .pairAndVerify(qr, wakuRunning = false, timeoutMs = 100L, pollIntervalMs = 50L)
        assertTrue(resOff is PairConnectResult.Connected)
        val savedOff = storeOff.list().single()
        assertEquals(WAKU_B, savedOff.wakuId)
        assertFalse("Waku was not seen connected, must stay unverified", savedOff.wakuVerified)
        assertEquals(WAKU_B, savedOff.allowedWakuId)
        assertTrue(savedOff.peerSummary().contains("(not checked)"))

        // Once seen connected, markSeen sets wakuVerified = true and clears "(not checked)"
        now += 1_000L
        storeOff.markSeen(emptySet(), setOf(WAKU_B), now)
        val afterSeen = storeOff.list().single()
        assertTrue(afterSeen.wakuVerified)
        assertEquals(WAKU_B, afterSeen.allowedWakuId)
        assertFalse(afterSeen.peerSummary().contains("(not checked)"))

        // Pairing while Waku IS running: scanned WAKU_B goes into Waku allowed-peers as a pending id
        // BEFORE it connects so the gate lets it in, and once seen connected it is saved with wakuVerified = true.
        val filesOn = MeshFiles(tmp.newFolder("mesh-waku-pair-on"))
        filesOn.writeMode(MeshMode.MESH_ONLY)
        val storeOn = PairedDeviceStore(filesOn.pairedFile)
        val wakuGatePosts = mutableListOf<List<String>>()
        val wakuConnected = mutableSetOf<String>()
        var wakuPollCount = 0
        val wakuOn = MeshWaku(
            get = {
                wakuPollCount++
                // Connect on the second poll so the gate POST is verified BEFORE Waku is connected
                if (wakuPollCount >= 2) wakuConnected += WAKU_B
                val items = wakuConnected.joinToString(",") { """{"peerId":"$it","connected":"Connected"}""" }
                200 to "[$items]"
            },
            post = { path, body ->
                if (path == MeshWaku.PATH_PEER_GATE) {
                    val arr = JSONObject(body).getJSONArray("peers")
                    wakuGatePosts += (0 until arr.length()).map { arr.getString(it) }
                }
                200 to "{}"
            },
        )
        var t = 10_000L
        val resOn = MeshController(filesOn, storeOn, nodeConnectedB, wakuOn, nowMs = { t }, dialRunner = { it() })
            .pairAndVerify(qr, wakuRunning = true, timeoutMs = 5_000L, pollIntervalMs = 50L, sleep = { t += it })
        assertTrue(resOn is PairConnectResult.Connected)
        assertTrue("scanned WAKU_B must be in pending Waku allowed-peers during pairing", wakuGatePosts.isNotEmpty() && WAKU_B in wakuGatePosts.first())
        val savedOn = storeOn.list().single()
        assertTrue("Waku peer was seen connected during pairing", savedOn.wakuVerified)
        assertEquals(WAKU_B, savedOn.allowedWakuId)
    }

    // ---- Round 4 fixes: A (hotspot network binding env, binding restart, wait after JoinReady), B (paired Waku id allowed) ----

    @Test fun meshBindEnvBuildsOnlyWhenHandleAndLibraryPresent() {
        val libDir = "/data/app/~~abc/io.github.jefdiesel.logosnode/lib/arm64"
        // No handle -> empty map (Online-mode environment stays byte-identical)
        assertEquals(emptyMap<String, String>(), MeshBindEnv.build(null, libDir, libExists = true))
        // Zero handle -> empty map (meshbind.c rejects 0)
        assertEquals(emptyMap<String, String>(), MeshBindEnv.build(0L, libDir, libExists = true))
        // Library missing -> empty map
        assertEquals(emptyMap<String, String>(), MeshBindEnv.build(432902426637L, libDir, libExists = false))
        // Blank libDir -> empty map
        assertEquals(emptyMap<String, String>(), MeshBindEnv.build(432902426637L, "  ", libExists = true))

        // Valid handle + library present -> LD_PRELOAD and decimal LOGOS_BIND_NETWORK
        assertEquals(
            mapOf(
                "LD_PRELOAD" to "$libDir/libmeshbind.so",
                "LOGOS_BIND_NETWORK" to "432902426637",
            ),
            MeshBindEnv.build(432902426637L, libDir, libExists = true),
        )
        // Trailing slash in libDir does not produce a double slash
        assertEquals(
            mapOf(
                "LD_PRELOAD" to "$libDir/libmeshbind.so",
                "LOGOS_BIND_NETWORK" to "432902426637",
            ),
            MeshBindEnv.build(432902426637L, "$libDir/", libExists = true),
        )
        // Unsigned 64-bit network handle (high bit set) formats as unsigned decimal for strtoull
        assertEquals(
            mapOf(
                "LD_PRELOAD" to "$libDir/libmeshbind.so",
                "LOGOS_BIND_NETWORK" to "18446744073709551615",
            ),
            MeshBindEnv.build(-1L, libDir, libExists = true),
        )
    }

    @Test fun meshRestartTrackerRestartsOnNetworkBindingChangeRegardlessOfMode() {
        val tracker = MeshNodeRestartTracker()
        tracker.onConfigWritten(MeshMode.ONLINE)
        tracker.onProcessStarted(MeshMode.ONLINE, bindHandle = null)

        // Same mode (ONLINE) and same binding (null) -> skipped
        assertTrue(
            tracker.requestRestart(
                reason = MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED,
                processRunning = true,
                nodeStarting = false,
                blockedByLifecycle = false,
                currentMode = MeshMode.ONLINE,
                walletBusyReason = { null },
                currentBindHandle = null,
            ) is MeshNodeRestartTracker.Action.Skip
        )

        // Joined hotspot handle appears (null -> 1001L) in ONLINE mode -> NOT blocked by MESH_ONLY-ness check
        assertEquals(
            MeshNodeRestartTracker.Action.RestartNow("network binding changed"),
            tracker.requestRestart(
                reason = MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED,
                processRunning = true,
                nodeStarting = false,
                blockedByLifecycle = false,
                currentMode = MeshMode.ONLINE,
                walletBusyReason = { null },
                currentBindHandle = 1001L,
            ),
        )

        // Process restarts with bindHandle = 1001L -> no post-start restart needed
        tracker.onProcessStopped()
        tracker.onProcessStarted(MeshMode.ONLINE, bindHandle = 1001L)
        assertNull(tracker.consumePostStartReason(MeshMode.ONLINE, currentBindHandle = 1001L))

        // Handle changes (1001L -> 2002L) in BRIDGE mode -> restarts
        tracker.onProcessStarted(MeshMode.BRIDGE, bindHandle = 1001L)
        assertEquals(
            MeshNodeRestartTracker.Action.RestartNow("network binding changed"),
            tracker.requestRestart(
                reason = MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED,
                processRunning = true,
                nodeStarting = false,
                blockedByLifecycle = false,
                currentMode = MeshMode.BRIDGE,
                walletBusyReason = { null },
                currentBindHandle = 2002L,
            ),
        )

        // Handle goes away (2002L -> null) in MESH_ONLY mode -> restarts
        tracker.onProcessStarted(MeshMode.MESH_ONLY, bindHandle = 2002L)
        assertEquals(
            MeshNodeRestartTracker.Action.RestartNow("network binding changed"),
            tracker.requestRestart(
                reason = MeshNodeRestartTracker.REASON_NETWORK_BINDING_CHANGED,
                processRunning = true,
                nodeStarting = false,
                blockedByLifecycle = false,
                currentMode = MeshMode.MESH_ONLY,
                walletBusyReason = { null },
                currentBindHandle = null,
            ),
        )

        // Handle changes during startup (process launched with null while handle already became 3003L) -> post-start restarts
        tracker.onProcessStopped()
        tracker.onConfigWritten(MeshMode.ONLINE)
        tracker.onProcessStarted(MeshMode.ONLINE, bindHandle = null)
        assertEquals("network binding changed", tracker.consumePostStartReason(MeshMode.ONLINE, currentBindHandle = 3003L))
    }

    @Test fun waitForHotspotRestartWaitsForBoundNodeAndWakuBeforeConnect() {
        val files = MeshFiles(tmp.newFolder("mesh-hotspot-wait"))
        val store = PairedDeviceStore(files.pairedFile)
        val node = MeshNode(get = { 200 to "{}" }, post = { _, _ -> 200 to "{}" })
        val waku = MeshWaku(get = { 200 to "[]" }, post = { _, _ -> 200 to "{}" })
        var now = 0L
        val ctrl = MeshController(files, store, node, waku, nowMs = { now }, dialRunner = { it() })

        // 1) Old unbound node and Waku answer immediately, then stop, then restart bound to handle 777L
        val target = 777L
        var step = 0
        val progress = mutableListOf<String>()
        val status = ctrl.waitForHotspotRestart(
            targetHandle = target,
            currentHandle = { target },
            nodeBoundHandle = { if (step >= 2) target else null },
            nodeReady = { step == 0 || step >= 3 },
            waitWaku = true,
            wakuBoundHandle = { if (step >= 3) target else null },
            wakuReady = { step == 0 || step >= 4 },
            timeoutMs = 60_000L,
            pollIntervalMs = 500L,
            onProgress = { progress += it },
            sleep = { dt -> now += dt; step++ },
        )
        assertEquals(RestartWaitStatus.READY, status)
        assertEquals(listOf("Restarting the node on the other phone's network…"), progress)
        assertEquals("must wait until BOTH node and Waku restarted with target handle", 4, step)

        // 2) Hotspot lost mid-restart returns HOTSPOT_LOST immediately
        var lostStep = 0
        val lostStatus = ctrl.waitForHotspotRestart(
            targetHandle = target,
            currentHandle = { if (lostStep >= 1) null else target },
            nodeBoundHandle = { null },
            nodeReady = { false },
            waitWaku = false,
            wakuBoundHandle = { null },
            wakuReady = { false },
            timeoutMs = 60_000L,
            pollIntervalMs = 500L,
            sleep = { dt -> now += dt; lostStep++ },
        )
        assertEquals(RestartWaitStatus.HOTSPOT_LOST, lostStatus)

        // 3) Timeout after 60 s returns TIMED_OUT
        val startT = now
        val timeoutStatus = ctrl.waitForHotspotRestart(
            targetHandle = target,
            currentHandle = { target },
            nodeBoundHandle = { null },
            nodeReady = { true },
            waitWaku = false,
            wakuBoundHandle = { null },
            wakuReady = { false },
            timeoutMs = MeshController.DEFAULT_RESTART_WAIT_MS,
            pollIntervalMs = 5_000L,
            sleep = { dt -> now += dt },
        )
        assertEquals(RestartWaitStatus.TIMED_OUT, timeoutStatus)
        assertEquals(60_000L, now - startT)
    }
}
