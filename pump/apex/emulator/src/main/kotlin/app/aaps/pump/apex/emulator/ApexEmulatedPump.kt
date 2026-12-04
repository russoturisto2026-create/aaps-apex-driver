package app.aaps.pump.apex.emulator

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * The pump itself, as `pump/apex/protocol/` describes it: what it holds and how it changes with time and
 * commands. Every method takes the phone time; the pump clock is that time plus [clockOffsetMs], as on the
 * real pump, whose clock is the one the driver last wrote.
 *
 * Amounts are kept in the pump's raw units: 0.025 U for doses and rates, 0.001 U for the reservoir.
 */
class ApexEmulatedPump(
    var serial: String = "12345678",
    private val zone: () -> ZoneId = { ZoneId.systemDefault() }
) {

    /** 1.1.1.0 and protocol 4.12, the bench pump (object_0x31_handshake.md). */
    var firmware = listOf(1, 1, 1, 0)
    var protocolMajor = 4
    var protocolMinor = 12

    /** The Bluetooth password, `000000` for none (COMMANDS.md §4). */
    var password = "000000"
    var clockOffsetMs = 0L

    /** The 16 bytes of the settings, as `35/A1/32` writes them (COMMANDS.md §6.13). */
    var settings: ByteArray = byteArrayOf(0x40, 0x01, 0x00, 0x01, 20, 4, 0x00, 0x01, 0x2c, 0x01, 100, 0x00, 0x40, 0x01, 0xe8.toByte(), 0x03)
    var locked = false
    var paused = false
    var lastStop: LocalDateTime? = null
    val profiles = Array(8) { IntArray(SLOTS) { 40 } }
    var activeProfile = 0
    var presets = IntArray(8)
    var reservoirMilli = 200_000
    var batteryBars = 4
    var batteryCentiVolts = 140
    var screenMarker = 0
    var heartbeatPeriod = 3
    var heartbeatOn = true

    /** Active alarms by code (object_0x00_status_v1.md): under any of them the pump is frozen. */
    val alarms = mutableListOf<Int>()
    val frozen: Boolean get() = alarms.isNotEmpty()

    /** The bolus journal, newest first, 128 records at most (object_0x21_bolus_history.md). */
    val bolusRecords = ArrayDeque<BolusRecord>()

    /** The daily totals by pump date (object_0x06_daily_stats.md). */
    val days = sortedMapOf<LocalDate, Day>(compareByDescending { it })
    var tbr: Tbr? = null
    var lastTbrCommand: Tbr? = null
    var lastFinishedTbr: FinishedTbr? = null

    /**
     * When the status was last rebuilt by an event within its minute: a stop or a resume, a cancel of a
     * temporary basal, a clock write (the driver's `ApexStatusV1.clockSeconds`). A start of a temporary
     * basal, a bolus, a profile or a settings write do not rebuild it.
     */
    internal var eventSnapshot: LocalDateTime? = null
    internal var advancedMs: Long? = null
    internal val carry = DoubleArray(3)

    class BolusRecord(val start: LocalDateTime, val askedRaw: Int, val givenRaw: Int)
    class Day(var bolusRaw: Int = 0, var basalRaw: Int = 0, var tempRaw: Int = 0)
    class Tbr(val start: LocalDateTime, val absolute: Boolean, val quarters: Int, val setValue: Int, val rateRaw: Int, var deliveredRaw: Int = 0)
    class FinishedTbr(val tbr: Tbr, val result: Int, val end: LocalDateTime)

    fun pumpTime(nowMs: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs + clockOffsetMs), zone())

    /** The time the status carries: the start of the minute, or the second of an event within it. */
    fun snapshotTime(nowMs: Long): LocalDateTime {
        val minute = pumpTime(nowMs).truncatedTo(ChronoUnit.MINUTES)
        return eventSnapshot?.takeIf { !it.isBefore(minute) } ?: minute
    }

    /** An event that rebuilds the status at its second, see [eventSnapshot]. */
    fun rebuildAt(nowMs: Long) {
        eventSnapshot = pumpTime(nowMs).truncatedTo(ChronoUnit.SECONDS)
    }

    fun today(nowMs: Long): Day = days.getOrPut(pumpTime(nowMs).toLocalDate()) { Day() }

    /** What the pump gave today, 0.025 U: basal, temporary basal and boluses. */
    fun deliveredTodayRaw(nowMs: Long): Int = today(nowMs).let { it.bolusRaw + it.basalRaw + it.tempRaw }

    fun scheduledRateRaw(nowMs: Long): Int {
        val time = pumpTime(nowMs)
        return profiles[activeProfile][(time.hour * 60 + time.minute) / 30]
    }

    val maxBasalRaw: Int get() = u16(12)
    val maxBolusRaw: Int get() = u16(14)
    val extendedAllowed: Boolean get() = settings[6].toInt() and 1 != 0
    fun u16(at: Int): Int = (settings[at].toInt() and 0xFF) or ((settings[at + 1].toInt() and 0xFF) shl 8)

    /**
     * The basal given from the last call to [nowMs]: the scheduled rate, or the temporary basal's rate,
     * in steps of 0.025 U. Nothing while paused or frozen. A temporary basal that has run its length ends
     * at its end.
     */
    fun advance(nowMs: Long) {
        var from = advancedMs ?: nowMs
        advancedMs = nowMs
        while (from < nowMs) {
            val running = tbr
            val tbrEndMs = running?.let { tbrEndMs(it) }
            val slotEndMs = nextSlotMs(from)
            val to = listOfNotNull(nowMs, slotEndMs, tbrEndMs?.takeIf { it > from }).min()
            if (!paused && !frozen) {
                val rateRaw = running?.rateRaw ?: scheduledRateRaw(from)
                give(from, rateRaw * (to - from) / HOUR_MS.toDouble(), if (running != null) TEMP else BASAL)
            }
            if (running != null && tbrEndMs != null && to >= tbrEndMs) finishTbr(to, RESULT_ENDED, pumpTime(tbrEndMs))
            from = to
        }
    }

    /** [units] in raw steps given as [kind]; whole steps reach the counters and the reservoir. */
    fun give(nowMs: Long, raw: Double, kind: Int) {
        carry[kind] += raw
        val steps = carry[kind].toInt()
        if (steps == 0) return
        carry[kind] -= steps
        val day = today(nowMs)
        when (kind) {
            BOLUS -> day.bolusRaw += steps
            BASAL -> day.basalRaw += steps
            else  -> day.tempRaw += steps
        }
        if (kind == TEMP) tbr?.let { it.deliveredRaw += steps }
        reservoirMilli -= steps * 25
        // The pump stops at 5.000 U with the empty reservoir alarm (object_0x00_status_v1.md).
        if (reservoirMilli <= EMPTY_AT_MILLI && EMPTY_RESERVOIR !in alarms) alarms += EMPTY_RESERVOIR
    }

    fun startTbr(nowMs: Long, absolute: Boolean, quarters: Int, setValue: Int): Boolean {
        advance(nowMs)
        val rateRaw = if (absolute) setValue else (scheduledRateRaw(nowMs) * setValue + 50) / 100
        if (rateRaw > maxBasalRaw) return false
        tbr?.let { finishTbr(nowMs, RESULT_CANCELLED, snapshotTime(nowMs)) }
        // Stamped with the status time: a set does not rebuild it (object_0x00_status_v1.md).
        val started = Tbr(snapshotTime(nowMs), absolute, quarters, setValue, rateRaw)
        tbr = started
        lastTbrCommand = started
        return true
    }

    fun cancelTbr(nowMs: Long) {
        advance(nowMs)
        // The end is the status time before the cancel rebuilds it (object_0x0b_last_finished_tbr.md).
        if (tbr != null) finishTbr(nowMs, RESULT_CANCELLED, snapshotTime(nowMs))
        rebuildAt(nowMs)
    }

    private fun finishTbr(nowMs: Long, result: Int, end: LocalDateTime) {
        val ended = tbr ?: return
        lastFinishedTbr = FinishedTbr(ended, result, end)
        tbr = null
    }

    /**
     * The end of a temporary basal that runs its length: the pump minute of its start plus its length, so it
     * is shorter than ordered by the seconds the command came into its minute.
     */
    fun tbrEndMs(tbr: Tbr): Long = tbr.start.truncatedTo(ChronoUnit.MINUTES).plusMinutes(tbr.quarters * 15L).atZone(zone()).toInstant().toEpochMilli() - clockOffsetMs

    /** Minutes gone of [tbr] at [nowMs]: 0 at the start, one more at each new pump minute (the driver's `TbrFacts.startFromStatus`). */
    fun tbrElapsedMinutes(tbr: Tbr, nowMs: Long): Int =
        ChronoUnit.MINUTES.between(tbr.start.truncatedTo(ChronoUnit.MINUTES), pumpTime(nowMs).truncatedTo(ChronoUnit.MINUTES)).toInt()

    /** A bolus record, stamped with its start minute and second 59, 58 for a second one in that minute; a bolus that gave nothing has none. */
    fun writeBolusRecord(start: LocalDateTime, askedRaw: Int, givenRaw: Int) {
        if (givenRaw <= 0) return
        val minute = start.truncatedTo(ChronoUnit.MINUTES)
        val inMinute = bolusRecords.count { it.start.truncatedTo(ChronoUnit.MINUTES) == minute }
        bolusRecords.addFirst(BolusRecord(minute.withSecond(59 - inMinute), askedRaw, givenRaw))
        while (bolusRecords.size > JOURNAL_SIZE) bolusRecords.removeLast()
    }

    fun setClock(nowMs: Long, time: LocalDateTime) {
        advance(nowMs)
        clockOffsetMs = time.atZone(zone()).toInstant().toEpochMilli() - nowMs
        rebuildAt(nowMs)
    }

    fun pause(nowMs: Long, stop: Boolean) {
        advance(nowMs)
        paused = stop
        if (stop) lastStop = pumpTime(nowMs)
        rebuildAt(nowMs)
    }

    private fun nextSlotMs(fromMs: Long): Long {
        val time = pumpTime(fromMs)
        val slotStart = time.truncatedTo(ChronoUnit.HOURS).plusMinutes(if (time.minute >= 30) 30 else 0)
        return slotStart.plusMinutes(30).atZone(zone()).toInstant().toEpochMilli() - clockOffsetMs
    }

    companion object {

        const val SLOTS = 48
        const val JOURNAL_SIZE = 128
        const val BOLUS = 0
        const val BASAL = 1
        const val TEMP = 2
        const val RESULT_ENDED = 1
        const val RESULT_KEYPAD = 2
        const val RESULT_CANCELLED = 3
        const val EMPTY_RESERVOIR = 13
        const val OCCLUSION = 8
        const val LOW_BATTERY = 1
        const val EMPTY_AT_MILLI = 5_000
        const val HOUR_MS = 3_600_000L
    }
}
