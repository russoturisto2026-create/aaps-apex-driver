package app.aaps.pump.apex.emulator

import app.aaps.core.interfaces.pump.emulator.EmulatedAlarm
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.pump.apex.link.ApexBleCallback
import app.aaps.pump.apex.protocol.ApexBasalProfile
import app.aaps.pump.apex.protocol.ApexBolusRecord
import app.aaps.pump.apex.protocol.ApexDailyRecord
import app.aaps.pump.apex.protocol.ApexFinishedTbr
import app.aaps.pump.apex.protocol.ApexFrame
import app.aaps.pump.apex.protocol.ApexResponseFrame
import app.aaps.pump.apex.protocol.ApexStatusV1
import app.aaps.pump.apex.protocol.ApexTbrStatus
import app.aaps.pump.apex.protocol.ApexVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The emulated pump against the real bytes of `pump/apex/protocol/` and against the driver's decoders, which
 * were made on real captures: a frame they read as the pump's is the pump's.
 */
class ApexPumpEmulatorTest {

    private val serial = "12345678"
    private val emulator = ApexPumpEmulator(ApexEmulatedPump(serial))
    private val frames = CopyOnWriteArrayList<ByteArray>()
    private var connected = 0
    private var dropped = 0
    private var refused = 0

    init {
        emulator.setCallback(object : ApexBleCallback {
            override fun onConnected() {
                connected++
            }

            override fun onDisconnected() {
                dropped++
            }

            override fun onDataReceived(chunk: ByteArray) {
                frames += chunk
            }

            override fun onSendError(reason: String) = Unit
            override fun onAuthenticationRejected() {
                refused++
            }
        })
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "not seen: $what" }
            Thread.sleep(5)
        }
    }

    private fun connect() {
        assertTrue(emulator.connect(ApexPumpEmulator.ADDRESS))
        waitFor("the link") { emulator.isConnected }
    }

    /** Ask the pump and wait for [answers] frames; the frames it gave. */
    private fun ask(group: Int, mode: Int, opcode: Int, parameter: Int = 0xAA, payload: ByteArray = ByteArray(0), answers: Int = 1): List<ByteArray> {
        frames.clear()
        emulator.write(ApexFrame.buildRequest(group.toByte(), mode.toByte(), opcode.toByte(), ApexFrame.identityOf(serial), parameter.toByte(), payload))
        waitFor("$answers frame(s) to 0x%02x".format(opcode)) { frames.size >= answers }
        return frames.toList()
    }

    private fun control(opcode: Int, payload: ByteArray = ByteArray(0)) = ask(0x35, 0xA1, opcode, payload = payload).first()
    private fun read(opcode: Int, parameter: Int = 0xAA, answers: Int = 1) = ask(0x35, 0xA3, opcode, parameter, answers = answers)
    private fun status() = ApexStatusV1.decode(ApexResponseFrame(read(0x00).single()))!!

    @Test
    fun `the fixed frames are byte for byte those of the captures`() {
        assertEquals("aa0a00a155aa0000ec39", hex(EmulatorFrames.ack(null)))
        assertEquals("aa0a00a1a5aa0000df39", hex(EmulatorFrames.rejected()))
        assertEquals("aa0a00a30300ffffa5e1", hex(EmulatorFrames.emptyHistory(0x03)))
        assertEquals("aa0600a5030080c2", hex(EmulatorFrames.heartbeat(3)))
        assertEquals("aa0a00a1aaaa0200dd4d", hex(EmulatorFrames.completed(2)))
        assertEquals("aa0a00a1a0aa0000dff5", hex(EmulatorFrames.progress(0)))
    }

    @Test
    fun `a bolus - acknowledged with its echo as on 07 09 2026, given portion by portion, then its record`() {
        connect()
        val before = status().deliveredTodayUnits
        assertEquals("aa0b00a155aa2800007949", hex(control(0x12, byteArrayOf(0x28, 0x00, 0x00))))
        waitFor("the completion") { frames.any { it[4] == EmulatorFrames.BOLUS_COMPLETED } }
        assertEquals(20, frames.count { it[4] == EmulatorFrames.BOLUS_PROGRESS })
        val record = ApexBolusRecord.decode(ApexResponseFrame(read(0x01, parameter = 0x00).single()))!!
        assertEquals(40, record.rawRequested)
        assertEquals(40, record.rawDelivered)
        assertEquals(1.0, status().deliveredTodayUnits - before, 0.03)
    }

    @Test
    fun `a temporary basal - running in the status and in 0x0A, cancelled by command in 0x0B`() {
        connect()
        control(0x02, byteArrayOf(0x01, 0x04, 0x00, 0x00))
        assertTrue(status().tbrActive)
        val command = ApexTbrStatus.decode(ApexResponseFrame(read(0x0A).single()))!!
        assertEquals(0.0, command.rate!!, 1e-9)
        assertEquals(60, command.durationMinutes)
        control(0x05)
        assertFalse(status().tbrActive)
        val finished = ApexFinishedTbr.decode(ApexResponseFrame(read(0x0B).single()))!!
        assertEquals(3, finished.result)
    }

    @Test
    fun `refusals - above the pump's maximum bolus, and a bolus under an alarm, while a temporary basal is taken`() {
        connect()
        assertEquals(EmulatorFrames.REJECTED, control(0x12, byteArrayOf(0xE9.toByte(), 0x03, 0x00))[4])
        emulator.raise(EmulatedAlarm.EMPTY_RESERVOIR)
        assertEquals(EmulatorFrames.REJECTED, control(0x12, byteArrayOf(0x28, 0x00, 0x00))[4])
        assertEquals(EmulatorFrames.ACK, control(0x02, byteArrayOf(0x01, 0x02, 0x78, 0x00))[4])
        assertTrue(status().tbrActive)
    }

    @Test
    fun `the password - a wrong one is refused, a new one drops the link and is taken at the next`() {
        emulator.pump.password = "424242"
        emulator.setPassword("111111")
        emulator.connect(ApexPumpEmulator.ADDRESS)
        waitFor("the refusal") { refused == 1 }
        emulator.setPassword("424242")
        connect()
        // 553149 − 65536 = 487613 (COMMANDS.md §6.14).
        control(0x35, byteArrayOf(5, 5, 3, 1, 4, 9))
        waitFor("the link dropped") { !emulator.isConnected }
        assertEquals("487613", emulator.pump.password)
        emulator.setPassword("487613")
        connect()
    }

    @Test
    fun `the version, the profiles and the newest days read as the driver reads them`() {
        connect()
        val version = ApexVersion.decode(ApexResponseFrame(read(0x31).single()))!!
        assertEquals("4.12", version.protocolText)
        val profiles = read(0x08, answers = 8).map { ApexBasalProfile.decode(ApexResponseFrame(it))!! }
        assertEquals(8, profiles.size)
        status()
        val day = ApexDailyRecord.decode(ApexResponseFrame(read(0x26, parameter = 0x01).first()))!!
        assertTrue(day.hasDate)
    }

    @Test
    fun `a lost command does nothing, a lost answer does the command and says nothing`() {
        connect()
        emulator.loseCommand(EmulatedCommand.TEMP_BASAL_START)
        emulator.loseAnswer(EmulatedCommand.TEMP_BASAL_STOP)
        frames.clear()
        emulator.write(ApexFrame.buildRequest(0x35, 0xA1.toByte(), 0x02, ApexFrame.identityOf(serial), payload = byteArrayOf(0x01, 0x04, 0x00, 0x00)))
        emulator.settle()
        assertTrue(frames.isEmpty())
        assertFalse(status().tbrActive)
        control(0x02, byteArrayOf(0x01, 0x04, 0x00, 0x00))
        frames.clear()
        emulator.write(ApexFrame.buildRequest(0x35, 0xA1.toByte(), 0x05, ApexFrame.identityOf(serial)))
        emulator.settle()
        assertTrue(frames.isEmpty())
        assertFalse(status().tbrActive)
    }
}
