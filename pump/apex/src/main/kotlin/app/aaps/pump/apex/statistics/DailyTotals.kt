package app.aaps.pump.apex.statistics

import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.apex.clock.ApexClock
import app.aaps.pump.apex.protocol.ApexDailyRecord
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.store.ApexStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * The daily totals AAPS asks the pump for. They come from the driver's copy of the pump's daily
 * statistics, the one the last heartbeat reconciled: the pump is not read for them. The day under
 * way is given too, as it stood at that heartbeat; a later load writes it again in the same row.
 */
@SingleIn(AppScope::class)
@Inject
class DailyTotals(
    private val aapsLogger: AAPSLogger,
    private val store: ApexStore,
    private val pumpSync: PumpSync
) {

    /** One day of the pump: its boluses, and its basal with the temporary basals in it, U. */
    data class Day(val dayClockSeconds: Long, val bolusUnits: Double, val basalUnits: Double) {

        val totalUnits: Double get() = ApexProtocol.onStep(bolusUnits + basalUnits)
    }

    /** Writes the days kept to AAPS. False when no day is kept yet: no heartbeat was reconciled. */
    suspend fun load(serial: String, nowMs: Long): Boolean {
        val days = days(StatisticsDays(store, serial).kept())
        if (days.isEmpty()) return false
        val offsetMs = ApexClock.offsetMs(store, serial, ApexClock.phoneOffsetMs(nowMs))
        days.forEach {
            pumpSync.createOrUpdateTotalDailyDose(ApexClock.momentOf(it.dayClockSeconds, offsetMs), it.bolusUnits, it.basalUnits, it.totalUnits, it.dayClockSeconds, PumpType.APEX, serial)
        }
        aapsLogger.debug(LTag.PUMP, "Apex: ${days.size} daily totals given to AAPS")
        return true
    }

    companion object {

        /**
         * The days of [newestFirst], newest first, one for each date: the parts of a date are added and
         * the copies left out, by the rules of [StatisticsDays.counted] and [StatisticsDays.datesOf]. A
         * day whose date cannot be told is left out.
         */
        fun days(newestFirst: List<ApexDailyRecord>): List<Day> {
            val dates = StatisticsDays.datesOf(newestFirst)
            return newestFirst.indices
                .filter { dates[it] != null && !StatisticsDays.isCopy(newestFirst, it) }
                .groupBy({ dates[it]!! }, { newestFirst[it] })
                .map { (date, parts) -> Day(date, ApexProtocol.onStep(parts.sumOf { it.bolusUnits }), ApexProtocol.onStep(parts.sumOf { it.basalUnits + it.tbrUnits })) }
                .sortedByDescending { it.dayClockSeconds }
        }
    }
}
