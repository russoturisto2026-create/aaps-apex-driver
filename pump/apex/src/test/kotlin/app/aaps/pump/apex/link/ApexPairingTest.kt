package app.aaps.pump.apex.link

import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.R
import app.aaps.pump.apex.keys.ApexStringKey
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.pulse.PumpAlarmCard
import app.aaps.pump.apex.store.FakeStore
import app.aaps.shared.tests.AAPSLoggerTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails

/** D9: a pump the user removes is removed whether it answers or not, and AAPS counts nothing more from it. */
class ApexPairingTest {

    private val serial = "12345678"
    private val preferences: Preferences = mock(Preferences::class.java)
    private val pumpSync: PumpSync = mock(PumpSync::class.java)
    private val connection: ApexConnection = mock(ApexConnection::class.java)
    private val notifications: NotificationManager = mock(NotificationManager::class.java)
    private val rh: ResourceHelper = mock(ResourceHelper::class.java)
    private val pumpState = ApexPumpState()
    private val store = FakeStore()
    private val pairing = ApexPairing(
        AAPSLoggerTest(), preferences, mock(CommandQueue::class.java), pumpSync, pumpState, store, notifications, rh,
        CoroutineScope(SupervisorJob()), lazy { connection }, mock(PumpAlarmCard::class.java)
    )

    private fun calls(mock: Any, name: String) = mockingDetails(mock).invocations.filter { it.method.name == name }

    private fun paired(withSerial: String) {
        doReturn(withSerial).`when`(preferences).get(ApexStringKey.ApexSerialNumber)
        doReturn("removed").`when`(rh).gs(R.string.apex_removed_not_stopped)
        pumpState.serialNumber = withSerial
        if (withSerial.isNotEmpty()) store.putState(withSerial, "key", "value")
    }

    @Test
    fun `a removed pump - nothing is sent to it, AAPS counts nothing more from it, the user is told to take it off`() {
        paired(serial)
        runBlocking { pairing.disconnect().join() }

        assertEquals(1, calls(pumpSync, "connectNewPump").size)
        assertNull(store.state(serial, "key"))
        assertEquals("", pumpState.serialNumber)
        assertEquals(1, calls(connection, "disconnect").size)
        assertEquals(0, calls(connection, "connect").size)
        val posted = calls(notifications, "post").single()
        assertEquals(NotificationId.PUMP_WARNING, posted.getArgument(0))
        assertEquals("removed", posted.getArgument(1))
        // Address, serial, password and the second reading of the password.
        assertEquals(4, calls(preferences, "put").count { it.getArgument<Any>(1) == "" })
    }

    @Test
    fun `no pump was connected - the link is closed, nothing is ended in AAPS and nobody is told`() {
        paired("")
        runBlocking { pairing.disconnect().join() }

        assertEquals(0, calls(pumpSync, "connectNewPump").size)
        assertEquals(0, calls(notifications, "post").size)
        assertEquals(1, calls(connection, "disconnect").size)
    }
}
