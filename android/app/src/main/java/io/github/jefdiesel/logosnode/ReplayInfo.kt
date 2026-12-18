package io.github.jefdiesel.logosnode

/**
 * The start-up of the node, from its own log lines, for the Node screen: which replay the patched node
 * chose and why (its own reason text), how many stored blocks it replayed fast and how many in full,
 * and when it was Following. Plain string handling, no regular expressions.
 */
object ReplayInfo {
    /** A line for the screen if `line` is one of the start-up milestones, else null. `ms`: since the start. */
    fun fromLine(line: String, ms: Long): String? {
        val at = String.format(java.util.Locale.US, "at +%.1f s", ms / 1000.0)
        return when {
            line.contains("replay mode chosen: ") -> {
                // the node's own reason, without the structured fields after it
                var reason = line.substringAfter("replay mode chosen: ")
                for (field in listOf(" vouched_tip=", " replay_verification=", " marker=")) reason = reason.substringBefore(field)
                reason = reason.trim()
                val oldMode = line.substringAfter("replay_verification=", "").trim('"', ' ').substringBefore(' ').trim('"')
                when {
                    oldMode.isNotEmpty() -> "Restart check: $oldMode ($reason)"              // the first patch build
                    reason.startsWith("full replay") -> "Restart check: full (${reason.removePrefix("full replay").trimStart(':', ' ').ifEmpty { "asked for" }})"
                    else -> "Restart check: fast where already verified ($reason)"
                }
            }
            line.contains("replay timing (") -> {
                // "replay timing (1000 blocks: 990 fast, 10 with full verification): load …, apply …"
                val inner = line.substringAfter("replay timing (").substringBefore(")")
                val n = inner.substringBefore(" blocks").trim()
                val fast = inner.substringAfter(": ", "").substringBefore(" fast").trim()
                val full = inner.substringAfter("fast, ", "").substringBefore(" with full").trim()
                if (fast.isNotEmpty() && full.isNotEmpty()) "Replayed $n blocks: $fast fast, $full in full ($at)" else null
            }
            line.contains("stored blocks to replay") ->
                "Found ${numberBefore(line, " stored blocks to replay")} stored blocks to replay ($at)"
            line.contains(" blocks replayed") ->
                "${numberBefore(line, " blocks replayed")} blocks replayed ($at)"
            line.contains("replay marker written") -> "Replay marker written: later starts replay fast"
            line.contains("could not write the replay marker") -> "Couldn't write the replay marker: the next start replays in full"
            line.contains("entering Following phase") -> "Following the chain ($at)"
            else -> null
        }
    }

    /** What the screen says before any of those lines, and for the unpatched node, which logs no choice. */
    fun summary(lines: List<String>, variant: String): List<String> =
        if (lines.isEmpty()) emptyList()
        else if (lines.none { it.startsWith("Restart check:") } && variant != "patched") listOf("Restart check: full (no fast-restart patch)") + lines
        else lines

    /**
     * While the node re-checks its saved blocks after a start (its API answers nothing until that is done, 10 minutes
     * and more on a slow phone): the Node screen's words for it, from this start's lines (`fromLine`'s, as kept in
     * replay-info.txt). Null when it isn't re-checking (no "Found" line yet, or the replay is over).
     */
    fun catchingUp(lines: List<String>): String? {
        val found = lines.indexOfLast { it.startsWith("Found ") && it.contains(" stored blocks to replay") }
        if (found < 0 || lines.drop(found + 1).any { it.contains(" blocks replayed") || it.startsWith("Replayed ") }) return null
        val n = lines[found].removePrefix("Found ").substringBefore(" stored blocks")
        val shown = n.toLongOrNull()?.let { String.format(java.util.Locale.US, "%,d", it) } ?: n
        return "State: catching up, re-checking $shown saved blocks. The node answers once that is done; on a phone this can take 10 minutes or more."
    }

    /** How many saved blocks this start is re-checking ("133,467"), or null when it isn't (see [catchingUp]). */
    fun recheckingCount(lines: List<String>): String? {
        if (catchingUp(lines) == null) return null
        val found = lines.last { it.startsWith("Found ") && it.contains(" stored blocks to replay") }
        val n = found.removePrefix("Found ").substringBefore(" stored blocks")
        return n.toLongOrNull()?.let { String.format(java.util.Locale.US, "%,d", it) } ?: n
    }

    /** files/wallet/node-last-height.json ({"height", "at"}, written by the wallet's server.py): the height, or null. */
    fun parseLastHeight(json: String?): Long? = try {
        val o = org.json.JSONObject(json ?: "")
        val h = o.opt("height")
        if ((h is Int || h is Long) && (h as Number).toLong() >= 0) h.toLong() else null
    } catch (_: Exception) {
        null
    }

    /** "block 133,467". */
    fun block(height: Long): String = "block " + String.format(java.util.Locale.US, "%,d", height)

    /** The node's own state word in plain words ("Bootstrapping" is catching up, as the wallet says it). */
    fun stateWord(state: String?): String = when (state?.trim()) {
        null, "", "null" -> "Not known"
        "Bootstrapping" -> "Catching up"
        else -> state.trim()
    }

    /**
     * The Node screen while the node's API answers nothing (just started, re-checking its saved blocks, or stopped):
     * the last height it had and its state at once, never an empty number (Jef 2026-12-09). [processRunning]: a node
     * process is up; [wanted]: the service is meant to run it (it starts again after a pause); [rechecking]: the count
     * from [recheckingCount].
     */
    fun waitingStatus(lastHeight: Long?, processRunning: Boolean, wanted: Boolean, rechecking: String?): String {
        val height = if (lastHeight != null) "Last known: ${block(lastHeight)}" else "Last known: no height yet (the node hasn't answered on this phone)"
        val state = when {
            !processRunning && !wanted -> "State: Stopped"
            rechecking != null -> "State: Re-checking saved blocks ($rechecking)"
            else -> "State: Starting"
        }
        val note = when {
            !processRunning && !wanted -> "Press Start to run it."
            rechecking != null -> "The node answers once that is done; on a phone this can take 10 minutes or more. Then it catches up from there."
            processRunning -> "The node is starting. No answer yet."
            else -> "The node starts again in a moment."
        }
        return "$height\n$state\n$note"
    }

    private fun numberBefore(line: String, marker: String): String =
        line.substringBefore(marker).takeLastWhile { it.isDigit() }.ifEmpty { "?" }
}
