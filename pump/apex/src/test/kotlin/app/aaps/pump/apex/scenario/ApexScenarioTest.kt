package app.aaps.pump.apex.scenario

import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.command.BolusCommand
import app.aaps.pump.apex.scenario.EmulatorRig.Companion.waitFor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * The driver against its emulator through its own commands (driver acceptance S1, on the JVM): after each step, what
 * the driver handed to AAPS is compared with what the emulated pump gave.
 */
@Timeout(120)
class ApexScenarioTest {

    private val rig = EmulatorRig()

    @AfterEach
    fun down() {
        rig.close()
    }

    /** The bolus rows the driver handed to AAPS, last one per key: amount by start. */
    private fun bolusRows(): List<Double> = rig.written.mapNotNull {
        when (it) {
            is AapsWrite.Bolus      -> it.amountUnits
            is AapsWrite.EarlyBolus -> it.amountUnits
            else                    -> null
        }
    }

    @Test
    fun `S1 pairing - the link comes up and the first reconciliation passes`() {
        assertTrue(rig.connect())
        assertNotNull(rig.pumpState.statusCard)
        assertEquals("4.12", rig.pumpState.version?.protocolText)
    }

    @Test
    fun `S1 a bolus - given in full, one row of its amount, the pump's record matches at the heartbeat`() {
        assertTrue(rig.connect())
        val result = rig.deliver(1.0)
        assertTrue(result.success)
        assertEquals(1.0, result.deliveredUnits, 1e-9)
        assertTrue(rig.heartbeat())
        val given = rig.emulator.state().boluses
        assertEquals(listOf(1.0), given)
        assertEquals(1.0, bolusRows().last(), 1e-9)
    }

    @Test
    fun `S1 a bolus the user stops - AAPS counts what the pump gave`() {
        assertTrue(rig.connect())
        var result: BolusCommand.Result? = null
        val running = rig.inThread { result = rig.deliver(2.0) }
        waitFor("some portions") { rig.emulator.pump.today(System.currentTimeMillis()).bolusRaw >= 8 }
        rig.delivery.stopBolus()
        running.join(10_000)
        assertTrue(rig.heartbeat())
        val given = rig.emulator.state().boluses.single()
        assertTrue(given < 2.0)
        assertEquals(given, bolusRows().last(), 1e-9)
        assertNotNull(result)
    }

    @Test
    fun `S1 a temporary basal and its cancel - the pump runs it, then runs none`() {
        assertTrue(rig.connect())
        val set = rig.tbr.set(rig.serial, 0.5, 30, PumpSync.TemporaryBasalType.NORMAL)
        assertNull(set.failure)
        assertEquals(0.5, rig.emulator.state().tempBasal?.absolute!!, 1e-9)
        val cancel = rig.tbr.cancel(rig.serial)
        assertNull(cancel.failure)
        assertNull(rig.emulator.state().tempBasal)
        assertTrue(rig.syncCalls().any { it.contains("TemporaryBasal") })
    }
}
