package app.aaps.pump.apex.scenario

import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.TB
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.DetailedBolusInfo
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.LongNonKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.apex.refill.RefillJournal
import app.aaps.pump.apex.aaps.AapsCarrier
import app.aaps.pump.apex.aaps.AapsToday
import app.aaps.pump.apex.aaps.AapsWrite
import app.aaps.pump.apex.aaps.ApexLimits
import app.aaps.pump.apex.basal.BasalPeriodKeeper
import app.aaps.pump.apex.basal.SuspendRow
import app.aaps.pump.apex.basal.CommandRows
import app.aaps.pump.apex.basal.TbrCommand
import app.aaps.pump.apex.basal.TbrFactsReader
import app.aaps.pump.apex.basal.TbrReconciliation
import app.aaps.pump.apex.bolus.BolusReconciliation
import app.aaps.pump.apex.clock.ApexPumpClock
import app.aaps.pump.apex.command.ApexBolusDelivery
import app.aaps.pump.apex.command.BolusCommand
import app.aaps.pump.apex.emulator.ApexEmulatedPump
import app.aaps.pump.apex.emulator.ApexPumpEmulator
import app.aaps.pump.apex.exchange.ApexExchange
import app.aaps.pump.apex.keys.ApexBooleanKey
import app.aaps.pump.apex.keys.ApexIntKey
import app.aaps.pump.apex.keys.ApexStringKey
import app.aaps.pump.apex.link.ApexConnection
import app.aaps.pump.apex.link.ApexPairing
import app.aaps.pump.apex.manager.ApexBasalProfiles
import app.aaps.pump.apex.manager.ApexManager
import app.aaps.pump.apex.pulse.CodeFault
import app.aaps.pump.apex.pulse.HeartbeatGrid
import app.aaps.pump.apex.pulse.HeartbeatTick
import app.aaps.pump.apex.pulse.LinkSetup
import app.aaps.pump.apex.pulse.PictureReader
import app.aaps.pump.apex.pulse.PictureReport
import app.aaps.pump.apex.pulse.PumpAlarmCard
import app.aaps.pump.apex.pulse.Reconciliation
import app.aaps.pump.apex.pulse.RunningBolus
import app.aaps.pump.apex.pulse.StartTries
import app.aaps.pump.apex.state.ApexPumpState
import app.aaps.pump.apex.store.FakeStore
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.shared.tests.AAPSLoggerTest
import app.aaps.core.interfaces.queue.CommandQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import android.os.SystemClock
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.MockedStatic
import org.mockito.Mockito
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The driver's own code against the emulated pump, on the JVM (driver acceptance T3): the link, the exchange, the
 * manager, the reconciliation at the heartbeat, the bolus and the temporary basal commands are all the real ones;
 * only what stands around them in AAPS is a stand-in. What the driver hands to AAPS is kept in [written] and in the
 * calls on [pumpSync], to be compared with what the emulated pump really gave.
 *
 * The test is the command queue: it calls the driver's commands one at a time on its own thread, as the queue does.
 *
 * The driver keeps its waits on Android's monotonic clock, which on the JVM reads 0 and does not sleep: a wait for a
 * burst would never end. While a rig lives, its thread has that clock run on the JVM's: [SystemClock.elapsedRealtime]
 * is real time and [SystemClock.sleep] really sleeps. Another thread that runs driver code gets it by [inThread].
 * Nothing in the driver changes for it.
 */
