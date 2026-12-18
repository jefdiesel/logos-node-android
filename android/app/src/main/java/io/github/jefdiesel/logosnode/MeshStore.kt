package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Private files for local mesh settings and paired devices (files/mesh/).
 * Plain Kotlin + org.json only, so it is unit-tested on the JVM.
 */
class MeshFiles(val dir: File) {
    val modeFile = File(dir, "mode.txt")
    val pairedFile = File(dir, "paired-devices.json")
    /** Which paired devices are connected now, for the wallet's Settings line (MeshLive; written by the node's process). */
    val liveFile = File(dir, "live.json")
    /** What to pick up again after the app restarts (MeshResumeStore). */
    val resumeFile = File(dir, "resume.json")
    /** This phone's name, chosen on Connections ([PhoneName]); none: its model. */
    val phoneNameFile = File(dir, "phone-name.txt")

    /** The chosen name (cleaned as a pairing code carries it), or null when none was chosen. */
    fun readPhoneName(): String? = try {
        if (phoneNameFile.isFile) MeshQr.cleanDevice(phoneNameFile.readText()) else null
    } catch (_: Exception) {
        null
    }

    /** Saves the chosen name, cleaned; blank (or nothing left after cleaning) goes back to the model. Returns what was saved. */
    fun writePhoneName(raw: String?): String? {
        val clean = MeshQr.cleanDevice(raw)
        if (clean == null) phoneNameFile.delete() else AtomicFiles.writePrivate(phoneNameFile, clean + "\n")
        return clean
    }

    /** This phone's name as its code sends it: the chosen one, else [model]. */
    fun phoneName(model: String?): String? = PhoneName.own(readPhoneName(), model)

    fun mkdirs() {
        dir.mkdirs()
    }

    fun readMode(): MeshMode = try {
        MeshMode.parse(modeFile.readText()) ?: MeshMode.DEFAULT
    } catch (_: Exception) {
        MeshMode.DEFAULT
    }

    fun writeMode(mode: MeshMode) {
        mkdirs()
        AtomicFiles.writePrivate(modeFile, mode.key + "\n")
    }
}

/** Writes files atomically (unique temp file per write, 0600, fsync, atomic rename). */
object AtomicFiles {
    private val seq = AtomicLong(0)

