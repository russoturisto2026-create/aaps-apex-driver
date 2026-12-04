package app.aaps.pump.apex.scenario

import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.pump.apex.scenario.EmulatorRig.Companion.waitFor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * Lost commands and lost answers (driver acceptance S4 bolus, S5 temporary basal), named as the shared scenarios
 * name them: whatever is lost on the way, AAPS ends up knowing what the emulated pump really did, once.
 */
@Timeout(120)
class ApexFaultScenarioTest {

    private val rig = EmulatorRig()

    @AfterEach
    fun down() = rig.close()

    private fun given(): List<Double> = rig.emulator.state().boluses
    private fun bolusRunning() = rig.emulator.state().bolusRunning
    private fun pumpTbr() = rig.emulator.state().tempBasal

    /** A bolus of [units] on a thread of its own, as the queue gives it; the test stops or breaks it meanwhile. */
    private fun bolusAside(units: Double) = rig.inThread { rig.deliver(units) }

    private fun waitGiven(raw: Int) = waitFor("$raw steps given") { rig.emulator.pump.today(System.currentTimeMillis()).bolusRaw >= raw }

    // S4: bolus

    @Test
    fun aBolusWhoseAnswerIsLostIsCounted() {
        assertTrue(rig.connect())
        rig.emulator.loseAnswer(EmulatedCommand.BOLUS_START)
        rig.deliver(1.0)
        waitFor("the pump's bolus over") { !bolusRunning() && given().isNotEmpty() }
        assertTrue(rig.heartbeat())
        assertEquals(listOf(1.0), given())
        assertEquals(listOf(1.0), rig.aapsBoluses())
    }

    @Test
    fun aBolusStartThatIsLostGivesNoRecord() {
        assertTrue(rig.connect())
        rig.emulator.loseCommand(EmulatedCommand.BOLUS_START)
        val result = rig.deliver(1.0)
        assertTrue(!result.success)
        assertTrue(rig.heartbeat())
        assertEquals(emptyList<Double>(), given())
        assertEquals(emptyList<Double>(), rig.aapsBoluses())
    }

    @Test
    fun aBolusThePumpStopsCountsWhatItGave() {
        assertTrue(rig.connect())
        rig.emulator.stopNextBolusAt(0.5)
        rig.deliver(2.0)
        // The occlusion freezes the pump; the user takes the alarm off on the pump, and the record comes.
        rig.emulator.clearAlarms()
        rig.emulator.settle()
        assertTrue(rig.heartbeat())
        assertEquals(listOf(0.5), given())
        assertEquals(listOf(0.5), rig.aapsBoluses())
    }

    @Test
    fun aLinkLostDuringABolusIsCountedOnce() {
        assertTrue(rig.connect())
        val running = bolusAside(1.0)
        waitGiven(4)
        rig.emulator.breakLink()
        running.join(60_000)
        waitFor("the pump's bolus over") { !bolusRunning() && given().isNotEmpty() }
        assertTrue(rig.connect())
        assertTrue(rig.heartbeat())
        assertEquals(listOf(1.0), given())
        assertEquals(listOf(1.0), rig.aapsBoluses())
    }

    @Test
    fun aStopWhoseAnswerIsLostCountsWhatThePumpGave() {
        assertTrue(rig.connect())
        val running = bolusAside(2.0)
        waitGiven(8)
        rig.emulator.loseAnswer(EmulatedCommand.BOLUS_STOP)
        rig.delivery.stopBolus()
        running.join(60_000)
        assertTrue(rig.heartbeat())
        val stopped = given().single()
        assertTrue(stopped < 2.0)
        assertEquals(listOf(stopped), rig.aapsBoluses())
    }

    @Test
    fun aStopThatIsLostCountsWhatThePumpGave() {
        assertTrue(rig.connect())
        val running = bolusAside(1.0)
        waitGiven(4)
        rig.emulator.loseCommand(EmulatedCommand.BOLUS_STOP)
        rig.delivery.stopBolus()
        running.join(60_000)
        waitFor("the pump's bolus over") { !bolusRunning() && given().isNotEmpty() }
        assertTrue(rig.heartbeat())
        assertEquals(listOf(1.0), given())
        assertEquals(listOf(1.0), rig.aapsBoluses())
    }

    // S5: temporary basal

    private fun set() = rig.tbr.set(rig.serial, 0.5, 30, PumpSync.TemporaryBasalType.NORMAL)

    @Test
    fun aTempBasalWhoseAnswerIsLostIsKnown() {
        assertTrue(rig.connect())
        rig.emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_START)
        assertNull(set().failure)
        assertEquals(0.5, pumpTbr()?.absolute!!, 1e-9)
        assertTrue(rig.aapsTbrStarts() == 1)
    }

    @Test
    fun aTempBasalCancelWhoseAnswerIsLostIsKnown() {
        assertTrue(rig.connect())
        assertNull(set().failure)
        rig.emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_STOP)
        assertNull(rig.tbr.cancel(rig.serial).failure)
        assertNull(pumpTbr())
        assertTrue(rig.aapsTbrStops() >= 1)
    }

    @Test
    fun aTempBasalCancelWhoseCheckIsLostTooIsKnownAfterAStatusRead() {
        assertTrue(rig.connect())
        assertNull(set().failure)
        rig.emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_STOP)
        rig.emulator.loseAnswer(EmulatedCommand.STATUS)
        rig.tbr.cancel(rig.serial)
        assertNull(pumpTbr())
        assertTrue(rig.heartbeat())
        assertTrue(rig.aapsTbrStops() >= 1)
    }

    @Test
    fun aLostTempBasalIsKnownAsThePumpRunsIt() {
        assertTrue(rig.connect())
        rig.emulator.loseCommand(EmulatedCommand.TEMP_BASAL_START)
        assertNotNull(set().failure)
        assertNull(pumpTbr())
        assertEquals(0, rig.aapsTbrStarts())
    }

    @Test
    fun aTempBasalCancelThatIsLostKeepsTheTempBasal() {
        assertTrue(rig.connect())
        assertNull(set().failure)
        rig.emulator.loseCommand(EmulatedCommand.TEMP_BASAL_STOP)
        assertNotNull(rig.tbr.cancel(rig.serial).failure)
        assertEquals(0.5, pumpTbr()?.absolute!!, 1e-9)
        assertEquals(0, rig.aapsTbrStops())
    }
}
