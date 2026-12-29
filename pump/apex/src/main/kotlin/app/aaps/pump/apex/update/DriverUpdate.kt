package app.aaps.pump.apex.update

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.ApexConst
import app.aaps.pump.apex.R
import app.aaps.pump.apex.events.EventApexPumpDataChanged
import app.aaps.pump.apex.keys.ApexStringNonKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.IOException

/**
 * Tells the user that a newer driver is out. The file is read once a day; each version is told once, and
 * after that only the driver's screen shows it. Without the internet nothing is said, and the read is tried
 * again in an hour. It has nothing to do with the pump and the loop.
 */
@SingleIn(AppScope::class)
@Inject
class DriverUpdate(
    private val aapsLogger: AAPSLogger,
    private val rh: ResourceHelper,
    private val preferences: Preferences,
    private val notificationManager: NotificationManager,
    private val rxBus: RxBus,
    private val file: DriverUpdateFile
) {

    /** The newer version that is out, for the driver's screen; null when there is none or it is not known. */
    @Volatile var newerVersion: String? = null
        private set

    private var triedAtMs: Long? = null
    private var waitMs = 0L

    /** Reads the file when it is time to. Blocks while it reads. */
    fun checkIfDue(now: Long) {
        // A clock set back does not stop the checks.
        triedAtMs?.let { if (now - it in 0 until waitMs) return }
        triedAtMs = now
        waitMs = if (check()) EVERY_MS else RETRY_MS
    }

    /** True when the file was read and understood. */
    private fun check(): Boolean {
        val text = try {
            file.read()
        } catch (e: IOException) {
            aapsLogger.debug(LTag.PUMP, "Apex: the file of the newest driver was not read: $e")
            return false
        }
        val published = PublishedDriver.of(text)
        if (published == null) {
            aapsLogger.debug(LTag.PUMP, "Apex: the file of the newest driver is not understood")
            return false
        }
        aapsLogger.debug(LTag.PUMP, "Apex: the newest driver is ${published.version}, this one is ${ApexConst.DRIVER_VERSION}")
        val newer = published.version.takeIf { published.isNewerThan(ApexConst.DRIVER_VERSION) }
        if (newer != newerVersion) {
            newerVersion = newer
            rxBus.send(EventApexPumpDataChanged())
        }
        if (newer != null && newer != preferences.get(ApexStringNonKey.ToldDriverVersion)) {
            val message =
                if (published.fixed.isEmpty()) rh.gs(R.string.apex_driver_update, newer)
                else rh.gs(R.string.apex_driver_update_fixed, newer, published.fixed)
            notificationManager.post(NotificationId.NEW_VERSION_DETECTED, message)
            preferences.put(ApexStringNonKey.ToldDriverVersion, newer)
        }
        return true
    }

    companion object {

        /** How often the driver asks whether it is time to read the file. */
        const val CHECK_MS = 10 * 60_000L

        private const val EVERY_MS = 24 * 3_600_000L
        private const val RETRY_MS = 3_600_000L
    }
}
