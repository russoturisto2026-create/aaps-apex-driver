package app.aaps.pump.apex.emulator

import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.pump.apex.protocol.CrcUtil
import java.time.LocalDateTime

/**
 * A request as the pump takes it (COMMANDS.md): a frame with a wrong CRC or another pump's serial gets
 * silence, a read gets its object, a control command an acknowledgement, a refusal or silence.
 *
 * What the pump does besides answering (a bolus that runs on, a link it drops) is told to [effects].
 */
internal class EmulatorCommands(private val pump: ApexEmulatedPump, private val effects: Effects) {

    interface Effects {

        /** A bolus of [askedRaw] was accepted at [nowMs]: it runs on, portion by portion. */
        fun bolusStarted(nowMs: Long, askedRaw: Int)

        /** A running bolus is to stop; false when none runs. */
        fun bolusStop(nowMs: Long): Boolean

        /** The pump restarts its Bluetooth after a new password (COMMANDS.md §6.14). */
        fun passwordChanged()

        /** The heartbeat period or its switch changed (COMMANDS.md §6.15). */
        fun heartbeatChanged()
    }

    private val objects = EmulatorObjects(pump)

    /** A parsed request: [group], [mode], [opcode], [parameter], [payload]. */
    class Request(val group: Int, val mode: Int, val opcode: Int, val parameter: Int, val payload: ByteArray)

    /** The request in [raw], or null when the pump would not take it as one: silence. */
    fun parse(raw: ByteArray): Request? {
        if (raw.size < HEADER + 2 || !CrcUtil.isFrameValid(raw)) return null
        val length = (raw[1].toInt() and 0xFF) or ((raw[2].toInt() and 0xFF) shl 8)
        if (length != raw.size) return null
        if (String(raw, 6, 12, Charsets.US_ASCII) != "APEX" + pump.serial) return null
        return Request(raw[0].toInt() and 0xFF, raw[3].toInt() and 0xFF, raw[4].toInt() and 0xFF, raw[5].toInt() and 0xFF, raw.copyOfRange(HEADER, raw.size - 2))
    }

    /** What the request is, for the faults a test sets; null for one no fault names. */
    fun kindOf(r: Request): EmulatedCommand? = when {
        r.mode == READ && r.opcode in STATUS_READS               -> EmulatedCommand.STATUS
        r.mode != CONTROL                                        -> null
        r.group == CANCEL_GROUP && r.opcode == 0x02              -> EmulatedCommand.BOLUS_STOP
        r.opcode == 0x12                                         -> EmulatedCommand.BOLUS_START
        r.opcode == 0x02                                         -> EmulatedCommand.TEMP_BASAL_START
        r.opcode == 0x05                                         -> EmulatedCommand.TEMP_BASAL_STOP
        r.opcode == 0x00 || r.opcode == 0x04                     -> EmulatedCommand.BASAL_PROFILE
        else                                                     -> null
    }

    /** The frames that answer [r], after the pump has done what it says. */
    fun answer(r: Request, nowMs: Long): List<ByteArray> {
        if (r.mode == READ) return objects.read(r.opcode, r.parameter, nowMs)
        if (r.mode != CONTROL) return emptyList()
        // A locked pump refuses every command (COMMANDS.md §2).
        if (pump.locked) return listOf(EmulatorFrames.rejected())
        val p = r.payload
        return when {
            r.group == CANCEL_GROUP && r.opcode == 0x02 -> cancelBolus(nowMs)
            r.opcode == 0x12 && p.size == 3             -> bolus(nowMs, u16(p, 0))
            r.opcode == 0x02 && p.size == 4             -> tempBasal(nowMs, p[0].toInt() == 1, p[1].toInt() and 0xFF, u16(p, 2))
            r.opcode == 0x05 && p.isEmpty()             -> done { pump.cancelTbr(nowMs) }
            r.opcode == 0x00 && p.size == 96            -> done { pump.profiles[pump.activeProfile] = IntArray(48) { u16(p, it * 2) } }
            r.opcode == 0x04 && p.size == 1             -> done { pump.advance(nowMs); pump.activeProfile = p[0].toInt() and 7 }
            r.opcode == 0x11 && p.size == 16            -> done { pump.presets = IntArray(8) { u16(p, it * 2) } }
            r.opcode == 0x21 && p.size == 1             -> done { pump.pause(nowMs, p[0].toInt() == 1) }
            r.opcode == 0x31 && p.size == 6             -> done { pump.setClock(nowMs, timeOf(p)) }
            r.opcode == 0x32 && p.size == 16            -> done { pump.settings = p.copyOf() }
            r.opcode == 0x33 && p.size == 2             -> done { pump.heartbeatPeriod = p[0].toInt(); pump.heartbeatOn = p[1].toInt() == 0; effects.heartbeatChanged() }
            r.opcode == 0x34 && p.size == 16            -> done { pump.screenMarker = p[0].toInt() }
            r.opcode == 0x35 && p.size == 6             -> password(p)
            // A payload of the wrong length is refused: the pump checks it (COMMANDS.md §2).
            r.opcode in KNOWN_CONTROLS                  -> listOf(EmulatorFrames.rejected())
            else                                        -> emptyList()
        }
    }

