package io.github.jefdiesel.logosnode

/**
 * The words of the Connections and Connect to a phone screens, apart from the views, so a JVM test can check them
 * (MeshTextTest). Plain words from the peer ids the two nodes report (MeshSyncState), never gate modes or raw counts
 * with "(s)" (Jef 2026-12-09: "Blockchain node: 116 nodes (1 nearby)", "Messages: 7 nodes").
 */
object MeshStatusText {

    /** One paired device's row: its name, then whether it is connected now, then each node on its own line. */
    data class DeviceRow(
        val name: String,
        val connection: String,
        val node: String,
        val messaging: String,
        val connectedNow: Boolean,
    ) {
        val lines: List<String> get() = listOf(name, connection, node, messaging)
    }

    fun nodeConnected(d: PairedDevice, st: MeshSyncState): Boolean = d.nodeId in st.connectedNodePeers

    fun messagingConnected(d: PairedDevice, st: MeshSyncState): Boolean {
        val w = d.wakuId
        return st.wakuRunning && !w.isNullOrBlank() && w in st.connectedWakuPeers
    }

    /**
     * [onItsNetwork]: this phone is on that phone's own network (joined its hotspot) though the nodes haven't linked up
     * yet (seen 2026-12-09: "Paired, not connected" while Connections said "Connected to Pixel8's network").
     */
    fun deviceRow(d: PairedDevice, st: MeshSyncState, onItsNetwork: Boolean = false): DeviceRow {
        val node = nodeConnected(d, st)
        val msg = messagingConnected(d, st)
        val messaging = when {
            d.wakuId.isNullOrBlank() -> "Messaging: not paired"
            msg -> "Messaging: connected"
            !st.wakuRunning -> "Messaging: not connected (off on this phone)"
            else -> "Messaging: not connected"
        }
        return DeviceRow(
            name = d.displayLabel(),
            connection = when {
                node || msg -> "Connected now"
                onItsNetwork -> "On ${d.displayLabel()}'s network, linking up…"
                else -> "Paired, not connected"
            },
            node = if (node) "Node: connected" else "Node: not connected",
            messaging = messaging,
            connectedNow = node || msg,
        )
    }

    /** Paired devices whose blockchain node is connected now. */
    fun nearbyNodes(devices: List<PairedDevice>, st: MeshSyncState): Int = devices.count { nodeConnected(it, st) }

    /** Paired devices whose messaging node is connected now. */
    fun nearbyMessaging(devices: List<PairedDevice>, st: MeshSyncState): Int = devices.count { messagingConnected(it, st) }

    private fun nodes(n: Int): String = when (n) {
        0 -> "no nodes yet"
        1 -> "1 node"
        else -> "${String.format(java.util.Locale.US, "%,d", n)} nodes"
    }

    /**
     * "(1 nearby: Pixel8)" when paired devices are connected (by their nicknames); "(none nearby)" in a mesh mode
     * with none; nothing Online.
     */
    private fun nearby(names: List<String>, mode: MeshMode): String = when {
        names.isNotEmpty() -> " (${names.size} nearby: ${names(names)})"
        mode.dialsMesh -> " (none nearby)"
        else -> ""
    }

    /** "Pixel8", "Pixel8 and Pixel4a", "Pixel8, Pixel4a and 2 more". */
    fun names(names: List<String>): String = when (names.size) {
        0 -> ""
        1 -> names[0]
        2 -> "${names[0]} and ${names[1]}"
        else -> "${names[0]}, ${names[1]} and ${names.size - 2} more"
    }

    /** "Blockchain node: 116 nodes (1 nearby: Pixel8)". */
    fun nodeLine(st: MeshSyncState, devices: List<PairedDevice>): String =
        "Blockchain node: " + nodes(st.connectedNodePeers.size) +
            nearby(devices.filter { nodeConnected(it, st) }.map { it.shortName() }, st.mode)

    /** "Messages: 7 nodes", or "Messages: off" when the messaging node isn't running. */
    fun messagesLine(st: MeshSyncState, devices: List<PairedDevice>): String =
        if (!st.wakuRunning) "Messages: off (turn it on in Settings > Node)"
        else "Messages: " + nodes(st.connectedWakuPeers.size) +
            nearby(devices.filter { messagingConnected(it, st) }.map { it.shortName() }, st.mode)

    /**
     * Settings > Connections' line in the wallet: "Mesh only · Pixel8 connected", "Bridge · 2 paired, none connected",
     * "Online · no paired devices"; "Bridge · 2 paired devices" when the node's process hasn't said lately ([live] null).
     */
    fun summary(mode: MeshMode, devices: List<PairedDevice>, live: MeshLive.Snapshot?): String {
        val n = devices.size
        if (n == 0) return "${mode.label} · no paired devices"
        if (live == null) return "${mode.label} · $n paired device" + (if (n == 1) "" else "s")
        val on = devices.filter { d -> d.nodeId in live.nodeIds || (d.allowedWakuId?.let { it in live.wakuIds } == true) }
        return when {
            on.isNotEmpty() -> "${mode.label} · ${names(on.map { it.shortName() })} connected"
            n == 1 -> "${mode.label} · ${devices[0].shortName()} not connected"
            else -> "${mode.label} · $n paired, none connected"
        }
    }

