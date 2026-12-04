package app.aaps.pump.apex.emulator

import app.aaps.core.interfaces.pump.ble.BleAdapter
import app.aaps.core.interfaces.pump.ble.BleGatt
import app.aaps.core.interfaces.pump.ble.BleScanner
import app.aaps.core.interfaces.pump.ble.BleTransportListener
import app.aaps.core.interfaces.pump.ble.PairingState
import app.aaps.core.interfaces.pump.ble.ScannedDevice
import app.aaps.core.interfaces.pump.emulator.EmulatedAlarm
import app.aaps.core.interfaces.pump.emulator.EmulatedCommand
import app.aaps.core.interfaces.pump.emulator.EmulatedPumpState
import app.aaps.core.interfaces.pump.emulator.EmulatedTempBasal
import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import app.aaps.core.interfaces.pump.emulator.PumpEmulatorControl
import app.aaps.pump.apex.link.ApexBleCallback
import app.aaps.pump.apex.link.ApexBleTransport
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The Apex pump for tests: the driver talks to it as to the phone's Bluetooth ([ApexBleTransport]), and a test
 * sets faults and events on it ([PumpEmulatorControl]). What the pump does is [pump]; how it answers, the
 * documents in `pump/apex/protocol/`.
 *
 * One thread does everything the pump does, so an answer always goes out before what the pump sends after it.
 */