    fun writePrivate(file: File, text: String) {
        file.parentFile?.mkdirs()
        val unique = "${System.nanoTime()}-${seq.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}"
        val tmp = File(file.parentFile, "${file.name}.$unique.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                try {
                    Files.setPosixFilePermissions(
                        tmp.toPath(),
                        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    )
                } catch (_: Exception) {
                    tmp.setReadable(false, false); tmp.setReadable(true, true)
                    tmp.setWritable(false, false); tmp.setWritable(true, true)
                }
                fos.write(text.toByteArray(Charsets.UTF_8))
                fos.flush()
                try { fos.fd.sync() } catch (_: Exception) {}
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                if (!tmp.renameTo(file)) {
                    throw IllegalStateException("Couldn't save ${file.name}")
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }
}

/**
 * One paired device, keyed by its two peer ids ([nodeId] and [wakuId]), never by a MAC address.
 */
data class PairedDevice(
    val nodeId: String,
    val wakuId: String? = null,
    val label: String = "",
    val claimedName: String? = null,
    val nodeAddrs: List<String> = emptyList(),
    val wakuAddrs: List<String> = emptyList(),
    val pairedAtMs: Long = 0L,
    val lastSeenMs: Long? = null,
    val nameStatus: NameCheck.Status = if (claimedName != null) NameCheck.Status.NOT_CHECKED else NameCheck.Status.NONE,
    val wakuVerified: Boolean = false,
    /**
     * The name the phone sent in its pairing code (`dev`): the name its owner chose, else its model ("Pixel 8").
     * Sent since 0.5.57 (the model only, until the name setting came).
     */
    val deviceName: String? = null,
    /** Fresh addresses discovered on the current local network (kept apart from the QR addresses). */
    val currentNodeAddrs: List<String> = emptyList(),
    val currentWakuAddrs: List<String> = emptyList(),
    val currentSeenMs: Long? = null,
) {
    /** Keyed by the two peer ids, never a MAC address. */
    val key: String get() = keyOf(nodeId, wakuId)

    /** Waku peer id eligible for allowed-peers: any valid base58 id of a paired device. */
    val allowedWakuId: String?
        get() = wakuId?.trim()?.takeIf { MeshQr.isValidBase58PeerId(it) }

    /** Short peer-id summary for the Paired devices list; unverified Waku ids show "(not checked)". */
    fun peerSummary(): String = buildString {
        append("Node: ${MeshConnectionCheck.shortId(nodeId)}")
        if (!wakuId.isNullOrBlank()) {
            append("  ·  Messaging: ${MeshConnectionCheck.shortId(wakuId)}")
            if (!wakuVerified) append(" (not checked)")
        }
    }

    /** Its nickname if it has one, else its LNS name claim, else its phone model, else "Unnamed phone". No peer ids. */
    fun shortName(): String = label.trim().ifEmpty { claimedName?.trim().orEmpty() }
        .ifEmpty { deviceName?.trim().orEmpty() }.ifEmpty { "Unnamed phone" }

    /** Display title: claimed names always show "(not checked yet)" until verified online. */
    fun displayLabel(): String {
        val base = shortName()
        val claimed = claimedName?.trim()?.takeIf { it.isNotEmpty() } ?: return base
        return when (nameStatus) {
            NameCheck.Status.VERIFIED -> base
            NameCheck.Status.MISMATCH ->
                if (base == claimed) "$base (name does not match)" else "$base ($claimed, name does not match)"
            NameCheck.Status.NOT_CHECKED ->
                if (base == claimed) "$base (not checked yet)" else "$base ($claimed, not checked yet)"
            NameCheck.Status.NONE -> base
        }
    }

    companion object {
        fun keyOf(nodeId: String, wakuId: String?): String = "$nodeId|${wakuId.orEmpty()}"

        /** Builds a device from a scanned pairing QR with [wakuVerified] = false until seen connected. */
        fun fromQr(
            payload: MeshQr.Payload,
            pairedAtMs: Long = 0L,
            lastSeenMs: Long? = null,
            nameStatus: NameCheck.Status = if (payload.name != null) NameCheck.Status.NOT_CHECKED else NameCheck.Status.NONE,
        ): PairedDevice = PairedDevice(
            nodeId = payload.nodeId,
            wakuId = payload.wakuId?.trim()?.takeIf { MeshQr.isValidBase58PeerId(it) },
            label = payload.name ?: "",
            claimedName = payload.name,
            nodeAddrs = payload.nodeAddrs,
            wakuAddrs = payload.wakuAddrs,
            pairedAtMs = pairedAtMs,
            lastSeenMs = lastSeenMs,
            nameStatus = nameStatus,
            wakuVerified = false,
            deviceName = payload.device?.let { MeshQr.cleanDevice(it) },
        )
    }
}

/**
 * Atomic JSON store for paired devices.
 * Handles missing or corrupt files safely without crashing.
 */
class PairedDeviceStore(private val file: File) {
    @Volatile var lastError: String? = null
        private set

    @Synchronized
    fun list(): List<PairedDevice> {
        if (!file.exists()) {
            lastError = null
            return emptyList()
        }
        return try {
            val raw = file.readText()
            val root = JSONObject(raw)
            val arr = root.opt("devices") as? JSONArray
                ?: throw IllegalArgumentException("Missing devices list")
            val out = ArrayList<PairedDevice>(arr.length())
            val seenKeys = HashSet<String>()
            for (i in 0 until arr.length()) {
                val o = arr.opt(i) as? JSONObject ?: continue
                val d = fromJson(o) ?: continue
                if (seenKeys.add(d.key)) out += d
            }
            lastError = null
            out
        } catch (_: Exception) {
            lastError = "Paired devices file could not be read."
            emptyList()
        }
    }

