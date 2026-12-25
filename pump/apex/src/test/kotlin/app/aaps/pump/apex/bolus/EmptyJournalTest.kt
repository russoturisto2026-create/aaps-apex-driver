package app.aaps.pump.apex.bolus

import app.aaps.pump.apex.bolus.JournalBench.Companion.at
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A new pump, whose bolus journal is empty, answers with a count of 0: a state, and its first record is a new bolus. */
class EmptyJournalTest {

    private val bench = JournalBench()

    @Test
    fun `an empty journal is settled with nothing, and the first record after it is written as a bolus`() {
        bench.thenWhole(emptyList())
        assertTrue(bench.settle(emptyList(), dayRaw = 0, recordCount = 0))
        assertTrue(bench.rows().isEmpty())

        assertTrue(bench.settle(listOf(at(0, 12)), dayRaw = 12))
        assertEquals(0.3, bench.rows().single().amountUnits, 1e-9)
    }

    @Test
    fun `old records come into the empty journal with a new one - only the new one is written`() {
        bench.thenWhole(emptyList())
        assertTrue(bench.settle(emptyList(), dayRaw = 0, recordCount = 0))

        val old = (0 until 9).map { BolusRecordFrames.record(JournalBench.TWO - 48 * 3600L - it * 300L, 8, 8) }
        assertTrue(bench.settle(listOf(at(0, 12)) + old, dayRaw = 12))
        assertEquals(0.3, bench.rows().single().amountUnits, 1e-9)
    }
}