class ApexPumpEmulator(val pump: ApexEmulatedPump = ApexEmulatedPump(), private val now: () -> Long = System::currentTimeMillis) :
    ApexBleTransport, PumpEmulatorControl, EmulatorCommands.Effects {

    override var speed = EmulatorSpeed.FAST
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "ApexPumpEmulator").apply { isDaemon = true } }
    private val commands = EmulatorCommands(pump, this)
    private val bolus = EmulatorBolus(pump, now, ::send, ::later)

    @Volatile private var callback: ApexBleCallback? = null
    @Volatile private var presented = NO_PASSWORD
    @Volatile private var link = Link.DOWN
    @Volatile private var outOfRange = false
    @Volatile private var lastHeardMs = 0L
    @Volatile private var commandsTaken = 0
    private val lostCommands = ArrayDeque<EmulatedCommand>()
    private val lostAnswers = ArrayDeque<EmulatedCommand>()

    private enum class Link { DOWN, CONNECTING, UP }

    // ApexBleTransport

    override val isConnected: Boolean get() = link == Link.UP
    override val isConnecting: Boolean get() = link == Link.CONNECTING
    override val hasBluetooth = true
    override val isBluetoothOn = true
    override val backoffRemainingMs = 0L
    @Volatile override var linkUpAtMs = 0L
        private set
    override val quietForMs: Long get() = if (lastHeardMs == 0L) -1 else now() - lastHeardMs
    @Volatile override var onHeartbeat: (() -> Unit)? = null

    override fun isValidAddress(address: String) = address.isNotBlank()
    override fun setCallback(callback: ApexBleCallback?) {
        this.callback = callback
    }

    override fun setPassword(password: String?) {
        presented = password?.trim()?.takeIf { it.length == 6 && it.all(Char::isDigit) } ?: NO_PASSWORD
    }

    /** The link comes up after the pump answers; the password is presented first (COMMANDS.md §4). */
    override fun connect(address: String): Boolean {
        if (link != Link.DOWN) return true
        link = Link.CONNECTING
        if (outOfRange) {
            later(delay(CONNECT_TIMEOUT_REAL_MS)) { if (link == Link.CONNECTING) down() }
            return true
        }
        later(delay(LINK_UP_REAL_MS)) {
            if (link != Link.CONNECTING) return@later
            if (presented != pump.password) {
                down()
                callback?.onAuthenticationRejected()
                return@later
            }
            link = Link.UP
            linkUpAtMs = now()
            lastHeardMs = now()
            callback?.onConnected()
        }
        return true
    }

    override fun disconnect() {
        worker.execute { down() }
    }

    /** A request to the pump: it runs on the pump's thread; a lost one and one the pump ignores still count as written. */
    override fun write(data: ByteArray): Boolean {
        if (link != Link.UP) return false
        worker.execute { take(data) }
        return true
    }

    override fun noteHeartbeat() {
        lastHeardMs = now()
        onHeartbeat?.invoke()
    }

    private fun take(raw: ByteArray) {
        if (link != Link.UP) return
        val request = commands.parse(raw) ?: return
        commandsTaken++
        val kind = commands.kindOf(request)
        if (kind != null && lostCommands.firstOrNull() == kind) {
            lostCommands.removeFirst()
            return
        }
        val frames = commands.answer(request, now())
        if (kind != null && lostAnswers.firstOrNull() == kind) {
            lostAnswers.removeFirst()
            return
        }
        frames.forEachIndexed { i, frame -> if (i == 0) send(frame) else later(delay(BURST_GAP_REAL_MS) * i) { send(frame) } }
    }

    /** One notification to the driver, while the link is up. */
    private fun send(frame: ByteArray) {
        if (link != Link.UP) return
        lastHeardMs = now()
        callback?.onDataReceived(frame)
    }

    private fun later(delayMs: Long, action: () -> Unit) {
        worker.schedule(action, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun down() {
        if (link == Link.DOWN) return
        link = Link.DOWN
        linkUpAtMs = 0L
        callback?.onDisconnected()
    }

    private fun delay(realMs: Long) = if (speed == EmulatorSpeed.REAL) realMs else maxOf(1L, realMs / FAST_DIVISOR)

    // EmulatorCommands.Effects

    override fun bolusStarted(nowMs: Long, askedRaw: Int) = bolus.start(nowMs, askedRaw, fromKeypad = false, speed = speed)
    override fun bolusStop(nowMs: Long): Boolean = bolus.stop(nowMs)
    override fun passwordChanged() = later(delay(PASSWORD_DROP_REAL_MS)) { down() }
    override fun heartbeatChanged() = Unit

    /** The pump's heartbeat now, while the link is up and the heartbeat is on (object_a5_03_heartbeat.md). */
    fun heartbeat() = worker.execute { if (pump.heartbeatOn) send(EmulatorFrames.heartbeat(pump.heartbeatPeriod)) }

    /** The user takes the alarms off on the pump: it works again, and a bolus stopped by the alarm gets its record. */
    fun clearAlarms() = worker.execute { bolus.alarmsCleared(now()) }

    /** Wait until the pump has done everything set to run by now. */
    fun settle() = worker.submit {}.get()

    // PumpEmulatorControl

    override fun breakLink(): Boolean {
        worker.execute { down() }
        return true
    }

    override fun setOutOfRange(outOfRange: Boolean): Boolean {
        this.outOfRange = outOfRange
        if (outOfRange) breakLink()
        return true
    }

    override fun loseCommand(command: EmulatedCommand): Boolean = synchronized(lostCommands) { lostCommands.addLast(command); true }
    override fun loseAnswer(command: EmulatedCommand): Boolean = synchronized(lostAnswers) { lostAnswers.addLast(command); true }

    /** The alarm codes of object_0x00_status_v1.md; a low reservoir and a long stop have no code there. */
    override fun raise(alarm: EmulatedAlarm): Boolean {
        val code = when (alarm) {
            EmulatedAlarm.EMPTY_RESERVOIR -> ApexEmulatedPump.EMPTY_RESERVOIR
            EmulatedAlarm.OCCLUSION       -> ApexEmulatedPump.OCCLUSION
            EmulatedAlarm.LOW_BATTERY     -> ApexEmulatedPump.LOW_BATTERY
            else                          -> return false
        }
        worker.execute {
            pump.advance(now())
            if (code !in pump.alarms) pump.alarms += code
        }
        return true
    }

    override fun stopNextBolusAt(units: Double): Boolean {
        bolus.stopAtRaw = Math.round(units / 0.025).toInt()
        return true
    }

    override fun shiftPumpClock(offsetMs: Long): Boolean {
        worker.execute { pump.advance(now()); pump.clockOffsetMs += offsetMs }
        return true
    }

    /** A bolus from the pump's keys: the pump tells the phone nothing of it, it shows in the journal. */
    override fun bolusOnPump(units: Double): Boolean {
        worker.execute { bolus.start(now(), Math.round(units / 0.025).toInt(), fromKeypad = true, speed = speed) }
        return true
    }

    override fun suspendOnPump(suspended: Boolean): Boolean {
        worker.execute { pump.pause(now(), suspended) }
        return true
    }

    /** The same pump back after a new battery: nothing runs (PumpEmulatorControl). */
    override fun replaceWithNewPump(): Boolean {
        worker.execute { pump.advance(now()); pump.tbr = null; pump.alarms.clear(); pump.paused = false }
        return true
    }

    override fun state(): EmulatedPumpState = worker.submit<EmulatedPumpState> {
        pump.advance(now())
        val tbr = pump.tbr
        EmulatedPumpState(
            boluses = pump.bolusRecords.reversed().map { it.givenRaw * 0.025 },
            bolusRunning = bolus.running,
            tempBasal = tbr?.let { EmulatedTempBasal(absolute = it.rateRaw * 0.025, percent = if (it.absolute) null else it.setValue) },
            suspended = pump.paused,
            reservoir = pump.reservoirMilli / 1000.0,
            linkUp = isConnected,
            commands = commandsTaken,
            basal = (0 until 24).map { pump.profiles[pump.activeProfile][it * 2] * 0.025 }
        )
    }.get()

    /** All the pump holds, with the bolus it is giving, for the app restart scenario; see [restored]. */
    override fun saveState(): ByteArray? = worker.submit<ByteArray> { pump.advance(now()); EmulatorState.save(pump, bolus.saved()) }.get()

    // BleTransport, for the shared contract: the pump is found by its serial, and never bonded.

    private val _pairing = MutableStateFlow(PairingState())
    override val pairingState: StateFlow<PairingState> = _pairing
    override fun updatePairingState(state: PairingState) {
        _pairing.value = state
    }

    override fun setListener(listener: BleTransportListener?) = Unit

    override val adapter: BleAdapter = object : BleAdapter {
        override fun enable() = Unit
        override fun getDeviceName(address: String) = pump.serial
        override fun isDeviceBonded(address: String) = false
        override fun createBond(address: String) = false
        override fun removeBond(address: String) = Unit
    }

    override val scanner: BleScanner = object : BleScanner {
        private val found = MutableSharedFlow<ScannedDevice>(extraBufferCapacity = 16)
        override val scannedDevices: SharedFlow<ScannedDevice> = found
        override fun startScan() {
            if (!outOfRange) found.tryEmit(ScannedDevice(pump.serial, ADDRESS))
        }

        override fun stopScan() = Unit
    }

    override val gatt: BleGatt = object : BleGatt {
        override fun connect(address: String) = this@ApexPumpEmulator.connect(address)
        override fun disconnect() = this@ApexPumpEmulator.disconnect()
        override fun close() = this@ApexPumpEmulator.disconnect()
        override fun discoverServices() = Unit
        override fun findCharacteristics() = isConnected
        override fun enableNotifications() = Unit
        override fun writeCharacteristic(data: ByteArray) {
            write(data)
        }
    }

    companion object {

        /** The pump [saved] by [saveState], gone on alone while the app was gone: its delivery and its bolus go on. */
        fun restored(saved: ByteArray, speed: EmulatorSpeed = EmulatorSpeed.FAST): ApexPumpEmulator {
            val (pump, running) = EmulatorState.restore(saved)
            return ApexPumpEmulator(pump).also { emulator ->
                emulator.speed = speed
                running?.let { emulator.worker.execute { emulator.bolus.resume(it, speed) } }
            }
        }

        const val ADDRESS = "00:11:22:AA:BB:CC"
        const val NO_PASSWORD = "000000"

        /** COMMANDS.md §4: link up to the first answerable request, about two seconds. */
        const val LINK_UP_REAL_MS = 1_600L
        const val CONNECT_TIMEOUT_REAL_MS = 18_000L

        /** COMMANDS.md §5: 128 records in 2.7 s, about 20 ms a frame. */
        const val BURST_GAP_REAL_MS = 20L
        const val PASSWORD_DROP_REAL_MS = 1_000L
        const val FAST_DIVISOR = 50L
    }
}
