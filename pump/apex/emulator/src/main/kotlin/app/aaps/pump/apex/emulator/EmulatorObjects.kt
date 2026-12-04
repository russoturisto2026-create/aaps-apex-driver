package app.aaps.pump.apex.emulator

import app.aaps.pump.apex.emulator.EmulatorFrames.MODE_HISTORY
import app.aaps.pump.apex.emulator.EmulatorFrames.NO_INDEX
import app.aaps.pump.apex.emulator.EmulatorFrames.frame
import app.aaps.pump.apex.emulator.EmulatorFrames.record
import app.aaps.pump.apex.emulator.EmulatorFrames.stamp
import app.aaps.pump.apex.emulator.EmulatorFrames.u16
import app.aaps.pump.apex.emulator.EmulatorFrames.u24

/** The answers to the reads, each built from [pump] as its document in `pump/apex/protocol/` lays it out. */
internal class EmulatorObjects(private val pump: ApexEmulatedPump) {

    /** The frames that answer a read of [objectType] with [parameter]; empty when the pump stays silent (COMMANDS.md §5). */
    fun read(objectType: Int, parameter: Int, nowMs: Long): List<ByteArray> {
        pump.advance(nowMs)
        return when {
            objectType == STATUS_V1 && parameter == NO_PARAMETER     -> listOf(statusV1(nowMs))
            objectType == BOLUS_HISTORY && parameter == NO_PARAMETER -> bolusHistory(objectType, cap = null)
            // The newest record alone (object_0x21_bolus_history.md: `35/A3/01/00`, one frame).
            objectType == BOLUS_HISTORY && parameter == 0            -> bolusHistory(objectType, cap = 1)
            objectType == LATEST_BOLUS && parameter == 1             -> bolusHistory(objectType, cap = ALIAS_FRAMES)
            objectType == DAILY_STATS && parameter == NO_PARAMETER   -> dailyStats(objectType, cap = null)
            objectType == LATEST_DAILY && parameter == 1             -> dailyStats(objectType, cap = ALIAS_FRAMES)
            objectType == PROFILES && parameter == NO_PARAMETER      -> profiles()
            objectType == TBR_COMMAND && parameter == NO_PARAMETER   -> listOf(tbrCommand())
            objectType == TBR_FINISHED && parameter == NO_PARAMETER  -> listOf(tbrFinished())
            objectType == STATUS_V2 && parameter == NO_PARAMETER     -> listOf(statusV2())
            objectType == VERSION && parameter == NO_PARAMETER       -> listOf(version())
            else                                                     -> emptyList()
        }
    }

    /** object_0x00_status_v1.md: 96 bytes, data offsets counted from the object byte. */
    fun statusV1(nowMs: Long): ByteArray {
        val s = pump.settings
        val switches = s[0].toInt()
        val d = ByteArray(STATUS_V1_DATA)
        fun put(at: Int, bytes: ByteArray) = bytes.copyInto(d, at - 2)
        fun put(at: Int, value: Int) {
            d[at - 2] = value.toByte()
        }
        put(2, pump.batteryBars)
        put(3, s[1].toInt())
        put(4, switches and 0x01)
        put(5, s[2].toInt())
        put(6, (s[6].toInt() and 0x03) * 2)
        put(7, switches shr 1 and 1)
        put(8, switches shr 2 and 1)
        put(9, s[3].toInt())
        put(10, s[4].toInt())
        put(11, s[5].toInt())
        put(12, switches shr 3 and 1)
        put(13, if (pump.locked) 1 else 0)
        put(14, pump.activeProfile)
        put(15, switches shr 5 and 1)
        put(16, byteArrayOf(s[8], s[9]))
        put(18, u16(pump.deliveredTodayRaw(nowMs)))
        put(22, byteArrayOf(s[10], s[11]))
        put(26, byteArrayOf(s[12], s[13]))
        put(28, byteArrayOf(s[14], s[15]))
        pump.presets.forEachIndexed { i, raw -> put(30 + 2 * i, u16(raw)) }
        put(46, stamp(pump.snapshotTime(nowMs)))
        put(52, switches shr 6 and 1)
        val tbr = pump.tbr
        put(53, if (tbr != null) 1 else 0)
        put(54, u24(pump.reservoirMilli.coerceAtLeast(0)))
        pump.alarms.take(2).forEachIndexed { i, code -> put(58 + 2 * i, byteArrayOf(code.toByte(), 1)) }
        put(78, if (pump.paused) u16(0xFFFF) else u16(pump.scheduledRateRaw(nowMs)))
        pump.lastStop?.let { put(80, byteArrayOf(it.hour.toByte(), it.minute.toByte())) }
        if (tbr != null) {
            put(82, u16(tbr.rateRaw))
            put(84, u16(if (tbr.absolute) 1 else 0))
            put(86, u16(tbr.quarters * 15))
            put(88, u16(pump.tbrElapsedMinutes(tbr, nowMs)))
        }
        return frame(1, MODE_HISTORY, STATUS_V1.toByte(), NO_INDEX, d)
    }

