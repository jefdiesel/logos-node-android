package io.github.jefdiesel.logosnode

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File

/**
 * The blockchain node starts by itself again when the person had it running: after the app is updated (Android
 * stops the app's service for an install), after the phone restarts, and when the app is opened and the node isn't
 * running (it was stopped from Android's settings, say). Never on a fresh install: a node with no database syncs from
 * the chain's first block, which a phone can't finish, so the first start stays a press on the Node screen (after a
 * snapshot import).
 *
 * What the person chose is kept in `files/node/node-wanted.txt` ("on" after Start, "off" after Stop), a file rather
 * than SharedPreferences because the wallet's own process reads it too. A phone updated from a build without that
 * file counts as "on" when the node has a database (it has run here before).
 *
 * The messaging node, when its switch is on, comes back at the same moments, also without the blockchain node: chats and
 * a connected computer need only that one.
 */
object AutoStart {
    const val ON = "on"
    const val OFF = "off"
    const val EXTRA_AUTO = "auto"           // ACTION_START's extra: why it was started by itself (for the log)

    /** `record`: the file's text, null when there is none. `stateDir`: the node's database folder. */
    fun shouldStart(record: String?, stateDir: File): Boolean = when (record?.trim()) {
        OFF -> false
        ON -> true
        else -> hasNodeData(stateDir)
    }

    enum class Start { NODE, MESSAGING, NOTHING }

    /** What starts by itself. The node's start takes the messaging node with it, when its switch is on. */
    fun whatStarts(record: String?, stateDir: File, messagingOn: Boolean): Start = when {
        shouldStart(record, stateDir) -> Start.NODE
        messagingOn -> Start.MESSAGING
        else -> Start.NOTHING
    }

    fun hasNodeData(stateDir: File): Boolean = stateDir.isDirectory && (stateDir.list()?.isNotEmpty() == true)

    fun read(file: File): String? = try {
        if (file.isFile) file.readText().take(16) else null
    } catch (_: Exception) {
        null
    }

    /** Start pressed: "on"; Stop pressed: "off". Written whole (temp file, then rename). */
    fun record(file: File, on: Boolean) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(if (on) ON else OFF)
            if (!tmp.renameTo(file)) {
                file.writeText(if (on) ON else OFF)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    /** Starts the node service if the person had the node or the messaging node running; `why` goes to the node's log. */
    fun startIfWanted(context: Context, why: String): Boolean {
        val files = NodeFiles(context)
        val messagingOn = NodeService.messagingPrefs(context).getBoolean("enabled", false)
        val action = when (whatStarts(read(files.wanted), files.state, messagingOn)) {
            Start.NODE -> NodeService.ACTION_START
            Start.MESSAGING -> NodeService.ACTION_MESSAGING
            Start.NOTHING -> return false
        }
        return try {
            context.startForegroundService(Intent(context, NodeService::class.java).setAction(action).putExtra(EXTRA_AUTO, why))
            true
        } catch (_: Exception) {
            false               // not allowed from here (a background start Android refuses): the Node screen's Start
        }
    }
}

/** After an app update and after the phone starts: the node and the messaging node again, if they were on (AutoStart). */
class AutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val why = when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> "app updated"
            Intent.ACTION_BOOT_COMPLETED -> "phone started"
            else -> return
        }
        AutoStart.startIfWanted(context, why)
    }
}
