package app.aaps.pump.apex.emulator

import app.aaps.pump.apex.protocol.CrcUtil
import java.time.LocalDateTime

/**
 * The frames the pump sends, built byte by byte as `pump/apex/protocol/` describes them. Nothing here
 * comes from the driver's own encoders: a frame the driver reads wrongly must not be built as wrongly.
 *
 * Every answer frame: `AA <length> <count> <mode> <object> <index> <data…> <crc16 LE>`.
 */
internal object EmulatorFrames {

    const val MARKER: Byte = 0xAA.toByte()
    const val MODE_CONTROL: Byte = 0xA1.toByte()
    const val MODE_HISTORY: Byte = 0xA3.toByte()
    const val MODE_HEARTBEAT: Byte = 0xA5.toByte()
    const val NO_INDEX: Byte = 0xAA.toByte()
    const val ACK: Byte = 0x55
    const val REJECTED: Byte = 0xA5.toByte()
    const val BOLUS_PROGRESS: Byte = 0xA0.toByte()
    const val BOLUS_COMPLETED: Byte = 0xAA.toByte()

    /** One answer frame around [data], its length the real length (COMMANDS.md §1). */
    fun frame(count: Int, mode: Byte, objectType: Byte, index: Byte, data: ByteArray): ByteArray {
        val raw = ByteArray(6 + data.size + 2)
        raw[0] = MARKER
        raw[1] = raw.size.toByte()
        raw[2] = count.toByte()
        raw[3] = mode
        raw[4] = objectType
        raw[5] = index
        data.copyInto(raw, 6)
        return withCrc(raw)
    }

    fun withCrc(raw: ByteArray): ByteArray {
        CrcUtil.crc16ModbusLeBytes(raw, raw.size - 2).copyInto(raw, raw.size - 2)
        return raw
    }

    /** The acknowledgement: the echo of the command, or `00 00` when it has none to echo (COMMANDS.md §2). */
    fun ack(echo: ByteArray?): ByteArray = frame(0, MODE_CONTROL, ACK, NO_INDEX, echo ?: ByteArray(2))

    /** The refusal: always ten bytes, its echo two zeros (COMMANDS.md §2). */
    fun rejected(): ByteArray = frame(0, MODE_CONTROL, REJECTED, NO_INDEX, ByteArray(2))

    /** Progress of a running bolus, the delivered amount so far (object_a1_a0_bolus_progress.md). */
    fun progress(deliveredRaw: Int): ByteArray = frame(0, MODE_CONTROL, BOLUS_PROGRESS, NO_INDEX, u16(deliveredRaw))

    /** A bolus came to its end (object_a1_aa_bolus_complete.md). */
    fun completed(deliveredRaw: Int): ByteArray = frame(0, MODE_CONTROL, BOLUS_COMPLETED, NO_INDEX, u16(deliveredRaw))

    /** The heartbeat: eight bytes, the length field two below them (object_a5_03_heartbeat.md). */
    fun heartbeat(periodMinutes: Int): ByteArray = withCrc(byteArrayOf(MARKER, 0x06, 0x00, MODE_HEARTBEAT, periodMinutes.toByte(), 0x00, 0, 0))

    /** A history with no record: count 0, index 0 and `ff ff` (COMMANDS.md §5). */
    fun emptyHistory(objectType: Byte): ByteArray = frame(0, MODE_HISTORY, objectType, 0, byteArrayOf(-1, -1))

    /** One record of a history burst: the count of all records the pump holds, the record's index. */
    fun record(objectType: Byte, count: Int, index: Int, record: ByteArray): ByteArray =
        frame(count, MODE_HISTORY, objectType, index.toByte(), record)

    /** A pump time as the pump writes it: year after 2000, month, day, hour, minute, second. */
    fun stamp(time: LocalDateTime?): ByteArray =
        if (time == null) ByteArray(6)
        else byteArrayOf((time.year - 2000).toByte(), time.monthValue.toByte(), time.dayOfMonth.toByte(), time.hour.toByte(), time.minute.toByte(), time.second.toByte())

    fun u16(value: Int): ByteArray = byteArrayOf(value.toByte(), (value shr 8).toByte())

    fun u24(value: Int): ByteArray = byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte())
}
