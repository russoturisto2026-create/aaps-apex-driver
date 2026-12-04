package app.aaps.pump.apex.link

import android.bluetooth.BluetoothAdapter
import android.content.Context
import app.aaps.core.interfaces.pump.ble.BleTransport
import app.aaps.pump.apex.trace.ApexTrace
import app.aaps.shared.tests.AAPSLoggerTest
import app.aaps.shared.tests.ble.BleTransportContract
import org.mockito.kotlin.mock

/**
 * The Apex radio code against the shared Bluetooth contract (T2). The Apex link tells its state and data
 * through its own [ApexBleCallback] and sets itself up after a connect, so only the shared part of the
 * contract runs here, as for Medtrum.
 */
class ApexBleTransportContractTest : BleTransportContract() {

    override val profile = GattProfile(
        service = GattAttributes.serviceNotifyUuid,
        notify = GattAttributes.characteristicNotifyUuid,
        write = GattAttributes.characteristicWriteUuid
    )
    override val advertisedName = "APEX"
    override val reportsThroughListener = false

    override fun createTransport(context: Context, adapter: BluetoothAdapter): BleTransport {
        val logger = AAPSLoggerTest()
        return ApexBleTransportImpl(logger, context, mock<ApexTrace>(), ApexBleScanner(context, logger))
    }
}
