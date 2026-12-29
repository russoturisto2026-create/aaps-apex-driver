package app.aaps.pump.apex.pulse

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationHandle
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.pump.apex.R
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * The pump's alarm, told in AAPS: a red card, as for a pump that cannot be reached, while the status shows one, and
 * gone when the user clears it on the pump. Under an alarm the pump takes no bolus and no change until it is cleared
 * on the pump itself; the basal goes on under most alarms, see [app.aaps.pump.apex.basal.SuspendRow]. The pump tells
 * nothing of it by itself, so the status read is where it is seen.
 */
@SingleIn(AppScope::class)
@Inject
class PumpAlarmCard(
    private val aapsLogger: AAPSLogger,
    private val notificationManager: NotificationManager,
    private val rh: ResourceHelper
) {

    @Volatile private var told: List<Int> = emptyList()
    @Volatile private var card: NotificationHandle? = null

    /** The alarm codes the status shows now. */
    fun seen(codes: List<Int>) {
        if (codes == told) return
        told = codes
        // Only this card goes: other pump errors stay.
        card?.let { notificationManager.dismiss(it) }
        card = null
        if (codes.isEmpty()) {
            aapsLogger.info(LTag.PUMP, "Apex: the pump's alarm was cleared on the pump")
            return
        }
        val names = codes.joinToString(", ") { nameOf(it) }
        aapsLogger.error(LTag.PUMP, "Apex: the pump has an alarm: $codes ($names)")
        card = notificationManager.post(NotificationId.PUMP_ERROR, rh.gs(R.string.apex_pump_alarm, names), level = NotificationLevel.URGENT)
    }

    /** The pump is forgotten or the driver stopped: its card goes, and the next status read tells its alarms anew. */
    fun forgetRun() {
        told = emptyList()
        card?.let { notificationManager.dismiss(it) }
        card = null
    }

    /** The alarm codes of the protocol (object_0x03_alarm_history.md); any other is told by its number. */
    private fun nameOf(code: Int): String = when (code) {
        1    -> rh.gs(R.string.apex_alarm_low_battery)
        2    -> rh.gs(R.string.apex_alarm_glucose)
        3    -> rh.gs(R.string.apex_alarm_low_insulin)
        8    -> rh.gs(R.string.apex_alarm_occlusion)
        11   -> rh.gs(R.string.apex_alarm_motor_error)
        13   -> rh.gs(R.string.apex_alarm_reservoir_empty)
        14   -> rh.gs(R.string.apex_alarm_daily_limit)
        else -> rh.gs(R.string.apex_alarm_code, code)
    }
}