    /**
     * The status card's lines: the two counts, then anything that went wrong or is waiting (gate errors, dial
     * notes, a deferred restart, a store error), each on its own line so no problem is hidden by the counts.
     */
    fun statusLines(
        st: MeshSyncState,
        devices: List<PairedDevice>,
        restartMessage: String? = null,
        storeError: String? = null,
        resumeLine: String? = null,
        discoveryLine: String? = null,
    ): List<String> {
        val out = mutableListOf(nodeLine(st, devices), messagesLine(st, devices))
        listOfNotNull(resumeLine, discoveryLine, st.nodeMessage, if (st.wakuRunning) st.wakuMessage else null, st.dialMessage, restartMessage, storeError)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { out += it }
        return out
    }
}

/**
 * Phone names (Jef 2026-12-09: "hotspots should get to name themselves, so connectors know").
 *
 * Each phone has a name of its own ("This phone's name" on Connections; by default its model, like "Pixel 8"), sent in
 * its pairing code's `dev` field (the field 0.5.57 added for the model, so 0.5.57/0.5.58 phones read it too). The
 * phone that scans it shows that name, never the hotspot's Wi-Fi name ("AndroidShare_4922", only under Details). A
 * nickname set on this phone for a paired device still wins over the name the other phone sends.
 */
object PhoneName {
    /** The other phone, before anything names it. */
    const val OTHER = "the other phone"

    /** The first of [names] that isn't blank, trimmed, or null. */
    private fun first(vararg names: String?): String? = names.firstNotNullOfOrNull { n -> n?.trim()?.takeIf { it.isNotEmpty() } }

    /** This phone's name for its code: the name chosen on Connections, else its model, cleaned to what a code may carry. */
    fun own(chosen: String?, model: String?): String? = MeshQr.cleanDevice(chosen) ?: MeshQr.cleanDevice(model)

    /** What to call another phone: the nickname set here, else the name it sent, else its model, else "the other phone". */
    fun pick(nickname: String?, sent: String?, model: String? = null): String = first(nickname, sent, model) ?: OTHER

    /**
     * The name for a scanned code. A paired entry's nickname (or LNS claim, which pairing saves as its nickname) wins;
     * then the name in the code (its LNS claim, then its `dev` name: the name the phone chose, or its model), then the
     * name saved when it was paired.
     */
    fun forCode(payload: MeshQr.Payload, paired: List<PairedDevice>): String {
        val d = paired.firstOrNull { it.nodeId == payload.nodeId }
        return pick(first(d?.label, d?.claimedName), first(payload.name, payload.device), d?.deviceName)
    }

    /** "Pixel8's network" (the other phone's hotspot, named by its owner); "the other phone's network". */
    fun network(name: String): String = "$name's network"

    /** The first letter in capitals, for a name that starts a sentence ("The other phone's network"). */
    fun cap(text: String): String = text.replaceFirstChar { it.uppercase() }
}

/**
 * The one "Connect to a phone" flow (Jef 2026-12-09: "make one connect button for all"): both phones show their code
 * and scan the other's, and what the scanned code holds decides what happens. The person never picks between joining
 * a hotspot, pairing and reconnecting.
 */
object ConnectPlan {
    sealed class Step {
        /** The code is this phone's own. */
        object OwnCode : Step()
        /** The code carries the other phone's network (it lets nearby phones connect): join it, then connect. */
        data class JoinNetwork(val wifi: MeshQr.WifiInfo) : Step()
        /** Both phones are on one private network already (the same hotspot, or a private Wi-Fi): connect there. */
        object ConnectHere : Step()
        /** On an ordinary Wi-Fi not marked private: ask once whether it is the person's own, then connect there. */
        object AskWifiPrivate : Step()
        /** Both phones let nearby phones connect: neither can join the other. */
        object BothHosting : Step()
        /** No network the two phones share. */
        object NoNetwork : Step()
    }

    /** Where this phone is now. [joinedSsid]: the other phone's network it is on; [wifiMarkedPrivate]: its Wi-Fi is. */
    data class Here(
        val hosting: Boolean,
        val joinedSsid: String? = null,
        val onWifi: Boolean = false,
        val wifiMarkedPrivate: Boolean = false,
    )

    /** What to do, whether it is a phone paired before (then it just reconnects), and what to call it. */
    data class Plan(val step: Step, val reconnect: Boolean, val name: String)

