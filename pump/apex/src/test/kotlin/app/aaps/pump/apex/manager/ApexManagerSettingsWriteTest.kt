package app.aaps.pump.apex.manager

import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.basal.TbrFrames
import app.aaps.pump.apex.command.ApexBolusDelivery
import app.aaps.pump.apex.exchange.ApexAnswer
import app.aaps.pump.apex.exchange.ApexExchange
import app.aaps.pump.apex.keys.ApexIntNonKey
import app.aaps.pump.apex.link.ApexBleTransport
import app.aaps.pump.apex.link.ApexConnection
import app.aaps.pump.apex.protocol.ApexSettings
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.shared.tests.AAPSLoggerTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.Mockito.mockingDetails

/** D7: a settings write is done only when the pump shows it, also when its answer was lost. */
class ApexManagerSettingsWriteTest {

    private val preferences: Preferences = mock()
    private val exchange: ApexExchange = mock()
    private val pumpState = ApexPumpState()
    private val manager = ApexManager(
        AAPSLoggerTest(), mock<RxBus>(), preferences, mock<DateUtil>(), mock<ApexBleTransport>(), pumpState, mock<ApexTrace>(),
        mock<ApexConnection>(), exchange, mock<ApexBolusDelivery>()
    )

    private val old = ApexSettings(
        lowBolusSpeed = false, keypadLock = false, autoOff = false, basalPatterns = false, dailyLimitEnabled = false, english = true,
        alarmSignalType = ApexSettings.ALARM_TYPE_VIBRATION, brightnessLevel = 3, autoOffHours = 1, lowInsulinUnits = 20, lowInsulinHalfHours = 2,
        extendedBolusAllowed = true, bgReminder = false, alarmDuration = ApexSettings.ALARM_DURATION_NORMAL, screenTimeoutRaw = 150,
        dailyLimitUnits = 0, maxBasalRaw = 100, maxBolusRaw = 400
    )
    private val wanted = old.copy(extendedBolusAllowed = false, brightnessLevel = 0)

    /** The pump answers the write with [answer], and its status then shows [shown]. */
    private fun pump(answer: ApexAnswer, shown: ApexSettings) {
        whenever(exchange.sendControlAndWait(any(), any<ByteArray>(), any())) doReturn answer
        val frame = TbrFrames.status(running = false)
        whenever(exchange.sendAndWait(any(), any(), any(), any())) doReturn frame
        pumpState.applyStatus(TbrFrames.statusOf(frame), frame.raw, 0L, shown)
    }

    private fun reads() = mockingDetails(exchange).invocations.count { it.method.name == "sendAndWait" }
    private fun alarmDurationKept() =
        mockingDetails(preferences).invocations.count { it.method.name == "put" && it.getArgument<Any>(0) == ApexIntNonKey.AlarmDuration }

    @Test
    fun `the answer is lost but the status shows the new settings - done`() {
        pump(ApexAnswer.NONE, shown = wanted)
        assertNull(manager.writeSettings(wanted))
        assertEquals(1, alarmDurationKept())
    }

    @Test
    fun `the answer is lost and the status shows the old settings - failed, nothing kept`() {
        pump(ApexAnswer.NONE, shown = old)
        assertNotNull(manager.writeSettings(wanted))
        assertEquals(0, alarmDurationKept())
    }

    @Test
    fun `the pump refused - failed at once, the status is not read`() {
        pump(ApexAnswer.REFUSED, shown = wanted)
        assertNotNull(manager.writeSettings(wanted))
        assertEquals(0, reads())
        assertEquals(0, alarmDurationKept())
    }

    @Test
    fun `the pump accepted and the status shows the new settings - done`() {
        pump(ApexAnswer.ACCEPTED, shown = wanted)
        assertNull(manager.writeSettings(wanted))
        assertEquals(1, alarmDurationKept())
    }
}
