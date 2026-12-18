package io.github.jefdiesel.logosnode

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/**
 * The one "Connect to a phone" flow and phone names (Jef 2026-12-09: "hotspots should get to name themselves, so
 * connectors know"; "make one connect button for all"): what a scanned code makes happen, which name shows, and the
 * name's trip through the pairing code (old 0.5.57/0.5.58 codes still read).
 */
class OneConnectTest {
    @get:Rule val tmp = TemporaryFolder()

    private companion object {
        const val ME = "12D3KooWTestNodePeerM0000000000000000000000000000000"
        const val NODE_A = "12D3KooWTestNodePeerA1111111111111111111111111111111"
        const val WAKU_A = "16Uiu2HAmTestWakuPeerA1111111111111111111111111111111"
        const val ADDR = "/ip4/192.168.43.1/udp/3000/quic-v1"
        const val SSID = "AndroidShare_4922"
    }

    private val wifi = MeshQr.WifiInfo(SSID, "pass12345678")
    private val code = MeshQr.Payload(nodeId = NODE_A, wakuId = WAKU_A, nodeAddrs = listOf(ADDR), device = "Pixel8")
    private val withNetwork = code.copy(wifi = wifi)
    private val nowhere = ConnectPlan.Here(hosting = false)

    private fun plan(p: MeshQr.Payload, here: ConnectPlan.Here, paired: List<PairedDevice> = emptyList(), me: String? = ME) =
        ConnectPlan.decide(p, me, paired, here)

    // ---- what the scanned code decides ----

    @Test fun codeWithANetworkJoinsIt() {
        val pl = plan(withNetwork, nowhere)
        assertEquals(ConnectPlan.Step.JoinNetwork(wifi), pl.step)
        assertFalse(pl.reconnect)
        assertEquals("Joining Pixel8's network…", ConnectPlan.message(pl))
        // from an ordinary or private Wi-Fi too: the code's network is the one both phones can reach
        assertEquals(ConnectPlan.Step.JoinNetwork(wifi), plan(withNetwork, ConnectPlan.Here(false, null, onWifi = true, wifiMarkedPrivate = true)).step)
        // already on that very network (a rejoin after a restart): connect there, no leave and rejoin
        assertEquals(ConnectPlan.Step.ConnectHere, plan(withNetwork, ConnectPlan.Here(false, joinedSsid = SSID)).step)
        // on another phone's network: still join this one
        assertEquals(ConnectPlan.Step.JoinNetwork(wifi), plan(withNetwork, ConnectPlan.Here(false, joinedSsid = "AndroidShare_1111")).step)
    }

    @Test fun samePrivateWifiConnectsThere() {
        assertEquals(ConnectPlan.Step.ConnectHere, plan(code, ConnectPlan.Here(false, null, onWifi = true, wifiMarkedPrivate = true)).step)
        // this phone's own network or another phone's: both are private
        assertEquals(ConnectPlan.Step.ConnectHere, plan(code, ConnectPlan.Here(hosting = true)).step)
        assertEquals(ConnectPlan.Step.ConnectHere, plan(code, ConnectPlan.Here(false, joinedSsid = SSID)).step)
        assertEquals("Connecting to Pixel8…", ConnectPlan.message(plan(code, ConnectPlan.Here(hosting = true))))
        // an ordinary Wi-Fi: ask once whether it is the person's own (no separate switch to find first)
        assertEquals(ConnectPlan.Step.AskWifiPrivate, plan(code, ConnectPlan.Here(false, null, onWifi = true)).step)
        assertTrue(ConnectPlan.askWifiText("Home").contains("\"Home\""))
        assertTrue(ConnectPlan.askWifiText(null).contains("not a café's"))
    }

    @Test fun newOrPairedBefore() {
        val here = ConnectPlan.Here(false, null, onWifi = true, wifiMarkedPrivate = true)
        assertFalse(plan(code, here).reconnect)                                  // new: it saves the pairing
        val paired = listOf(PairedDevice(nodeId = NODE_A, wakuId = WAKU_A, deviceName = "Pixel8"))
        val again = plan(code, here, paired)
        assertTrue(again.reconnect)                                               // paired: it just reconnects
        assertEquals("Reconnecting to Pixel8…", ConnectPlan.message(again))
        assertTrue(plan(withNetwork, nowhere, paired).reconnect)                  // over its network too
    }

