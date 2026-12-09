package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NodeScreenTextTest {

    @Test fun waitingSplitsOverTheCards() {
        val c = NodeScreenText.waiting(ReplayInfo.waitingStatus(133467, processRunning = true, wanted = true, rechecking = "120,000"))
        assertEquals("Last known: block 133,467", c.big)
        assertNull(c.sub)
        assertEquals("Re-checking saved blocks (120,000)", c.state)
        assertEquals(
            "The node answers once that is done; on a phone this can take 10 minutes or more. Then it catches up from there.",
            c.status,
        )
        val stopped = NodeScreenText.waiting(ReplayInfo.waitingStatus(5, processRunning = false, wanted = false, rechecking = null))
        assertEquals("Stopped", stopped.state)
        assertEquals("Press Start to run it.", stopped.status)
        val starting = NodeScreenText.waiting(ReplayInfo.waitingStatus(null, processRunning = true, wanted = true, rechecking = null))
        assertEquals("Starting", starting.state)
        assertEquals(true, starting.big.startsWith("Last known: no height yet"))
    }

    @Test fun answeringShowsTheNumberAndPlainWords() {
        val c = NodeScreenText.answering(133467, "Bootstrapping", "7", null)
        assertEquals("133,467", c.big)
        assertEquals("blocks on this device", c.sub)
        assertEquals("Catching up", c.state)
        assertEquals("7", c.peers)
        assertEquals("Measuring…", c.rate)
        val online = NodeScreenText.answering(10, "Online", "?", 3.0)
        assertEquals("Online: the node is following the chain.", online.status)
        assertEquals("Not known", online.peers)
        assertEquals("3", online.rate)
    }

    @Test fun rateLabels() {
        assertEquals("Measuring…", NodeScreenText.rateLabel(null))
        assertEquals("2.5", NodeScreenText.rateLabel(2.5))
        assertEquals("1,250", NodeScreenText.rateLabel(1250.4))
        assertEquals("0", NodeScreenText.rateLabel(-1.0))
    }

    @Test fun blockRateNeedsTwentySeconds() {
        val r = BlockRate()
        r.add(0, 100)
        assertNull(r.perMinute())
        r.add(10_000, 110)
        assertNull(r.perMinute())                       // 10 s: not yet
        r.add(30_000, 130)
        assertEquals(60.0, r.perMinute()!!, 0.001)      // 30 blocks in 30 s
        // a minute on, the old heights drop out: the measure follows the recent speed
        for (t in 33_000L..150_000L step 3_000) r.add(t, 130 + (t - 30_000) / 1_000 * 2)
        assertEquals(120.0, r.perMinute()!!, 0.5)
        r.add(153_000, 50)                              // went back to a lower height: starts again
        assertNull(r.perMinute())
        r.add(180_000, 60); r.reset(); assertNull(r.perMinute())
    }
}
