package io.github.jefdiesel.logosnode

/**
 * The Node screen's words, apart from the screen (NodeActivity draws them in the app's look, AppLook): the height card
 * (the block number, or "Last known: block N" while the node's API answers nothing), one plain status line, and the
 * stats card (State, Nodes connected, New blocks a minute), as the web app's Node card shows them.
 */
object NodeScreenText {

    /** What the height and stats cards show. [big]: the number or the "Last known" line; [sub]: the line under a number. */
    data class Cards(val big: String, val sub: String?, val status: String, val state: String, val peers: String, val rate: String)

    /** "133,467". */
    fun number(height: Long): String = String.format(java.util.Locale.US, "%,d", height)

    /** While the API answers nothing: [ReplayInfo.waitingStatus]'s three lines, split over the cards. */
    fun waiting(waiting: String): Cards {
        val lines = waiting.lines()
        return Cards(
            big = lines.getOrElse(0) { "Last known: no height yet" },
            sub = null,
            status = lines.drop(2).joinToString(" ").ifBlank { "The node isn't answering yet." },
            state = lines.getOrElse(1) { "" }.removePrefix("State: ").ifBlank { "Not known" },
            peers = "Not known",
            rate = "Not known",
        )
    }

    /** The API answered: the height, the node's state word, its peers ("?" when its network info didn't answer). */
    fun answering(height: Long?, state: String?, peers: String, rate: Double?): Cards {
        val word = ReplayInfo.stateWord(state)
        return Cards(
            big = height?.let { number(it) } ?: "Not known",
            sub = "blocks on this device",
            status = when (word) {
                "Online" -> "Online: the node is following the chain."
                "Catching up" -> "Catching up with the network. New blocks a minute shows how fast."
                "Not known" -> "The node is running."
                else -> "The node is running ($word)."
            },
            state = word,
            peers = if (peers == "?") "Not known" else peers,
            rate = rateLabel(rate),
        )
    }

    /** "Measuring…" until 20 s of heights are in, then whole blocks a minute ("1,250"); one decimal under 10. */
    fun rateLabel(rate: Double?): String = when {
        rate == null -> "Measuring…"
        rate < 0 -> "0"
        rate < 10 && rate != Math.floor(rate) -> String.format(java.util.Locale.US, "%.1f", rate)
        else -> number(Math.round(rate))
    }
}

/**
 * New blocks a minute, measured as the web Node page does: from the heights seen at each refresh over the last
 * minute, known once two of them are at least 20 s apart. A lower height (a go-back, a new database) starts again.
 */
class BlockRate(private val windowMs: Long = 60_000, private val minMs: Long = 20_000) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun add(atMs: Long, height: Long) {
        if (samples.isNotEmpty() && (height < samples.last().second || atMs < samples.last().first)) samples.clear()
        samples.addLast(atMs to height)
        // drop the old ones, but keep one at least [minMs] back so the measure stays known
        while (samples.size > 2 && atMs - samples[1].first >= windowMs) samples.removeFirst()
    }

    /** The node stopped answering: the next measure starts fresh. */
    fun reset() = samples.clear()

    fun perMinute(): Double? {
        if (samples.size < 2) return null
        val (t0, h0) = samples.first()
        val (t1, h1) = samples.last()
        val dt = t1 - t0
        if (dt < minMs) return null
        return (h1 - h0) * 60_000.0 / dt
    }
}
