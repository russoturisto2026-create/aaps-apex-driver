package app.aaps.pump.apex.basal

import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.TB
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.apex.aaps.AapsCarrier
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.shared.tests.AAPSLoggerTest
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** A pump stopped on its buttons is a suspension row in AAPS, from the mark of the heartbeat that saw it to the one that saw it give again. */
class SuspendRowTest {

    private val serial = "12345678"
    private val mark = 1_800_000_000_000L
    private val written = ArrayList<AapsWrite>()
    private val active = ArrayList<TB>()
    private val persistence: PersistenceLayer = mock()
    private val carrier: AapsCarrier = mock {
        on { carry(any(), any()) } doAnswer { written.add(it.getArgument(0)); Unit }
    }
    private val row = SuspendRow(AAPSLoggerTest(), persistence, carrier, mock<ApexTrace>())

    init {
        runBlocking { whenever(persistence.getTemporaryBasalsActiveAt(any())).thenAnswer { active.toList() } }
    }

    private fun card(suspended: Boolean, alarms: List<Int> = emptyList()): ApexPumpState.StatusCard = mock {
        on { this.suspended } doReturn suspended
        on { activeAlarmCodes } doReturn alarms
    }

    private fun tb(type: TB.Type, start: Long = mark - 60_000, pumpId: Long = 1L) =
        TB(timestamp = start, type = type, isAbsolute = true, rate = 0.0, duration = 3_600_000, ids = IDs(pumpType = PumpType.APEX, pumpSerial = serial, pumpId = pumpId))

    @Test
    fun `a stopped pump - the row opens at the mark, and the next heartbeat makes the same row longer`() {
        row.onHeartbeat(serial, card(true), mark)
        assertEquals(listOf(AapsWrite.Tbr(mark + 3, mark, 0.0, true, SuspendRow.LENGTH_MS, PumpSync.TemporaryBasalType.PUMP_SUSPEND.name)), written)
        active += tb(TB.Type.PUMP_SUSPEND, start = mark, pumpId = mark + 3)
        row.onHeartbeat(serial, card(true), mark + 300_000)
        assertEquals(AapsWrite.Tbr(mark + 3, mark, 0.0, true, 300_000 + SuspendRow.LENGTH_MS, PumpSync.TemporaryBasalType.PUMP_SUSPEND.name), written.last())
        assertEquals(2, written.size)
    }

    @Test
    fun `an alarm - the pump gives nothing, the row opens`() {
        row.onHeartbeat(serial, card(false, alarms = listOf(8)), mark)
        assertEquals(PumpSync.TemporaryBasalType.PUMP_SUSPEND.name, (written.single() as AapsWrite.Tbr).type)
    }

    @Test
    fun `the pump gives again - its suspension row ends at the mark`() {
        active += tb(TB.Type.PUMP_SUSPEND)
        row.onHeartbeat(serial, card(false), mark)
        assertEquals(listOf(AapsWrite.StopTbr(mark)), written)
    }

    @Test
    fun `a pump that gives - a running temporary basal is not touched`() {
        active += tb(TB.Type.NORMAL)
        row.onHeartbeat(serial, card(false), mark)
        assertEquals(emptyList<AapsWrite>(), written)
    }
}
