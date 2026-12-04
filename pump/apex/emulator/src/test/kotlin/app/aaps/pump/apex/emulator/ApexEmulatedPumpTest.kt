package app.aaps.pump.apex.emulator

import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/** The pump's own rules, on a clock the test turns: the ones the driver v4 is built on. */
class ApexEmulatedPumpTest {

    private val zone = ZoneOffset.UTC
    private val pump = ApexEmulatedPump(zone = { zone })
    private fun ms(time: String) = LocalDateTime.parse(time).toInstant(zone).toEpochMilli()

    @Test
    fun `a temporary basal - stamped with the status minute, its minutes counted at each new pump minute`() {
        val sent = ms("2026-12-01T10:00:50")
        pump.startTbr(sent, absolute = true, quarters = 1, setValue = 40)
        val tbr = pump.tbr!!
        assertEquals(LocalDateTime.parse("2026-12-01T10:00"), tbr.start)
        assertEquals(0, pump.tbrElapsedMinutes(tbr, ms("2026-12-01T10:00:59")))
        assertEquals(1, pump.tbrElapsedMinutes(tbr, ms("2026-12-01T10:01:00")))
    }

    @Test
    fun `a temporary basal that runs its length ends at its start minute plus the length, result 01`() {
        pump.startTbr(ms("2026-12-01T10:00:50"), absolute = true, quarters = 1, setValue = 40)
        pump.advance(ms("2026-12-01T10:14:59"))
        assertNotNull(pump.tbr)
        pump.advance(ms("2026-12-01T10:15:30"))
        assertNull(pump.tbr)
        val finished = pump.lastFinishedTbr!!
        assertEquals(ApexEmulatedPump.RESULT_ENDED, finished.result)
        assertEquals(LocalDateTime.parse("2026-12-01T10:15"), finished.end)
    }

    @Test
    fun `a cancel - the end is the status time before it, then the status carries the second of the cancel`() {
        pump.startTbr(ms("2026-12-01T10:00:50"), absolute = true, quarters = 2, setValue = 40)
        pump.cancelTbr(ms("2026-12-01T10:05:07"))
        assertEquals(LocalDateTime.parse("2026-12-01T10:05"), pump.lastFinishedTbr!!.end)
        assertEquals(ApexEmulatedPump.RESULT_CANCELLED, pump.lastFinishedTbr!!.result)
        assertEquals(LocalDateTime.parse("2026-12-01T10:05:07"), pump.snapshotTime(ms("2026-12-01T10:05:30")))
        assertEquals(LocalDateTime.parse("2026-12-01T10:06"), pump.snapshotTime(ms("2026-12-01T10:06:01")))
    }

    @Test
    fun `a bolus that gave nothing leaves no record`() {
        pump.writeBolusRecord(LocalDateTime.parse("2026-12-01T10:00:20"), 40, 0)
        assertTrue(pump.bolusRecords.isEmpty())
    }

    @Test
    fun `the pump saved in the middle of a bolus goes on giving it, and its record comes`() {
        val emulator = ApexPumpEmulator(ApexEmulatedPump("12345678"))
        emulator.speed = EmulatorSpeed.REAL
        emulator.bolusOnPump(1.0)
        Thread.sleep(2_500)
        val saved = emulator.saveState()!!
        val back = ApexPumpEmulator.restored(saved, EmulatorSpeed.FAST)
        val end = System.currentTimeMillis() + 5_000
        while (back.pump.bolusRecords.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(10)
        back.settle()
        val record = back.pump.bolusRecords.first()
        assertEquals(40, record.askedRaw)
        assertEquals(40, record.givenRaw)
    }
}
