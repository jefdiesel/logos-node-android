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
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class MeshTest {
    @get:Rule val tmp = TemporaryFolder()

    companion object {
        private const val NODE_A = "12D3KooWTestNodePeerA1111111111111111111111111111111"
        private const val NODE_B = "12D3KooWTestNodePeerB2222222222222222222222222222222"
        private const val WAKU_A = "16Uiu2HAmTestWakuPeerA1111111111111111111111111111111"
        private const val WAKU_B = "16Uiu2HAmTestWakuPeerB2222222222222222222222222222222"
        private const val NODE_ADDR_A = "/ip4/192.0.2.1/udp/3000/quic-v1"
        private const val WAKU_ADDR_A = "/ip4/192.0.2.1/tcp/60000"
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
            nodeAddrs = listOf("/ip4/198.51.100.2/udp/3000/quic-v1"),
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
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["http://192.0.2.1"]}}""", "non-multiaddr")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["/ip4/999.0.2.1/udp/3000/quic-v1"]}}""", "bad ipv4")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["/ip4/192.0.2.1/udp/70000/quic-v1"]}}""", "bad port")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["/ip4/192.0.2.1"]}}""", "missing transport")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"extra":1}""", "unknown top key")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"name":"Alice"}""", "uppercase LNS name")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"name":"alice\u202E"}""", "bidi char in name")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"wifi":{"ssid":"net"}}""", "wifi missing pass")
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]},"wifi":{"ssid":"","pass":"abc"}}""", "empty ssid")

        // Too many addresses (> MAX_ADDRS_PER_NODE)
        val tooMany = (1..MeshQr.MAX_ADDRS_PER_NODE + 1).joinToString(",") { "\"/ip4/192.0.2.$it/udp/3000/quic-v1\"" }
        assertRejected("""{"v":1,"node":"$NODE_A","addrs":{"node":[$tooMany]}}""", "too many addrs")

        // Exceeds MAX_BYTES
        val big = """{"v":1,"node":"$NODE_A","addrs":{"node":["$NODE_ADDR_A"]}}""" + " ".repeat(MeshQr.MAX_BYTES)
        assertRejected(big, "over MAX_BYTES")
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
        assertFalse(File(dir, "paired-devices.json.tmp").exists())
        val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
        assertEquals("rw-------", perms)

        // Second device without a claimed name
        val unnamed = PairedDevice(
            nodeId = NODE_B,
            nodeAddrs = listOf("/ip4/198.51.100.2/udp/3000/quic-v1"),
            pairedAtMs = 1_700_000_001_000L,
        )
        store.addOrUpdate(unnamed)
        assertEquals("device ${MeshConnectionCheck.shortId(NODE_B)}", unnamed.displayLabel())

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
        store.addOrUpdate(alice.copy(nodeAddrs = listOf("/ip4/203.0.113.5/udp/3000/quic-v1")))
        val afterUpdate = PairedDeviceStore(file).list()
        assertEquals(2, afterUpdate.size)
        assertEquals("Alice phone", afterUpdate[0].label)
        assertEquals(listOf("/ip4/203.0.113.5/udp/3000/quic-v1"), afterUpdate[0].nodeAddrs)

        // Remove
        assertTrue(store.remove(NODE_A, WAKU_A))
        assertFalse(store.remove(NODE_A, WAKU_A))
        val afterRemove = PairedDeviceStore(file).list()
        assertEquals(1, afterRemove.size)
        assertEquals(NODE_B, afterRemove[0].nodeId)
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

    // ---- 404 handling (node and Waku) + MeshController ----

    @Test fun nodeAndWaku404HandlingDisablesMeshModesWithoutCrashing() {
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

        val ctrl = MeshController(files, store, oldNode, oldWaku)
        val st = ctrl.sync(reason = "test", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertFalse(st.nodeGateSupported)
        assertFalse(st.wakuGateSupported)
        assertFalse(st.meshModesAllowed)
        assertEquals("This node build can't limit peers", st.nodeMessage)
        assertEquals("This messaging build can't limit peers", st.wakuMessage)
        assertTrue(dialed.isEmpty())
    }

    @Test fun pairAndVerifySavesOnlyWhenIdsAppearConnected() {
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
                // Dial replies 200 even when the peer never shows up in connected_peers
                200 to """{"mode":"all","peers":[],"disconnected":[]}"""
            },
        )
        val waku = MeshWaku(get = { null }, post = { _, _ -> null })
        val ctrl = MeshController(files, store, node, waku, nowMs = { time })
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

    @Test fun syncPausesDialingOnPublicWifiAndDialsOnPrivateWifi() {
        val files = MeshFiles(tmp.newFolder("mesh-dial"))
        files.writeMode(MeshMode.MESH_ONLY)
        val store = PairedDeviceStore(files.pairedFile)
        store.addOrUpdate(PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, nodeAddrs = listOf(NODE_ADDR_A), wakuAddrs = listOf(WAKU_ADDR_A)))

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
                200 to "{}"
            },
        )
        val ctrl = MeshController(files, store, node, waku)

        // Public / unmarked Wi-Fi: gate sent, dialing paused
        val paused = ctrl.sync("public", privateWifiAllowed = false, wakuRunning = true, backoffMs = listOf(0L))
        assertTrue(nodeDials.isEmpty())
        assertTrue(wakuDials.isEmpty())
        assertNotNull(paused.dialMessage)

        // Private Wi-Fi: dials both nodes with /p2p/<id> appended
        ctrl.sync("private", privateWifiAllowed = true, wakuRunning = true, backoffMs = listOf(0L))
        assertEquals(listOf("$NODE_ADDR_A/p2p/$NODE_A"), nodeDials)
        assertEquals(1, wakuDials.size)
        val wakuArr = org.json.JSONArray(wakuDials.single())
        assertEquals(1, wakuArr.length())
        assertEquals("$WAKU_ADDR_A/p2p/$WAKU_A", wakuArr.getString(0))
    }

    @Test fun wakuPeersParserAcceptsStringsMultiaddrsAndObjects() {
        assertEquals(setOf(WAKU_A), MeshWaku.parsePeers("""["$WAKU_A"]"""))
        assertEquals(setOf(WAKU_A), MeshWaku.parsePeers("""["/ip4/192.0.2.1/tcp/60000/p2p/$WAKU_A"]"""))
        assertEquals(setOf(WAKU_A, WAKU_B), MeshWaku.parsePeers("""[{"peerId":"$WAKU_A"},{"multiaddr":"/ip4/198.51.100.2/tcp/60000/p2p/$WAKU_B"}]"""))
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

    // ---- Network policy & Waku runner info lines ----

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
}
