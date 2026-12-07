package app.aaps.pump.apex.scenario

import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.emulator.EmulatedAlarm
import app.aaps.core.data.model.TB
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.basal.SuspendRow
import app.aaps.pump.apex.emulator.ApexPumpEmulator
import app.aaps.pump.apex.scenario.EmulatorRig.Companion.waitFor
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito.mockingDetails
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * The driver itself, what happens on the pump, alarms and an app restart (driver acceptance S7–S10), on the JVM
 * against the emulator. Named as the shared scenarios name them.
 */
@Timeout(360)
class ApexDriverScenarioTest {

    private var rig = EmulatorRig()

    @AfterEach
    fun down() = rig.close()

    private fun given() = rig.emulator.state().boluses
    private fun waitBolusOver() = waitFor("the pump's bolus over", 60_000) { !rig.emulator.state().bolusRunning && given().isNotEmpty() }
    private fun set() = rig.tbr.set(rig.serial, 0.5, 30, PumpSync.TemporaryBasalType.NORMAL)

    // S7: the driver itself

    @Test
    fun aDriverReloadKeepsThePump() {
        assertTrue(rig.connect())
        rig.deliver(0.5)
        assertTrue(rig.heartbeat())
        assertTrue(rig.reload())
        assertTrue(rig.heartbeat())
        assertEquals(listOf(0.5), given())
        assertEquals(listOf(0.5), rig.aapsBoluses())
    }

    @Test
    fun aPumpSwitchedAwayAndBackKeepsItsTempBasal() {
        assertTrue(rig.connect())
        assertNull(set().failure)
        assertTrue(rig.reload())
        assertTrue(rig.heartbeat())
        assertEquals(0.5, rig.emulator.state().tempBasal?.absolute!!, 1e-9)
        assertEquals(0, rig.aapsTbrStops())
    }

    @Test
    fun aPumpOutOfRangeFailsCleanly() {
        assertTrue(rig.connect())
        rig.emulator.setOutOfRange(true)
        waitFor("the link down") { !rig.connection.isConnected }
        assertFalse(rig.deliver(1.0).success)
        assertNotNull(set().failure)
        assertEquals(emptyList<Double>(), given())
        assertEquals(emptyList<Double>(), rig.aapsBoluses())
    }

    @Test
    fun aDeadPumpCanBeRemoved() {
        assertTrue(rig.connect())
        assertNull(set().failure)
        rig.emulator.setOutOfRange(true)
        runBlocking { rig.pairing.disconnect().join() }
        assertTrue(rig.syncCalls().contains("connectNewPump"))
        assertTrue(mockingDetails(rig.notifications).invocations.any { it.method.name == "post" && it.arguments[0] == NotificationId.PUMP_WARNING })
    }

    // S8: what happens on the pump

    /** The pump stopped, then giving again: one suspension row, from the mark that saw it stopped to the mark that saw it give. */
    private fun stopAndGiveAgain(beat: () -> Boolean) {
        assertTrue(rig.connect())
        assertTrue(beat())
        rig.emulator.suspendOnPump(true)
        assertTrue(beat())
        val opened = rig.suspendRows().last()
        assertTrue(beat())
        assertEquals(opened.startMs, rig.suspendRows().last().startMs, "the row goes on, not a new one")
        assertTrue(rig.rowsActiveAt(System.currentTimeMillis()).any { it.type == TB.Type.PUMP_SUSPEND })
        rig.emulator.suspendOnPump(false)
        assertTrue(beat())
        val stop = rig.written.filterIsInstance<AapsWrite.StopTbr>().last()
        assertTrue(stop.endMs > opened.startMs)
        assertTrue(rig.rowsActiveAt(System.currentTimeMillis()).none { it.type == TB.Type.PUMP_SUSPEND })
    }

    @Test
    fun aSuspendOnThePumpIsRecorded() = stopAndGiveAgain { rig.heartbeatNextMinute() }

    @Test
    fun aSuspendOnThePumpIsRecordedWithTheExactBasal() {
        rig.close()
        rig = EmulatorRig(exactBasal = "heartbeat")
        stopAndGiveAgain { rig.heartbeatNextMinute() }
    }

    @Test
    fun aSuspensionRowEndsByItselfWithNoLink() {
        assertTrue(rig.connect())
        rig.emulator.suspendOnPump(true)
        assertTrue(rig.heartbeat())
        val row = rig.suspendRows().single()
        assertTrue(row.durationMs <= SuspendRow.LENGTH_MS + 60_000, "a row of ${row.durationMs / 60_000} min")
    }

    @Test
    fun aBolusGivenOnThePumpIsImported() {
        assertTrue(rig.connect())
        assertTrue(rig.heartbeat())
        rig.emulator.bolusOnPump(0.5)
        waitBolusOver()
        assertTrue(rig.heartbeat())
        assertEquals(listOf(0.5), rig.aapsBoluses())
    }

