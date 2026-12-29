package app.aaps.pump.apex.manager

import android.os.SystemClock
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.ApexConst
import app.aaps.pump.apex.clock.ApexClock
import app.aaps.pump.apex.command.ApexBolusDelivery
import app.aaps.pump.apex.command.ApexClockWrite
import app.aaps.pump.apex.command.ApexFailure
import app.aaps.pump.apex.events.EventApexPumpDataChanged
import app.aaps.pump.apex.exchange.ApexAnswer
import app.aaps.pump.apex.exchange.ApexExchange
import app.aaps.pump.apex.keys.ApexIntKey
import app.aaps.pump.apex.keys.ApexIntNonKey
import app.aaps.pump.apex.keys.ApexStringKey
import app.aaps.pump.apex.link.ApexBleTransport
import app.aaps.pump.apex.link.ApexBtPassword
import app.aaps.pump.apex.link.ApexConnection
import app.aaps.pump.apex.protocol.ApexBolusRecord
import app.aaps.pump.apex.protocol.ApexDailyRecord
import app.aaps.pump.apex.protocol.ApexFinishedTbr
import app.aaps.pump.apex.protocol.ApexFinishedTbrAnswer
import app.aaps.pump.apex.protocol.ApexFrame
import app.aaps.pump.apex.protocol.ApexJournalAnswer
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.protocol.ApexRead
import app.aaps.pump.apex.protocol.ApexRefillRecord
import app.aaps.pump.apex.protocol.ApexResponseFrame
import app.aaps.pump.apex.protocol.ApexSettings
import app.aaps.pump.apex.protocol.ApexStatusV1
import app.aaps.pump.apex.protocol.ApexStatusV2
import app.aaps.pump.apex.protocol.ApexLastTbrCommand
import app.aaps.pump.apex.protocol.ApexTbrStatus
import app.aaps.pump.apex.protocol.ApexVersion
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.pump.apex.trace.ApexTraceCat
import app.aaps.pump.apex.command.AwaitResult
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.SingleIn

/**
 * What the driver asks of the pump: reads, control commands and the bolus, each carried by
 * [ApexExchange] one request and its answer at a time, and what the pump's frames say about
 * itself put into [ApexPumpState]. Times in the frames stay the pump's wall clock keys; the
 * account turns them into moments.
 *
 * Callers on the command queue thread get a definite outcome. Nothing is reported as successful
 * on the strength of an acknowledgement alone: a control operation is confirmed by reading the
 * pump's own state back afterwards.
 */
