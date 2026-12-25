package app.aaps.pump.apex.aaps

import app.aaps.core.data.model.BS
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.TE
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.data.ue.ValueWithUnit
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.pump.apex.R
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.pump.apex.trace.ApexTraceCat
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.runBlocking

/**
 * Puts the account's writes into AAPS. The account hands out [AapsWrite]s and knows nothing of
 * `PumpSync`; this is the one place that carries them, so that a row is written the same way
 * whoever found it. A write carried twice does no harm: the core knows the rows by their numbers.
 */
@SingleIn(AppScope::class)
@Inject
class AapsCarrier(
    private val aapsLogger: AAPSLogger,
    private val rh: ResourceHelper,
    private val pumpSync: PumpSync,
    private val notificationManager: NotificationManager,
    private val dateUtil: DateUtil,
    private val trace: ApexTrace,
    private val loop: Lazy<Loop>,
    private val profileFunction: ProfileFunction,
    private val persistenceLayer: PersistenceLayer
) {

    fun carry(write: AapsWrite, serial: String) {
        when (write) {
            is AapsWrite.EarlyBolus -> {
                val inserted = runBlocking { pumpSync.addBolusWithTempId(write.timestampMs, PumpInsulin(write.amountUnits), write.tempId, BS.Type.fromString(write.type), PumpType.APEX, serial) }
                aapsLogger.info(LTag.PUMP, "Apex: bolus row of our order ${write.tempId} ${write.amountUnits} U ${write.type} at ${write.timestampMs}, inserted $inserted")
                trace.event(ApexTraceCat.STATE, "row_bolus_early", "temp" to write.tempId, "at" to write.timestampMs, "units" to write.amountUnits, "type" to write.type, "inserted" to inserted)
            }

            is AapsWrite.Bolus   -> {
                val inserted = runBlocking { bolus(write, serial) }
                aapsLogger.info(LTag.PUMP, "Apex: bolus row ${write.pumpId} (order ${write.tempId}) ${write.amountUnits} U ${write.type} at ${write.timestampMs}, done $inserted")
                trace.event(ApexTraceCat.STATE, "row_bolus", "id" to write.pumpId, "temp" to write.tempId, "at" to write.timestampMs, "units" to write.amountUnits, "type" to write.type, "inserted" to inserted)
            }

            is AapsWrite.Tbr     -> {
                val done = runBlocking {
                    pumpSync.syncTemporaryBasalWithPumpId(
                        write.startMs, PumpRate(write.rate), write.durationMs, write.isAbsolute,
                        PumpSync.TemporaryBasalType.valueOf(write.type), write.pumpId, PumpType.APEX, serial
                    )
                }
                aapsLogger.info(LTag.PUMP, "Apex: temporary basal row ${write.pumpId} ${write.rate} for ${write.durationMs / 60_000} min ${write.type}, inserted $done")
            }

            is AapsWrite.StopTbr -> {
                val done = runBlocking { pumpSync.syncStopTemporaryBasalWithPumpId(write.endMs, write.endMs, PumpType.APEX, serial) }
                aapsLogger.info(LTag.PUMP, "Apex: temporary basal ends at ${write.endMs}, done $done")
            }

            is AapsWrite.Notice  -> {
                val text = when (write.kind) {
                    NoticeKind.JOURNAL_FAULT         -> rh.gs(R.string.apex_notice_journal_fault, dateUtil.timeString(write.atMs), write.units)
                    NoticeKind.JOURNAL_FAULT_UNKNOWN -> rh.gs(R.string.apex_notice_journal_fault_unknown, dateUtil.timeString(write.atMs))
                    NoticeKind.FAULTS_SHARED         -> rh.gs(R.string.apex_notice_faults_shared, dateUtil.timeString(write.atMs), write.units)
                    NoticeKind.OURS_NO_RECORD        -> rh.gs(R.string.apex_notice_ours_no_record, dateUtil.timeString(write.atMs), write.units)
                    NoticeKind.IMPLAUSIBLE_ROW       -> rh.gs(R.string.apex_notice_implausible_row, dateUtil.timeString(write.atMs), write.units)
                    NoticeKind.JOURNAL_MISMATCH       -> rh.gs(R.string.apex_notice_journal_mismatch, since(write.fromMs, write.atMs), dateUtil.timeString(write.atMs), write.units)
                    NoticeKind.JOURNAL_MISMATCH_AGAIN -> rh.gs(R.string.apex_notice_journal_mismatch_again, since(write.fromMs, write.atMs), dateUtil.timeString(write.atMs), write.units)
                }
                tell(text, NotificationLevel.URGENT, serial)
            }

            // Numbers that match need no alarm, the loop goes on.
            is AapsWrite.JournalFailed -> tell(journalFailed(write), if (write.match) NotificationLevel.IMPORTANT else NotificationLevel.URGENT, serial)

            is AapsWrite.Refill  -> {
                val type = typeOf(write)
                val done = runBlocking { refill(write, type, serial) }
                aapsLogger.info(LTag.PUMP, "Apex: refill record at ${write.atMs}, $type, ${write.units} U primed, inserted $done")
                trace.event(ApexTraceCat.STATE, "refill", "at" to write.atMs, "cannula" to write.cannula, "units" to write.units, "inserted" to done)
            }

            AapsWrite.OpenLoop   -> runBlocking { openLoop() }
        }
    }

    /**
     * The change of [write] as [type], only when it is later than the last change of that type AAPS has: a mark made
     * by hand later stays. Written to the database as `PumpSync` does it, but not through `PumpSync`: that drops
     * records older than the moment AAPS first heard of the pump, and the newest refill of a pump is always the one in use.
     */
    private suspend fun refill(write: AapsWrite.Refill, type: TE.Type, serial: String): Boolean {
        val last = persistenceLayer.getLastTherapyRecordUpToNow(type)
        if (last != null && last.timestamp >= write.atMs) return false
        val note = rh.gs(R.string.apex_refill_note, write.units)
        val event = TE(
            timestamp = write.atMs, type = type, duration = 0, note = note, enteredBy = "AndroidAPS",
            glucose = null, glucoseType = null, glucoseUnit = GlucoseUnit.MGDL,
            ids = IDs(pumpType = PumpType.APEX, pumpSerial = serial)
        )
        return persistenceLayer.insertPumpTherapyEventIfNewByTimestamp(
            therapyEvent = event, timestamp = write.atMs, action = Action.CAREPORTAL, source = Sources.Pump, note = note,
            listValues = listOf(ValueWithUnit.Timestamp(write.atMs), ValueWithUnit.TEType(type))
        ).inserted.isNotEmpty()
    }

    /** True when AAPS holds the change of [write], at its time or later. */
    fun holds(write: AapsWrite.Refill): Boolean =
        runBlocking { persistenceLayer.getLastTherapyRecordUpToNow(typeOf(write)) }?.let { it.timestamp >= write.atMs } == true

    private fun typeOf(write: AapsWrite.Refill): TE.Type = if (write.cannula) TE.Type.CANNULA_CHANGE else TE.Type.INSULIN_CHANGE

    /** The user is told [text]; it stays in the treatment history too, next to the bolus it is about. */
    private fun tell(text: String, level: NotificationLevel, serial: String) {
        aapsLogger.error(LTag.PUMP, "Apex: $text")
        notificationManager.post(NotificationId.PUMP_ERROR, text, level = level)
        runBlocking { pumpSync.insertAnnouncement(text, null, PumpType.APEX, serial) }
    }

    private fun journalFailed(write: AapsWrite.JournalFailed): String {
        val since = since(write.fromMs, write.atMs)
        val statistics = write.statisticsUnits ?: return rh.gs(R.string.apex_journal_failed_no_statistics, since, write.oursUnits, write.journalUnits)
        return rh.gs(if (write.match) R.string.apex_journal_failed_match else R.string.apex_journal_failed_mismatch, since, write.oursUnits, write.journalUnits, statistics)
    }

    /** Where the data from [fromMs] to [atMs] start: the time, with the date when it is another day than the end. */
    private fun since(fromMs: Long, atMs: Long): String =
        if (dateUtil.isSameDay(fromMs, atMs)) dateUtil.timeString(fromMs) else dateUtil.dateAndTimeString(fromMs)

    /** The loop is opened when it runs closed: what the pump delivered is not known in full, the user decides. */
    private suspend fun openLoop() {
        val mode = loop.value.runningMode()
        if (mode != RM.Mode.CLOSED_LOOP && mode != RM.Mode.CLOSED_LOOP_LGS) {
            aapsLogger.info(LTag.PUMP, "Apex: the loop runs $mode, it is not opened")
            return
        }
        val profile = profileFunction.getProfile() ?: return aapsLogger.error(LTag.PUMP, "Apex: no profile, the loop could not be opened")
        val opened = loop.value.handleRunningModeChange(RM.Mode.OPEN_LOOP, Action.OPEN_LOOP_MODE, Sources.Pump, profile = profile)
        aapsLogger.warn(LTag.PUMP, "Apex: the bolus account could not be settled, the loop is opened: $opened")
        trace.event(ApexTraceCat.STATE, "loop_opened", "done" to opened)
    }

    /**
     * A final bolus row. A bolus of ours sets the row written when the pump accepted it, found by its
     * temporary number: a row the user deleted stays deleted. When that row is not there (AAPS had no
     * profile then), the row is made: by the pump's number, or as a new row of the order when there is none.
     */
    private suspend fun bolus(write: AapsWrite.Bolus, serial: String): Boolean {
        val type = BS.Type.fromString(write.type)
        val amount = PumpInsulin(write.amountUnits)
        val tempId = write.tempId
        if (tempId != null && pumpSync.syncBolusWithTempId(write.timestampMs, amount, tempId, type, write.pumpId, PumpType.APEX, serial)) return true
        val pumpId = write.pumpId
        if (pumpId != null) return pumpSync.syncBolusWithPumpId(write.timestampMs, amount, type, pumpId, PumpType.APEX, serial)
        if (tempId == null || write.amountUnits < ApexProtocol.HALF_STEP) return false
        return pumpSync.addBolusWithTempId(write.timestampMs, amount, tempId, type, PumpType.APEX, serial)
    }
}
