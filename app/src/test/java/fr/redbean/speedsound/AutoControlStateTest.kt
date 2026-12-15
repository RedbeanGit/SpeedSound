package fr.redbean.speedsound

import fr.redbean.speedsound.AutoControlState.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [AutoControlState] (pure logic, no Android dependencies). */
class AutoControlStateTest {

    // ── Initial state ──────────────────────────────────────────────────────

    @Test
    fun `new state is idle and inactive`() {
        val s = AutoControlState()
        assertFalse(s.active)
        assertEquals(Status.IDLE, s.status)
    }

    @Test
    fun `constructor can start forced on`() {
        val s = AutoControlState(forcedOn = true)
        assertTrue(s.active)
        assertEquals(Status.ACTIVE, s.status)
    }

    // ── Headset-driven activation ──────────────────────────────────────────

    @Test
    fun `armed alone is waiting and inactive`() {
        val s = AutoControlState(armed = true)
        assertFalse(s.active)
        assertEquals(Status.WAITING, s.status)
    }

    @Test
    fun `armed plus headset connected is active`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        assertTrue(s.active)
        assertEquals(Status.ACTIVE, s.status)
    }

    @Test
    fun `headset connected but not armed stays inactive`() {
        val s = AutoControlState()
        s.onHeadsetConnected()
        assertFalse(s.active)
        assertEquals(Status.IDLE, s.status)
    }

    @Test
    fun `headset disconnect returns to waiting`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.onHeadsetDisconnected()
        assertFalse(s.active)
        assertEquals(Status.WAITING, s.status)
    }

    @Test
    fun `arming with headset already reported connected becomes active`() {
        // Service re-queries the connected headset after arming and reports it
        val s = AutoControlState()
        s.setArmed(true)
        s.onHeadsetConnected()
        assertTrue(s.active)
    }

    // ── Disarming ──────────────────────────────────────────────────────────

    @Test
    fun `disarming while active via headset stops control`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.setArmed(false)
        assertFalse(s.active)
        assertFalse(s.headsetConnected)
        assertEquals(Status.IDLE, s.status)
    }

    @Test
    fun `disarming does not stop a manually forced session`() {
        val s = AutoControlState(armed = true)
        s.onManualSwitch(true)
        s.setArmed(false)
        assertTrue(s.active)
    }

    @Test
    fun `disarming clears a pause`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.onManualSwitch(false)
        assertTrue(s.pausedByUser)
        s.setArmed(false)
        assertFalse(s.pausedByUser)
        s.setArmed(true)
        s.onHeadsetConnected()
        assertTrue(s.active)
    }

    // ── Manual on ──────────────────────────────────────────────────────────

    @Test
    fun `manual on while idle forces control on`() {
        val s = AutoControlState()
        s.onManualSwitch(true)
        assertTrue(s.active)
        assertEquals(Status.ACTIVE, s.status)
    }

    @Test
    fun `forced on survives headset connect and disconnect`() {
        val s = AutoControlState(armed = true)
        s.onManualSwitch(true)
        s.onHeadsetConnected()
        s.onHeadsetDisconnected()
        assertTrue(s.active)
    }

    @Test
    fun `manual on then off while not armed returns to idle without pause`() {
        val s = AutoControlState()
        s.onManualSwitch(true)
        s.onManualSwitch(false)
        assertFalse(s.active)
        assertFalse(s.pausedByUser)
        assertEquals(Status.IDLE, s.status)
    }

    // ── Manual off / pause ─────────────────────────────────────────────────

    @Test
    fun `manual off while headset-active pauses`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.onManualSwitch(false)
        assertFalse(s.active)
        assertTrue(s.pausedByUser)
        assertEquals(Status.PAUSED, s.status)
    }

    @Test
    fun `repeated connected event does not clear a pause`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.onManualSwitch(false)
        s.onHeadsetConnected()
        assertFalse(s.active)
        assertEquals(Status.PAUSED, s.status)
    }

    @Test
    fun `pause clears after disconnect and reconnect`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.onManualSwitch(false)
        s.onHeadsetDisconnected()
        assertEquals(Status.WAITING, s.status)
        s.onHeadsetConnected()
        assertTrue(s.active)
    }

    @Test
    fun `manual on clears a pause`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.onManualSwitch(false)
        s.onManualSwitch(true)
        assertTrue(s.active)
        assertFalse(s.pausedByUser)
    }

    @Test
    fun `manual off while forced on but headset not connected does not pause`() {
        val s = AutoControlState(armed = true)
        s.onManualSwitch(true)
        s.onManualSwitch(false)
        assertFalse(s.active)
        assertFalse(s.pausedByUser)
        assertEquals(Status.WAITING, s.status)
        // The next headset connect still activates control
        s.onHeadsetConnected()
        assertTrue(s.active)
    }

    @Test
    fun `manual off while forced on with headset connected pauses`() {
        val s = AutoControlState(armed = true)
        s.onHeadsetConnected()
        s.onManualSwitch(true)
        s.onManualSwitch(false)
        assertFalse(s.active)
        assertEquals(Status.PAUSED, s.status)
    }
}
