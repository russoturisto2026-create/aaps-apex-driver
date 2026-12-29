package app.aaps.pump.apex.update

import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.ApexConst
import app.aaps.pump.apex.R
import app.aaps.pump.apex.keys.ApexStringNonKey
import app.aaps.shared.tests.AAPSLoggerTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.IOException

/** A newer driver is told once, and nothing is said when there is none or the file is not there. */
class DriverUpdateTest {

    private var told = ""
    private val preferences: Preferences = mock {
        on { get(ApexStringNonKey.ToldDriverVersion) } doAnswer { told }
        on { put(any<ApexStringNonKey>(), any<String>()) } doAnswer { told = it.getArgument(1) }
    }
    private val rh: ResourceHelper = mock {
        on { gs(any<Int>(), any()) } doAnswer { "text" }
        on { gs(any<Int>(), any(), any()) } doAnswer { "text" }
    }
    private val notifications: NotificationManager = mock()
    private val file: DriverUpdateFile = mock()

    private fun driver() = DriverUpdate(AAPSLoggerTest(), rh, preferences, notifications, mock<RxBus>(), file)
    private val update = driver()

    private fun published(version: String, fixed: String = "basal") {
        whenever(file.read()) doReturn """{"version": "$version", "fixed": "$fixed"}"""
    }

    private fun posts(): Int = mockingDetails(notifications).invocations.count { it.method.name.startsWith("post") && it.arguments[0] == NotificationId.NEW_VERSION_DETECTED }

    @Test
    fun `a newer driver is told once, also after a restart, and stays on the screen`() {
        published(NEWER)
        for (day in 0L..3L) update.checkIfDue(day * DAY)
        assertEquals(1, posts())
        verify(rh).gs(R.string.apex_driver_update_fixed, NEWER, "basal")
        val restarted = driver()
        restarted.checkIfDue(4 * DAY)
        assertEquals(1, posts())
        assertEquals(NEWER, restarted.newerVersion)
    }

    @Test
    fun `the next version is told again`() {
        published(NEWER)
        update.checkIfDue(0)
        published("v4 2099.1.1.2")
        update.checkIfDue(DAY)
        assertEquals(2, posts())
    }

    @Test
    fun `the same or an older driver is not told`() {
        for (version in listOf(ApexConst.DRIVER_VERSION, "v4 2026.1.1.1")) {
            published(version)
            driver().let {
                it.checkIfDue(0)
                assertNull(it.newerVersion)
            }
        }
        assertEquals(0, posts())
    }

    @Test
    fun `the file is read once a day, and after a failure in an hour`() {
        whenever(file.read()) doThrow IOException("no internet")
        update.checkIfDue(0)
        update.checkIfDue(HOUR - 1)
        verify(file, times(1)).read()
        assertEquals(0, posts())
        // `doReturn` would call the mock that throws, so the answer is put in the other order.
        doReturn("""{"version": "$NEWER"}""").whenever(file).read()
        update.checkIfDue(HOUR)
        update.checkIfDue(HOUR + DAY - 1)
        verify(file, times(2)).read()
        assertEquals(1, posts())
        verify(rh).gs(R.string.apex_driver_update, NEWER)
    }

    @Test
    fun `a clock set back does not stop the checks`() {
        published(ApexConst.DRIVER_VERSION)
        update.checkIfDue(10 * DAY)
        update.checkIfDue(5 * DAY)
        verify(file, times(2)).read()
    }

    @Test
    fun `a file that is something else is not understood`() {
        for (text in listOf("", "404: Not Found", "[]", "{}", """{"version": ""}""", """{"version": "soon"}""", """{"version": "v4 2099.1.1"}"""))
            assertNull(PublishedDriver.of(text), text)
    }

    @Test
    fun `versions are compared by their numbers`() {
        fun newer(a: String, b: String) = PublishedDriver(a, "").isNewerThan(b)
        assertTrue(newer("v4 2026.12.29.10", "v4 2026.12.29.9"))
        assertTrue(newer("v4 2027.1.1.1", "v4 2026.12.31.5"))
        assertTrue(newer("v5 2026.1.1.1", "v4 2026.12.31.5"))
        assertFalse(newer("v4 2026.12.29.3", "v4 2026.12.29.3"))
        assertFalse(newer("v4 2026.9.30.1", "v4 2026.12.1.1"))
        // The version in the code has the form the file must have.
        assertEquals(ApexConst.DRIVER_VERSION, PublishedDriver.of("""{"version": "${ApexConst.DRIVER_VERSION}"}""")?.version)
    }

    private companion object {

        const val NEWER = "v4 2099.1.1.1"
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
    }
}
