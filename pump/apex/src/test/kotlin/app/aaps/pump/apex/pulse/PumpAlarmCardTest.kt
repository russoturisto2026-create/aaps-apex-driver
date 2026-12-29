package app.aaps.pump.apex.pulse

import app.aaps.core.interfaces.notifications.NotificationHandle
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.pump.apex.R
import app.aaps.shared.tests.AAPSLoggerTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

/** The pump's alarm is a red card in AAPS while it stands, and only that card goes when it is cleared. */
class PumpAlarmCardTest {

    private val handle = NotificationHandle(7)
    private val notifications: NotificationManager = mock {
        on { post(any<NotificationId>(), any<String>(), any<NotificationLevel>(), any<Int>(), anyOrNull(), any(), anyOrNull()) } doReturn handle
    }
    private val rh: ResourceHelper = mock {
        on { gs(R.string.apex_alarm_occlusion) } doReturn "no delivery (occlusion)"
        on { gs(R.string.apex_alarm_motor_error) } doReturn "motor error"
        on { gs(eq(R.string.apex_pump_alarm), any()) } doReturn "alarm"
    }
    private val card = PumpAlarmCard(AAPSLoggerTest(), notifications, rh)

    private fun posts() = mockingDetails(notifications).invocations.filter { it.method.name == "post" }

    @Test
    fun `an alarm - one red card, not posted again while it stands, its own card dismissed when cleared`() {
        card.seen(listOf(8))
        card.seen(listOf(8))
        assertEquals(1, posts().size)
        assertEquals(NotificationId.PUMP_ERROR, posts().single().arguments[0])
        assertEquals(NotificationLevel.URGENT, posts().single().arguments[2])
        card.seen(emptyList())
        verify(notifications).dismiss(handle)
        verify(notifications, never()).dismiss(NotificationId.PUMP_ERROR)
    }

    @Test
    fun `code 11 - the card names it a motor error`() {
        card.seen(listOf(11))
        verify(rh).gs(R.string.apex_pump_alarm, "motor error")
    }

    @Test
    fun `no alarm - nothing is told`() {
        card.seen(emptyList())
        assertEquals(0, posts().size)
    }
}