class EmulatorRig(
    val serial: String = "12345678",
    /** The pump; a test of an app restart gives the one it saved, gone on alone meanwhile. */
    val emulator: ApexPumpEmulator = ApexPumpEmulator(ApexEmulatedPump(serial)),
    /** The driver's own database; it survives an app restart. */
    val store: FakeStore = FakeStore(),
    /** What AAPS was given; its database survives an app restart too. */
    val written: CopyOnWriteArrayList<AapsWrite> = CopyOnWriteArrayList(),
    /** The exact basal record, the driver's setting: `off` (the default) or `heartbeat`. */
    exactBasal: String = "off"
) {

    val pumpState = ApexPumpState()
    /** AAPS's sync layer: every record the driver hands it is taken, as a database with room for it takes it. */
    val pumpSync: PumpSync = mock(defaultAnswer = { call ->
        if (call.method.name.startsWith("sync") || call.method.name.startsWith("add") || call.method.name.startsWith("insert")) true
        else Mockito.RETURNS_DEFAULTS.answer(call)
    })

    private val log = AAPSLoggerTest()
    private val trace: ApexTrace = mock()
    private val rh: ResourceHelper = mock { on { gs(any<Int>()) } doAnswer { "string ${it.arguments[0]}" } }
    val notifications: NotificationManager = mock()
    private val alarmCard = PumpAlarmCard(log, notifications, rh)
    private val rxBus: RxBus = mock()
    private val dateUtil: DateUtil = mock { on { now() } doAnswer { System.currentTimeMillis() } }
    private val preferences: Preferences = mock()

    val connection: ApexConnection
    val pairing: ApexPairing
    val exchange: ApexExchange
    val manager: ApexManager
    val basalProfiles: ApexBasalProfiles
    val delivery: ApexBolusDelivery
    val tick: HeartbeatTick
    val linkSetup: LinkSetup
    val bolus: BolusCommand
    val tbr: TbrCommand

    @Volatile private var heartbeatAtMs = 0L
    private val clock = realClock()

    init {
        whenever(preferences.get(ApexStringKey.ApexSerialNumber)).thenReturn(serial)
        whenever(preferences.get(ApexStringKey.ApexAddress)).thenReturn(ApexPumpEmulator.ADDRESS)
        whenever(preferences.get(ApexStringKey.ApexBtPassword)).thenReturn(ApexPumpEmulator.NO_PASSWORD)
        whenever(preferences.get(ApexStringKey.ApexBtPasswordAlternate)).thenReturn("")
        whenever(preferences.get(ApexStringKey.ExactBasal)).thenReturn(exactBasal)
        whenever(preferences.get(ApexBooleanKey.HoldLink)).thenReturn(true)
        whenever(preferences.get(ApexIntKey.HeartbeatPeriod)).thenReturn(3)
        whenever(preferences.get(LongNonKey.ActivePumpChangeTimestamp)).thenReturn(0L)
        whenever(preferences.get(DoubleKey.SafetyMaxBolus)).thenReturn(25.0)
        whenever(preferences.get(DoubleKey.ApsMaxBasal)).thenReturn(8.0)

        var linkLater: ApexConnection? = null
        pairing = ApexPairing(log, preferences, mock<CommandQueue>(), pumpSync, pumpState, store, notifications, rh, CoroutineScope(SupervisorJob()), lazy { linkLater!! }, alarmCard)
        connection = ApexConnection(log, rxBus, preferences, emulator, trace, notifications, rh, pairing)
        linkLater = connection
        exchange = ApexExchange(log, preferences, emulator, trace, connection, notifications, rh)
        delivery = ApexBolusDelivery(log, dateUtil, exchange)
        manager = ApexManager(log, rxBus, preferences, dateUtil, emulator, pumpState, trace, connection, exchange, delivery)
        basalProfiles = ApexBasalProfiles(log, dateUtil, pumpState, exchange, manager)

        val persistence: PersistenceLayer = mock()
        runBlocking {
            // The rows the driver gave AAPS, as AAPS would hold them; the period rows written straight to PumpSync are not here.
            whenever(persistence.getTemporaryBasalsActiveAt(any())).thenAnswer { rowsActiveAt(it.getArgument(0)) }
            whenever(persistence.getTemporaryBasalsStartingFromTimeToTime(any(), any(), any())).thenReturn(emptyList())
        }
        val carrier: AapsCarrier = mock()
        doAnswer { written.add(it.getArgument(0)); null }.whenever(carrier).carry(any(), any())
        // The basal AAPS orders: the profile of the emulated pump, 1 U/h, the same all day.
        val today: AapsToday = mock()
        runBlocking { whenever(today.basalBetween(any(), any())).thenAnswer { (it.getArgument<Long>(1) - it.getArgument<Long>(0)) / 3_600_000.0 } }
        runBlocking { whenever(today.pumpRowsMs(any(), any())).thenReturn(emptyMap()) }

        val keeper = BasalPeriodKeeper(log, preferences, store, pumpSync, persistence, mock<ProfileFunction>(), today, trace)
        val tbrReader = TbrFactsReader(log, manager)
        val reader = PictureReader(log, manager, store, pumpState, tbrReader, keeper, trace)
        val pumpClock = ApexPumpClock(log, store, pumpState, manager, delivery)
        val tbrReconciliation = TbrReconciliation(log, store, carrier, trace)
        val reconciliation = Reconciliation(
            log, store, BolusReconciliation(log, store, manager, reader, carrier, today, preferences, pumpState, trace), tbrReconciliation,
            keeper, SuspendRow(log, persistence, carrier, trace), RunningBolus(log, manager, delivery, trace), carrier, preferences, trace
        )
        tbr = TbrCommand(log, rh, dateUtil, manager, exchange, pumpClock, CommandRows(log, pumpSync, trace), tbrReconciliation, tbrReader, trace)
        tick = HeartbeatTick(
            log, reader, HeartbeatGrid(log, manager, trace), manager, pumpState, pumpClock, reconciliation, tbr,
            mock<ApexLimits>(), PictureReport(log, rxBus, store, pumpState, pumpClock, trace, alarmCard), CodeFault(log, notifications, rh), StartTries(log, notifications, rh),
            RefillJournal(log, manager, store, preferences, carrier, trace)
        )
        linkSetup = LinkSetup(log, rh, notifications, connection, manager, pumpState, tick)
        bolus = BolusCommand(log, mock<BolusProgressData>(), rh, delivery, store, carrier, pumpState, tick, trace)
        // The heartbeat queues a reconciliation in the app; here the test runs it, see [heartbeat].
        connection.askOnHeartbeat = { heartbeatAtMs = System.currentTimeMillis() }
        pumpState.serialNumber = serial
    }

    /** The link up and set up, as the queue does at the connected event: the first reconciliation since AAPS started. */
    fun connect(): Boolean {
        connection.connect("test")
        waitFor("the link") { connection.isConnected }
        return linkSetup.run()
    }

    /** A driver reload, as a settings import or a switch to another pump and back does it: the steps of `ApexPumpPlugin.onStop` and `onStart`. */
    fun reload(): Boolean {
        connection.disconnect("driver stopped")
        waitFor("the link down") { !connection.isConnected }
        pumpState.reset()
        linkSetup.forgetRun()
        tick.forgetRun()
        pumpState.follow(serial)
        return connect()
    }

    /** The pump's heartbeat, and the reconciliation the queue runs for it. */
    fun heartbeat(): Boolean {
        val before = heartbeatAtMs
        emulator.heartbeat()
        waitFor("the heartbeat") { heartbeatAtMs != before }
        return tick.run(heartbeatAtMs)
    }

    /** A heartbeat in the next minute: the driver closes its periods on whole minutes, so a period needs one to end. */
    fun heartbeatNextMinute(): Boolean {
        val minute = System.currentTimeMillis() / 60_000
        waitFor("the next minute", 70_000) { System.currentTimeMillis() / 60_000 > minute }
        return heartbeat()
    }

    fun deliver(units: Double): BolusCommand.Result = runBlocking { bolus.deliver(DetailedBolusInfo().apply { insulin = units }, serial) }

    /** Run [block] on a thread of its own with the real clock, as a tap on Stop runs beside the queue. */
    fun inThread(block: () -> Unit): Thread = thread { realClock().use { block() } }

    /** The end of the test: the link down, the clock of this thread back to Android's. */
    fun close() {
        connection.disconnect("test end")
        clock.close()
    }

    /**
     * The boluses AAPS holds, oldest first: an early row is made at the acceptance, and a row with the same temporary id
     * corrects it; a row from a pump record with no temporary id is a bolus of its own.
     */
    fun aapsBoluses(): List<Double> {
        val rows = LinkedHashMap<String, Pair<Long, Double>>()
        for (w in written) when (w) {
            is AapsWrite.EarlyBolus -> rows["t${w.tempId}"] = w.timestampMs to w.amountUnits
            is AapsWrite.Bolus      -> rows[w.tempId?.let { "t$it" } ?: "p${w.pumpId}"] = (rows[w.tempId?.let { "t$it" } ?: ""]?.first ?: w.timestampMs) to w.amountUnits
            else                    -> Unit
        }
        return rows.values.sortedBy { it.first }.map { Math.round(it.second * 1000) / 1000.0 }
    }

    /** Temporary basal rows AAPS was given: by the command and by the reconciliation. */
    fun aapsTbrStarts(): Int = syncCalls().count { it == "syncTemporaryBasalWithPumpId" } + written.count { it is AapsWrite.Tbr }

    /** Ends of temporary basal rows AAPS was given. */
    /**
     * The temporary basal rows of [written] that run at [atMs], as AAPS keeps them: a row runs from its start for its
     * length, a row of the same number writes it again, and a new row or a stop ends the one that runs.
     */
    fun rowsActiveAt(atMs: Long): List<TB> {
        val starts = LinkedHashMap<Long, AapsWrite.Tbr>()
        val ends = HashMap<Long, Long>()
        for (write in written) when (write) {
            is AapsWrite.Tbr     -> {
                for ((id, row) in starts) if (id != write.pumpId && row.startMs < write.startMs && ends.getValue(id) > write.startMs) ends[id] = write.startMs
                starts[write.pumpId] = write
                ends[write.pumpId] = write.startMs + write.durationMs
            }

            is AapsWrite.StopTbr -> for ((id, row) in starts) if (row.startMs <= write.endMs && ends.getValue(id) > write.endMs) ends[id] = write.endMs
            else                 -> Unit
        }
        return starts.values.filter { it.startMs <= atMs && ends.getValue(it.pumpId) > atMs }.map {
            TB(timestamp = it.startMs, type = TB.Type.valueOf(it.type), isAbsolute = it.isAbsolute, rate = it.rate, duration = ends.getValue(it.pumpId) - it.startMs,
               ids = IDs(pumpType = PumpType.APEX, pumpSerial = serial, pumpId = it.pumpId))
        }
    }

    /** The suspension rows the driver gave AAPS. */
    fun suspendRows(): List<AapsWrite.Tbr> = written.filterIsInstance<AapsWrite.Tbr>().filter { it.type == PumpSync.TemporaryBasalType.PUMP_SUSPEND.name }

    fun aapsTbrStops(): Int = syncCalls().count { it == "syncStopTemporaryBasalWithPumpId" } + written.count { it is AapsWrite.StopTbr }

    /** The calls the driver made on PumpSync, by name, in order. */
    fun syncCalls(): List<String> = mockingDetails(pumpSync).invocations.map { it.method.name }

    companion object {

        private fun realClock(): MockedStatic<SystemClock> = Mockito.mockStatic(SystemClock::class.java).also { m ->
            m.`when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { System.nanoTime() / 1_000_000 }
            m.`when`<Unit> { SystemClock.sleep(anyLong()) }.thenAnswer { Thread.sleep(it.getArgument<Long>(0)); null }
        }

        fun waitFor(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                check(System.currentTimeMillis() < end) { "not seen in time: $what" }
                Thread.sleep(5)
            }
        }
    }
}
