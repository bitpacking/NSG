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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/** Single access point for BLE scanning and the adapter lookups around it. */
@SuppressLint("MissingPermission")
class ScanController(context: Context, scope: CoroutineScope) {
    private val appContext = context.applicationContext
    private val bluetoothManager by lazy {
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    }
    val adapter: BluetoothAdapter? by lazy { bluetoothManager.adapter }
    private val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner

    private val leases = ScanLeaseRegistry(
        scheduler = TimeoutScheduler { delayMs, action ->
            val job = scope.launch {
                delay(delayMs)
                action()
            }
            Cancellable { job.cancel() }
        },
        onDetach = { owner ->
            // stopScan throws when the adapter vanished or the permission was revoked;
            // tearing the scan down must not take the caller with it.
            try {
                scanner?.stopScan(owner as ScanCallback)
            } catch (_: Exception) {
            }
        },
    )

    /** False when the adapter or scanner is unavailable (e.g. Bluetooth off). */
    val isAvailable: Boolean get() = scanner != null

    /** Whether Bluetooth is turned on, regardless of whether the scanner is usable yet. */
    val isEnabled: Boolean get() = adapter?.isEnabled == true

    /** True while any owner holds the scanner. */
    val isScanning: Boolean get() = leases.hasActive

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

    /**
     * Starts an exclusive scan and returns its lease. A previous owner is detached first,
     * so the shared scanner never serves two scans at once. When [timeoutMs] is set, the
     * lease detaches itself after that delay and [onTimeout] runs, but only if this lease
     * is still the current one.
     *
     * Throws SecurityException when the permission is missing, or IllegalStateException
     * when the scanner is unavailable.
     */
    fun start(
        filters: List<ScanFilter>,
        settings: ScanSettings,
        callback: ScanCallback,
        timeoutMs: Long? = null,
        onTimeout: (() -> Unit)? = null,
    ): ScanLease {
        val leScanner = scanner ?: throw IllegalStateException("BluetoothLeScanner unavailable")
        // Register the lease before starting: a result delivered during startScan must
        // already see its owner as active.
        val lease = leases.acquire(callback, timeoutMs, onTimeout)
        try {
            leScanner.startScan(filters, settings, callback)
        } catch (t: Throwable) {
            lease.release()
            throw t
        }
        return lease
    }

    /** Stops the scan owned by [callback], if it is still the current one. */
    fun stop(callback: ScanCallback?) {
        if (callback == null) return
        leases.release(callback)
    }

    /** Stops whichever scan currently owns the scanner. */
    fun stopCurrent() {
        leases.releaseCurrent()
    }

    /** True while [callback] owns the current scan. */
    fun isActive(callback: ScanCallback): Boolean = leases.isActive(callback)
}
