package app.aaps.pump.apex.bolus

import app.aaps.pump.apex.bolus.JournalBench.Companion.at
import app.aaps.pump.apex.aaps.NoticeKind
import app.aaps.pump.apex.bolus.JournalBench.Companion.NOW_MS
import app.aaps.pump.apex.statistics.StatisticsDays
import app.aaps.pump.apex.protocol.ApexJournalAnswer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The first journal of a pump, read whole: the driver holds no records of it yet. */
class WholeJournalTest {

    private val bench = JournalBench()

    /** Three records of after two, none of them in the cells. */
    private val others = listOf(at(9, 4), at(7, 4), at(5, 4))

    /** A record of yesterday, 02.11 18:00, 0.2 U: with it the journal holds today whole. */
    private val yesterday = BolusRecordFrames.record(JournalBench.TWO - 20 * 3600L, 8, 8)

    /** The journal of [records] read whole with the statistics: today 03.11 at [todayRaw], the closed day 02.11 at [closedRaw]. */
    private fun wholeJournal(records: List<BolusCells.Answered>, todayRaw: Int, closedRaw: Int, allDays: Boolean): Boolean {
        bench.thenWhole(records)
        val days = ApexJournalAnswer(listOf(JournalBench.day(todayRaw, 3, 0), JournalBench.day(closedRaw, 2, 1)), 2)
        return bench.settleWith(records, days, NOW_MS, allDays)
    }

    private fun closedDayKept(): Double = StatisticsDays(bench.store, bench.serial).kept()[1].bolusUnits

    @Test
    fun `the first journal of a pump that had none keeps the closed days of the copy, the first reconciliation since AAPS started takes them`() {
        for ((allDays, closedUnits) in listOf(false to 1.0, true to 2.475)) {
            val fresh = WholeJournalTest()
            assertTrue(fresh.wholeJournal(emptyList(), todayRaw = 0, closedRaw = 40, allDays = true))
            // The records do not sum to the move of today: they are taken as the first journal.
            assertTrue(fresh.wholeJournal(others + yesterday, todayRaw = 12, closedRaw = 99, allDays = allDays))
            assertEquals(closedUnits, fresh.closedDayKept(), 1e-9)
        }
    }

    @Test
    fun `our bolus with no record in the journal read whole, the field of its day did not move by it - nothing, the user is told`() {
        bench.newestBolusMs = null
        bench.ours(JournalBench.TWO * 1000L + 10 * 60_000L, 0.5, 0.0, seen = false)
        assertTrue(wholeJournal(others + yesterday, todayRaw = 12, closedRaw = 40, allDays = true))
        assertEquals(0.0, bench.rows().single { it.tempId != null }.amountUnits, 1e-9)
        assertEquals(listOf(NoticeKind.OURS_NO_RECORD), bench.notices().map { it.kind })
        assertTrue(bench.openCommands().isEmpty())
    }

    @Test
    fun `our bolus with no record in the journal read whole, the field of its day holds it - it stays, nothing to tell`() {
        bench.newestBolusMs = null
        bench.ours(JournalBench.TWO * 1000L + 10 * 60_000L, 0.5, 0.0, seen = false)
        assertTrue(wholeJournal(others + yesterday, todayRaw = 32, closedRaw = 40, allDays = true))
        assertTrue(bench.rows().none { it.tempId != null })
        assertTrue(bench.notices().isEmpty())
        assertTrue(bench.openCommands().isEmpty())
    }

    @Test
    fun `a faulty record of the journal read whole above the reservoir - not written, the user is told`() {
        bench.newestBolusMs = null
        bench.status(reservoirUnits = 50.0)
        // More given than asked: faulty at once; the day leaves it 99.8 U.
        val records = listOf(BolusRecordFrames.record(JournalBench.TWO + 7 * 60L, 4, 12), at(5, 4), at(3, 4), yesterday)
        bench.thenWhole(records)
        assertTrue(bench.settle(records, dayRaw = 4000))
        assertTrue(bench.rows().none { it.amountUnits > 50.0 })
        assertTrue(bench.notices().any { it.kind == NoticeKind.IMPLAUSIBLE_ROW })
    }
}
