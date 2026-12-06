package info.skyblond.nsp.service.pairing

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import info.skyblond.nsp.R
import info.skyblond.nsp.service.BleHelpers
import info.skyblond.nsp.service.connection.ConnectionState
import info.skyblond.nsp.service.ScanController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "ClassicBonding"
private const val MAX_CLASSIC_RETRIES = 3

/**
 * Discovers the camera over classic Bluetooth and drives the system bonding flow
 * that companion pairing requires. The BLE handshake runs separately; this class
 * only steps in when the operating system bond still has to be created or repaired
 * before the BLE link can be trusted.
 */
@SuppressLint("MissingPermission")
class ClassicBonding(
    private val context: Context,
    private val scope: CoroutineScope,
    private val scanController: ScanController,
    private val host: Host
) {
    /** Everything the bonding flow needs from the session that owns it. */
    interface Host {
        fun currentState(): ConnectionState
        fun log(message: String)
        fun currentBleDevice(): BluetoothDevice?
        fun isNewPairing(): Boolean
        fun isHandshakeFinished(): Boolean

        /** Publishes that the system bonding flow is in progress. */
        fun onBondingStarted()

        fun onBondingFailed(reason: String)

        /** Drops the BLE link so the system pairing dialog can take over the radio. */
        fun disconnectBleForPairing()

        /** Reconnects on the BLE address once the classic bond completed. */
        fun reconnectAfterBonding()

        /** Reports that the bond is in place and the session may become ready. */
        fun onBonded()
    }

    /** True while the flow waits for the camera to finish classic bonding. */
    var isAwaitingBond: Boolean = false
        private set

    private var classicDevice: BluetoothDevice? = null
    private var classicBondComplete = false
    private var reBondAfterRemoval = false
    private var classicDiscoveryRetryCount = 0
    private var bondingTimeoutJob: Job? = null
    private var discoveryReceiver: BroadcastReceiver? = null
    private var discoveryRestartJob: Job? = null

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device = intent.parcelableDevice() ?: return
                    val isRelevant = device.address == host.currentBleDevice()?.address ||
                        device.address == classicDevice?.address
                    if (!isRelevant) return
                    val bondState = intent.getIntExtra(
                        BluetoothDevice.EXTRA_BOND_STATE,
                        BluetoothDevice.BOND_NONE
                    )
                    val previousBondState = intent.getIntExtra(
                        BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                        BluetoothDevice.BOND_NONE
                    )
                    Log.d(TAG, "Bond state changed for ${device.address}: $previousBondState -> $bondState")
                    when (bondState) {
                        BluetoothDevice.BOND_BONDING -> host.onBondingStarted()
                        BluetoothDevice.BOND_BONDED -> {
                            bondingTimeoutJob?.cancel()
                            if (device.address == classicDevice?.address) {
                                Log.d(TAG, "Classic Bluetooth device bonded; will use it for the BLE connection")
                                classicBondComplete = true
                            }
                            if (isAwaitingBond) {
                                Log.d(TAG, "Bonded while disconnected; reconnecting to complete handshake")
                                isAwaitingBond = false
                                stopClassicDiscovery()
                                host.reconnectAfterBonding()
                            } else if (host.isHandshakeFinished()) {
                                host.onBonded()
                            } else {
                                Log.d(TAG, "Bonded before handshake completed, waiting for handshake")
                            }
                        }
                        BluetoothDevice.BOND_NONE -> {
                            if (reBondAfterRemoval) {
                                reBondAfterRemoval = false
                                Log.d(TAG, "Stale bond removed; creating fresh bond now")
                                val created = device.createBond()
                                Log.d(TAG, "createBond() after removal returned $created")
                                if (!created) {
                                    host.log(context.getString(R.string.log_repairing_manual_hint))
                                }
                                return
                            }
                            Log.w(TAG, "Bonding failed for ${device.address}; waiting for discovery to find camera again")
                            host.log(context.getString(R.string.log_pairing_removed_or_failed))
                        }
                    }
                }

                BluetoothDevice.ACTION_PAIRING_REQUEST -> {
                    val device = intent.parcelableDevice()
                    val isRelevant = device != null &&
                        (device.address == host.currentBleDevice()?.address ||
                            device.address == classicDevice?.address)
                    if (!isRelevant || device == null) return
                    val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, 0)
                    val key = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, 0)
                    Log.d(TAG, "Pairing request from ${device.address}: variant=$variant key=$key")
                    val passkey = String.format("%06d", key)
                    host.log(context.getString(R.string.log_camera_pairing_request, passkey))
                }
            }
        }
    }

    fun register() {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
        }
        ContextCompat.registerReceiver(context, bondReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    fun dispose() {
        // A service can be destroyed mid-bond; stop the discovery receiver, the
        // restart timer and the bond timeout before dropping the bond receiver.
        cancel()
        resetAttempt()
        try {
            context.unregisterReceiver(bondReceiver)
        } catch (_: IllegalArgumentException) {
            // already unregistered
        }
    }

    /** True when the OS already holds a classic bond for the camera. */
    fun hasClassicBond(): Boolean =
        classicBondComplete || classicDevice?.bondState == BluetoothDevice.BOND_BONDED

    /**
     * Adopts an already-bonded classic device whose name matches the camera's BLE
     * name, the saved camera name or the controller name. Returns true when found.
     */
    fun adoptExistingBond(
        bleName: String?,
        savedCameraName: String?,
        controllerName: String
    ): Boolean {
        val bonded = scanController.adapter?.bondedDevices?.firstOrNull {
            BleHelpers.namesMatch(it.name, bleName) ||
                BleHelpers.namesMatch(it.name, savedCameraName) ||
                BleHelpers.namesMatch(it.name, controllerName)
        } ?: return false
        Log.d(TAG, "Found bonded classic device ${bonded.address} (${bonded.name})")
        classicDevice = bonded
        classicBondComplete = true
        return true
    }

    /** Starts a fresh bond: drops the BLE link, arms the timeout and scans classic. */
    fun beginBonding() {
        host.onBondingStarted()
        isAwaitingBond = true
        Log.d(TAG, "Not bonded yet; disconnecting BLE GATT to allow classic pairing")
        host.disconnectBleForPairing()
        bondingTimeoutJob?.cancel()
        bondingTimeoutJob = scope.launch {
            delay(90_000)
            if (isAwaitingBond) {
                Log.w(TAG, "Bonding did not complete within 90s")
                host.log(context.getString(R.string.log_pairing_timeout))
                isAwaitingBond = false
                stopClassicDiscovery()
                host.onBondingFailed(context.getString(R.string.error_bonding_timeout))
            }
        }
        // Give the camera a moment to switch to classic mode after the BLE handshake
        // before scanning for it over classic Bluetooth.
        scope.launch {
            delay(1_500)
            if (isAwaitingBond) startClassicDiscovery()
        }
    }

    /** Cancels the timeout and discovery once the bond is in place. */
    fun onBonded() {
        bondingTimeoutJob?.cancel()
        stopClassicDiscovery()
        isAwaitingBond = false
    }

    /** Resets per-connection bond tracking when a new GATT link starts. */
    fun resetAttempt() {
        isAwaitingBond = false
        classicBondComplete = false
        classicDevice = null
    }

    /** Records that the classic bond was confirmed after reconnecting from it. */
    fun markClassicBondComplete() {
        classicBondComplete = true
    }

    /** Stops discovery and clears pending bond state when the session disconnects. */
    fun cancel() {
        bondingTimeoutJob?.cancel()
        stopClassicDiscovery()
        reBondAfterRemoval = false
    }

    @SuppressLint("MissingPermission")
    private fun removeBondCompat(device: BluetoothDevice): Boolean {
        // BluetoothDevice.removeBond() is a hidden API; call it via reflection.
        return try {
            val method = BluetoothDevice::class.java.getMethod("removeBond")
            method.invoke(device) as? Boolean ?: false
        } catch (e: Exception) {
            Log.w(TAG, "removeBond via reflection failed: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startClassicDiscovery() {
        val adapter = scanController.adapter
        if (adapter == null) {
            Log.e(TAG, "BluetoothAdapter is null, cannot start classic discovery")
            return
        }
        if (adapter.isDiscovering) {
            Log.d(TAG, "Classic discovery already running")
            return
        }
        // Clean up any previous receiver.
        stopClassicDiscovery()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothAdapter.ACTION_DISCOVERY_STARTED -> {
                        Log.d(TAG, "Classic discovery started")
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        Log.d(TAG, "Classic discovery finished")
                        if (isAwaitingBond || host.currentState() == ConnectionState.Bonding) {
                            Log.d(TAG, "Discovery finished while still awaiting bond; restarting in 1s")
                            discoveryRestartJob?.cancel()
                            discoveryRestartJob = scope.launch {
                                delay(1_000)
                                startClassicDiscovery()
                            }
                        }
                    }
                    BluetoothDevice.ACTION_FOUND -> {
                        val found = intent.parcelableDevice()
                        val foundName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME) ?: found?.name
                        Log.d(TAG, "Classic discovery found: ${found?.address} name=$foundName")
                        if (found == null) return
                        val target = host.currentBleDevice() ?: return
                        // The camera often advertises a different classic Bluetooth address
                        // than its BLE address, so match by name (with a fuzzy match, since
                        // some ROMs report a slightly different name over classic discovery).
                        if (found.address == target.address || BleHelpers.namesMatch(foundName, target.name)) {
                            handleTargetFound(found, foundName)
                        } else {
                            Log.d(TAG, "Ignoring non-camera device: $foundName (${found.address})")
                        }
                    }
                }
            }
        }
        discoveryReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_FOUND)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        val started = adapter.startDiscovery()
        Log.d(TAG, "startDiscovery() returned $started")
        if (started) {
            host.log(context.getString(R.string.log_searching_camera_bt))
        } else {
            Log.w(TAG, "startDiscovery() returned false, will retry in 2s")
            discoveryRestartJob?.cancel()
            discoveryRestartJob = scope.launch {
                delay(2_000)
                startClassicDiscovery()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleTargetFound(found: BluetoothDevice, foundName: String?) {
        Log.d(TAG, "Target camera found via classic discovery, creating bond")
        classicDevice = found
        stopClassicDiscovery()
        if (found.bondState == BluetoothDevice.BOND_BONDED) {
            if (host.isNewPairing()) {
                // The camera never confirmed this stale bond (no 6-digit code
                // was ever shown on the camera), so it is not a valid pairing.
                // Remove it and re-pair from scratch so the system dialog and
                // the camera passkey prompt both appear.
                Log.w(TAG, "NEW mode found stale bond on ${found.address}; removing to re-pair")
                host.log(context.getString(R.string.log_stale_pairing_removing))
                reBondAfterRemoval = true
                classicDevice = found
                bondingTimeoutJob?.cancel()
                bondingTimeoutJob = scope.launch {
                    delay(15_000)
                    if (isAwaitingBond && classicDevice == found && reBondAfterRemoval) {
                        host.log(context.getString(R.string.log_stale_pairing_remove_timeout))
                    }
                }
                val removed = removeBondCompat(found)
                Log.d(TAG, "removeBond() returned $removed")
                if (!removed) {
                    reBondAfterRemoval = false
                    host.log(context.getString(R.string.log_stale_pairing_remove_failed))
                }
                return
            }
            Log.d(TAG, "Camera already bonded, skipping createBond")
            host.log(context.getString(R.string.log_camera_paired_continuing))
            classicBondComplete = true
            isAwaitingBond = false
            // The BLE GATT link was dropped after the handshake; reconnect
            // before reporting Ready so the GPS channel actually works.
            host.reconnectAfterBonding()
            return
        }
        host.log(context.getString(R.string.log_found_camera_requesting_pairing, foundName ?: found.address))
        bondingTimeoutJob?.cancel()
        bondingTimeoutJob = scope.launch {
            delay(20_000)
            if (isAwaitingBond && classicDevice == found) {
                host.log(context.getString(R.string.log_pairing_request_not_confirmed))
            }
        }
        val created = found.createBond()
        Log.d(TAG, "createBond() from discovery returned $created")
        if (!created) {
            bondingTimeoutJob?.cancel()
            classicDiscoveryRetryCount++
            if (classicDiscoveryRetryCount >= MAX_CLASSIC_RETRIES) {
                Log.w(TAG, "createBond kept failing, giving up classic pairing")
                host.log(context.getString(R.string.log_repeated_pairing_failures))
                isAwaitingBond = false
                stopClassicDiscovery()
                host.onBondingFailed(context.getString(R.string.error_classic_pairing_failed))
                return
            }
            scope.launch {
                delay(3_000)
                if (isAwaitingBond && classicDevice == found) {
                    Log.w(TAG, "createBond returned false, retrying discovery")
                    host.log(context.getString(R.string.log_pairing_request_failed_retry))
                    // Re-arm the pairing timeout for this retry.
                    bondingTimeoutJob?.cancel()
                    bondingTimeoutJob = scope.launch {
                        delay(20_000)
                        if (isAwaitingBond && classicDevice == found) {
                            host.log(context.getString(R.string.log_pairing_request_not_confirmed))
                        }
                    }
                    startClassicDiscovery()
                }
            }
        } else {
            classicDiscoveryRetryCount = 0
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopClassicDiscovery() {
        discoveryRestartJob?.cancel()
        discoveryReceiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: IllegalArgumentException) {
                // already unregistered
            }
            discoveryReceiver = null
        }
        scanController.adapter?.takeIf { it.isDiscovering }?.cancelDiscovery()
    }
}

@Suppress("DEPRECATION")
private fun Intent.parcelableDevice(): BluetoothDevice? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else {
        getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
    }
