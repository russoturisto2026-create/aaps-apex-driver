package app.aaps.pump.apex.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.ble.BleAdapter

/**
 * The phone's Bluetooth adapter, as the shared transport has it. The pump is never bonded: the link
 * is let in by the Bluetooth password, not by a bond. So bonding is here only as the contract asks.
 * Without the connect permission nothing is touched.
 */
@SuppressLint("MissingPermission")
internal class ApexBleAdapter(private val context: Context, private val aapsLogger: AAPSLogger) : BleAdapter {

    private fun device(address: String): BluetoothDevice? {
        if (!canConnect(context)) return null
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return null
        return runCatching { adapter.getRemoteDevice(address) }.getOrNull()
    }

    override fun enable() = Unit

    override fun getDeviceName(address: String): String? = runCatching { device(address)?.name }.getOrNull()

    override fun isDeviceBonded(address: String): Boolean = device(address)?.bondState == BluetoothDevice.BOND_BONDED

    override fun createBond(address: String): Boolean = runCatching { device(address)?.createBond() == true }.getOrDefault(false)

    override fun removeBond(address: String) {
        // The driver never bonds the pump, so it has no bond of its own to remove.
        aapsLogger.debug(LTag.PUMPBTCOMM, "Apex: no bond to remove, the pump is not bonded")
    }

    companion object {

        /** Whether the app may connect to Bluetooth devices: asked before any device is touched. */
        fun canConnect(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        /** Whether the app may scan for Bluetooth devices. */
        fun canScan(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    }
}