    @Test fun nothingToConnectOver() {
        assertEquals(ConnectPlan.Step.OwnCode, plan(code.copy(nodeId = ME), nowhere).step)
        assertEquals(ConnectPlan.Step.OwnCode, plan(withNetwork.copy(nodeId = ME), ConnectPlan.Here(hosting = true)).step)
        assertEquals(ConnectPlan.Step.NoNetwork, plan(code, nowhere).step)
        assertEquals(ConnectPlan.Step.NoNetwork, plan(code, nowhere, me = null).step)   // own id unknown yet: still reads
        assertEquals(ConnectPlan.Step.BothHosting, plan(withNetwork, ConnectPlan.Here(hosting = true)).step)
        for (s in listOf(plan(code, nowhere), plan(withNetwork, ConnectPlan.Here(hosting = true)))) {
            assertTrue(ConnectPlan.message(s), ConnectPlan.message(s).contains(ConnectPlan.LET_NEARBY))
        }
    }

    @Test fun noLineShowsAWifiNameOrAPeerId() {
        val heres = listOf(nowhere, ConnectPlan.Here(true), ConnectPlan.Here(false, SSID), ConnectPlan.Here(false, null, true, false),
            ConnectPlan.Here(false, null, true, true))
        for (p in listOf(code, withNetwork, code.copy(device = null), withNetwork.copy(device = null))) {
            for (h in heres) {
                val m = ConnectPlan.message(plan(p, h))
                assertFalse(m, m.contains("AndroidShare") || m.contains("12D3") || m.contains("its hotspot"))
            }
        }
        // no name sent at all (a 0.5.56 code): "the other phone", never a peer id
        assertEquals("Joining the other phone's network…", ConnectPlan.message(plan(withNetwork.copy(device = null), nowhere)))
        for (mode in MeshMode.entries) for (hosting in listOf(true, false)) for (joined in listOf("Pixel8", null)) for (w in listOf(true, false)) {
            val line = ConnectPlan.networkLine(mode, hosting, "Pixel 8", joined, w, w)
            assertFalse(line, line.contains("AndroidShare") || line.contains("its hotspot"))
        }
        assertEquals("Connected to Pixel8's network.", ConnectPlan.networkLine(MeshMode.MESH_ONLY, false, "Pixel 4a", "Pixel8", false, false))
        assertTrue(ConnectPlan.networkLine(MeshMode.BRIDGE, true, "Pixel 8", null, false, false).contains("\"Pixel 8's network\""))
    }

    // ---- which name shows ----

    @Test fun namePrecedenceNicknameThenSentNameThenModel() {
        assertEquals("Kitchen", PhoneName.pick("Kitchen", "Jef phone", "Pixel 8"))
        assertEquals("Jef phone", PhoneName.pick("  ", "Jef phone", "Pixel 8"))
        assertEquals("Pixel 8", PhoneName.pick(null, null, "Pixel 8"))
        assertEquals(PhoneName.OTHER, PhoneName.pick(null, " ", null))
        // this phone's own: the chosen name, else its model, cleaned as the code carries it
        assertEquals("Jef phone", PhoneName.own("Jef phone", "Pixel 8"))
        assertEquals("Pixel 8", PhoneName.own("  ", "Pixel 8"))
        assertEquals("Pixel 8", PhoneName.own("!!!", "Pixel 8"))
        assertEquals("Jefs phone", PhoneName.own("Jef's phone", "Pixel 8"))
        assertNull(PhoneName.own(null, null))
        // a scanned code: a nickname set here wins over the name the phone sends; then the name it sends; then the saved one
        val sent = code.copy(device = "Jef phone")
        assertEquals("Jef phone", PhoneName.forCode(sent, emptyList()))
        val paired = PairedDevice(nodeId = NODE_A, deviceName = "Pixel 8")
        assertEquals("Jef phone", PhoneName.forCode(sent, listOf(paired)))             // the newer name it sends
        assertEquals("Pixel 8", PhoneName.forCode(code.copy(device = null), listOf(paired)))   // the one saved before
        assertEquals("Kitchen", PhoneName.forCode(sent, listOf(paired.copy(label = "Kitchen"))))
        assertEquals("alice", PhoneName.forCode(sent.copy(name = "alice"), emptyList()))       // an LNS claim, as before
        // what the list shows after pairing: the nickname, else the name it sent
        val store = PairedDeviceStore(tmp.newFile("paired.json"))
        store.addOrUpdate(PairedDevice.fromQr(sent, pairedAtMs = 1L))
        assertEquals("Jef phone", store.list().single().shortName())
        assertTrue(store.rename(NODE_A, WAKU_A, "Kitchen"))
        store.addOrUpdate(PairedDevice.fromQr(sent.copy(device = "New name"), pairedAtMs = 2L))
        assertEquals("Kitchen", store.list().single().shortName())                      // the nickname still wins
        assertEquals("New name", store.list().single().deviceName)                      // the sent name is kept up to date
        // the network the joining phone shows
        assertEquals("Pixel8's network", PhoneName.network("Pixel8"))
        assertEquals("The other phone's network", PhoneName.cap(PhoneName.network(PhoneName.OTHER)))
    }

