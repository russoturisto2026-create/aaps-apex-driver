package app.aaps.pump.apex.command

import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.ApexConst
import app.aaps.pump.apex.R
import app.aaps.pump.apex.exchange.ApexAnswer
import app.aaps.pump.apex.keys.ApexStringKey
import app.aaps.pump.apex.link.ApexBtPassword
import app.aaps.pump.apex.link.ApexConnection
import app.aaps.pump.apex.manager.ApexManager
import app.aaps.pump.apex.protocol.ApexStamp
import app.aaps.pump.apex.protocol.ApexVersion
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.shared.tests.AAPSLoggerTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Answers
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** D7: a password change whose answer was lost leaves the pump reachable whichever password it holds. */
class ApexPasswordChangeTest {

    /** Setting a version sets the form of the stamps for the whole run; leave it plain for the next test. */
    @AfterEach
    fun plainStamps() {
        ApexStamp.digits = false
    }

    private val old = "424242"
    private val preferences: Preferences = mock { on { get(ApexStringKey.ApexBtPassword) } doReturn old }
    private val manager: ApexManager = mock()
    private val connection: ApexConnection = mock { on { isConnected } doReturn true }
    private val rh: ResourceHelper = mock { on { gs(R.string.apex_password_unconfirmed) } doReturn "unconfirmed" }
    private val result: PumpEnactResult = mock(defaultAnswer = Answers.RETURNS_SELF)
    private val pumpState = ApexPumpState().apply {
        version = ApexVersion(listOf(1, 1, 1), ApexConst.PASSWORD_PROTOCOL_MAJOR, ApexConst.PASSWORD_PROTOCOL_MINOR, listOf(0, 0))
    }
    private val setup = ApexPumpSetup(AAPSLoggerTest(), rh, manager, connection, pumpState, mock<NotificationManager>(), preferences) { result }

    /** What was stored under [key], the last value. */
    private fun stored(key: ApexStringKey): String? =
        mockingDetails(preferences).invocations.lastOrNull { it.method.name == "put" && it.getArgument<Any>(0) == key }?.getArgument(1)

    private fun calls(name: String) = mockingDetails(result).invocations.filter { it.method.name == name }.map { it.getArgument<Any>(0) }

    /** The pump answers the change with [answer]; returns the new password asked for, as the pump would show it. */
    private fun change(answer: ApexAnswer): List<String> {
        var asked = 0
        whenever(manager.setBtPassword(any())).thenAnswer { asked = it.getArgument(0); answer }
        setup.changeBtPassword()
        return ApexBtPassword.candidatesFor(asked)
    }

    @Test
    fun `the answer is lost - the new password and then the old one are tried, the user is told`() {
        val candidates = change(ApexAnswer.NONE)
        assertEquals(candidates[0], stored(ApexStringKey.ApexBtPassword))
        assertEquals(ApexBtPassword.alternates(candidates[1], old), stored(ApexStringKey.ApexBtPasswordAlternate))
        assertEquals(listOf<Any>(true), calls("success"))
        assertEquals(listOf<Any>("unconfirmed"), calls("comment"))
    }

    @Test
    fun `the pump accepted - only the two readings of the new password`() {
        val candidates = change(ApexAnswer.ACCEPTED)
        assertEquals(candidates[0], stored(ApexStringKey.ApexBtPassword))
        assertEquals(ApexBtPassword.alternates(candidates[1]), stored(ApexStringKey.ApexBtPasswordAlternate))
        assertEquals(listOf<Any>(true), calls("success"))
    }

    @Test
    fun `the pump refused - the old password stays, nothing stored`() {
        change(ApexAnswer.REFUSED)
        assertEquals(null, stored(ApexStringKey.ApexBtPassword))
        assertEquals(null, stored(ApexStringKey.ApexBtPasswordAlternate))
        assertEquals(listOf<Any>(false), calls("success"))
    }
}
