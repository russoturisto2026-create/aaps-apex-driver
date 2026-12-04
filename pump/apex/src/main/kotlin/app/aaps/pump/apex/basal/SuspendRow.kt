package app.aaps.pump.apex.basal

import app.aaps.core.data.model.TB
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.pump.apex.aaps.AapsCarrier
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.clock.ApexClock
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.pump.apex.trace.ApexTraceCat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.runBlocking

/**
 * A pump that gives nothing shows in AAPS as a suspension row: a pump stopped on its own buttons, and a pump under
 * an alarm, which gives nothing until the alarm is cleared on the pump. The pump tells nothing of it by itself: the
 * status read at the heartbeat shows it. So the row opens at the mark of the first heartbeat that sees it, and ends
 * at the mark of the first one that sees the pump give again. The bounds are the heartbeat marks, as for every
 * period of the driver.
 *
 * The row is short, [LENGTH_MS] past the mark, and every heartbeat that still sees the pump stopped makes it longer.
 * With no link the row ends by itself, and AAPS counts the basal again: if the pump gave again in that time, AAPS
 * does not count less insulin than went in.
 *
 * With the exact basal record on, the closed period takes the row out and writes its own row of what went in,
 * a suspension when nothing did, see [BasalPeriodRows]. Then the row opens again from the mark.
 */
@SingleIn(AppScope::class)
@Inject
class SuspendRow(
    private val aapsLogger: AAPSLogger,
    private val persistenceLayer: PersistenceLayer,
    private val carrier: AapsCarrier,
    private val trace: ApexTrace
) {

    /** At a heartbeat whose period is settled: [card] is the status it read, [markMs] its mark. */
    fun onHeartbeat(serial: String, card: ApexPumpState.StatusCard, markMs: Long) {
        val stopped = card.suspended || card.activeAlarmCodes.isNotEmpty()
        val open = runBlocking { persistenceLayer.getTemporaryBasalsActiveAt(markMs) }
            .firstOrNull { it.type == TB.Type.PUMP_SUSPEND && it.ids.pumpType == PumpType.APEX && it.ids.pumpSerial == serial && it.ids.pumpId != null }
        when {
            stopped && open == null -> {
                write(serial, idOf(markMs), markMs, markMs)
                aapsLogger.info(LTag.PUMP, "Apex: the pump gives nothing, suspended ${card.suspended}, alarms ${card.activeAlarmCodes}: its suspension row opens at $markMs")
                trace.event(ApexTraceCat.STATE, "suspend_row", "state" to "opened", "at" to markMs, "alarms" to card.activeAlarmCodes.ifEmpty { null })
            }

            stopped && open != null -> {
                write(serial, open.ids.pumpId!!, open.timestamp, markMs)
                aapsLogger.debug(LTag.PUMP, "Apex: the pump still gives nothing, its suspension row from ${open.timestamp} goes on")
            }

            !stopped && open != null -> {
                carrier.carry(AapsWrite.StopTbr(markMs), serial)
                aapsLogger.info(LTag.PUMP, "Apex: the pump gives again, its suspension row ends at $markMs")
                trace.event(ApexTraceCat.STATE, "suspend_row", "state" to "ended", "at" to markMs)
            }
        }
    }

    /** The row from [startMs] to [LENGTH_MS] past [markMs]; the same [pumpId] makes the row that stands longer. */
    private fun write(serial: String, pumpId: Long, startMs: Long, markMs: Long) =
        carrier.carry(AapsWrite.Tbr(pumpId, startMs, 0.0, true, markMs + LENGTH_MS - startMs, PumpSync.TemporaryBasalType.PUMP_SUSPEND.name), serial)

    companion object {

        /** How long past the last heartbeat that saw the pump stopped the row stands. */
        const val LENGTH_MS = 30 * ApexClock.MINUTE_MS

        /** Three milliseconds after the mark: the period rows take one and two, see [BasalPeriodRows.factId]. */
        fun idOf(markMs: Long): Long = markMs + 3
    }
}
