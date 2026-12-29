package app.aaps.pump.apex.manager

import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.command.ApexBolusDelivery
import app.aaps.pump.apex.exchange.ApexExchange
import app.aaps.pump.apex.link.ApexBleTransport
import app.aaps.pump.apex.link.ApexConnection
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.protocol.ApexResponseFrame
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.shared.tests.AAPSLoggerTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** Today of the daily statistics is the record number 0, whatever came first. */
class ApexManagerDailyStatsTest {

    private val exchange: ApexExchange = mock()
    private val manager = ApexManager(
        AAPSLoggerTest(), mock<RxBus>(), mock<Preferences>(), mock<DateUtil>(), mock<ApexBleTransport>(), ApexPumpState(), mock<ApexTrace>(),
        mock<ApexConnection>(), exchange, mock<ApexBolusDelivery>()
    )

    /** The day [index] of ten, its fields in pump steps. */
    private fun day(index: Int, bolus: Int = 40, basal: Int = 4, tbr: Int = 100): ApexResponseFrame {
        val raw = ByteArray(20)
        raw[0] = 0xAA.toByte(); raw[1] = 0x12; raw[2] = 10; raw[3] = 0xA3.toByte()
        raw[4] = ApexProtocol.HistoryOpcode.LATEST_DAILY_STATS
        raw[5] = index.toByte()
        listOf(bolus, basal, tbr).forEachIndexed { i, v -> raw[6 + 2 * i] = (v and 0xFF).toByte(); raw[7 + 2 * i] = (v shr 8).toByte() }
        raw[12] = 26; raw[13] = 12; raw[14] = (29 - index).toByte()
        return ApexResponseFrame(raw)
    }

    private val today = day(0, bolus = 343, basal = 2, tbr = 41)
    private val oldest = day(9, bolus = 309, basal = 40, tbr = 233)

    private fun comes(frames: List<ApexResponseFrame>) {
        whenever(exchange.exchangeForBurst(any(), any(), any(), any(), any())) doReturn frames
    }

    /** A real log: the oldest day of the read before came late, ahead of today. */
    @Test
    fun `the record 9 comes first - today is still the record 0`() {
        comes(listOf(oldest, today) + (1..8).map { day(it) } + oldest)
        val answer = manager.readDailyStats()!!
        assertEquals((0..9).toList(), answer.entries.map { it.record.index })
        val first = answer.entries.first().record
        assertEquals(8.575, first.bolusUnits, 1e-9)
        assertEquals(0.05, first.basalUnits, 1e-9)
        assertEquals(1.025, first.tbrUnits, 1e-9)
        assertEquals(0, answer.lost)
    }

    @Test
    fun `no record 0 in the answer - a record is missing, it is read again`() {
        comes((1..8).map { day(it) } + oldest)
        assertEquals(1, manager.readDailyStats()!!.lost)
    }
}
