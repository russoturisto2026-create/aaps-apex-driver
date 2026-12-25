package app.aaps.pump.apex.bolus

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.clock.ApexClock
import app.aaps.pump.apex.protocol.ApexBolusRecord
import app.aaps.pump.apex.protocol.ApexDailyRecord
import app.aaps.pump.apex.protocol.ApexFrame
import app.aaps.pump.apex.protocol.ApexJournalAnswer
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.protocol.ApexResponseFrame
import app.aaps.pump.apex.statistics.StatisticsDays
import app.aaps.pump.apex.store.ApexStore
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.pump.apex.trace.ApexTraceCat
import kotlin.math.abs

/**
 * The bolus journal of the pump failed: the whole journal, the same at every read, does not hold the records
 * of the driver's copy under its new ones, see [BolusCells.newIn]. The pump lost records, or gave old ones back.
 *
 * Our boluses are the fact: their rows stay as they are, and no record of the pump goes to AAPS. Three
 * numbers since the last reconciliation are held against each other: our boluses, the records of the pump's
 * journal and the move of its statistics. When they match, the user is told and the loop goes on. When they do
 * not, the loop is opened too, and the user sets the treatments right by hand.
 *
 * The journal the pump holds now becomes the copy, and our boluses are settled. An empty journal is no copy:
 * the old one stays, our boluses wait, and the failure is told again only when a bolus was given since.
 */
internal class JournalFailure(private val aapsLogger: AAPSLogger, private val store: ApexStore, private val trace: ApexTrace) {

    /** Our boluses, the pump's journal and its statistics since the last reconciliation, U; [statistics] null when they do not tell. */
    private class Numbers(val ours: Double, val journal: Double, val statistics: Double?) {

        val match: Boolean get() = same(ours, journal) && same(ours, statistics) && same(journal, statistics)

        override fun toString() = "$ours;$journal;$statistics"
    }

    /** Settle the failure [whole] shows against the copy in [journal]. Run inside a transaction of the store. */
    fun settle(
        serial: String, journal: BolusCells, whole: ApexJournalAnswer<ApexBolusRecord>, days: ApexJournalAnswer<ApexDailyRecord>,
        offsetMs: Long, nowMs: Long, comparedAtMs: Long
    ): BolusReconciliation.Settled {
        val account = BolusAccount(store, serial)
        val open = account.openActions()
        val fromMs = StatisticsDays(store, serial).keptAtMs() ?: journal.readAtMs() ?: comparedAtMs
        val numbers = Numbers(
            ours = ApexProtocol.onStep(open.sumOf { FaultyCell.startUnits(it, account) }),
            journal = ApexProtocol.onStep(recordsSince(fromMs, whole, journal, offsetMs).sumOf { it.totalDeliveredUnits }),
            statistics = BolusGate(store, serial).bolusMovedSinceKept(days)?.let { ApexProtocol.onStep(it) }
        )
        // An empty journal holds no bolus: numbers that match say that none was given since the last word to the user.
        val toldBefore = whole.empty && store.state(serial, TOLD_KEY)?.let { numbers.match || it == numbers.toString() } == true
        store.putState(serial, TOLD_KEY, numbers.toString().takeIf { whole.empty })
        if (!toldBefore) dump(serial, journal, whole, days, numbers)
        if (!whole.empty) {
            val records = journal.restart(BolusCells.boluses(whole), offsetMs, nowMs).records
            journal.settled(
                records.map { BolusCells.Filled(it.seq, null, ApexBolusRecord.decode(it.frame)?.totalDeliveredUnits ?: 0.0, it.atMs, faulty = false, inAaps = false, comparedAtMs) } +
                    open.map { BolusCells.Filled(null, it.id, FaultyCell.startUnits(it, account), it.acceptedAtMs, faulty = false, inAaps = true, comparedAtMs) }
            )
            journal.prune()
        }
        if (toldBefore) return BolusReconciliation.Settled(emptyList())
        val told = AapsWrite.JournalFailed(numbers.ours, numbers.journal, numbers.statistics, fromMs, comparedAtMs, numbers.match)
        return BolusReconciliation.Settled(emptyList(), told = listOfNotNull(told, AapsWrite.OpenLoop.takeIf { !numbers.match }))
    }

    /** The journal lay over the copy: a failure told before is over. */
    fun over(serial: String) {
        if (store.state(serial, TOLD_KEY) != null) store.putState(serial, TOLD_KEY, null)
    }

    /**
     * The records of [whole] given since [fromMs] by their stamps: not in the copy, and not stamped more than a
     * minute before. The pump stamps the minute, and its clock may be a little behind.
     */
    private fun recordsSince(fromMs: Long, whole: ApexJournalAnswer<ApexBolusRecord>, journal: BolusCells, offsetMs: Long): List<ApexBolusRecord> {
        val kept = journal.keptFrames().orEmpty().map { ApexResponseFrame(it).recordIdentity() }
        val firstMs = ApexClock.minuteStart(fromMs) - ApexClock.MINUTE_MS
        return whole.entries.filter { read ->
            !read.record.dateBroken && ApexClock.momentOf(read.record.clockSeconds, offsetMs) >= firstMs && kept.none { it.contentEquals(read.frame.recordIdentity()) }
        }.map { it.record }
    }

    /** Everything the failure is judged by goes to the log, for the developer. */
    private fun dump(serial: String, journal: BolusCells, whole: ApexJournalAnswer<ApexBolusRecord>, days: ApexJournalAnswer<ApexDailyRecord>, numbers: Numbers) {
        fun frames(what: String, frames: List<ByteArray>) = frames.forEach { aapsLogger.error(LTag.PUMP, "Apex: $what: ${ApexFrame.hex(it)}") }
        val kept = journal.keptFrames().orEmpty()
        aapsLogger.error(
            LTag.PUMP,
            "Apex: the bolus journal of the pump failed: it holds ${whole.recordCount} records and does not lay over the ${kept.size} kept; " +
                "since the last reconciliation ours ${numbers.ours} U, the journal ${numbers.journal} U, the statistics ${numbers.statistics} U"
        )
        trace.event(
            ApexTraceCat.STATE, "bolus_journal_failed", "records" to whole.recordCount, "kept" to kept.size,
            "ours" to numbers.ours, "journal" to numbers.journal, "statistics" to numbers.statistics, "match" to numbers.match
        )
        frames("bolus record kept", kept)
        frames("bolus record of the pump", whole.entries.map { it.frame.raw })
        frames("day kept", StatisticsDays(store, serial).keptFrames())
        frames("day of the pump", days.entries.map { it.frame.raw })
    }

    companion object {

        /**
         * True when [statistics], null when they do not tell, are [units] U. The record of a stopped bolus may stand
         * one step short of what the pump showed: one step is no difference.
         */
        fun same(units: Double, statistics: Double?): Boolean = statistics != null && abs(units - statistics) <= ApexProtocol.DOSE_SCALE + ApexProtocol.ROUNDING

        /** The numbers told while the pump's journal stays empty; null when none stand. */
        private const val TOLD_KEY = "bolus_journal_failure_told"
    }
}
