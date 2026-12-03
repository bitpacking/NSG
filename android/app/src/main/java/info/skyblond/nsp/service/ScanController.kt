package info.skyblond.nsp.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context

/** Single access point for BLE scanning and the adapter lookups around it. */
@SuppressLint("MissingPermission")
class ScanController(context: Context) {
    private val bluetoothManager by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    }
    val adapter: BluetoothAdapter? by lazy { bluetoothManager.adapter }
    private val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner

    /** False when the adapter or scanner is unavailable (e.g. Bluetooth off). */
    val isAvailable: Boolean get() = scanner != null

    /** Starts a scan; throws SecurityException when the permission is missing. */
    fun start(filters: List<ScanFilter>, settings: ScanSettings, callback: ScanCallback) {
        val leScanner = scanner ?: throw IllegalStateException("BluetoothLeScanner unavailable")
        leScanner.startScan(filters, settings, callback)
    }

    fun stop(callback: ScanCallback?) {
        val cb = callback ?: return
        try {
            scanner?.stopScan(cb)
        } catch (_: Exception) {
        }
    }
}
