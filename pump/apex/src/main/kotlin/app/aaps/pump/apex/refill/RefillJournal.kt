package app.aaps.pump.apex.refill

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.ApexConst
import app.aaps.pump.apex.aaps.AapsCarrier
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.clock.ApexClock
import app.aaps.pump.apex.keys.ApexBooleanKey
import app.aaps.pump.apex.manager.ApexManager
import app.aaps.pump.apex.protocol.ApexJournalAnswer
import app.aaps.pump.apex.protocol.ApexRead
import app.aaps.pump.apex.protocol.ApexRefillRecord
import app.aaps.pump.apex.pulse.PumpPicture
import app.aaps.pump.apex.pulse.ReadAgain
import app.aaps.pump.apex.store.ApexStore
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.pump.apex.trace.ApexTraceCat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * The newest tubing and cannula records of the pump's refill journal, as the insulin and the cannula changes,
 * see [AapsCarrier]. Read at every heartbeat until it comes: after AAPS started or another pump was connected, in
 * each half hour of the clock (from :00 and :30), and after the reservoir grew until AAPS holds the insulin change,
 * see [markGrowth]. An answer with no record it can read is only logged; a silent pump is counted by the exchange.
 */
@SingleIn(AppScope::class)
@Inject
class RefillJournal(
    private val aapsLogger: AAPSLogger,
    private val manager: ApexManager,
    private val store: ApexStore,
    private val preferences: Preferences,
    private val carrier: AapsCarrier,
    private val trace: ApexTrace
) {

    /** The pump whose journal came since AAPS started: the first heartbeat of a link reads until it comes. */
    @Volatile private var readSinceStart: String? = null

    /** After a reconciliation that succeeded: [picture] is its picture. */
    fun onHeartbeat(serial: String, picture: PumpPicture, offsetMs: Long) {
        if (!preferences.get(ApexBooleanKey.RefillEvent)) return store.putState(serial, WATCH_KEY, null)
        val nowMs = picture.heartbeatAtMs
        val watch = runningWatch(serial, nowMs)
        val halfHour = Math.floorDiv(nowMs + offsetMs, ApexConst.REFILL_READ_EVERY_MS)
        if (watch == null && readSinceStart == serial && store.state(serial, READ_AT_KEY)?.toLongOrNull() == halfHour) return

        val read = ReadAgain.journal(aapsLogger, "refill journal", manager::readRefills, ::notRead, ::newestBroken) ?: return
        store.putState(serial, READ_AT_KEY, halfHour.toString())
        readSinceStart = serial
        val sound = read.answer.entries.map { it.record }.filterNot { it.dateBroken }
        sound.filter { it.kind != ApexRefillRecord.TUBING && it.kind != ApexRefillRecord.CANNULA }
            .forEach { aapsLogger.warn(LTag.PUMP, "Apex: refill record ${it.index} of kind ${it.kind}, not known, skipped") }
        sound.firstOrNull { it.kind == ApexRefillRecord.CANNULA }?.let { hand(serial, it, offsetMs, nowMs) }
        val tubing = sound.firstOrNull { it.kind == ApexRefillRecord.TUBING } ?: return
        val write = hand(serial, tubing, offsetMs, nowMs)
        if (watch == null || write.atMs <= watch.sinceMs || !carrier.holds(write)) return
        val cannula = sound.filter { it.kind == ApexRefillRecord.CANNULA && it.clockSeconds >= tubing.clockSeconds }.sumOf { it.units }
        closeWatch(serial, picture, tubing, cannula, write.atMs)
    }

    /** The watch after a growth, or null; one older than [ApexConst.REFILL_WATCH_MS] ends here. */
    private fun runningWatch(serial: String, nowMs: Long): Watch? {
        val watch = Watch.decode(store.state(serial, WATCH_KEY)) ?: return null
        if (nowMs - watch.grewAtMs <= ApexConst.REFILL_WATCH_MS) return watch
        aapsLogger.warn(LTag.PUMP, "Apex: the reservoir grew at ${watch.grewAtMs}, no new tubing record came in the refill journal since")
        trace.event(ApexTraceCat.STATE, "refill_watch", "state" to "no_record", "grewAt" to watch.grewAtMs)
        store.putState(serial, WATCH_KEY, null)
        return null
    }

    /**
     * The tubing record of the growth is in AAPS: the level against full less primed goes to the log. [cannulaUnits]:
     * the cannula fills since the tubing one, they come out of the new reservoir too.
     */
    private fun closeWatch(serial: String, picture: PumpPicture, tubing: ApexRefillRecord, cannulaUnits: Double, tubingAtMs: Long) {
        val left = picture.status.status.reservoirUnits
        val expected = ApexRefillRecord.FULL_RESERVOIR_UNITS - tubing.units - cannulaUnits
        aapsLogger.info(LTag.PUMP, "Apex: the reservoir grew, its tubing record at $tubingAtMs: the pump holds $left U, full less tubing ${tubing.units} U and cannula $cannulaUnits U is $expected U")
        trace.event(ApexTraceCat.STATE, "refill_watch", "state" to "record", "at" to tubingAtMs, "left" to left, "primed" to tubing.units, "cannula" to cannulaUnits)
        store.putState(serial, WATCH_KEY, null)
    }

    /** [record] to AAPS, at its moment on the phone's clock. */
    private fun hand(serial: String, record: ApexRefillRecord, offsetMs: Long, nowMs: Long): AapsWrite.Refill {
        val atMs = ApexClock.momentOfStamp(store, serial, record.clockSeconds, offsetMs, nowMs)
        val write = AapsWrite.Refill(atMs, cannula = record.kind == ApexRefillRecord.CANNULA, units = record.units)
        carrier.carry(write, serial)
        return write
    }

    private fun notRead(why: String) = aapsLogger.warn(LTag.PUMP, "Apex: $why; the refill journal waits for the next read")

    /** The newest records with no date: a cell read while the pump writes it. One deeper is old, it is skipped. */
    private fun newestBroken(answer: ApexJournalAnswer<ApexRefillRecord>): List<ApexRead<ApexRefillRecord>> =
        answer.entries.takeWhile { it.record.dateBroken }

    /** The reservoir grew at [grewAtMs]; the status before it was read at [sinceMs]. */
    private class Watch(val sinceMs: Long, val grewAtMs: Long) {

        fun encode(): String = "$sinceMs;$grewAtMs"

        companion object {

            fun decode(text: String?): Watch? {
                val parts = text?.split(';') ?: return null
                return Watch(parts.getOrNull(0)?.toLongOrNull() ?: return null, parts.getOrNull(1)?.toLongOrNull() ?: return null)
            }
        }
    }

    companion object {

        internal const val WATCH_KEY = "refill_watch"
        internal const val READ_AT_KEY = "refill_read_at"

        /** The reservoir grew at [grewAtMs] since the status read at [sinceMs]. A watch still running stays. */
        fun markGrowth(store: ApexStore, serial: String, sinceMs: Long, grewAtMs: Long) {
            val running = Watch.decode(store.state(serial, WATCH_KEY))
            if (running != null && grewAtMs - running.grewAtMs <= ApexConst.REFILL_WATCH_MS) return
            store.putState(serial, WATCH_KEY, Watch(sinceMs, grewAtMs).encode())
        }
    }
}
