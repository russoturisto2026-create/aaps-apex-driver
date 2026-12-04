package app.aaps.pump.apex.link

import app.aaps.core.interfaces.pump.ble.BleGatt

/**
 * The GATT of the shared transport over the Apex link. The link sets itself up after a connect, so
 * discovery and notifications are no steps of their own here: they happen inside the link, and it is
 * ready when [ApexBleTransport.isConnected].
 */
internal class ApexBleGatt(private val transport: ApexBleTransport) : BleGatt {

    override fun connect(address: String): Boolean = transport.connect(address)

    override fun disconnect() = transport.disconnect()

    /** Ending the link closes its client too: the link never keeps a closed client open. */
    override fun close() = transport.disconnect()

    override fun discoverServices() = Unit

    override fun findCharacteristics(): Boolean = transport.isConnected

    override fun enableNotifications() = Unit

    override fun writeCharacteristic(data: ByteArray) {
        transport.write(data)
    }
}
