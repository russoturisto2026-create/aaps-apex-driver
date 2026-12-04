package app.aaps.pump.apex.manager

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.pump.apex.ApexConst
import app.aaps.pump.apex.command.AwaitResult
import app.aaps.pump.apex.exchange.ApexAnswer
import app.aaps.pump.apex.exchange.ApexExchange
import app.aaps.pump.apex.exchange.ReadRule
import app.aaps.pump.apex.protocol.ApexBasalProfile
import app.aaps.pump.apex.protocol.ApexPayload
import app.aaps.pump.apex.protocol.ApexProtocol
import app.aaps.pump.apex.protocol.ApexResponseFrame
import app.aaps.pump.apex.state.ApexPumpState
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * The pump's basal profiles: AAPS's profile written into the driver's slot, made active and read back.
 * The profile frames come through [ApexManager], which hands them here, see [ApexManager.basalProfileSink].
 */
@SingleIn(AppScope::class)
@Inject
class ApexBasalProfiles(
    private val aapsLogger: AAPSLogger,
    private val dateUtil: DateUtil,
    private val pumpState: ApexPumpState,
    private val exchange: ApexExchange,
    private val manager: ApexManager
) {

    /** Profiles collected from the current read, keyed by pump profile index. */
    private val collectedProfiles = HashMap<Int, DoubleArray>()

    /** What [ApexManager] hands over: the profile frames, and a new link, which drops a read half done. */
    interface Sink {

        fun onFrame(frame: ApexResponseFrame)
        fun onLinkUp()
    }

    init {
        manager.basalProfileSink = object : Sink {
            override fun onFrame(frame: ApexResponseFrame) = collect(frame)
            override fun onLinkUp() = synchronized(collectedProfiles) { collectedProfiles.clear() }
        }
    }

    /**
     * Read the stored basal profiles; true when at least one came. The pump can send fewer than it
     * declares, so the read ends when the pump goes quiet and what arrived is kept.
     */
    fun readBasalProfiles(): Boolean {
        synchronized(collectedProfiles) { collectedProfiles.clear() }
        val isProfile = { frame: ApexResponseFrame ->
            frame.frameId == ApexProtocol.MODE_HISTORY && frame.objectType == ApexProtocol.ReadOpcode.BASAL_PROFILES
        }
        // A burst is asked again here, not in the exchange: a silent read counts as one of the reads, see ReadAgain.
        val answered = ReadRule.untilAnswered { ask ->
            exchange.exchange(
                "read 0x%02X, ask $ask of ${ReadRule.READS}".format(ApexProtocol.ReadOpcode.BASAL_PROFILES),
                match = {
                    isProfile(it) &&
                        synchronized(collectedProfiles) { collectedProfiles.size >= it.recordCount && it.recordCount > 0 }
                },
                burstOf = isProfile
            ) {
                exchange.sendRead(ApexProtocol.ReadOpcode.BASAL_PROFILES)
            }
        }
        if (!answered) return false
        return publishProfiles()
    }

    /** Hand the profiles that came to [pumpState]; a profile not sent stays an empty slot, so an index keeps its slot. */
    private fun publishProfiles(): Boolean {
        val profiles = synchronized(collectedProfiles) { HashMap(collectedProfiles) }
        if (profiles.isEmpty()) {
            aapsLogger.error(LTag.PUMPCOMM, "Apex: the pump sent no basal profiles")
            return false
        }
        val count = maxOf(profiles.keys.max() + 1, ApexProtocol.PROFILE_COUNT)
        pumpState.profiles = ApexPumpState.Profiles(Array(count) { index -> profiles[index] ?: DoubleArray(ApexProtocol.BASAL_SLOTS) })
        pumpState.lastConnection = dateUtil.now()
        aapsLogger.debug(LTag.PUMPCOMM, "Apex: ${profiles.size} basal profile(s) read of $count slots")
        return true
    }

    /**
     * Put [rates] into the driver's profile slot and prove it took: the slot made active, the same
     * rates read back.
     *
     * @return null on success, else what did not match
     */
    fun writeBasalProfile(rates: DoubleArray): String? {
        require(rates.size == ApexProtocol.BASAL_SLOTS) { "expected ${ApexProtocol.BASAL_SLOTS} rates" }

        val card = manager.readStatus() ?: return "pump did not report its status"

        val target = ApexConst.DRIVER_PROFILE_INDEX
        if (card.status.activeProfileIndex != target) {
            aapsLogger.debug(
                LTag.PUMP,
                "Apex: pump is on profile ${card.status.activeProfileIndex}, selecting $target before writing"
            )
            if (!switchToProfile(target)) {
                return "pump stayed on profile ${pumpState.activeProfileIndex} instead of $target"
            }
        }

        if (exchange.sendControlAndWait(ApexProtocol.ControlOpcode.WRITE_BASAL_PROFILE, ApexPayload.basalProfile(rates)) != ApexAnswer.ACCEPTED) {
            return "pump did not acknowledge the basal profile"
        }

        // Read back, a few times: the stored profile follows the acknowledgement with a delay.
        var lastProblem = "pump did not return the basal profiles"
        val awaited = AwaitResult.until(
            ApexConst.EFFECT_POLL_ATTEMPTS, ApexConst.EFFECT_POLL_INTERVAL_MS, silenceEnds = false,
            read = {
                if (!readBasalProfiles()) null
                else pumpState.profiles?.rates?.getOrNull(target).also { if (it == null) lastProblem = "pump did not return profile $target" }
            },
            took = { stored ->
                val differing = ApexPumpState.differingSlots(rates, stored)
                if (differing.isNotEmpty()) {
                    lastProblem = "pump stored different rates: " + differing.joinToString(", ", limit = 5) {
                        "${ApexPumpState.slotLabel(it)} wanted ${rates[it]} got ${stored[it]}"
                    }
                    aapsLogger.debug(LTag.PUMP, "Apex: read back does not match yet, $lastProblem")
                }
                differing.isEmpty()
            }
        )
        return if (awaited.took) null else lastProblem
    }

    /** Make [index] the active profile and confirm it from the status, which follows the acknowledgement with a delay. */
    fun switchToProfile(index: Int): Boolean {
        if (exchange.sendControlAndWait(ApexProtocol.ControlOpcode.SWITCH_PROFILE, byteArrayOf(index.toByte())) != ApexAnswer.ACCEPTED) {
            aapsLogger.error(LTag.PUMP, "Apex: no acknowledgement for selecting profile $index")
            return false
        }
        val awaited = AwaitResult.until(
            ApexConst.EFFECT_POLL_ATTEMPTS, ApexConst.EFFECT_POLL_INTERVAL_MS, silenceEnds = false,
            read = { manager.readStatus() },
            took = { card ->
                (card.status.activeProfileIndex == index).also { if (!it) aapsLogger.debug(LTag.PUMP, "Apex: waiting for profile $index, pump reports ${card.status.activeProfileIndex}") }
            }
        )
        if (awaited.took) aapsLogger.debug(LTag.PUMP, "Apex: profile $index active")
        return awaited.took
    }

    /** One profile frame of the answer being read. */
    private fun collect(frame: ApexResponseFrame) {
        val profile = ApexBasalProfile.decode(frame)
        if (profile == null) {
            aapsLogger.error(LTag.PUMPCOMM, "Apex: malformed basal profile frame, size ${frame.raw.size}")
            return
        }
        synchronized(collectedProfiles) { collectedProfiles[profile.index] = profile.rates }
        aapsLogger.debug(
            LTag.PUMPCOMM,
            "Apex: profile ${profile.index} of ${frame.recordCount}, ${profile.dailyUnits} U/day"
        )
        // Kept by readBasalProfiles, which knows when the answer is over.
    }
}
