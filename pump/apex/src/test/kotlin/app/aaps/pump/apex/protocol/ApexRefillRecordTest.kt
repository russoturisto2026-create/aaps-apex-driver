package app.aaps.pump.apex.protocol

import app.aaps.pump.apex.protocol.CrcUtilTest.Companion.hexToBytes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

/** Refill journal records as the pumps sent them. */
class ApexRefillRecordTest {

    @AfterEach
    fun plainStamps() {
        ApexStamp.digits = false
    }

    private fun frame(hex: String): ApexResponseFrame = ApexResponseParser().feed(hexToBytes(hex)).single()

    private fun key(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        calendar.clear()
        calendar.set(year, month - 1, day, hour, minute, 0)
        return calendar.timeInMillis / 1000L
    }

    @Test
    fun `a new reservoir on 4_12 - tubing, plain stamp, primed units`() {
        // The first record after an empty journal; the pump then held 30.125 U.
        val record = ApexRefillRecord.decode(frame("aa1201a304001a0817111100192b0100d455"))!!
        assertEquals(ApexRefillRecord.TUBING, record.kind)
        assertEquals(key(2026, 8, 23, 17, 17), record.clockSeconds)
        assertEquals(275.825, record.units, 1e-9)
        assertFalse(record.dateBroken)
    }

    @Test
    fun `a filled cannula on 4_12`() {
        val record = ApexRefillRecord.decode(frame("aa1209a304061a09030c2500200000007a0b"))!!
        assertEquals(ApexRefillRecord.CANNULA, record.kind)
        assertEquals(6, record.index)
        assertEquals(key(2026, 9, 3, 12, 37), record.clockSeconds)
        assertEquals(0.8, record.units, 1e-9)
    }

    @Test
    fun `a record on 4_10 - the stamp in digits`() {
        ApexStamp.digits = true
        val record = ApexRefillRecord.decode(frame("aa1219a30400250120133200d01e0100df21"))!!
        assertEquals(ApexRefillRecord.TUBING, record.kind)
        assertEquals(key(2025, 1, 20, 13, 32), record.clockSeconds)
        assertEquals(197.2, record.units, 1e-9)
    }

    @Test
    fun `an empty journal - a short frame of count 0, no record`() {
        val empty = frame("aa0a00a30400ffffa495")
        assertEquals(0, empty.recordCount)
        assertNull(ApexRefillRecord.decode(empty))
    }

    @Test
    fun `a stamp with no month - the date is broken`() {
        val raw = hexToBytes("aa1201a304001a0817111100192b0100d455")
        raw[7] = 0
        val crc = CrcUtil.crc16ModbusLeBytes(raw, raw.size - 2)
        raw[raw.size - 2] = crc[0]
        raw[raw.size - 1] = crc[1]
        assertTrue(ApexRefillRecord.decode(ApexResponseFrame(raw))!!.dateBroken)
    }
}
