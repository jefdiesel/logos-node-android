package io.github.jefdiesel.logosnode

import org.json.JSONObject
import java.io.File

/**
 * Picking the local mesh up again after the app's process restarts (an update, a crash, the phone restarting), in
 * Mesh only or Bridge. Plain Kotlin, so the decisions run in JVM tests (MeshResumeTest); NodeService.MeshRuntime does
 * what they say.
 *
 * What Android allows (checked 2026-12-09 against the SDK 36 stubs and the developer reference):
 * - A LocalOnlyHotspot gets a new name and password from Android each time it starts. An app can't choose them on
 *   Android 13 (the Pixel 4a): the call that takes a configuration is a system API there. Android 16's SDK
 *   (36, the Pixel 8) makes startLocalOnlyHotspotWithConfiguration public, but its public SoftApConfiguration.Builder
 *   only has build() and setChannels() (checked again 2026-12-09 in platforms/android-36: the stubs and
 *   data/api-versions.xml), and AOSP main's public Wi-Fi API (packages/modules/Wifi framework/api/current.txt) still
 *   has only those: setWifiSsid and setPassphrase are system APIs. developer.android.com's page lists them as public,
 *   but no SDK the app can build with has them. If one ever does: compileSdk above 36, and always a passphrase (the
 *   Builder's default is an open network). So the phones show the host's own name (PhoneName, sent in the code),
 *   never the Wi-Fi name.
 * - So after the HOST restarts, its network comes back (this phone starts it again by itself) with new details, and
 *   the other phone has to scan the new code once. Nothing can carry the new password to it without a scan: the only
 *   channel between paired phones off the hotspot is the messaging network, and the app has no end-to-end channel
 *   there for a Wi-Fi password (sending it in the clear would publish it).
 * - After the JOINER restarts while the host kept running, the host's hotspot still has the same name and password,
 *   so the joiner joins it again by itself from the saved details. That case resumes fully.
 *
 * The record is kept in files/mesh/resume.json (0600, app-private): the role, the other phone's name, and for a joiner
 * the hotspot's name and password (needed to join it again). It is never logged. It is removed when the person stops
 * or leaves the other phone's network, turns "Let nearby phones connect to this one" off, stops the node, or chooses Online, and after the 30-minute idle release.
 */
