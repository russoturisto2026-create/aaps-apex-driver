package app.aaps.pump.apex.compose

import app.aaps.core.data.time.SystemTimeZone
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.MidnightTime
import app.aaps.pump.apex.aaps.AapsToday
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.state.ApexPumpState

/** One part of today's delivery: by the AAPS rows and by the pump, U; the pump's is null when it did not say. */
class DayLine(val aapsUnits: Double, val pumpUnits: Double?)

/** Today by AAPS and by the pump at the last reconciliation, [atMs]; [validatedText] is its time with seconds. */
class DayTable(val atMs: Long, val fromText: String, val atText: String, val validatedText: String, val bolus: DayLine, val basal: DayLine, val total: DayLine) {

    companion object {

        /**
         * The AAPS rows up to the moment of [point], against the pump's count read at it; null when AAPS could not
         * count them. The AAPS sum is rates over time and comes out between the pump's steps: it is shown on the
         * nearest step, so a thousandth of a unit is not shown as a gap.
         */
        suspend fun count(point: ApexPumpState.ReconcilePoint, aapsToday: AapsToday, dateUtil: DateUtil): DayTable? {
            val fromMs = point.fromMs ?: MidnightTime.before(point.atMs, SystemTimeZone.current())
            val aaps = aapsToday.count(point.atMs, fromMs) ?: return null
            val bolus = DayLine(ApexProtocol.onStep(aaps.bolusUnits), point.dayBolusUnits)
            val basal = DayLine(ApexProtocol.onStep(aaps.basalUnits), point.dayBasalUnits)
            return DayTable(
                atMs = point.atMs,
                fromText = dateUtil.timeString(fromMs),
                atText = dateUtil.timeString(point.atMs),
                validatedText = dateUtil.timeStringWithSeconds(point.atMs),
                bolus = bolus,
                basal = basal,
                total = sumOf(bolus, basal)
            )
        }

        /** The total is the sum of the lines above it, in each column. */
        private fun sumOf(bolus: DayLine, basal: DayLine) = DayLine(
            bolus.aapsUnits + basal.aapsUnits,
            bolus.pumpUnits?.let { b -> basal.pumpUnits?.let { b + it } }
        )
    }
}
