package app.aaps.pump.apex.bolus

import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.bolus.JournalBench.Companion.NOW_MS
import app.aaps.pump.apex.bolus.JournalBench.Companion.TWO
import app.aaps.pump.apex.bolus.JournalBench.Companion.at
import app.aaps.pump.apex.bolus.JournalBench.Companion.ten
import app.aaps.pump.apex.protocol.ApexJournalAnswer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The pump's bolus journal fails: it does not hold the driver's copy under its new records. The past: ten
 * records of 0.2 U, the newest a minute before two, reconciled at a quarter past two.
 */
class JournalFailureTest {

    private val bench = JournalBench()
    private val capacity = BolusCells.CAPACITY.toInt()

    /** Our bolus of the test: accepted sixteen minutes after two. */
    private val acceptedAt = TWO * 1000L + 16 * 60_000L

    /** The old records the pump gives back: of two days before, none of them in the copy. */
    private val old = (0 until 40).map { BolusRecordFrames.record(TWO - 48 * 3600L - it * 300L, 9, 9) }

    init {
        bench.past(ten(), dayRaw = 80)
    }

    /** A heartbeat [minutes] after the past: the pump answers [journal], [count] records, at every read. */
    private fun heartbeat(minutes: Int, journal: List<BolusCells.Answered>, dayRaw: Int, count: Int = capacity): Boolean {
        bench.written.clear()
        repeat(3) { bench.thenWhole(journal, count) }
        return bench.settle(journal.take(10), dayRaw, NOW_MS + minutes * 60_000L, count).also { bench.dropQueued() }
    }

    private fun failed() = bench.written.filterIsInstance<AapsWrite.JournalFailed>().singleOrNull()

    private fun assertFailed(ours: Double, journal: Double, statistics: Double?, match: Boolean) {
        val told = failed()!!
        assertEquals(ours, told.oursUnits, 1e-9)
        assertEquals(journal, told.journalUnits, 1e-9)
        if (statistics == null) assertNull(told.statisticsUnits) else assertEquals(statistics, told.statisticsUnits!!, 1e-9)
        assertEquals(match, told.match)
        assertEquals(!match, AapsWrite.OpenLoop in bench.written)
        assertTrue(bench.rows().isEmpty())
    }

    @Test
    fun `14 December - the journal comes empty, then with our bolus over old records - two warnings, the loop goes on, the next heartbeat is a plain one`() {
        assertTrue(heartbeat(5, emptyList(), dayRaw = 80, count = 0))
        assertFailed(0.0, 0.0, 0.0, match = true)

        assertTrue(heartbeat(10, emptyList(), dayRaw = 80, count = 0))
        assertTrue(bench.written.isEmpty())

        bench.ours(NOW_MS + 12 * 60_000L, 0.175, 0.175)
        val back = listOf(at(27, 7)) + old
        assertTrue(heartbeat(15, back, dayRaw = 87))
        assertFailed(0.175, 0.175, 0.175, match = true)
        assertTrue(bench.openCommands().isEmpty())

        assertTrue(heartbeat(20, back, dayRaw = 87))
        assertTrue(bench.written.isEmpty())

        assertTrue(heartbeat(25, listOf(at(38, 8)) + back, dayRaw = 95))
        assertEquals(0.2, bench.rows().single().amountUnits, 1e-9)
        assertNull(failed())
    }

    @Test
    fun `4 November - the journal starts over with our cancelled bolus - a warning, the records after it are plain`() {
        bench.ours(acceptedAt, 0.75, 0.075)
        assertTrue(heartbeat(5, listOf(BolusRecordFrames.record(TWO + 16 * 60L, 30, 3)), dayRaw = 83, count = 1))
        assertFailed(0.075, 0.075, 0.075, match = true)

        bench.ours(acceptedAt + 5 * 60_000L, 0.3, 0.3)
        assertTrue(heartbeat(10, listOf(at(21, 12), BolusRecordFrames.record(TWO + 16 * 60L, 30, 3)), dayRaw = 95, count = 2))
        assertEquals(0.3, bench.rows().single().amountUnits, 1e-9)
        assertNull(failed())
    }

    @Test
    fun `our bolus is lost with the journal - the loop is opened once, our bolus stays and waits`() {
        bench.ours(acceptedAt, 0.175, 0.175)
        assertTrue(heartbeat(5, emptyList(), dayRaw = 87, count = 0))
        assertFailed(0.175, 0.0, 0.175, match = false)
        assertEquals(1, bench.openCommands().size)

        assertTrue(heartbeat(10, emptyList(), dayRaw = 87, count = 0))
        assertTrue(bench.written.isEmpty())
    }

    @Test
    fun `the journal comes back whole with our bolus on top - settled as usual, one row`() {
        bench.ours(acceptedAt, 0.175, 0.175)
        assertTrue(heartbeat(5, emptyList(), dayRaw = 87, count = 0))
        assertTrue(heartbeat(10, listOf(at(16, 7)) + ten(), dayRaw = 87))
        assertEquals(0.175, bench.rows().single().amountUnits, 1e-9)
        assertTrue(bench.openCommands().isEmpty())
        assertNull(failed())
    }

    @Test
    fun `a failure after one that was over is told again`() {
        heartbeat(5, emptyList(), dayRaw = 80, count = 0)
        heartbeat(10, ten(), dayRaw = 80)
        heartbeat(15, emptyList(), dayRaw = 80, count = 0)
        assertFailed(0.0, 0.0, 0.0, match = true)
    }

