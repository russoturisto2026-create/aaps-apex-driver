package app.aaps.pump.apex.refill

import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.aaps.AapsCarrier
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.keys.ApexBooleanKey
import app.aaps.pump.apex.manager.ApexManager
import app.aaps.pump.apex.protocol.ApexJournalAnswer
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.protocol.ApexRead
import app.aaps.pump.apex.protocol.ApexRefillRecord
import app.aaps.pump.apex.protocol.ApexResponseFrame
import app.aaps.pump.apex.protocol.CrcUtil
import app.aaps.pump.apex.pulse.PumpPicture
import app.aaps.pump.apex.store.FakeStore
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.shared.tests.AAPSLoggerTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Answers
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.Calendar
import java.util.TimeZone

/** When the refill journal is read, and what of it goes to AAPS. */
class RefillJournalTest {

    private val serial = "12345678"
    private val store = FakeStore()
    private val manager: ApexManager = mock()
    private val preferences: Preferences = mock { on { get(ApexBooleanKey.RefillEvent) } doAnswer { switchOn } }
    private val carrier: AapsCarrier = mock()
    private val written = ArrayList<AapsWrite>()
    private val journal = RefillJournal(AAPSLoggerTest(), manager, store, preferences, carrier, mock<ApexTrace>())
    private var switchOn = true

    init {
        doAnswer { written.add(it.getArgument(0)); null }.whenever(carrier).carry(any(), any())
    }

    private fun picture(atMs: Long): PumpPicture = Mockito.mock(PumpPicture::class.java, Answers.RETURNS_DEEP_STUBS).also {
        whenever(it.heartbeatAtMs).thenReturn(atMs)
    }