data class MeshResumeRecord(
    val role: Role,
    /** The other phone's display name (its nickname, else the name it sent), for the one line on screen; "" if none yet. */
    val peer: String,
    /** Joiner: the host's hotspot, to join again. Null for a host. */
    val wifi: MeshQr.WifiInfo? = null,
    val atMs: Long = 0L,
    /** Joiner: joining the saved hotspot failed (its host restarted with a new name): a new scan is needed. */
    val needsScan: Boolean = false,
    /** Host: the hotspot was started again after a restart with new details; the other phone has to scan them. */
    val restarted: Boolean = false,
    /** The other phone's blockchain peer id, to show its current nickname ([MeshResumePlan.named]). */
    val peerNode: String? = null,
) {
    enum class Role(val key: String) {
        HOST("host"), JOINER("joiner");

        companion object {
            fun parse(key: String?): Role? = entries.firstOrNull { it.key == key }
        }
    }

    fun toJson(): String = JSONObject().apply {
        put("v", 1)
        put("role", role.key)
        put("peer", peer)
        wifi?.let { put("ssid", it.ssid); put("pass", it.pass) }
        put("at", atMs)
        if (needsScan) put("needs_scan", true)
        if (restarted) put("restarted", true)
        peerNode?.let { put("node", it) }
    }.toString()

    companion object {
        fun fromJson(text: String): MeshResumeRecord? = try {
            val o = JSONObject(text)
            val role = Role.parse(o.opt("role") as? String)
            val peer = (o.opt("peer") as? String)?.let { LnsUrl.cleanDisplayText(it, 64) }.orEmpty()
            val ssid = o.opt("ssid") as? String
            val pass = o.opt("pass") as? String
            val wifi = if (ssid != null && pass != null && MeshQr.isValidSsid(ssid) && MeshQr.isValidWifiPass(pass)) MeshQr.WifiInfo(ssid, pass) else null
            when {
                role == null -> null
                role == Role.JOINER && wifi == null -> null       // a joiner record is useless without the hotspot
                else -> MeshResumeRecord(
                    role = role,
                    peer = peer,
                    wifi = if (role == Role.JOINER) wifi else null,
                    atMs = o.optLong("at", 0L),
                    needsScan = o.optBoolean("needs_scan", false),
                    restarted = o.optBoolean("restarted", false),
                    peerNode = (o.opt("node") as? String)?.trim()?.takeIf { MeshQr.isValidPeerId(it) },
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}

/** files/mesh/resume.json: read, written atomically (0600), removed. A bad file reads as none. */
class MeshResumeStore(private val file: File) {
    @Synchronized
    fun read(): MeshResumeRecord? = try {
        if (file.isFile) MeshResumeRecord.fromJson(file.readText()) else null
    } catch (_: Exception) {
        null
    }

    @Synchronized
    fun write(record: MeshResumeRecord) {
        AtomicFiles.writePrivate(file, record.toJson())
    }

    @Synchronized
    fun clear() {
        file.delete()
    }
}

/** What to do with a resume record now, and the one line to show about it. */
object MeshResumePlan {
    sealed class Action {
        object None : Action()
        object StartHotspot : Action()
        data class Join(val wifi: MeshQr.WifiInfo) : Action()
        /** The record no longer applies (Online): remove it. */
        object Forget : Action()
    }

    /**
     * Called when the node's service starts in a new process and again whenever the app or Connections comes to the
     * front (Android may refuse a hotspot or a join from the background, so a refused start is tried again then).
     * [inFlight]: a start or join from an earlier call hasn't answered yet.
     */
    fun decide(
        mode: MeshMode,
        record: MeshResumeRecord?,
        hosting: Boolean,
        joined: Boolean,
        hasHotspotPermission: Boolean,
        inFlight: Boolean,
    ): Action = when {
        record == null -> Action.None
        !mode.dialsMesh -> Action.Forget
        inFlight -> Action.None
        record.role == MeshResumeRecord.Role.HOST ->
            if (hosting || !hasHotspotPermission) Action.None else Action.StartHotspot
        else -> {
            val wifi = record.wifi
            if (joined || hosting || record.needsScan || wifi == null) Action.None else Action.Join(wifi)
        }
    }

    /**
     * The one plain line about what is left, or null when nothing is. [peerConnected]: the paired phone is connected
     * now (then nothing is left). [startFailed]: the last automatic hotspot start was refused.
     */
    fun line(
        record: MeshResumeRecord?,
        mode: MeshMode,
        hosting: Boolean,
        joined: Boolean,
        peerConnected: Boolean,
        hasHotspotPermission: Boolean = true,
        startFailed: Boolean = false,
        inFlight: Boolean = false,
    ): String? {
        if (record == null || !mode.dialsMesh || peerConnected) return null
        val who = record.peer.ifBlank { "the other phone" }
        val whose = if (record.peer.isBlank()) "the other phone's" else "${record.peer}'s"
        return when (record.role) {
            MeshResumeRecord.Role.HOST -> when {
                // turned on with no phone connected through it yet: nobody to name, nothing to rescan
                hosting && record.restarted && record.peer.isNotBlank() -> "Nearby phones can connect again, with a new code. Let $who scan it to reconnect."
                hosting -> null
                !hasHotspotPermission -> (if (record.peer.isBlank()) "To let nearby phones connect again" else "To reconnect $who") +
                    ", turn on \"${ConnectPlan.LET_NEARBY}\"."
                startFailed -> "Couldn't let nearby phones connect again by itself. Turn \"${ConnectPlan.LET_NEARBY}\" on again."
                inFlight -> "Letting nearby phones connect again…"
                else -> null
            }
            MeshResumeRecord.Role.JOINER -> when {
                record.needsScan -> "Scan $whose new code to reconnect (Connect to a phone)."
                joined -> null
                inFlight -> "Joining ${PhoneName.network(who)} again…"
                else -> null
            }
        }
    }

    /** After a join of the saved hotspot failed: the host must have restarted with a new name, so a scan is needed. */
    fun afterJoinFailed(record: MeshResumeRecord): MeshResumeRecord =
        if (record.role == MeshResumeRecord.Role.JOINER) record.copy(needsScan = true) else record

    /** After the hotspot was started again by itself: new details, which the other phone has to scan. */
    fun afterHotspotRestarted(record: MeshResumeRecord, nowMs: Long): MeshResumeRecord =
        if (record.role == MeshResumeRecord.Role.HOST) record.copy(restarted = true, atMs = nowMs) else record

    /**
     * A connection that kept a network (Connect to a phone → adoptPairingNetwork), or "Let nearby phones connect to this
     * one" turned on ([hosted], [peer] "" until a phone connects): what to remember for a restart.
     */
    fun afterPairing(hosted: Boolean, joinedWifi: MeshQr.WifiInfo?, peer: String, nowMs: Long, peerNode: String? = null): MeshResumeRecord? = when {
        hosted -> MeshResumeRecord(MeshResumeRecord.Role.HOST, peer, null, nowMs, peerNode = peerNode)
        joinedWifi != null -> MeshResumeRecord(MeshResumeRecord.Role.JOINER, peer, joinedWifi, nowMs, peerNode = peerNode)
        else -> null
    }

    /** The record with the other phone's name as it is now (its nickname may have changed since pairing). */
    fun named(record: MeshResumeRecord, devices: List<PairedDevice>): MeshResumeRecord {
        val d = record.peerNode?.let { n -> devices.firstOrNull { it.nodeId == n } } ?: return record
        return record.copy(peer = d.shortName())
    }
}

/**
 * Which mode-specific cards Connections shows (Jef 2026-12-09: "hotspot should only be under Bridge"; "make one connect
 * button for all"). Connecting is always the one "Connect to a phone" button; these cards only show where this phone is.
 */
object MeshCards {
    data class Visible(
        /** "Let nearby phones connect to this one": the switch under Bridge, and whenever it is on (so it can be turned off). */
        val hostCard: Boolean,
        /** "Connected to Pixel8's network", with Leave: only while this phone is on another's network. */
        val joinCard: Boolean,
        /** "This Wi-Fi is private": only in a mesh mode, on an ordinary Wi-Fi (not a phone's network). */
        val privateWifi: Boolean,
    )

    fun visible(mode: MeshMode, hosting: Boolean, joined: Boolean, onWifi: Boolean): Visible = when (mode) {
        // Online: nothing local, apart from turning off or leaving a network still up from before
        MeshMode.ONLINE -> Visible(hostCard = hosting, joinCard = joined, privateWifi = false)
        // Bridge: this phone is the one with the internet, so nearby phones connect to it
        MeshMode.BRIDGE -> Visible(hostCard = true, joinCard = joined, privateWifi = onWifi && !hosting && !joined)
        // Mesh only: it connects to others; the switch shows only while still on from before (so it can be turned off)
        MeshMode.MESH_ONLY -> Visible(hostCard = hosting, joinCard = joined, privateWifi = onWifi && !hosting && !joined)
    }
}
