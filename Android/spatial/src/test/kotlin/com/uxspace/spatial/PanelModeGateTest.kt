package com.uxspace.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules that stop the panel switching in a circle.
 *
 * Every case here is one that happened, on hardware, in one evening. Switching
 * the panel renegotiates the video link, which re-enumerates the display, which
 * recreates the workspace activity, which reopens the file, which reports
 * `st3d` again — and asks for the same switch. The picture flashes and the
 * audio restarts, over and over, until the app is force-stopped.
 *
 * Two attempts at guarding it failed for reasons that are obvious written down
 * and were not obvious at the time, so both are pinned below.
 */
class PanelModeGateTest {

    private val film = "file:///Movies/motorist.mp4"
    private val other = "file:///Movies/ods.mp4"

    @Test
    fun `asks for the switch the first time`() {
        val gate = PanelModeGate()
        assertTrue(gate.shouldSwitch(film, stereo = true, panelIsStereo = false))
    }

    @Test
    fun `does not ask twice for the same source`() {
        val gate = PanelModeGate()
        gate.shouldSwitch(film, stereo = true, panelIsStereo = false)
        // The activity has been recreated by the switch and the file reopened.
        // This is the call that used to start the circle.
        assertFalse(gate.shouldSwitch(film, stereo = true, panelIsStereo = false))
    }

    @Test
    fun `a teardown must not reopen the gate`() {
        // The first guard cleared itself in closePanorama, and the panel switch
        // *calls* closePanorama, because it tears the activity down. So the
        // guard opened on precisely the path it existed to block.
        val gate = PanelModeGate()
        gate.shouldSwitch(film, stereo = true, panelIsStereo = false)
        gate.onTeardown()
        assertFalse(gate.shouldSwitch(film, stereo = true, panelIsStereo = false))
    }

    @Test
    fun `a different file is a fresh decision`() {
        val gate = PanelModeGate()
        gate.shouldSwitch(film, stereo = true, panelIsStereo = false)
        assertTrue(gate.shouldSwitch(other, stereo = true, panelIsStereo = false))
    }

    @Test
    fun `the viewer closing playback is a fresh decision`() {
        val gate = PanelModeGate()
        gate.shouldSwitch(film, stereo = true, panelIsStereo = false)
        gate.onClosedByViewer()
        assertTrue(gate.shouldSwitch(film, stereo = true, panelIsStereo = false))
    }

    @Test
    fun `does not ask when the panel is already right`() {
        val gate = PanelModeGate()
        assertFalse(gate.shouldSwitch(film, stereo = true, panelIsStereo = true))
    }

    @Test
    fun `mono on a split panel switches back`() {
        val gate = PanelModeGate()
        assertTrue(gate.shouldSwitch(film, stereo = false, panelIsStereo = true))
    }

    @Test
    fun `a decision that changed nothing is not remembered`() {
        // Declining because the panel already agreed must not count as having
        // settled this file: if the panel is later knocked back to 2D by a
        // renegotiation, the file still needs its switch.
        val gate = PanelModeGate()
        assertFalse(gate.shouldSwitch(film, stereo = true, panelIsStereo = true))
        assertTrue(gate.shouldSwitch(film, stereo = true, panelIsStereo = false))
    }

    @Test
    fun `counts how often it would have switched`() {
        // The regression that matters, expressed as a number: whatever the
        // sequence of reopenings, one file gets one switch.
        val gate = PanelModeGate()
        var switches = 0
        repeat(20) {
            if (gate.shouldSwitch(film, stereo = true, panelIsStereo = false)) switches++
            gate.onTeardown()
        }
        assertEquals(1, switches)
    }
}
