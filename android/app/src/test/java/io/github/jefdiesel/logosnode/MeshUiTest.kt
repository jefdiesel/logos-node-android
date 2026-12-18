package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/**
 * 0.5.57's Connections / Connect to a phone words, the per-mode cards, nicknames, the resume-after-restart decisions, the
 * scanner's purpose line and the Node screen's last known height (Jef 2026-12-09).
 */
class MeshUiTest {
    @get:Rule val tmp = TemporaryFolder()

    private companion object {
        const val NODE_A = "12D3KooWTestNodePeerA1111111111111111111111111111111"
        const val NODE_B = "12D3KooWTestNodePeerB2222222222222222222222222222222"
        const val WAKU_A = "16Uiu2HAmTestWakuPeerA1111111111111111111111111111111"
        const val WAKU_B = "16Uiu2HAmTestWakuPeerB2222222222222222222222222222222"
        const val ADDR = "/ip4/192.168.43.1/udp/3000/quic-v1"
    }

    private fun peers(n: Int, vararg real: String): Set<String> = (real.toList() + (1..n - real.size).map { "12D3KooWOther$it" }).toSet()

    private val pixel8 = PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, label = "Pixel8", nodeAddrs = listOf(ADDR))
    private val pixel4a = PairedDevice(nodeId = NODE_B, wakuId = WAKU_B, deviceName = "Pixel 4a", nodeAddrs = listOf(ADDR))

    // ---- per-device rows ----

    @Test fun deviceRowConnectedNowWithBothNodes() {
        val st = MeshSyncState(mode = MeshMode.BRIDGE, wakuRunning = true, connectedNodePeers = setOf(NODE_A), connectedWakuPeers = setOf(WAKU_A))
        val row = MeshStatusText.deviceRow(pixel8, st)
        assertEquals(listOf("Pixel8", "Connected now", "Node: connected", "Messaging: connected"), row.lines)
        assertTrue(row.connectedNow)
    }

    @Test fun deviceRowOnItsNetworkBeforeTheNodesLinkUp() {
        // 2026-12-09: on Pixel8's network, yet the row said "Paired, not connected"
        val st = MeshSyncState(mode = MeshMode.MESH_ONLY, wakuRunning = true)
        val row = MeshStatusText.deviceRow(pixel8, st, onItsNetwork = true)
        assertEquals("On Pixel8's network, linking up…", row.connection)
        assertTrue(!row.connectedNow)
        // linked: plain "Connected now" wins
        assertEquals("Connected now", MeshStatusText.deviceRow(pixel8, st.copy(connectedNodePeers = setOf(NODE_A)), onItsNetwork = true).connection)
    }

    @Test fun deviceRowPartlyAndNotConnected() {
        val st = MeshSyncState(mode = MeshMode.MESH_ONLY, wakuRunning = true, connectedNodePeers = setOf(NODE_A), connectedWakuPeers = emptySet())
        assertEquals(listOf("Pixel8", "Connected now", "Node: connected", "Messaging: not connected"), MeshStatusText.deviceRow(pixel8, st).lines)
        assertEquals(listOf("Pixel 4a", "Paired, not connected", "Node: not connected", "Messaging: not connected"),
            MeshStatusText.deviceRow(pixel4a, st).lines)
        // messaging off on this phone: says so; a device paired without a messaging id says that
        val off = st.copy(wakuRunning = false, connectedWakuPeers = setOf(WAKU_A))
        assertEquals("Messaging: not connected (off on this phone)", MeshStatusText.deviceRow(pixel8, off).messaging)
        assertEquals("Messaging: not paired", MeshStatusText.deviceRow(pixel8.copy(wakuId = null), off).messaging)
    }

    @Test fun deviceRowsNeverShowPeerIds() {
        val st = MeshSyncState(mode = MeshMode.BRIDGE)
        val unnamed = PairedDevice(nodeId = NODE_B, nodeAddrs = listOf(ADDR))
        for (d in listOf(pixel8, pixel4a, unnamed)) {
            for (line in MeshStatusText.deviceRow(d, st).lines) assertFalse(line, line.contains("12D3") || line.contains("16Uiu"))
        }
        assertEquals("Unnamed phone", MeshStatusText.deviceRow(unnamed, st).name)
    }

    // ---- the status lines ----

    @Test fun plainStatusLines() {
        val st = MeshSyncState(
            mode = MeshMode.BRIDGE, wakuRunning = true,
            connectedNodePeers = peers(116, NODE_A), connectedWakuPeers = peers(7),
        )
        val devices = listOf(pixel8, pixel4a)
        assertEquals("Blockchain node: 116 nodes (1 nearby: Pixel8)", MeshStatusText.nodeLine(st, devices))
        assertEquals("Messages: 7 nodes (none nearby)", MeshStatusText.messagesLine(st, devices))
        assertEquals("Messages: off (turn it on in Settings > Node)", MeshStatusText.messagesLine(st.copy(wakuRunning = false), devices))
        // Online: no "nearby" at all when none; one node, none yet, thousands
        val online = MeshSyncState(mode = MeshMode.ONLINE, wakuRunning = true, connectedNodePeers = peers(1), connectedWakuPeers = emptySet())
        assertEquals("Blockchain node: 1 node", MeshStatusText.nodeLine(online, devices))
        assertEquals("Messages: no nodes yet", MeshStatusText.messagesLine(online, devices))
        assertEquals("Blockchain node: 1,200 nodes", MeshStatusText.nodeLine(online.copy(connectedNodePeers = peers(1200)), devices))
        // two nearby, by nickname, then device name
        val both = st.copy(connectedNodePeers = peers(10, NODE_A, NODE_B))
        assertEquals("Blockchain node: 10 nodes (2 nearby: Pixel8 and Pixel 4a)", MeshStatusText.nodeLine(both, devices))
    }

    @Test fun statusLinesKeepEveryProblem() {
        val st = MeshSyncState(mode = MeshMode.MESH_ONLY, wakuRunning = true, nodeMessage = "Couldn't set the peer gate.",
            wakuMessage = "Messaging gate failed.", dialMessage = "Dialing Pixel8…")
        val lines = MeshStatusText.statusLines(st, listOf(pixel8), restartMessage = "Restart waits for a send.", storeError = null,
            resumeLine = "Scan Pixel8's new code to reconnect.")
        assertEquals("Blockchain node: no nodes yet (none nearby)", lines[0])
        assertEquals("Messages: no nodes yet (none nearby)", lines[1])
        assertEquals(listOf("Scan Pixel8's new code to reconnect.", "Couldn't set the peer gate.", "Messaging gate failed.",
            "Dialing Pixel8…", "Restart waits for a send."), lines.drop(2))
        // a messaging error isn't shown while messaging is off
        assertFalse(MeshStatusText.statusLines(st.copy(wakuRunning = false), emptyList()).contains("Messaging gate failed."))
    }

    @Test fun noRawGateWordsLeft() {
        val st = MeshSyncState(mode = MeshMode.BRIDGE, wakuRunning = true, connectedNodePeers = peers(3))
        val text = MeshStatusText.statusLines(st, listOf(pixel8)).joinToString("\n")
        for (bad in listOf("gate local", "gate all", "peer(s)", "gate off")) assertFalse(text, text.contains(bad))
    }

    // ---- Settings > Connections' line in the wallet ----

    @Test fun settingsSummary() {
        val now = 1_000_000L
        val devices = listOf(pixel8, pixel4a)
        assertEquals("Online · no paired devices", MeshStatusText.summary(MeshMode.ONLINE, emptyList(), null))
        assertEquals("Bridge · 2 paired devices", MeshStatusText.summary(MeshMode.BRIDGE, devices, null))
        assertEquals("Mesh only · Pixel8 connected",
            MeshStatusText.summary(MeshMode.MESH_ONLY, devices, MeshLive.Snapshot(setOf(NODE_A), emptySet(), now)))
        assertEquals("Mesh only · Pixel 4a connected",
            MeshStatusText.summary(MeshMode.MESH_ONLY, devices, MeshLive.Snapshot(emptySet(), setOf(WAKU_B), now)))
        assertEquals("Bridge · 2 paired, none connected", MeshStatusText.summary(MeshMode.BRIDGE, devices, MeshLive.Snapshot(emptySet(), emptySet(), now)))
        assertEquals("Bridge · Pixel8 not connected", MeshStatusText.summary(MeshMode.BRIDGE, listOf(pixel8), MeshLive.Snapshot(emptySet(), emptySet(), now)))
        assertEquals("Bridge · Pixel8 and Pixel 4a connected",
            MeshStatusText.summary(MeshMode.BRIDGE, devices, MeshLive.Snapshot(setOf(NODE_A, NODE_B), emptySet(), now)))
    }

    @Test fun liveFileWrittenAndFresh() {
        val file = tmp.newFolder("mesh").resolve("live.json")
        val st = MeshSyncState(wakuRunning = true, connectedNodePeers = peers(50, NODE_A), connectedWakuPeers = setOf(WAKU_B, "16Uiu2HAmStranger"))
        MeshLive.write(file, st, listOf(pixel8, pixel4a), 10_000L)
        val snap = MeshLive.read(file, 20_000L)
        assertNotNull(snap)
        assertEquals(setOf(NODE_A), snap!!.nodeIds)               // only paired ids are written, no strangers
        assertEquals(setOf(WAKU_B), snap.wakuIds)
        assertNull(MeshLive.read(file, 10_000L + MeshLive.FRESH_MS + 1))   // old: not known
        assertNull(MeshLive.parse("not json", 1L))
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
    }

    // ---- nicknames ----

    @Test fun nicknameStoreAndFallbacks() {
        val store = PairedDeviceStore(tmp.newFile("paired.json"))
        val payload = MeshQr.Payload(nodeId = NODE_B, wakuId = WAKU_B, nodeAddrs = listOf(ADDR), device = "Pixel 4a")
        store.addOrUpdate(PairedDevice.fromQr(payload, pairedAtMs = 1L))
        assertEquals("Pixel 4a", store.list().single().shortName())         // no nickname: its device name
        assertTrue(store.rename(NODE_B, WAKU_B, "  Jef's spare  "))
        assertEquals("Jef's spare", store.list().single().shortName())      // the nickname, everywhere
        assertEquals("Jef's spare", store.list().single().displayLabel())
        // pairing again (a new scan) keeps the nickname and the device name
        store.addOrUpdate(PairedDevice.fromQr(payload.copy(device = null), pairedAtMs = 2L))
        assertEquals("Jef's spare", store.list().single().shortName())
        assertEquals("Pixel 4a", store.list().single().deviceName)
        // cleared: back to the device name; kept on disk across a reload
        assertTrue(store.rename(NODE_B, WAKU_B, ""))
        assertEquals("Pixel 4a", PairedDeviceStore(tmp.root.resolve("paired.json")).list().single().shortName())
        assertFalse(store.rename(NODE_A, WAKU_A, "nobody"))
        // nothing at all: "Unnamed phone"; an LNS claim comes before the device name
        assertEquals("Unnamed phone", PairedDevice(nodeId = NODE_A).shortName())
        assertEquals("alice", PairedDevice(nodeId = NODE_A, claimedName = "alice", deviceName = "Pixel 8").shortName())
    }

    @Test fun deviceNameInThePairingCode() {
        val p = MeshQr.Payload(nodeId = NODE_A, wakuId = WAKU_A, nodeAddrs = listOf(ADDR), device = "Pixel 8")
        val back = (MeshQr.decode(MeshQr.encode(p)) as MeshQr.ParseResult.Ok).payload
        assertEquals("Pixel 8", back.device)
        assertEquals("Pixel 8", MeshQr.cleanDevice("Pixel 8"))
        assertEquals("SM-S918B (Galaxy)", MeshQr.cleanDevice("SM-S918B <Galaxy>".replace("<", "(").replace(">", ")")))
        assertEquals("Pixel8", MeshQr.cleanDevice("Pixel\u00008\n"))
        assertNull(MeshQr.cleanDevice("   "))
        assertEquals(40, MeshQr.cleanDevice("x".repeat(100))!!.length)
        // a bad device name in a scanned code is refused with a plain reason
        val bad = MeshQr.encode(p).replace("\"Pixel 8\"", "\"<script>\"")
        assertTrue(MeshQr.decode(bad) is MeshQr.ParseResult.Error)
        // a code without it still reads (0.5.56 phones)
        assertNull((MeshQr.decode(MeshQr.encode(p.copy(device = null))) as MeshQr.ParseResult.Ok).payload.device)
    }

    // ---- which cards each mode shows ----

    @Test fun perModeCards() {
        // Bridge: the one switch "Let nearby phones connect to this one"; the Network card only while on another's
        MeshCards.visible(MeshMode.BRIDGE, hosting = false, joined = false, onWifi = true).let {
            assertTrue(it.hostCard); assertFalse(it.joinCard); assertTrue(it.privateWifi)
        }
        MeshCards.visible(MeshMode.BRIDGE, hosting = true, joined = false, onWifi = true).let {
            assertTrue(it.hostCard); assertFalse(it.privateWifi)
        }
        // Mesh only: no switch, unless it is still on from before (so it can be turned off); no join card until joined
        MeshCards.visible(MeshMode.MESH_ONLY, hosting = false, joined = false, onWifi = false).let {
            assertFalse(it.hostCard); assertFalse(it.joinCard); assertFalse(it.privateWifi)
        }
        MeshCards.visible(MeshMode.MESH_ONLY, hosting = true, joined = false, onWifi = true).let {
            assertTrue(it.hostCard)
        }
        MeshCards.visible(MeshMode.MESH_ONLY, hosting = false, joined = true, onWifi = true).let {
            assertTrue(it.joinCard); assertFalse(it.privateWifi)
        }
        // Online: nothing local, apart from turning off or leaving what is still up
        MeshCards.visible(MeshMode.ONLINE, hosting = false, joined = false, onWifi = true).let {
            assertFalse(it.hostCard); assertFalse(it.joinCard); assertFalse(it.privateWifi)
        }
        MeshCards.visible(MeshMode.ONLINE, hosting = true, joined = true, onWifi = true).let {
            assertTrue(it.hostCard); assertTrue(it.joinCard)
        }
    }

    // ---- the pairing steps ----

    @Test fun pairingStepLine() {
        assertEquals("1 Show your code · 2 Scan theirs · 3 Connect", PairSteps.line(PairSteps.State(codeReady = false, scanned = false)))
        assertEquals("1 Show your code ✓ · 2 Scan theirs · 3 Connect", PairSteps.line(PairSteps.State(codeReady = true, scanned = false)))
        assertEquals("1 Show your code ✓ · 2 Scan theirs ✓ · 3 Connecting…", PairSteps.line(PairSteps.State(codeReady = true, scanned = true, connecting = true)))
        assertEquals("1 Show your code ✓ · 2 Scan theirs ✓ · 3 Connected ✓", PairSteps.line(PairSteps.State(codeReady = true, scanned = true, connected = true)))
        assertEquals("Let the other phone scan your code, then scan theirs.", PairSteps.next(PairSteps.State(codeReady = true, scanned = false)))
        // a phone with no network yet scans first: its own code shows once it joined the other's network
        assertTrue(PairSteps.next(PairSteps.State(codeReady = false, scanned = false)).startsWith("Scan the other phone's code"))
        assertTrue(PairSteps.next(PairSteps.State(codeReady = false, scanned = true)).startsWith("Waiting for this phone's code"))
        // a phone paired before reconnects
        assertEquals("1 Show your code ✓ · 2 Scan theirs ✓ · 3 Reconnecting…", PairSteps.line(PairSteps.State(codeReady = true, scanned = true, connecting = true, reconnect = true)))
        assertEquals("1 Show your code ✓ · 2 Scan theirs ✓ · 3 Reconnected ✓", PairSteps.line(PairSteps.State(codeReady = true, scanned = true, connected = true, reconnect = true)))
        assertTrue(PairSteps.next(PairSteps.State(codeReady = true, scanned = true, connected = true)).startsWith("Done."))
    }

    // ---- resuming after a restart ----

    private val wifi = MeshQr.WifiInfo("AndroidShare_1234", "pass12345678")
    private val host = MeshResumeRecord(MeshResumeRecord.Role.HOST, "Pixel4a", null, 5L)
    private val joiner = MeshResumeRecord(MeshResumeRecord.Role.JOINER, "Pixel8", wifi, 5L)

    @Test fun resumeRecordRoundTripAndBadFiles() {
        assertEquals(host, MeshResumeRecord.fromJson(host.toJson()))
        assertEquals(joiner, MeshResumeRecord.fromJson(joiner.toJson()))
        val scan = joiner.copy(needsScan = true)
        assertEquals(scan, MeshResumeRecord.fromJson(scan.toJson()))
        assertNull(MeshResumeRecord.fromJson("{"))
        assertNull(MeshResumeRecord.fromJson("""{"role":"boss"}"""))
        assertNull(MeshResumeRecord.fromJson("""{"role":"joiner","peer":"x"}"""))            // a joiner needs the hotspot
        assertNull(MeshResumeRecord.fromJson("""{"role":"host","ssid":"a","pass":"b"}""")!!.wifi)   // a host keeps none
        // the store: 0600, cleared, bad file reads as none
        val f = tmp.newFolder("m").resolve("resume.json")
        val store = MeshResumeStore(f)
        assertNull(store.read())
        store.write(joiner)
        assertEquals(joiner, store.read())
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())))
        f.writeText("garbage")
        assertNull(store.read())
        store.clear()
        assertFalse(f.exists())
    }

    @Test fun resumeDecisions() {
        fun d(mode: MeshMode, rec: MeshResumeRecord?, hosting: Boolean = false, joined: Boolean = false, perm: Boolean = true, inFlight: Boolean = false) =
            MeshResumePlan.decide(mode, rec, hosting, joined, perm, inFlight)
        assertEquals(MeshResumePlan.Action.None, d(MeshMode.BRIDGE, null))
        // the host starts its network again by itself, in either mesh mode
        assertEquals(MeshResumePlan.Action.StartHotspot, d(MeshMode.BRIDGE, host))
        assertEquals(MeshResumePlan.Action.StartHotspot, d(MeshMode.MESH_ONLY, host))
        assertEquals(MeshResumePlan.Action.None, d(MeshMode.BRIDGE, host, hosting = true))
        assertEquals(MeshResumePlan.Action.None, d(MeshMode.BRIDGE, host, perm = false))
        assertEquals(MeshResumePlan.Action.None, d(MeshMode.BRIDGE, host, inFlight = true))
        // the joiner joins the saved hotspot again (works when only the joiner restarted)
        assertEquals(MeshResumePlan.Action.Join(wifi), d(MeshMode.MESH_ONLY, joiner))
        assertEquals(MeshResumePlan.Action.None, d(MeshMode.MESH_ONLY, joiner, joined = true))
        assertEquals(MeshResumePlan.Action.None, d(MeshMode.MESH_ONLY, joiner.copy(needsScan = true)))   // no join loop
        // Online: forget it
        assertEquals(MeshResumePlan.Action.Forget, d(MeshMode.ONLINE, joiner))
        assertEquals(MeshResumePlan.Action.Forget, d(MeshMode.ONLINE, host))
    }

    @Test fun resumeOneLine() {
        fun l(rec: MeshResumeRecord?, mode: MeshMode = MeshMode.BRIDGE, hosting: Boolean = false, joined: Boolean = false,
              connected: Boolean = false, perm: Boolean = true, failed: Boolean = false, inFlight: Boolean = false) =
            MeshResumePlan.line(rec, mode, hosting, joined, connected, perm, failed, inFlight)
        // the joiner after its host restarted: exactly one plain line naming the host
        val failed = MeshResumePlan.afterJoinFailed(joiner)
        assertTrue(failed.needsScan)
        assertEquals("Scan Pixel8's new code to reconnect (Connect to a phone).", l(failed, MeshMode.MESH_ONLY))
        assertEquals("Scan the other phone's new code to reconnect (Connect to a phone).", l(failed.copy(peer = ""), MeshMode.MESH_ONLY))
        assertEquals("Joining Pixel8's network again…", l(joiner, MeshMode.MESH_ONLY, inFlight = true))
        assertNull(l(joiner, MeshMode.MESH_ONLY, joined = true))
        // the host after it started its network again
        val restarted = MeshResumePlan.afterHotspotRestarted(host, 9L)
        assertTrue(restarted.restarted)
        assertEquals("Nearby phones can connect again, with a new code. Let Pixel4a scan it to reconnect.", l(restarted, hosting = true))
        assertEquals("To reconnect Pixel4a, turn on \"Let nearby phones connect to this one\".", l(host, perm = false))
        assertEquals("Couldn't let nearby phones connect again by itself. Turn \"Let nearby phones connect to this one\" on again.", l(host, failed = true))
        // the switch turned on with no phone through it yet: nobody to name, nothing to rescan
        val switchedOn = host.copy(peer = "")
        assertNull(l(MeshResumePlan.afterHotspotRestarted(switchedOn, 9L), hosting = true))
        assertEquals("To let nearby phones connect again, turn on \"Let nearby phones connect to this one\".", l(switchedOn, perm = false))
        // nothing left once the paired phone is back, or in Online
        assertNull(l(restarted, hosting = true, connected = true))
        assertNull(l(failed, MeshMode.ONLINE))
        assertNull(l(null))
        // what a connection that kept a network remembers
        assertEquals(MeshResumeRecord.Role.HOST, MeshResumePlan.afterPairing(true, null, "Pixel4a", 1L)!!.role)
        assertEquals(wifi, MeshResumePlan.afterPairing(false, wifi, "Pixel8", 1L)!!.wifi)
        assertNull(MeshResumePlan.afterPairing(false, null, "x", 1L))
        // the name shown is the other phone's nickname now, not the one it had when they paired
        val rec = MeshResumePlan.afterPairing(false, wifi, "Pixel 8", 1L, peerNode = NODE_A)!!.copy(needsScan = true)
        assertEquals(rec, MeshResumeRecord.fromJson(rec.toJson()))
        val named = MeshResumePlan.named(rec, listOf(pixel8.copy(label = "Kitchen phone")))
        assertEquals("Scan Kitchen phone's new code to reconnect (Connect to a phone).", l(named, MeshMode.MESH_ONLY))
        assertEquals(rec, MeshResumePlan.named(rec, emptyList()))           // unpaired since: the saved name
    }

    // ---- the scanner's line of help ----

    @Test fun scanPurposeText() {
        assertEquals("Scan the other phone's pairing code", ScanPurpose.parse("pairing").help)
        assertEquals("Scan a LEZ Receive code", ScanPurpose.parse("send").help)
        assertEquals("Scan a messaging address", ScanPurpose.parse("messaging").help)
        assertEquals("Scan their safety code", ScanPurpose.parse(" Safety ").help)
        assertEquals(ScanPurpose.ANY, ScanPurpose.parse(null))
        assertEquals(ScanPurpose.ANY, ScanPurpose.parse("<img onerror=x>"))
    }

    // ---- light or dark for the native screens ----

    @Test fun appearanceFromThePage() {
        assertEquals("light", AppAppearance.fromBackground(BrowserPalette.LIGHT.bg))
        assertEquals("dark", AppAppearance.fromBackground(BrowserPalette.DARK.bg))
        assertEquals(true, AppAppearance.parse("dark\n"))
        assertEquals(false, AppAppearance.parse("light"))
        assertNull(AppAppearance.parse("purple"))
        assertNull(AppAppearance.parse(null))
    }
}