    @Synchronized
    fun addOrUpdate(device: PairedDevice): List<PairedDevice> {
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.key == device.key || it.nodeId == device.nodeId }
        if (idx >= 0) {
            val old = current[idx]
            val keptLabel = old.label.ifBlank { device.label }
            val nextWakuId = device.wakuId ?: old.wakuId
            val nextWakuVerified = when {
                nextWakuId == null || !MeshQr.isValidBase58PeerId(nextWakuId) -> false
                device.wakuId != null -> device.wakuVerified || (device.wakuId == old.wakuId && old.wakuVerified)
                else -> old.wakuVerified
            }
            val nextNodeAddrs = device.nodeAddrs.ifEmpty { old.nodeAddrs }
            val nextWakuAddrs = device.wakuAddrs.ifEmpty { old.wakuAddrs }
            val qrChanged = nextNodeAddrs != old.nodeAddrs || nextWakuAddrs != old.wakuAddrs
            val keepOldCurrent = device.currentSeenMs == null && !qrChanged
            current[idx] = device.copy(
                label = keptLabel,
                wakuId = nextWakuId,
                nodeAddrs = nextNodeAddrs,
                wakuAddrs = nextWakuAddrs,
                pairedAtMs = if (old.pairedAtMs > 0L) old.pairedAtMs else device.pairedAtMs,
                lastSeenMs = device.lastSeenMs ?: old.lastSeenMs,
                wakuVerified = nextWakuVerified,
                deviceName = device.deviceName ?: old.deviceName,
                currentNodeAddrs = if (keepOldCurrent) old.currentNodeAddrs else device.currentNodeAddrs,
                currentWakuAddrs = if (keepOldCurrent) old.currentWakuAddrs else device.currentWakuAddrs,
                currentSeenMs = if (keepOldCurrent) old.currentSeenMs else device.currentSeenMs,
            )
        } else {
            val cleanVerified = device.wakuVerified && device.wakuId != null && MeshQr.isValidBase58PeerId(device.wakuId)
            current += device.copy(wakuVerified = cleanVerified)
        }
        save(current)
        return current
    }

    @Synchronized
    fun rename(nodeId: String, wakuId: String?, newLabel: String): Boolean {
        val cleaned = LnsUrl.cleanDisplayText(newLabel, 64)
        val current = list().toMutableList()
        val key = PairedDevice.keyOf(nodeId, wakuId)
        val idx = current.indexOfFirst { it.key == key }
        if (idx < 0) return false
        current[idx] = current[idx].copy(label = cleaned)
        save(current)
        return true
    }

    @Synchronized
    fun remove(nodeId: String, wakuId: String?): Boolean {
        val current = list().toMutableList()
        val key = PairedDevice.keyOf(nodeId, wakuId)
        val removed = current.removeAll { it.key == key }
        if (!removed) return false
        save(current)
        return true
    }

    @Synchronized
    fun markSeen(connectedNodeIds: Set<String>, connectedWakuIds: Set<String>, nowMs: Long): List<PairedDevice> {
        if (connectedNodeIds.isEmpty() && connectedWakuIds.isEmpty()) return list()
        val current = list().toMutableList()
        var changed = false
        for (i in current.indices) {
            val d = current[i]
            val wakuConnected = d.wakuId != null && d.wakuId in connectedWakuIds && MeshQr.isValidBase58PeerId(d.wakuId)
            val seen = d.nodeId in connectedNodeIds || wakuConnected
            if (seen) {
                val newlyVerified = wakuConnected && !d.wakuVerified
                val prev = d.lastSeenMs ?: 0L
                if (newlyVerified || nowMs - prev >= 30_000L) {
                    current[i] = d.copy(
                        lastSeenMs = nowMs,
                        wakuVerified = d.wakuVerified || wakuConnected,
                    )
                    changed = true
                }
            }
        }
        if (changed) save(current)
        return current
    }