    /** object_0x21_bolus_history.md: newest first; the alias answers its first ten records only. */
    private fun bolusHistory(objectType: Int, cap: Int?): List<ByteArray> {
        val records = pump.bolusRecords
        if (records.isEmpty()) return listOf(EmulatorFrames.emptyHistory(objectType.toByte()))
        return records.take(cap ?: records.size).mapIndexed { i, r ->
            record(objectType.toByte(), records.size, i, stamp(r.start) + u16(r.askedRaw) + u16(r.givenRaw) + u16(0) + u16(0))
        }
    }

    /** object_0x06_daily_stats.md: one record a day, newest first. */
    private fun dailyStats(objectType: Int, cap: Int?): List<ByteArray> {
        val days = pump.days.entries.toList()
        if (days.isEmpty()) return listOf(EmulatorFrames.emptyHistory(objectType.toByte()))
        return days.take(cap ?: days.size).mapIndexed { i, (date, day) ->
            val data = u16(day.bolusRaw) + u16(day.basalRaw) + u16(day.tempRaw) +
                byteArrayOf((date.year - 2000).toByte(), date.monthValue.toByte(), date.dayOfMonth.toByte(), 0)
            record(objectType.toByte(), days.size, i, data)
        }
    }

    /** object_0x08_basal_profiles.md: eight frames, index 0..7, 48 rates each. */
    private fun profiles(): List<ByteArray> = pump.profiles.mapIndexed { i, rates ->
        record(PROFILES.toByte(), 8, i, rates.fold(ByteArray(0)) { acc, raw -> acc + u16(raw) })
    }

    /** object_0x0a_last_tbr_command.md: kept after the temporary basal ended; all zeros before the first one. */
    private fun tbrCommand(): ByteArray {
        val tbr = pump.lastTbrCommand ?: return frame(0, MODE_HISTORY, TBR_COMMAND.toByte(), 0, ByteArray(20))
        val start = stamp(tbr.start)
        val data = start + byteArrayOf(0) + start + byteArrayOf(if (tbr.absolute) 1 else 0) + u16(tbr.quarters) + u16(tbr.setValue) + u16(tbr.deliveredRaw)
        return frame(0, MODE_HISTORY, TBR_COMMAND.toByte(), 0, data)
    }

    /** object_0x0b_last_finished_tbr.md: the last that ended, with how it ended; all zeros before the first one. */
    private fun tbrFinished(): ByteArray {
        val finished = pump.lastFinishedTbr ?: return frame(0, MODE_HISTORY, TBR_FINISHED.toByte(), 0, ByteArray(26))
        val tbr = finished.tbr
        val start = stamp(tbr.start)
        val data = byteArrayOf(finished.result.toByte()) + start + start + byteArrayOf(if (tbr.absolute) 1 else 0) +
            u16(tbr.quarters) + u16(tbr.setValue) + stamp(finished.end) + u16(tbr.deliveredRaw)
        return frame(0, MODE_HISTORY, TBR_FINISHED.toByte(), 0, data)
    }

    /** object_0x0c_status_v2.md: the battery voltage and the settings screen marker; byte 7 stands at 3. */
    private fun statusV2(): ByteArray {
        val data = ByteArray(20)
        data[3] = pump.batteryCentiVolts.toByte()
        data[4] = pump.screenMarker.toByte()
        data[5] = 3
        return frame(1, MODE_HISTORY, STATUS_V2.toByte(), NO_INDEX, data)
    }

    /** object_0x31_handshake.md: firmware with its low part first, then the protocol, major and minor. */
    private fun version(): ByteArray {
        val firmware = pump.firmware.reversed().map { it.toByte() }.toByteArray()
        return frame(0, MODE_HISTORY, VERSION.toByte(), 0, byteArrayOf(0, 0) + firmware + byteArrayOf(pump.protocolMajor.toByte(), pump.protocolMinor.toByte()))
    }

    companion object {

        const val NO_PARAMETER = 0xAA
        const val STATUS_V1 = 0x00
        const val BOLUS_HISTORY = 0x01
        const val DAILY_STATS = 0x06
        const val PROFILES = 0x08
        const val TBR_COMMAND = 0x0A
        const val TBR_FINISHED = 0x0B
        const val STATUS_V2 = 0x0C
        const val LATEST_BOLUS = 0x21
        const val LATEST_DAILY = 0x26
        const val VERSION = 0x31
        const val ALIAS_FRAMES = 10
        const val STATUS_V1_DATA = 96 - 8
    }
}
