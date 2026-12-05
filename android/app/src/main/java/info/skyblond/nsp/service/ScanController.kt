package info.skyblond.nsp.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** Single access point for BLE scanning and the adapter lookups around it. */
@SuppressLint("MissingPermission")
class ScanController(context: Context) {
    private val appContext = context.applicationContext
    private val bluetoothManager by lazy {
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    }
    val adapter: BluetoothAdapter? by lazy { bluetoothManager.adapter }
    private val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner

    /** False when the adapter or scanner is unavailable (e.g. Bluetooth off). */
    val isAvailable: Boolean get() = scanner != null

    /** Whether Bluetooth is turned on, regardless of whether the scanner is usable yet. */
    val isEnabled: Boolean get() = adapter?.isEnabled == true

    /**
     * Emits the adapter's enabled state on every change. Collecting registers the
     * receiver; cancelling the collection unregisters it.
     */
    val adapterStateChanges: Flow<Boolean> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                trySend(state == BluetoothAdapter.STATE_ON)
            }
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        awaitClose { appContext.unregisterReceiver(receiver) }
    }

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
