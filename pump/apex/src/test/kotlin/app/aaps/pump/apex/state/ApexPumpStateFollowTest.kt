package app.aaps.pump.apex.state

import app.aaps.pump.apex.basal.TbrFrames
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** D1: the driver trusts nothing read of a pump other than the one in the settings. */
class ApexPumpStateFollowTest {

    private val state = ApexPumpState()

    private fun read() {
        val frame = TbrFrames.status(running = false)
        state.applyStatus(TbrFrames.statusOf(frame), frame.raw, 0L)
        state.lastConnection = 1_000L
    }

    @Test
    fun `the same pump - what was read stays`() {
        state.serialNumber = "11111111"
        read()
        assertFalse(state.follow("11111111"))
        assertNotNull(state.statusCard)
        assertTrue(state.isInitialized)
    }

    @Test
    fun `another pump in the settings, as after a settings import - what was read of the last one is dropped`() {
        state.serialNumber = "11111111"
        read()
        assertTrue(state.follow("22222222"))
        assertEquals("22222222", state.serialNumber)
        assertNull(state.statusCard)
        assertFalse(state.isInitialized)
    }

    @Test
    fun `no pump known yet - the serial is taken, nothing to drop`() {
        assertFalse(state.follow("22222222"))
        assertEquals("22222222", state.serialNumber)
    }
}
