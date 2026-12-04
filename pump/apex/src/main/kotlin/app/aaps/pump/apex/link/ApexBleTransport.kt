package app.aaps.pump.apex.link

import app.aaps.core.interfaces.pump.ble.BleTransport

/**
 * The Bluetooth link to the pump as the rest of the driver sees it: connect, present the password,
 * write bytes, and hear back through [ApexBleCallback]. The real one is [ApexBleTransportImpl] on the
 * phone's Bluetooth; a test can put its own in its place, so the driver cannot tell a test from a pump.
 *
 * The link sets itself up after [connect] (MTU, discovery, the password, the data subscription) and
 * tells [ApexBleCallback.onConnected] when it is ready. So the parts of [BleTransport] that set up a
 * link step by step are kept only for the shared transport contract, see [ApexBleGatt].
 */
interface ApexBleTransport : BleTransport {

    val isConnected: Boolean
    val isConnecting: Boolean

    /** Whether the phone has Bluetooth at all. */
    val hasBluetooth: Boolean

    /** Whether the phone's Bluetooth is on: off, some phones still let a link come up and fail it at the first write. */
    val isBluetoothOn: Boolean

    /** How long connecting is held off, milliseconds, 0 when it is allowed. */
    val backoffRemainingMs: Long

    /** When the link came up, milliseconds, 0 while there is none. */
    val linkUpAtMs: Long

    /** How long the pump has been silent, milliseconds, -1 when nothing has arrived yet. */
    val quietForMs: Long

    /** What the pump's heartbeat starts, besides counting as a frame. */
    var onHeartbeat: (() -> Unit)?

    /** Whether [address] is a Bluetooth address a link can be asked for. */
    fun isValidAddress(address: String): Boolean

    fun setCallback(callback: ApexBleCallback?)

    /** The password to present on the next link; blank or malformed is none, and `000000` is presented. */
    fun setPassword(password: String?)

    /**
     * Ask for a link to the pump at [address].
     *
     * @return false when no attempt is under way: no permission, an unusable address, or no Bluetooth
     */
    fun connect(address: String): Boolean

    /** End the link, if there is one. */
    fun disconnect()

    /**
     * Write one payload and wait until the stack reports it done.
     *
     * @return false when there is no usable link, the write was refused, or it did not complete in time
     */
    fun write(data: ByteArray): Boolean

    /** The pump's heartbeat came: counted as a frame, and it starts [onHeartbeat]. */
    fun noteHeartbeat()
}
