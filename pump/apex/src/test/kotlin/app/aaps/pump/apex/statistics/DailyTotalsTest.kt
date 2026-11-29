package app.aaps.pump.apex.statistics

import app.aaps.pump.apex.protocol.ApexDailyRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DailyTotalsTest {

    private val day = 86_400L
    private val monday = 1_795_824_000L

    @Test
    fun `each day gives its boluses and its basal with the temporary basals in it`() {
        val days = DailyTotals.days(listOf(ApexDailyRecord(0, 1.5, 2.0, 0.5, monday + day), ApexDailyRecord(1, 10.0, 12.0, 3.0, monday)))
        assertEquals(listOf(DailyTotals.Day(monday + day, 1.5, 2.5), DailyTotals.Day(monday, 10.0, 15.0)), days)
        assertEquals(25.0, days[1].totalUnits, 1e-9)
    }

    @Test
    fun `a copy of a day is not counted twice`() {
        val days = DailyTotals.days(listOf(ApexDailyRecord(0, 4.0, 6.0, 1.0, monday), ApexDailyRecord(1, 4.0, 6.0, 1.0, monday)))
        assertEquals(listOf(DailyTotals.Day(monday, 4.0, 7.0)), days)
    }

    @Test
    fun `a day with no date is of the day after the dated one below it`() {
        // The power was lost on the second day: the day begun at midnight lost its date, and a new one began on top.
        val days = DailyTotals.days(listOf(ApexDailyRecord(0, 1.0, 2.0, 0.0, monday + day), ApexDailyRecord(1, 3.0, 4.0, 0.5, 0L), ApexDailyRecord(2, 8.0, 9.0, 1.0, monday)))
        assertEquals(listOf(DailyTotals.Day(monday + day, 4.0, 6.5), DailyTotals.Day(monday, 8.0, 10.0)), days)
    }

    @Test
    fun `no days kept gives nothing`() {
        assertEquals(emptyList<DailyTotals.Day>(), DailyTotals.days(emptyList()))
    }
}