    data class CurrentAddrUpdate(val device: PairedDevice, val changed: Boolean)

    /**
     * Saves fresh local-network addresses discovered for a paired device, keeping its QR addresses intact.
     * Matches by [nodeId] first, else [wakuId]. Returns null if not paired or no valid addresses are given.
     */
    @Synchronized
    fun updateCurrentAddrs(
        nodeId: String,
        wakuId: String? = null,
        currentNodeAddrs: List<String>,
        currentWakuAddrs: List<String>,
        seenMs: Long,
    ): CurrentAddrUpdate? {
        val cleanNode = currentNodeAddrs.map { it.trim() }.filter { MeshQr.isValidMultiaddr(it) }.distinct()
        val cleanWaku = currentWakuAddrs.map { it.trim() }.filter { MeshQr.isValidMultiaddr(it) }.distinct()
        if (cleanNode.isEmpty() && cleanWaku.isEmpty()) return null
        val current = list().toMutableList()
        val idx = current.indexOfFirst { it.nodeId == nodeId }.takeIf { it >= 0 }
            ?: wakuId?.let { w -> current.indexOfFirst { it.allowedWakuId == w } }?.takeIf { it >= 0 }
            ?: return null
        val old = current[idx]
        val addrsChanged = cleanNode != old.currentNodeAddrs || cleanWaku != old.currentWakuAddrs
        val prevSeen = old.currentSeenMs
        val updated = old.copy(
            currentNodeAddrs = cleanNode,
            currentWakuAddrs = cleanWaku,
            currentSeenMs = seenMs,
        )
        if (addrsChanged || prevSeen == null || seenMs - prevSeen >= 60_000L) {
            current[idx] = updated
            save(current)
        }
        return CurrentAddrUpdate(device = updated, changed = addrsChanged || prevSeen == null)
    }

    private fun save(devices: List<PairedDevice>) {
        val arr = JSONArray()
        for (d in devices) arr.put(toJson(d))
        val root = JSONObject().put("v", 1).put("devices", arr)
        AtomicFiles.writePrivate(file, root.toString(2) + "\n")
        lastError = null
    }

    private fun toJson(d: PairedDevice): JSONObject = JSONObject().apply {
        put("node", d.nodeId)
        if (!d.wakuId.isNullOrBlank()) {
            put("waku", d.wakuId)
            put("waku_verified", d.wakuVerified)
        }
        put("label", d.label)
        if (!d.claimedName.isNullOrBlank()) put("claimed_name", d.claimedName)
        put("node_addrs", JSONArray(d.nodeAddrs))
        put("waku_addrs", JSONArray(d.wakuAddrs))
        put("paired_at", d.pairedAtMs)
        d.lastSeenMs?.let { put("last_seen", it) }
        put("name_status", d.nameStatus.key)
        d.deviceName?.let { put("device", it) }
        if (d.currentNodeAddrs.isNotEmpty()) put("current_node_addrs", JSONArray(d.currentNodeAddrs))
        if (d.currentWakuAddrs.isNotEmpty()) put("current_waku_addrs", JSONArray(d.currentWakuAddrs))
        d.currentSeenMs?.takeIf { it > 0L }?.let { put("current_seen", it) }
    }