    @Test
    fun `a bolus on the pump is lost with its record - the statistics show it, the loop is opened`() {
        assertTrue(heartbeat(5, old, dayRaw = 100))
        assertFailed(0.0, 0.0, 0.5, match = false)
    }

    @Test
    fun `the statistics lost the day kept - they do not tell, the loop is opened`() {
        bench.ours(acceptedAt, 0.175, 0.175)
        assertTrue(heartbeat(5, listOf(at(16, 7)) + old, dayRaw = 7))
        assertFailed(0.175, 0.175, null, match = false)
        assertTrue(bench.openCommands().isEmpty())
    }

    @Test
    fun `a bolus on the pump is lost and the journal stays empty - the alarm is not replaced by a word that all is well`() {
        assertTrue(heartbeat(5, emptyList(), dayRaw = 100, count = 0))
        assertFailed(0.0, 0.0, 0.5, match = false)
        assertTrue(heartbeat(10, emptyList(), dayRaw = 100, count = 0))
        assertTrue(bench.written.isEmpty())
        // One more bolus on the pump is lost: told.
        assertTrue(heartbeat(15, emptyList(), dayRaw = 120, count = 0))
        assertFailed(0.0, 0.0, 0.5, match = false)
    }

    @Test
    fun `the journal stays empty over midnight of the pump - told once`() {
        assertTrue(heartbeat(5, emptyList(), dayRaw = 80, count = 0))
        bench.written.clear()
        repeat(3) { bench.thenWhole(emptyList(), 0) }
        val days = ApexJournalAnswer(listOf(JournalBench.day(0, 4, 0), JournalBench.day(80, 3, 1)), 2)
        assertTrue(bench.settleWith(emptyList(), days, NOW_MS + 10 * 3_600_000L))
        assertTrue(bench.written.isEmpty())
    }

    @Test
    fun `a journal of one record gets a second one of the same minute and dose - a new bolus, no failure`() {
        val fresh = JournalBench()
        fresh.thenWhole(listOf(at(5, 8)))
        fresh.newestBolusMs = NOW_MS
        assertTrue(fresh.settle(listOf(at(5, 8)), dayRaw = 8))
        assertTrue(fresh.settle(listOf(at(5, 8), at(5, 8)), dayRaw = 16, nowMs = NOW_MS + 60_000L))
        assertEquals(0.2, fresh.rows().single().amountUnits, 1e-9)
        assertTrue(fresh.written.none { it is AapsWrite.JournalFailed })
    }

    @Test
    fun `any record of the copy lost or changed is a failure`() {
        val shifted = listOf(ten()[0], BolusRecordFrames.record(TWO - 2 * 60L, 30, 30)) + ten().drop(2)
        val swapped = listOf(ten()[0], ten()[2], ten()[1]) + ten().drop(3)
        for (journal in listOf(ten().drop(1) + old, ten().take(4) + ten().drop(5) + old, shifted, swapped)) {
            val fresh = JournalFailureTest()
            assertTrue(fresh.heartbeat(5, journal, dayRaw = 80))
            fresh.assertFailed(0.0, 0.0, 0.0, match = true)
        }
    }

    @Test
    fun `a journal not full lost its oldest record - a failure`() {
        val fresh = JournalBench()
        fresh.thenWhole(ten())
        assertTrue(fresh.settle(ten(), dayRaw = 80))
        repeat(3) { fresh.thenWhole(ten().take(9)) }
        assertTrue(fresh.settle(ten().take(9), dayRaw = 80))
        assertEquals(1, fresh.written.filterIsInstance<AapsWrite.JournalFailed>().size)
    }

    @Test
    fun `the pump names a wrong count once - the whole journal lays over the copy, nothing to tell`() {
        bench.thenWhole(ten(), capacity)
        assertTrue(bench.settle(ten(), dayRaw = 80, recordCount = 88))
        assertTrue(bench.written.isEmpty())
        assertEquals(1, bench.wholeReads)
    }

    @Test
    fun `the reads differ - nothing is settled and nothing is told, the next heartbeat reads again`() {
        bench.ours(acceptedAt, 0.175, 0.175)
        bench.thenWhole(emptyList(), 0)
        bench.thenWhole(emptyList(), 0)
        bench.thenWhole(old, capacity)
        assertFalse(bench.settle(emptyList(), dayRaw = 87, recordCount = 0))
        assertTrue(bench.written.isEmpty())
        assertEquals(1, bench.openCommands().size)
    }

    @Test
    fun `more boluses than the journal holds since the last read - none of the copy is left, the loop is opened`() {
        val all = (capacity downTo 1).map { BolusRecordFrames.record(TWO + 16 * 60L + 6L * it, 4, 4) }
        assertTrue(heartbeat(20, all, dayRaw = 80 + 4 * capacity))
        assertFailed(0.0, 0.1 * capacity, 0.1 * capacity, match = false)
    }

    @Test
    fun `cells lost from the base - the pump's records above the ones left are not taken as new`() {
        val cells = bench.store.cells(bench.serial).filter { it.seq != null }.sortedBy { it.seq }
        bench.store.dropCells(bench.serial, cells.takeLast(3).map { it.id })
        assertTrue(heartbeat(5, ten(), dayRaw = 80))
        assertFailed(0.0, 0.0, 0.0, match = true)
    }
}
