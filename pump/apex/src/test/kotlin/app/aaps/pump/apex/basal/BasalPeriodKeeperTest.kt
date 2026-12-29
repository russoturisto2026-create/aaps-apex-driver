package app.aaps.pump.apex.basal

import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.bolus.BolusGate
import app.aaps.pump.apex.bolus.JournalBench
import app.aaps.pump.apex.clock.ApexClock
import app.aaps.pump.apex.keys.ApexStringKey
import app.aaps.pump.apex.protocol.ApexDailyRecord
import app.aaps.pump.apex.protocol.ApexJournalAnswer
import app.aaps.pump.apex.protocol.ApexRead
import app.aaps.pump.apex.pulse.JournalRead
import app.aaps.pump.apex.pulse.PumpPicture
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.statistics.Delivered
import app.aaps.pump.apex.store.FakeStore
import app.aaps.shared.tests.AAPSLoggerTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

/** Whether a heartbeat closes the period of the exact basal record: the temporary basal facts are not read then. */
class BasalPeriodKeeperTest {

    private val serial = "A1"
    private val today = 1_793_836_800L
    private val tenOhFive = today * 1000L + 10 * 3_600_000L + 5 * 60_000L + 2_000L
    private val tenTen = tenOhFive + 5 * 60_000L
    private val store = FakeStore()
    private val preferences: Preferences = mock()
    private val pumpSync: PumpSync = mock()
    private val keeper = BasalPeriodKeeper(AAPSLoggerTest(), preferences, store, pumpSync, mock(), mock(), mock(), mock())

    private fun day(basalRaw: Int, key: Long = today) = ApexDailyRecord(0, 1.0, basalRaw * 0.025, 0.0, key)

    private fun mode(mode: ExactBasalMode) = whenever(preferences.get(ApexStringKey.ExactBasal)).thenReturn(mode.value)

    private fun closesAt(now: Delivered) = keeper.closesAt(serial, tenTen, now, tenTen + 5_000L, null)

    private fun begunAt(atMs: Long, day: ApexDailyRecord) =
        store.putState(serial, BasalPeriodKeeper.STATE_PERIOD, BasalPeriod.Mark(atMs - 2_000L, day).encode())

    @Test
    fun `the period begun at the last heartbeat closes at this one`() {
        mode(ExactBasalMode.HEARTBEAT)
        begunAt(tenOhFive, day(400))
        assertTrue(closesAt(Delivered(listOf(day(404)))))
    }

    @Test
    fun `nothing closes - the mode is off, no period is under way, the statistics are broken, or the day kept is gone`() {
        mode(ExactBasalMode.OFF)
        begunAt(tenOhFive, day(400))
        assertFalse(closesAt(Delivered(listOf(day(404)))))

        mode(ExactBasalMode.HEARTBEAT)
        assertFalse(closesAt(Delivered(listOf(day(404)), broken = true)))
        // The pump started the day over: the day kept is not found, the period begins anew and its rows stay.
        assertFalse(closesAt(Delivered(listOf(day(10, key = today + 1)))))

        store.putState(serial, BasalPeriodKeeper.STATE_PERIOD, null)
        assertFalse(closesAt(Delivered(listOf(day(404)))))
    }

    @Test
    fun `more than the pump can deliver closes nothing - the temporary basal facts are read`() {
        mode(ExactBasalMode.HEARTBEAT)
        begunAt(tenOhFive, day(400))
        assertFalse(closesAt(Delivered(listOf(day(400 + 1614)))))
    }

    @Test
    fun `more than the pump can deliver - no row is written, the period begins anew from today`() {
        mode(ExactBasalMode.HEARTBEAT)
        begunAt(tenOhFive, day(400))
        val top = JournalBench.day(40, 3, 0)
        val now = ApexDailyRecord(0, 1.0, (400 + 1614) * 0.025, 0.0, today)
        val card = ApexPumpState.StatusCard(TbrFrames.statusOf(TbrFrames.status(running = false)), TbrFrames.status(running = false).raw, tenTen, null)
        val picture = PumpPicture(
            tenTen, card, null, BolusGate.Decision(false, "test"),
            JournalRead(ApexJournalAnswer(listOf(ApexRead(top.frame, now)), 1), repeatedBroken = false),
            null, TbrGate.Decision(false, "test"), tenTen + 5_000L
        )
        keeper.onHeartbeat(serial, picture)
        verifyNoInteractions(pumpSync)
        val mark = BasalPeriod.Mark.decode(store.state(serial, BasalPeriodKeeper.STATE_PERIOD))!!
        assertEquals(now.basalUnits, mark.day.basalUnits, 1e-9)
        assertEquals(ApexClock.minuteStart(tenTen), mark.atMs)
    }
}