    private fun fromJson(o: JSONObject): PairedDevice? {
        val nodeId = (o.opt("node") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val wakuId = (o.opt("waku") as? String)?.trim()?.takeIf { MeshQr.isValidBase58PeerId(it) }
        val wakuVerified = wakuId != null && o.optBoolean("waku_verified", false)
        val label = (o.opt("label") as? String)?.let { LnsUrl.cleanDisplayText(it, 64) } ?: ""
        val claimedName = (o.opt("claimed_name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val nodeAddrs = readStringArray(o.opt("node_addrs"))
        val wakuAddrs = readStringArray(o.opt("waku_addrs"))
        val pairedAt = o.optLong("paired_at", 0L)
        val lastSeen = if (o.has("last_seen") && !o.isNull("last_seen")) o.optLong("last_seen", 0L).takeIf { it > 0L } else null
        val defaultStatus = if (claimedName != null) NameCheck.Status.NOT_CHECKED else NameCheck.Status.NONE
        val status = if (o.has("name_status")) NameCheck.Status.parse(o.opt("name_status") as? String) else defaultStatus
        val currentNodeAddrs = readStringArray(o.opt("current_node_addrs")).filter { MeshQr.isValidMultiaddr(it) }
        val currentWakuAddrs = readStringArray(o.opt("current_waku_addrs")).filter { MeshQr.isValidMultiaddr(it) }
        val currentSeen = if (o.has("current_seen") && !o.isNull("current_seen")) {
            o.optLong("current_seen", 0L).takeIf { it > 0L }
        } else null
        return PairedDevice(
            nodeId = nodeId,
            wakuId = wakuId,
            label = label,
            claimedName = claimedName,
            nodeAddrs = nodeAddrs,
            wakuAddrs = wakuAddrs,
            pairedAtMs = pairedAt,
            lastSeenMs = lastSeen,
            nameStatus = status,
            wakuVerified = wakuVerified,
            deviceName = (o.opt("device") as? String)?.let { MeshQr.cleanDevice(it) },
            currentNodeAddrs = currentNodeAddrs,
            currentWakuAddrs = currentWakuAddrs,
            currentSeenMs = currentSeen,
        )
    }

    private fun readStringArray(raw: Any?): List<String> {
        val arr = raw as? JSONArray ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = (arr.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            if (s != null) out += s
        }
        return out
    }
}

/**
 * Which paired devices are connected now, for the wallet's Settings > Connections line. The node's process writes
 * files/mesh/live.json after each mesh sync or refresh ({"at", "node": [...], "waku": [...]}, paired peer ids only); the
 * wallet's process reads it and names the devices with their current nicknames. Older than [FRESH_MS]: not known.
 */
object MeshLive {
    const val FRESH_MS = 3L * 60_000L

    data class Snapshot(val nodeIds: Set<String>, val wakuIds: Set<String>, val atMs: Long)

    fun toJson(st: MeshSyncState, devices: List<PairedDevice>, nowMs: Long): String {
        val node = devices.map { it.nodeId }.filter { it in st.connectedNodePeers }
        val waku = devices.mapNotNull { it.allowedWakuId }.filter { st.wakuRunning && it in st.connectedWakuPeers }
        return JSONObject().put("at", nowMs).put("node", JSONArray(node)).put("waku", JSONArray(waku)).toString()
    }

    fun parse(text: String, nowMs: Long): Snapshot? = try {
        val o = JSONObject(text)
        val at = o.optLong("at", 0L)
        if (at <= 0L || nowMs - at > FRESH_MS || at - nowMs > FRESH_MS) null
        else {
            fun ids(k: String): Set<String> {
                val a = o.optJSONArray(k) ?: return emptySet()
                return (0 until a.length()).mapNotNull { a.opt(it) as? String }.toSet()
            }
            Snapshot(ids("node"), ids("waku"), at)
        }
    } catch (_: Exception) {
        null
    }

    fun read(file: File, nowMs: Long): Snapshot? = try {
        if (file.isFile) parse(file.readText(), nowMs) else null
    } catch (_: Exception) {
        null
    }

    /** Writes it only when the connected set changed or the last write is getting old (no write per 3 s refresh). */
    fun write(file: File, st: MeshSyncState, devices: List<PairedDevice>, nowMs: Long) {
        try {
            val prev = read(file, nowMs)
            val next = toJson(st, devices, nowMs)
            val nextSnap = parse(next, nowMs)
            if (prev != null && nextSnap != null && prev.nodeIds == nextSnap.nodeIds && prev.wakuIds == nextSnap.wakuIds &&
                nowMs - prev.atMs < FRESH_MS / 2) return
            AtomicFiles.writePrivate(file, next)
        } catch (_: Exception) {
        }
    }
}

