package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoStartTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun stateWithData(): File = tmp.newFolder("state").also { File(it, "CURRENT").writeText("x") }

    @Test fun freshInstallNeverStartsByItself() {
        val empty = tmp.newFolder("state")
        assertFalse(AutoStart.shouldStart(null, empty))
        assertFalse(AutoStart.shouldStart(null, File(tmp.root, "missing")))
    }

    @Test fun updateFromABuildWithoutTheRecordStartsANodeThatRanHere() {
        val state = stateWithData()
        assertTrue(AutoStart.shouldStart(null, state))
        assertTrue(AutoStart.shouldStart("", state))
    }

    @Test fun stopWinsOverData() {
        val state = stateWithData()
        assertFalse(AutoStart.shouldStart("off", state))
        assertFalse(AutoStart.shouldStart(" off\n", state))
    }

    @Test fun startPressedStartsAgain() {
        assertTrue(AutoStart.shouldStart("on", tmp.newFolder("state")))   // the person's own choice, even with no data
    }

    @Test fun messagingComesBackWithoutTheNode() {
        val empty = tmp.newFolder("state")
        assertEquals(AutoStart.Start.MESSAGING, AutoStart.whatStarts(null, empty, messagingOn = true))
        assertEquals(AutoStart.Start.MESSAGING, AutoStart.whatStarts("off", empty, messagingOn = true))    // a stopped node stays stopped
        assertEquals(AutoStart.Start.NOTHING, AutoStart.whatStarts("off", empty, messagingOn = false))
        assertEquals(AutoStart.Start.NOTHING, AutoStart.whatStarts(null, empty, messagingOn = false))
        assertEquals(AutoStart.Start.NODE, AutoStart.whatStarts("on", empty, messagingOn = true))          // it takes messaging with it
        assertEquals(AutoStart.Start.NODE, AutoStart.whatStarts("on", empty, messagingOn = false))
    }

    @Test fun recordRoundTrips() {
        val f = File(tmp.root, "node/node-wanted.txt")
        assertNull(AutoStart.read(f))
        AutoStart.record(f, on = true)
        assertEquals("on", AutoStart.read(f))
        AutoStart.record(f, on = false)
        assertEquals("off", AutoStart.read(f))
        assertFalse(File(f.parentFile, f.name + ".tmp").exists())
        assertFalse(AutoStart.shouldStart(AutoStart.read(f), stateWithData()))
    }

    @Test fun anUnknownRecordFallsBackToTheData() {
        assertTrue(AutoStart.shouldStart("garbage", stateWithData()))
        assertFalse(AutoStart.shouldStart("garbage", File(tmp.root, "nothing")))
    }
}
