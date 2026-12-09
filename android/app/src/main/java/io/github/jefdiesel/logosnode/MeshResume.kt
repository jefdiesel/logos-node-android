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
 *   only sets channels; setting a name and password is only in newer SDKs than this app builds with.
 * - So after the HOST restarts, its hotspot comes back (this phone starts it again by itself) with new details, and
 *   the other phone has to scan the new code once. Nothing can carry the new password to it without a scan: the only
 *   channel between paired phones off the hotspot is the messaging network, and the app has no end-to-end channel
 *   there for a Wi-Fi password (sending it in the clear would publish it).
 * - After the JOINER restarts while the host kept running, the host's hotspot still has the same name and password,
 *   so the joiner joins it again by itself from the saved details. That case resumes fully.
 *
 * The record is kept in files/mesh/resume.json (0600, app-private): the role, the other phone's name, and for a joiner
 * the hotspot's name and password (needed to join it again). It is never logged. It is removed when the person stops
 * or leaves the hotspot, stops the node, or chooses Online, and after the 30-minute idle release.
 */
data class MeshResumeRecord(
    val role: Role,
    /** The other phone's display name (its nickname, else its device name), for the one line on screen. */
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
                hosting && record.restarted -> "Hotspot started again with a new code. Let $who scan it to reconnect."
                hosting -> null
                !hasHotspotPermission -> "To reconnect $who, open Pair a new device and start the hotspot."
                startFailed -> "Couldn't start the hotspot again by itself. Open Pair a new device and start it."
                inFlight -> "Starting the hotspot again…"
                else -> null
            }
            MeshResumeRecord.Role.JOINER -> when {
                record.needsScan -> "Scan $whose new code to reconnect."
                joined -> null
                inFlight -> "Joining $whose hotspot again…"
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

    /** A pairing that kept its hotspot (MeshPairActivity → adoptPairingNetwork): what to remember for a restart. */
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

/** Which mode-specific parts Connections and Pair a device show (Jef 2026-12-09: "hotspot should only be under Bridge"). */
object MeshCards {
    data class Visible(
        /** The hotspot card (this phone hosts one). Its Start button only in Bridge; Stop whenever it is hosting. */
        val hostCard: Boolean,
        /** "Host a hotspot" / "Start private hotspot": Bridge only. */
        val hostStart: Boolean,
        /** The join card: the paired phone's hotspot and whether this phone is on it. */
        val joinCard: Boolean,
        /** "This Wi-Fi is private": only in a mesh mode, on an ordinary Wi-Fi (not a hotspot). */
        val privateWifi: Boolean,
    )

    fun visible(mode: MeshMode, hosting: Boolean, joined: Boolean, onWifi: Boolean): Visible = when (mode) {
        // Online: nothing local, apart from a Stop/Leave for a hotspot still up from before (so it can be closed)
        MeshMode.ONLINE -> Visible(hostCard = hosting, hostStart = false, joinCard = joined, privateWifi = false)
        // Bridge: this phone is the one with the internet, so it hosts; it can still be on another's hotspot
        MeshMode.BRIDGE -> Visible(hostCard = true, hostStart = true, joinCard = joined, privateWifi = onWifi && !hosting && !joined)
        // Mesh only: the join side. Hosting still works (Stop shows while it hosts) but starting one is under Bridge.
        MeshMode.MESH_ONLY -> Visible(hostCard = hosting, hostStart = false, joinCard = true, privateWifi = onWifi && !hosting && !joined)
    }
}