    fun decide(payload: MeshQr.Payload, myNodeId: String?, paired: List<PairedDevice>, here: Here): Plan {
        val reconnect = paired.any { it.nodeId == payload.nodeId }
        val name = PhoneName.forCode(payload, paired)
        val wifi = payload.wifi
        val step = when {
            myNodeId != null && payload.nodeId == myNodeId -> Step.OwnCode
            wifi != null && here.joinedSsid == wifi.ssid -> Step.ConnectHere     // already on its network: no leave and rejoin
            wifi != null && here.hosting -> Step.BothHosting
            wifi != null -> Step.JoinNetwork(wifi)
            here.hosting || here.joinedSsid != null || (here.onWifi && here.wifiMarkedPrivate) -> Step.ConnectHere
            here.onWifi -> Step.AskWifiPrivate
            else -> Step.NoNetwork
        }
        return Plan(step, reconnect, name)
    }

    /** The line shown as the step starts (or why it can't). */
    fun message(plan: Plan): String = when (val s = plan.step) {
        Step.OwnCode -> "That is this phone's own code. Scan the other phone's instead."
        is Step.JoinNetwork -> "Joining ${PhoneName.network(plan.name)}…"
        Step.ConnectHere -> (if (plan.reconnect) "Reconnecting to " else "Connecting to ") + plan.name + "…"
        Step.AskWifiPrivate -> "Connect over this Wi-Fi?"
        Step.BothHosting -> "Both phones let nearby phones connect, so neither can join the other. Turn \"$LET_NEARBY\" off on " +
            "one of them (in Connections), then scan again."
        Step.NoNetwork -> "The phones don't share a network yet. On the phone in Bridge, turn on \"$LET_NEARBY\" " +
            "(in Connections) and scan its code, or put both phones on your own Wi-Fi."
    }

    /** The question before connecting over an ordinary Wi-Fi (the private-Wi-Fi mark, in the flow). */
    fun askWifiText(ssid: String?): String =
        "Connect over the Wi-Fi " + (if (ssid != null) "\"$ssid\"" else "this phone is on") + "? Only on your own Wi-Fi " +
            "(home or office), not a café's: other people on it could see that the two phones talk."

    /**
     * Connect to a phone's one line about where this phone is. [ownName]: this phone's name; [joinedName]: the phone
     * whose network it is on (never a Wi-Fi name like AndroidShare_4922).
     */
    fun networkLine(
        mode: MeshMode,
        hosting: Boolean,
        ownName: String?,
        joinedName: String?,
        onWifi: Boolean,
        wifiMarkedPrivate: Boolean,
    ): String = when {
        hosting -> "Nearby phones can connect to this one. They see its network as " +
            "\"${PhoneName.network(ownName ?: "this phone")}\"."
        joinedName != null -> "Connected to ${PhoneName.network(joinedName)}."
        onWifi && wifiMarkedPrivate -> "On your own Wi-Fi: phones on it can connect."
        mode == MeshMode.BRIDGE -> "A phone with no Wi-Fi can connect once you turn on \"$LET_NEARBY\" (in Connections)."
        onWifi -> "On a Wi-Fi: connecting asks once whether it is your own."
        else -> "Not on a network yet: scan the code of a phone in Bridge that lets nearby phones connect."
    }

    /** The host side's one switch, under Bridge on Connections. */
    const val LET_NEARBY = "Let nearby phones connect to this one"
}

/**
 * The step line at the top of Connect to a phone: "1 Show your code ✓ · 2 Scan theirs · 3 Connect", updated as each
 * step completes, and one plain sentence of what is left. A phone paired before says Reconnect.
 */
object PairSteps {
    data class State(
        /** This phone's QR code is ready to show (its node's peer id and a local address are known). */
        val codeReady: Boolean,
        /** The other phone's code was scanned and read. */
        val scanned: Boolean,
        /** Connecting to it now. */
        val connecting: Boolean = false,
        /** Connected and saved. */
        val connected: Boolean = false,
        /** The scanned phone was paired before: it reconnects. */
        val reconnect: Boolean = false,
    )

    private const val DONE = " ✓"

    fun line(s: State): String {
        val one = "1 Show your code" + if (s.codeReady) DONE else ""
        val two = "2 Scan theirs" + if (s.scanned || s.connected) DONE else ""
        val three = when {
            s.connected -> (if (s.reconnect) "3 Reconnected" else "3 Connected") + DONE
            s.connecting -> if (s.reconnect) "3 Reconnecting…" else "3 Connecting…"
            else -> "3 Connect"
        }
        return "$one · $two · $three"
    }

    /** What is left, in one sentence (also what TalkBack reads for the step line). */
    fun next(s: State): String = when {
        s.connected -> "Done. You can leave this screen."
        s.connecting -> "Connecting to the other phone…"
        !s.codeReady && !s.scanned -> "Scan the other phone's code. Yours shows here once this phone is on a network " +
            "the other can reach (its network, or your own Wi-Fi)."
        !s.codeReady -> "Waiting for this phone's code: the node needs to be running."
        !s.scanned -> "Let the other phone scan your code, then scan theirs."
        else -> "Connect to the other phone."
    }
}