    @Test fun thisPhonesNameSetting() {
        val files = MeshFiles(tmp.newFolder("mesh"))
        assertNull(files.readPhoneName())
        assertEquals("Pixel 8", files.phoneName("Pixel 8"))                             // default: the model
        assertEquals("Jef phone", files.writePhoneName("  Jef phone \n"))
        assertEquals("Jef phone", files.readPhoneName())
        assertEquals("Jef phone", files.phoneName("Pixel 8"))
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(files.phoneNameFile.toPath())))
        assertEquals("Jefs phone", files.writePhoneName("Jef's phone"))                 // cleaned as the code carries it
        assertNull(files.writePhoneName("   "))                                         // empty: back to the model
        assertFalse(files.phoneNameFile.exists())
        assertEquals("Pixel 8", files.phoneName("Pixel 8"))
        files.phoneNameFile.writeText("<bad>\u0000")                                    // a damaged file still reads
        assertEquals("bad", files.readPhoneName())
    }

    // ---- the name in the pairing code ----

    @Test fun codeRoundTripWithTheName() {
        val own = PhoneName.own("Jef phone (2)", "Pixel 8")!!
        val p = withNetwork.copy(device = own, name = "alice")
        val json = MeshQr.encode(p)
        val back = (MeshQr.decode(json) as MeshQr.ParseResult.Ok).payload
        assertEquals(p, back)
        assertEquals("Jef phone (2)", back.device)
        // the name rides in the field 0.5.57 added: no new field, so 0.5.57/0.5.58 phones read this code too
        val keys = JSONObject(json).keys().asSequence().toSet()
        assertTrue(keys.toString(), setOf("v", "node", "waku", "addrs", "wifi", "name", "dev").containsAll(keys))
        assertEquals("Jef phone (2)", JSONObject(json).getString("dev"))
    }

    @Test fun codesFromOlderPhonesStillRead() {
        // 0.5.57/0.5.58: the model in dev, with or without a network
        val old = """{"v":1,"node":"$NODE_A","waku":"$WAKU_A","addrs":{"node":["$ADDR"]},"wifi":{"ssid":"$SSID","pass":"pass12345678"},"dev":"Pixel 8"}"""
        val p = (MeshQr.decode(old) as MeshQr.ParseResult.Ok).payload
        assertEquals("Pixel 8", p.device)
        assertEquals(wifi, p.wifi)
        assertEquals("Joining Pixel 8's network…", ConnectPlan.message(ConnectPlan.decide(p, ME, emptyList(), nowhere)))
        // 0.5.56: no dev at all
        val older = """{"v":1,"node":"$NODE_A","addrs":{"node":["$ADDR"]}}"""
        val q = (MeshQr.decode(older) as MeshQr.ParseResult.Ok).payload
        assertNull(q.device)
        assertEquals(PhoneName.OTHER, PhoneName.forCode(q, emptyList()))
    }
}