    @Test
    fun aBolusWithThePumpClockOffIsStoredAtItsTime() {
        rig.emulator.shiftPumpClock(3 * 60_000L)
        assertTrue(rig.connect())
        assertTrue(rig.heartbeat())
        val at = System.currentTimeMillis()
        rig.emulator.bolusOnPump(0.5)
        waitBolusOver()
        assertTrue(rig.heartbeat())
        val row = rig.written.filterIsInstance<AapsWrite.Bolus>().last()
        assertTrue(abs(row.timestampMs - at) < 70_000, "the row stands ${(row.timestampMs - at) / 1000} s off the bolus")
    }

    @Test
    fun aBolusGivenWhileTheAppWasDownWithThePumpClockOffIsStoredAtItsTime() {
        // A pump the driver knows: linked, read, its clock written.
        assertTrue(rig.connect())
        assertTrue(rig.heartbeat())
        val known = rig
        val written = CopyOnWriteArrayList(known.written)
        known.close()
        // The app is down: the pump clock goes 3 minutes off, and a bolus is given on the pump.
        known.emulator.shiftPumpClock(3 * 60_000L)
        val at = System.currentTimeMillis()
        known.emulator.bolusOnPump(0.5)
        waitFor("the pump's bolus over", 60_000) { !known.emulator.state().bolusRunning && known.emulator.state().boluses.isNotEmpty() }
        // The app back: its first link and first reconciliation, before any heartbeat and before the clock is written.
        rig = EmulatorRig(emulator = known.emulator, store = known.store, written = written)
        assertTrue(rig.connect())
        val row = rig.written.filterIsInstance<AapsWrite.Bolus>().last()
        assertEquals(0.5, row.amountUnits, 1e-9)
        assertTrue(abs(row.timestampMs - at) < 70_000, "the row stands ${(row.timestampMs - at) / 1000} s off the bolus")
    }

    // S9: alarms

    private fun alarmTold() = mockingDetails(rig.notifications).invocations.any { it.method.name == "post" && it.arguments[0] == NotificationId.PUMP_ERROR }

    @Test
    fun anOcclusionRaisesAnAlarm() {
        assertTrue(rig.connect())
        rig.emulator.raise(EmulatedAlarm.OCCLUSION)
        assertTrue(rig.heartbeat())
        assertTrue(alarmTold(), "the occlusion was not told to the user")
    }

    /** An alarm alone is no suspension: the pump's count decides it, and seconds apart it cannot (see SuspendRowTest). */
    @Test
    fun anAlarmIsToldUntilItIsClearedAndItsCardGoes() {
        assertTrue(rig.connect())
        rig.emulator.raise(EmulatedAlarm.OCCLUSION)
        assertTrue(rig.heartbeat())
        assertTrue(alarmTold())
        assertEquals(0, rig.suspendRows().size)
        rig.emulator.clearAlarms()
        assertTrue(rig.heartbeat())
        assertTrue(mockingDetails(rig.notifications).invocations.any { it.method.name == "dismiss" })
    }

    @Test
    fun aRemovedPumpTakesItsAlarmCardAway() {
        assertTrue(rig.connect())
        rig.emulator.raise(EmulatedAlarm.OCCLUSION)
        assertTrue(rig.heartbeat())
        assertTrue(alarmTold())
        runBlocking { rig.pairing.disconnect().join() }
        assertTrue(mockingDetails(rig.notifications).invocations.any { it.method.name == "dismiss" })
    }

    @Test
    fun anEmptyReservoirRaisesAnAlarm() {
        assertTrue(rig.connect())
        rig.emulator.raise(EmulatedAlarm.EMPTY_RESERVOIR)
        assertTrue(rig.heartbeat())
        assertTrue(alarmTold(), "the empty reservoir was not told to the user")
    }

    // S10: the app killed during a bolus

    @Test
    fun appKilledDuringABolus() {
        assertTrue(rig.connect())
        rig.inThread { rig.deliver(2.0) }
        waitFor("some portions") { rig.emulator.pump.today(System.currentTimeMillis()).bolusRaw >= 8 }
        // The app dies: the pump goes on alone; the driver's database and AAPS's are what they were.
        val saved = rig.emulator.saveState()!!
        val written = CopyOnWriteArrayList(rig.written)
        rig.emulator.breakLink()
        rig.close()
        rig = EmulatorRig(emulator = ApexPumpEmulator.restored(saved), store = rig.store, written = written)
        waitBolusOver()
        assertTrue(rig.connect())
        assertTrue(rig.heartbeat())
        assertEquals(listOf(2.0), given())
        assertEquals(listOf(2.0), rig.aapsBoluses())
    }
}