    /**
     * COMMANDS.md §6.6: refused above the pump's own maximum, with too little insulin, and under an alarm
     * (07.09.2026 12:13:01, a bolus at the empty reservoir). The acknowledgement echoes the payload.
     */
    private fun bolus(nowMs: Long, askedRaw: Int): List<ByteArray> {
        pump.advance(nowMs)
        if (askedRaw <= 0 || askedRaw > pump.maxBolusRaw || pump.frozen || pump.paused || askedRaw * 25 > pump.reservoirMilli) return listOf(EmulatorFrames.rejected())
        effects.bolusStarted(nowMs, askedRaw)
        return listOf(EmulatorFrames.ack(EmulatorFrames.u16(askedRaw) + byteArrayOf(0)))
    }

    /**
     * COMMANDS.md §6.9: a running bolus stops, with no completion frame. Sent with none running, the pump
     * writes a record from nowhere, asked 0 and given raw 2.
     */
    private fun cancelBolus(nowMs: Long): List<ByteArray> {
        if (!effects.bolusStop(nowMs)) pump.writeBolusRecord(pump.pumpTime(nowMs), 0, 2)
        return listOf(EmulatorFrames.ack(null))
    }

    /** COMMANDS.md §6.2: refused above the pump's maximum basal; taken under an alarm too, and then nothing is given. */
    private fun tempBasal(nowMs: Long, absolute: Boolean, quarters: Int, value: Int): List<ByteArray> =
        if (pump.startTbr(nowMs, absolute, quarters, value)) listOf(EmulatorFrames.ack(null)) else listOf(EmulatorFrames.rejected())

    /** COMMANDS.md §6.14: six digits of the new password plus 65536; the link drops soon after the acknowledgement. */
    private fun password(p: ByteArray): List<ByteArray> {
        val digits = p.joinToString("") { (it.toInt() and 0xFF).toString() }.toIntOrNull() ?: return listOf(EmulatorFrames.rejected())
        pump.password = (digits - 65_536).toString().padStart(6, '0')
        effects.passwordChanged()
        return listOf(EmulatorFrames.ack(null))
    }

    private inline fun done(action: () -> Unit): List<ByteArray> {
        action()
        return listOf(EmulatorFrames.ack(null))
    }

    private fun timeOf(p: ByteArray) = LocalDateTime.of(2000 + p[0], p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4].toInt(), p[5].toInt())

    private fun u16(p: ByteArray, at: Int) = (p[at].toInt() and 0xFF) or ((p[at + 1].toInt() and 0xFF) shl 8)

    companion object {

        const val HEADER = 18
        const val READ = 0xA3
        const val CONTROL = 0xA1
        const val CANCEL_GROUP = 0x55

        /** The reads of what the pump runs now: its status and its temporary basal, not its history. */
        val STATUS_READS = setOf(0x00, 0x0A, 0x0C)
        val KNOWN_CONTROLS = setOf(0x00, 0x02, 0x04, 0x05, 0x11, 0x12, 0x13, 0x14, 0x15, 0x21, 0x31, 0x32, 0x33, 0x34, 0x35)
    }
}