    /** One record frame: [atMs] as the stamp, plain bytes, with the offset 0. */
    private fun record(index: Int, count: Int, atMs: Long, kind: Int, raw: Int = 20, noMonth: Boolean = false): ApexRead<ApexRefillRecord> {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = atMs }
        val bytes = byteArrayOf(
            0xAA.toByte(), 0x12, count.toByte(), ApexProtocol.MODE_HISTORY, ApexProtocol.HistoryOpcode.REFILL_HISTORY, index.toByte(),
            (c.get(Calendar.YEAR) - 2000).toByte(), if (noMonth) 0 else (c.get(Calendar.MONTH) + 1).toByte(),
            c.get(Calendar.DAY_OF_MONTH).toByte(), c.get(Calendar.HOUR_OF_DAY).toByte(), c.get(Calendar.MINUTE).toByte(), 0,
            (raw and 0xFF).toByte(), (raw shr 8).toByte(), kind.toByte(), 0, 0, 0
        )
        val crc = CrcUtil.crc16ModbusLeBytes(bytes, bytes.size - 2)
        bytes[16] = crc[0]
        bytes[17] = crc[1]
        val frame = ApexResponseFrame(bytes)
        return ApexRead(frame, ApexRefillRecord.decode(frame)!!)
    }

    private fun answers(vararg records: ApexRead<ApexRefillRecord>) {
        whenever(manager.readRefills()).thenReturn(ApexJournalAnswer(records.toList(), records.size))
    }

    private val minute = 60_000L
    private val halfHour = 30 * minute

    /** The start of a half hour of the clock. */
    private val base = 1_760_000_000_000L / halfHour * halfHour

    @Test
    fun `the switch is off - the journal is not read`() {
        switchOn = false
        journal.onHeartbeat(serial, picture(base), 0L)
        verify(manager, never()).readRefills()
    }

    @Test
    fun `the newest record of each kind goes to AAPS at its own time, older ones do not`() {
        answers(record(0, 3, base - 10 * minute, ApexRefillRecord.CANNULA), record(1, 3, base - 12 * minute, ApexRefillRecord.TUBING, raw = 114), record(2, 3, base - 3 * 86_400_000L, ApexRefillRecord.TUBING))
        journal.onHeartbeat(serial, picture(base), 0L)
        assertEquals(setOf(AapsWrite.Refill(base - 12 * minute, cannula = false, units = 2.85), AapsWrite.Refill(base - 10 * minute, cannula = true, units = 0.5)), written.toSet())
        assertEquals(2, written.size)
    }

    @Test
    fun `read once in each half hour of the clock, at 00 and 30`() {
        answers(record(0, 1, base - 60 * minute, ApexRefillRecord.TUBING))
        journal.onHeartbeat(serial, picture(base), 0L)
        journal.onHeartbeat(serial, picture(base + 25 * minute), 0L)
        verify(manager, times(1)).readRefills()
        journal.onHeartbeat(serial, picture(base + 30 * minute), 0L)
        verify(manager, times(2)).readRefills()
    }

    @Test
    fun `the read of a half hour brought nothing - the next heartbeat of that half hour reads again`() {
        whenever(manager.readRefills()).thenReturn(null)
        journal.onHeartbeat(serial, picture(base), 0L)
        verify(manager, times(3)).readRefills()
        answers(record(0, 1, base - 60 * minute, ApexRefillRecord.TUBING))
        journal.onHeartbeat(serial, picture(base + 5 * minute), 0L)
        verify(manager, times(4)).readRefills()
        journal.onHeartbeat(serial, picture(base + 10 * minute), 0L)
        verify(manager, times(4)).readRefills()
    }

    @Test
    fun `AAPS started inside a half hour already read - the first heartbeat reads, again until it comes`() {
        store.putState(serial, RefillJournal.READ_AT_KEY, (base / halfHour).toString())
        whenever(manager.readRefills()).thenReturn(null)
        journal.onHeartbeat(serial, picture(base + 10 * minute), 0L)
        verify(manager, times(3)).readRefills()
        answers(record(0, 1, base - 60 * minute, ApexRefillRecord.TUBING))
        journal.onHeartbeat(serial, picture(base + 15 * minute), 0L)
        verify(manager, times(4)).readRefills()
        journal.onHeartbeat(serial, picture(base + 20 * minute), 0L)
        verify(manager, times(4)).readRefills()
    }

    @Test
    fun `an empty journal - nothing goes to AAPS`() {
        whenever(manager.readRefills()).thenReturn(ApexJournalAnswer(emptyList(), 0))
        journal.onHeartbeat(serial, picture(base), 0L)
        assertTrue(written.isEmpty())
    }

    @Test
    fun `the newest record has no date at every read - it is skipped, the next sound one is taken`() {
        answers(record(0, 2, base - minute, ApexRefillRecord.TUBING, noMonth = true), record(1, 2, base - 86_400_000L, ApexRefillRecord.TUBING))
        journal.onHeartbeat(serial, picture(base), 0L)
        verify(manager, times(3)).readRefills()
        assertEquals(listOf(AapsWrite.Refill(base - 86_400_000L, cannula = false, units = 0.5)), written)
    }

    @Test
    fun `no answer - the refill journal itself does not take the pump as not working`() {
        whenever(manager.readRefills()).thenReturn(null)
        journal.onHeartbeat(serial, picture(base), 0L)
        verify(manager, times(3)).readRefills()
        verify(manager, never()).pumpNotWorking(any())
    }

    @Test
    fun `the reservoir grew - read at every heartbeat until AAPS holds the insulin change of a later tubing record`() {
        answers(record(0, 1, base - 60 * minute, ApexRefillRecord.TUBING))
        journal.onHeartbeat(serial, picture(base), 0L)
        RefillJournal.markGrowth(store, serial, sinceMs = base + 3 * minute, grewAtMs = base + 5 * minute)
        journal.onHeartbeat(serial, picture(base + 5 * minute), 0L)
        verify(manager, times(2)).readRefills()
        assertNotNull(store.state(serial, RefillJournal.WATCH_KEY))

        // The record came, but AAPS did not take it: the watch goes on.
        answers(record(0, 2, base + 6 * minute, ApexRefillRecord.TUBING), record(1, 2, base - 60 * minute, ApexRefillRecord.TUBING))
        whenever(carrier.holds(any())).thenReturn(false)
        journal.onHeartbeat(serial, picture(base + 10 * minute), 0L)
        verify(manager, times(3)).readRefills()
        assertNotNull(store.state(serial, RefillJournal.WATCH_KEY))

        whenever(carrier.holds(any())).thenReturn(true)
        journal.onHeartbeat(serial, picture(base + 15 * minute), 0L)
        verify(manager, times(4)).readRefills()
        assertNull(store.state(serial, RefillJournal.WATCH_KEY))
        journal.onHeartbeat(serial, picture(base + 20 * minute), 0L)
        verify(manager, times(4)).readRefills()
    }

    @Test
    fun `the reservoir grew and no record came in 30 minutes - the watch ends`() {
        answers(record(0, 1, base - 60 * minute, ApexRefillRecord.TUBING))
        RefillJournal.markGrowth(store, serial, sinceMs = base - minute, grewAtMs = base)
        journal.onHeartbeat(serial, picture(base), 0L)
        journal.onHeartbeat(serial, picture(base + 31 * minute), 0L)
        assertNull(store.state(serial, RefillJournal.WATCH_KEY))
    }
}