@SingleIn(AppScope::class)
@Inject
class ApexManager(
    private val aapsLogger: AAPSLogger,
    private val rxBus: RxBus,
    private val preferences: Preferences,
    private val dateUtil: DateUtil,
    private val apexBLE: ApexBleTransport,
    private val pumpState: ApexPumpState,
    private val trace: ApexTrace,
    private val connection: ApexConnection,
    private val exchange: ApexExchange,
    private val bolusDelivery: ApexBolusDelivery
) : ApexExchange.FrameSink {

    init {
        exchange.frameSink = this
    }

    /** Where the basal profile frames go, see [ApexBasalProfiles]; set by it. */
    @Volatile var basalProfileSink: ApexBasalProfiles.Sink? = null

    /** True while the pump will not take another command, see [ApexExchange.isBusy]. Connecting is not busy: that breaks AAPS's keepalive. */
    val isBusy: Boolean get() = exchange.isBusy

    override val deliveryRunning: Boolean get() = bolusDelivery.bolusInProgress

    // Reads

    /** Three reads in a row brought nothing, [why]: the pump is taken as not working, see [ApexExchange.pumpNotWorking]. */
    fun pumpNotWorking(why: String) = exchange.pumpNotWorking(why)

    /** A heartbeat was reconciled in full, see [ApexExchange.pumpReconciled]. */
    fun pumpReconciled() = exchange.pumpReconciled()

    /** Read Status V1, what most of what the driver knows comes from. A frame that does not decode is asked for again. */
    fun readStatus(): ApexPumpState.StatusCard? =
        readObject(ApexProtocol.ReadOpcode.STATUS_V1) { ApexStatusV1.decode(it) != null }?.let { pumpState.statusCard }

    /**
     * One object, [opcode], read as a single frame and asked again until [decodes] takes it, see
     * [ApexExchange.sendAndWait]. Null when no frame was taken. [silenceDropsLink] false for a read the pump
     * may leave unanswered.
     */
    private fun readObject(opcode: Byte, silenceDropsLink: Boolean = true, decodes: (ApexResponseFrame) -> Boolean = { true }): ApexResponseFrame? =
        exchange.sendAndWait(opcode, valid = decodes, silenceDropsLink = silenceDropsLink) {
            it.frameId == ApexProtocol.MODE_HISTORY && it.objectType == opcode
        }

    /**
     * Read the firmware version, which says whether the pump can be given a Bluetooth password. A version
     * that cannot be read does not take the pump as not working: the driver works on without it, see
     * `LinkSetup.run`, so its asks are not counted toward that.
     */
    fun readVersion(): ApexVersion? =
        readObject(ApexProtocol.ReadOpcode.VERSION, silenceDropsLink = false) { ApexVersion.decode(it) != null }?.let { pumpState.version }

    /** Read Status V2, for the battery. */
    fun readStatusV2(): ApexStatusV2? =
        readObject(ApexProtocol.ReadOpcode.STATUS_V2) { ApexStatusV2.decode(it) != null }?.let { pumpState.statusV2 }

    /**
     * Read the last temporary basal command the pump accepted. The answer stays the same after that
     * temporary basal ends or is cancelled, until the next command. Every answer is a state of the
     * pump: one with zeros or a short one, empty, is a pump that has had no command since a reset.
     *
     * @return the answer, or null when none came
     */
    fun readLastTbrCommand(): ApexLastTbrCommand? {
        val frame = readObject(ApexProtocol.ReadOpcode.TBR_ACTIVE) ?: return null
        val command = ApexTbrStatus.decode(frame)
        if (command == null) aapsLogger.debug(LTag.PUMPCOMM, "Apex: no temporary basal command since the pump was reset")
        return ApexLastTbrCommand(command, frame.raw)
    }

    /**
     * Read the last finished temporary basal: how and when it ended. Every answer is a state of the
     * pump: one with zeros or a short one, empty, is a pump on which none has finished since a reset.
     * It is not asked again and does not count toward the pump not working.
     *
     * @return the answer, or null when none arrived
     */
    fun readFinishedTbr(): ApexFinishedTbrAnswer? {
        val frame = readObject(ApexProtocol.ReadOpcode.TBR_FINISHED) ?: return null
        val finished = ApexFinishedTbr.decode(frame)
        if (finished != null) aapsLogger.debug(LTag.PUMPCOMM, "Apex: last finished temporary basal ${finished.amountAsked} since key ${finished.startClockSeconds}, ${finished.resultText} at key ${finished.endClockSeconds}")
        else aapsLogger.debug(LTag.PUMPCOMM, "Apex: no temporary basal has finished since the pump was reset")
        return ApexFinishedTbrAnswer(finished)
    }

    /** Read the recent boluses, as the pump answers. An answer the pump spoilt is read again, see `ReadAgain`. */
    fun readBolusHistory(): ApexJournalAnswer<ApexBolusRecord>? =
        readRecords(
            "bolus history", ApexProtocol.HistoryOpcode.LATEST_BOLUS,
            ApexProtocol.GROUP_CONTROL, ApexProtocol.HistoryOpcode.LATEST_BOLUS, ApexProtocol.PARAMETER_LATEST,
            burstFrameCap = ApexProtocol.ALIAS_ANSWER_FRAMES,
            decode = ApexBolusRecord::decode, describe = ::describeBolus
        )

    /**
     * Read every bolus record the pump holds, newest first. The records are the same as those of
     * [readBolusHistory], but the answer does not stop at ten: it is long, so it is asked only when
     * the short answer does not lay over the records kept. Null when no answer came, or fewer
     * records came than the pump holds.
     */
    fun readWholeBolusHistory(): ApexJournalAnswer<ApexBolusRecord>? {
        val answer = readRecords(
            "whole bolus history", ApexProtocol.HistoryOpcode.BOLUS_HISTORY,
            ApexProtocol.GROUP_QUERY, ApexProtocol.HistoryOpcode.BOLUS_HISTORY, ApexFrame.NO_PARAMETER,
            decode = ApexBolusRecord::decode, describe = ::describeBolus
        ) ?: return null
        if (answer.cameWhole) return answer
        // A frame lost on the way leaves a hole no one can see: the answer is taken as not read.
        aapsLogger.warn(LTag.PUMPCOMM, "Apex: the whole bolus history brought ${answer.entries.size} records, the pump holds ${answer.recordCount}: taken as not read")
        return null
    }

    /**
     * Read the pump's last bolus record alone: one frame, the newest record, the same as the first of
     * [readBolusHistory]. Not asked by the account; kept as the reader of this object. Null when no answer came.
     */
    fun readLastBolusRecord(): ApexJournalAnswer<ApexBolusRecord>? =
        readRecords(
            "last bolus record", ApexProtocol.HistoryOpcode.BOLUS_HISTORY,
            ApexProtocol.GROUP_QUERY, ApexProtocol.HistoryOpcode.BOLUS_HISTORY, ApexProtocol.PARAMETER_LAST_RECORD,
            burstFrameCap = 1,
            decode = ApexBolusRecord::decode, describe = ::describeBolus
        )

    /**
     * Read the newest days of the daily statistics: insulin by kind, see [ApexDailyRecord]. Today is the record
     * number 0, not the one that came first: a late record of the read before can come ahead of it. An answer
     * without the record 0 has a record missing and is read again, see `ReadAgain`.
     */
    fun readDailyStats(): ApexJournalAnswer<ApexDailyRecord>? =
        readRecords(
            "daily statistics", ApexProtocol.HistoryOpcode.LATEST_DAILY_STATS,
            ApexProtocol.GROUP_CONTROL, ApexProtocol.HistoryOpcode.LATEST_DAILY_STATS, ApexProtocol.PARAMETER_LATEST,
            burstFrameCap = ApexProtocol.ALIAS_ANSWER_FRAMES,
            decode = ApexDailyRecord::decode
        ) { "day ${it.index} from key ${it.dayClockSeconds}: bolus ${it.bolusUnits} basal ${it.basalUnits} temporary ${it.tbrUnits} U" }?.byNumber()

    /** Read the refill journal, newest first, see [ApexRefillRecord]. */
    fun readRefills(): ApexJournalAnswer<ApexRefillRecord>? =
        readRecords(
            "refill journal", ApexProtocol.HistoryOpcode.REFILL_HISTORY,
            ApexProtocol.GROUP_QUERY, ApexProtocol.HistoryOpcode.REFILL_HISTORY, ApexFrame.NO_PARAMETER,
            decode = ApexRefillRecord::decode
        ) { "refill record ${it.index} kind ${it.kind} primed ${it.units} U at key ${it.clockSeconds}" }

    private fun describeBolus(record: ApexBolusRecord): String =
        "bolus record ${record.index}, requested ${record.requestedUnits} delivered ${record.deliveredUnits}" +
            (if (record.carriesExtendedPart) ", extended ${record.extendedRequestedUnits} delivered ${record.extendedDeliveredUnits}" else "")

    /**
     * One read answered by a burst of [objectType] records, each decoded with [decode] once and
     * logged by [describe]; only frames of this read are taken, not another client's.
     *
     * @param burstFrameCap the most frames the answer can bring, for an answer that ends by its count
     * @return the records with their frames, in arrival order, or null when the read failed
     */
    private fun <T : Any> readRecords(
        what: String,
        objectType: Byte,
        group: Byte,
        opcode: Byte,
        parameter: Byte,
        burstFrameCap: Int = 0,
        decode: (ApexResponseFrame) -> T?,
        describe: (T) -> String
    ): ApexJournalAnswer<T>? {
        val isRecord = { frame: ApexResponseFrame -> frame.frameId == ApexProtocol.MODE_HISTORY && frame.objectType == objectType }
        val frames = exchange.exchangeForBurst(what, isRecord, burstFrameCap) {
            exchange.send(group, ApexProtocol.MODE_HISTORY, opcode, parameter)
        } ?: return null
        // The count of records is what the pump says it holds, read from the frames: a frame past it is no record.
        val count = frames.lastOrNull()?.recordCount ?: -1
        val decoded = frames.filter { it.recordIndex < count }.mapNotNull { frame -> decode(frame)?.let { ApexRead(frame, it) } }
        decoded.forEach { aapsLogger.debug(LTag.PUMPCOMM, "Apex: ${describe(it.record)}") }
        if (count == 0) aapsLogger.debug(LTag.PUMPCOMM, "Apex: the $what holds no record")
        // A frame that failed its CRC or did not decode leaves its place empty: the answer is not the pump's.
        val places = if (burstFrameCap > 0) minOf(burstFrameCap, count) else count
        val came = decoded.map { it.frame.recordIndex }.toSet()
        val lost = (0 until places).count { it !in came }
        if (lost > 0) aapsLogger.warn(LTag.PUMPCOMM, "Apex: the $what came with $lost of $places records missing")
        return ApexJournalAnswer(decoded, count, lost)
    }

    // Clock

    /**
     * Put the phone's time in [offsetMs] into the pump, as a key in seconds, see [ApexStatusV1.encodeClock];
     * done when the pump acknowledges it. The time is taken when the request goes, after any wait for
     * the pump, and sent at the start of a whole second: the pump's clock then starts that second with
     * the phone's, not seconds behind it.
     *
     * @return the moment written, and what did not happen, when something did not
     */
    fun writeClock(offsetMs: Long): ApexClockWrite {
        var secondMs = 0L
        val answer = exchange.sendControlAndWait(ApexProtocol.ControlOpcode.SET_CLOCK) {
            val nowMs = System.currentTimeMillis()
            secondMs = (Math.floorDiv(nowMs, 1000L) + 1) * 1000L
            SystemClock.sleep(secondMs - nowMs)
            ApexStatusV1.encodeClock(ApexClock.clockSecondsOf(secondMs, offsetMs))
        }
        return when (answer) {
            ApexAnswer.REFUSED  -> ApexClockWrite(secondMs, "the pump refused the clock")
            ApexAnswer.NONE     -> ApexClockWrite(secondMs, "the pump did not acknowledge the clock")
            ApexAnswer.ACCEPTED -> {
                exchange.forgetHeartbeat()
                ApexClockWrite(secondMs, null)
            }
        }
    }

    /** How far behind the phone the pump's clock is, by its last heartbeat after the last clock write; null when none came. */
    fun pumpClockErrorMs(): Long? = exchange.clockErrorMs

    // Settings

    /**
     * Replace the pump's Bluetooth password; the answer is all the confirmation there is, the pump never
     * tells its password. The caller stores what to present before the link, which the pump drops after
     * a change, comes back.
     *
     * @throws IllegalArgumentException if [value] cannot be set, see [ApexBtPassword.isSettable]
     */
    fun setBtPassword(value: Int): ApexAnswer =
        exchange.sendControlAndWait(ApexProtocol.ControlOpcode.SET_BT_PASSWORD, ApexBtPassword.changePayload(value))

    /**
     * Write the whole settings block [wanted], built from what the pump last reported, and prove it
     * from the status, see [ApexSettings.mirroredFieldsMatch].
     *
     * A write whose answer was lost is not a refusal: the pump may have taken it. The status decides
     * then too, so a lost answer is not reported as a failure when the pump shows the new settings.
     *
     * @return null on success, else what did not match
     */
    fun writeSettings(wanted: ApexSettings): ApexFailure? {
        val answer = exchange.sendControlAndWait(ApexProtocol.ControlOpcode.WRITE_SETTINGS, wanted.toPayload())
        if (answer == ApexAnswer.REFUSED) return ApexFailure("the pump refused the settings")
        // The alarm duration is not in the status: kept once the pump accepted the write, or once
        // the status shows the rest of the write after a lost answer.
        if (answer == ApexAnswer.ACCEPTED) preferences.put(ApexIntNonKey.AlarmDuration, wanted.alarmDuration)
        else aapsLogger.warn(LTag.PUMP, "Apex: the settings write was not answered, the status decides whether the pump took it")

        var lastProblem = if (answer == ApexAnswer.ACCEPTED) "the pump did not report its settings back" else "the pump did not acknowledge the settings"
        val awaited = AwaitResult.until(
            ApexConst.EFFECT_POLL_ATTEMPTS, ApexConst.EFFECT_POLL_INTERVAL_MS, silenceEnds = false,
            read = { readStatus()?.settings },
            took = { stored ->
                wanted.mirroredFieldsMatch(stored).also {
                    if (!it) {
                        lastProblem = "the pump stored different settings"
                        aapsLogger.debug(LTag.PUMP, "Apex: settings read back does not match yet, wanted $wanted got $stored")
                    }
                }
            }
        )
        if (awaited.took && answer != ApexAnswer.ACCEPTED) preferences.put(ApexIntNonKey.AlarmDuration, wanted.alarmDuration)
        return if (awaited.took) null else ApexFailure(lastProblem)
    }

    /** The period the user chose last went to the pump on this link, minutes; null when it did not yet. */
    @Volatile private var heartbeatPeriodSent: Int? = null

    /** The period of the heartbeat the user chose, minutes, one of [ApexConst.HEARTBEAT_PERIODS]. */
    fun heartbeatPeriodMinutes(): Int =
        ApexConst.heartbeatPeriod(preferences.get(ApexIntKey.HeartbeatPeriod))

    /** True when the period the user chose did not go to the pump on this link yet: at the link, or after the user changed it. */
    fun heartbeatPeriodDue(): Boolean = heartbeatPeriodSent != heartbeatPeriodMinutes()

    /**
     * Put the pump's heartbeat on the period the user chose, and turned on: a pump left with the
     * heartbeat off, or on another period, by another client comes back to it. Sent
     * once per link and again when the user changed the period. The same period changes nothing on
     * the pump, so this is safe to send on every link.
     */
    fun ensureHeartbeatPeriod() {
        if (!heartbeatPeriodDue() || !apexBLE.isConnected) return
        val minutes = heartbeatPeriodMinutes()
        if (setHeartbeatPeriod(minutes) != ApexAnswer.NONE) heartbeatPeriodSent = minutes
    }

    /**
     * Set the heartbeat period, minutes, with the heartbeat on. The pump rebuilds the grid from its
     * last heartbeat; see `HeartbeatGrid`. It does not always answer this command and carries it
     * out all the same, so the answer is reported, not judged.
     */
    fun setHeartbeatPeriod(minutes: Int): ApexAnswer {
        val answer = exchange.sendControlAndWait(
            ApexProtocol.ControlOpcode.SET_HEARTBEAT,
            byteArrayOf(minutes.toByte(), ApexProtocol.HEARTBEAT_ON)
        )
        trace.event(ApexTraceCat.SESS, "heartbeat_period", "minutes" to minutes, "answer" to answer.name)
        // The pump carries it out even unanswered: the next heartbeat is waited for on the new period.
        exchange.heartbeatPeriodMs = minutes * ApexClock.MINUTE_MS
        if (answer != ApexAnswer.ACCEPTED) aapsLogger.warn(LTag.PUMP, "Apex: the heartbeat period $minutes min was " + if (answer == ApexAnswer.REFUSED) "refused" else "not answered; the pump may carry it out all the same")
        return answer
    }

    // The link

    override fun onLinkUp() {
        heartbeatPeriodSent = null
        basalProfileSink?.onLinkUp()
        // A different pump inherits nothing of what was read from the last one.
        val serial = preferences.get(ApexStringKey.ApexSerialNumber)
        val was = pumpState.serialNumber
        if (pumpState.follow(serial)) {
            aapsLogger.debug(LTag.PUMP, "Apex: a different pump answered, forgetting what was known of the last one")
            trace.event(ApexTraceCat.SESS, "pump_changed", "was" to was, "now" to serial)
        }
    }

    override fun onFrame(frame: ApexResponseFrame) {
        if (frame.frameId == ApexProtocol.MODE_CONTROL) {
            when (frame.objectType) {
                ApexProtocol.ObjectType.REJECTED                ->
                    aapsLogger.error(LTag.PUMPCOMM, "Apex: pump refused the command")

                ApexProtocol.ObjectType.BOLUS_PROGRESS          -> bolusDelivery.onProgress(frame)
                ApexProtocol.ObjectType.BOLUS_COMPLETED         -> bolusDelivery.onCompleted(frame)

                ApexProtocol.ObjectType.EXTENDED_BOLUS_PROGRESS -> {
                    // Started elsewhere: the driver never asks for an extended bolus.
                    val delivered = if (frame.has(2, 2)) frame.u16le(2) * ApexProtocol.DOSE_SCALE else 0.0
                    aapsLogger.debug(LTag.PUMPCOMM, "Apex: extended bolus progress $delivered U, not ours")
                }

                else                                         ->
                    aapsLogger.debug(LTag.PUMPCOMM, "Apex: control answer, object ${frame.objectType}")
            }
            return
        }
        if (frame.frameId != ApexProtocol.MODE_HISTORY) {
            aapsLogger.debug(LTag.PUMPCOMM, "Apex: unhandled frame $frame")
            return
        }
        when (frame.objectType) {
            ApexProtocol.ReadOpcode.STATUS_V1      -> handleStatusV1(frame)
            ApexProtocol.ReadOpcode.BASAL_PROFILES -> basalProfileSink?.onFrame(frame)

            ApexProtocol.ReadOpcode.VERSION        ->
                ApexVersion.decode(frame)?.let {
                    pumpState.version = it
                    aapsLogger.debug(
                        LTag.PUMPCOMM,
                        "Apex: firmware ${it.firmwareText}, protocol ${it.protocolText}"
                    )
                    rxBus.send(EventApexPumpDataChanged())
                } ?: aapsLogger.error(LTag.PUMPCOMM, "Apex: handshake answer too short, size ${frame.raw.size}")

            ApexProtocol.ReadOpcode.STATUS_V2      ->
                ApexStatusV2.decode(frame)?.let {
                    pumpState.applyStatusV2(it)
                    aapsLogger.debug(LTag.PUMPCOMM, "Apex: battery ${it.batteryVolts} V, pump reckons ${it.activeInsulinUnits} U on board")
                    rxBus.send(EventApexPumpDataChanged())
                }

            // Journal records, the daily statistics and the temporary basal marks are decoded once, by the read that asked for them.
            ApexProtocol.HistoryOpcode.LATEST_BOLUS,
            ApexProtocol.HistoryOpcode.BOLUS_HISTORY,
            ApexProtocol.HistoryOpcode.LATEST_DAILY_STATS,
            ApexProtocol.HistoryOpcode.REFILL_HISTORY,
            ApexProtocol.ReadOpcode.TBR_ACTIVE,
            ApexProtocol.HistoryOpcode.TBR_HISTORY,
            ApexProtocol.ReadOpcode.TBR_FINISHED   -> Unit

            else                                   ->
                aapsLogger.debug(LTag.PUMPCOMM, "Apex: unhandled object in $frame")
        }
    }

    private fun handleStatusV1(frame: ApexResponseFrame) {
        val status = ApexStatusV1.decode(frame)
        if (status == null) {
            aapsLogger.error(LTag.PUMPCOMM, "Apex: Status V1 frame too short, size ${frame.raw.size}")
            return
        }
        val settings = ApexSettings.decode(frame, preferences.get(ApexIntNonKey.AlarmDuration))
        if (settings == null) aapsLogger.error(LTag.PUMPCOMM, "Apex: Status V1 too short for the settings block")
        pumpState.applyStatus(status, frame.raw, dateUtil.now(), settings)
        aapsLogger.debug(
            LTag.PUMPCOMM,
            (if (status.suspended) "Apex: THE PUMP IS SUSPENDED, " else "Apex: ") +
                "status profile=${status.activeProfileIndex} reservoir=${status.reservoirUnits} " +
                "basal=${status.scheduledBasalRate} tbr=${status.tbrActive} " +
                "tbrRate=${status.tbrRate} tbrMode=${status.tbrMode} tbrFor=${status.tbrDurationMinutes}"
        )
        rxBus.send(EventApexPumpDataChanged())
    }
}
