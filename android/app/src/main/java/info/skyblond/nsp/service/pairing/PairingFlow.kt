package info.skyblond.nsp.service.pairing

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import info.skyblond.nsp.R
import info.skyblond.nsp.ble.CameraBleManager
import info.skyblond.nsp.data.DiscoveredCamera
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.BleHelpers
import info.skyblond.nsp.service.ScanController
import info.skyblond.nsp.service.ScanLease
import info.skyblond.nsp.service.connection.IdentityRecoveryPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TAG = "PairingFlow"
private const val SCAN_TIMEOUT_MS = 15_000L

/**
 * Runs the new-camera pairing scan and turns the advertisements it sees into the
 * UI camera list. The owner handles everything past "user picked a camera": the
 * BLE link, the handshake and the SnapBridge ID recovery.
 */
@SuppressLint("MissingPermission")
class PairingFlow(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsRepository,
    private val scanController: ScanController,
    private val host: Host
) {
    interface Host {
        fun log(message: String)
        fun isPairingIntent(): Boolean

        /** Publishes the pairing scan start. */
        fun onPairingScanStarted()

        /** Leaves Scanning if the pairing scan still owns it; returns whether it published. */
        fun onPairingScanEnded(): Boolean

        fun onPairingScanFailed(reason: String)

        /** Resets the owner for a user-driven pairing session, optionally naming the selected camera. */
        fun beginPairingSelection(cameraName: String?)

        fun resetConnectionRetries()

        /** Stops the owner's reconnect scan; the BLE scanner is shared and only one scan may run. */
        fun stopReconnectScan()

        /** Hands the selected camera back to the owner to open the BLE link. */
        fun beginPairingConnection(
            device: BluetoothDevice?,
            adoptedDeviceId: Long?,
            controllerName: String
        )

        /** Recovers the SnapBridge device ID when the camera already has a pairing record. */
        fun startAutoExtractFor(camera: PairedCamera, advertisedDevice: Long)

        /** True when SnapBridge is installed, so a stored device identity can be recovered. */
        fun canAutoExtractIdentity(): Boolean
    }

    private var lastAdvertisedDevice: Long? = null

    @Volatile
    private var scanLease: ScanLease? = null

    private val _discoveredCameras = MutableStateFlow<List<DiscoveredCamera>>(emptyList())
    val discoveredCameras: StateFlow<List<DiscoveredCamera>> = _discoveredCameras.asStateFlow()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            result ?: return
            logScanResult(result, "ScanResult")
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach {
                logScanResult(it, "BatchScanResult")
                handleScanResult(it)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "Scan failed: errorCode=$errorCode")
            // Release first so the scan timeout cannot later overwrite the Error state.
            scanController.stop(this)
            scanLease = null
            host.log(context.getString(R.string.log_scan_failed, errorCode))
            host.onPairingScanFailed(context.getString(R.string.log_scan_failed, errorCode))
        }
    }

    fun start() {
        scope.launch {
            host.beginPairingSelection(cameraName = null)
            // The background reconnect scan may still own the shared scanner; stop it so
            // it cannot connect the previous camera during the pairing session.
            host.stopReconnectScan()
            _discoveredCameras.value = emptyList()
            host.onPairingScanStarted()
            if (!scanController.isAvailable) {
                host.log(context.getString(R.string.log_bluetooth_scanner_unavailable))
                host.onPairingScanFailed(context.getString(R.string.log_bluetooth_scanner_unavailable))
                return@launch
            }
            host.log(context.getString(R.string.log_pairing_scan_started))
            try {
                Log.d(TAG, "Starting BLE scan with Nikon service filter")
                val filter = ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(CameraBleManager.SERVICE_UUID))
                    .build()
                val scanSettings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                // Acquiring the lease supersedes any previous scan on the shared scanner.
                scanLease = scanController.start(
                    filters = listOf(filter),
                    settings = scanSettings,
                    callback = scanCallback,
                    timeoutMs = SCAN_TIMEOUT_MS,
                    onTimeout = {
                        if (host.onPairingScanEnded()) {
                            host.log(context.getString(R.string.log_scan_timeout))
                        }
                    },
                )
            } catch (e: SecurityException) {
                host.onPairingScanFailed(context.getString(R.string.error_missing_bt_permission))
            } catch (e: Exception) {
                host.onPairingScanFailed(
                    context.getString(R.string.error_scan_start_failed, e.message ?: "")
                )
            }
        }
    }

    fun stop() {
        scanLease?.release()
        scanLease = null
        host.onPairingScanEnded()
    }

    fun select(camera: DiscoveredCamera) {
        scope.launch {
            Log.d(TAG, "selectDiscoveredCamera: ${camera.name} [${camera.address}]")
            stop()
            host.beginPairingSelection(cameraName = camera.name)
            host.resetConnectionRetries()
            val advertised = camera.manufacturerData?.let { BleHelpers.extractAdvertisedDeviceId(it) }
            val fixedDevice = settings.fixedDeviceId()
            val controllerName = settings.spoofControllerName()
                ?: BleHelpers.DEFAULT_CONTROLLER_NAME
            if (advertised != null && fixedDevice != null && advertised != fixedDevice) {
                // The fixed identity no longer matches what the camera advertises (e.g. the
                // camera was re-paired with another device). Clear it so the auto-extraction
                // below can recover the correct identity instead of failing with status 133.
                host.log(
                    context.getString(
                        R.string.log_fixed_id_mismatch_reextract,
                        advertised,
                        fixedDevice
                    )
                )
                settings.setFixedDeviceId(null)
            }
            // Re-read after the mismatch branch may have cleared the fixed identity.
            val currentFixedDevice = settings.fixedDeviceId()
            if (advertised != null && IdentityRecoveryPolicy.shouldAutoExtractOnPairing(
                    advertised,
                    currentFixedDevice,
                    host.canAutoExtractIdentity()
                )
            ) {
                // The camera already has a pairing record and SnapBridge is installed, so
                // its full identity can be recovered and reused without deleting the record.
                host.log(
                    context.getString(R.string.log_paired_record_autocrack, advertised)
                )
                host.startAutoExtractFor(
                    camera = PairedCamera(
                        name = camera.name,
                        address = camera.address,
                        addressType = BluetoothDevice.DEVICE_TYPE_LE,
                        device = advertised,
                        nonce = 0L,
                        controllerName = controllerName
                    ),
                    advertisedDevice = advertised
                )
                return@launch
            }
            if (advertised != null && currentFixedDevice == null) {
                // SnapBridge is not installed, so the stored identity cannot be recovered.
                // Pair as a brand-new controller; the camera must drop its old pairing
                // record first or it rejects this fresh identity.
                host.log(
                    context.getString(R.string.log_snapbridge_missing_pair_new, advertised)
                )
                host.beginPairingConnection(
                    device = remoteDevice(camera.address),
                    adoptedDeviceId = null,
                    controllerName = controllerName
                )
                return@launch
            }
            host.beginPairingConnection(
                device = remoteDevice(camera.address),
                adoptedDeviceId = advertised,
                controllerName = controllerName
            )
        }
    }

    /** Stops the scan and drops the discovered list; the scanner is shared with the owner. */
    fun dispose() {
        scanLease?.release()
        scanLease = null
        _discoveredCameras.value = emptyList()
        lastAdvertisedDevice = null
    }

    private fun remoteDevice(address: String): BluetoothDevice? =
        scanController.adapter?.getRemoteDevice(address)

    private fun handleScanResult(result: ScanResult) {
        val record = result.scanRecord
        val name = result.device.name ?: "<no name>"
        val address = result.device.address ?: "<no address>"
        val serviceUuids = record?.serviceUuids?.map { it.uuid.toString() } ?: emptyList()
        val hasNikonService = record?.serviceUuids?.any { it.uuid == CameraBleManager.SERVICE_UUID } == true

        Log.d(
            TAG,
            "[BLE SCAN] name=$name address=$address rssi=${result.rssi} " +
                "services=$serviceUuids " +
                "manufacturer=[${BleHelpers.formatManufacturerData(record)}] " +
                "isConnectable=${result.isConnectable}"
        )

        if (hasNikonService) {
            Log.d(TAG, "[BLE SCAN] Nikon service UUID found on $address")
        }

        // Only add Nikon cameras to the UI list.
        if (!hasNikonService) {
            return
        }

        val hasManData = (record?.manufacturerSpecificData?.size() ?: 0) > 0

        if (hasManData) {
            val advertised = BleHelpers.extractAdvertisedDeviceId(record)
            if (advertised != null && advertised != lastAdvertisedDevice) {
                lastAdvertisedDevice = advertised
                Log.d(TAG, "[BLE SCAN] Camera $address advertises known device ID=0x%08X".format(advertised))
                if (host.isPairingIntent()) {
                    host.log(context.getString(R.string.log_found_paired_camera_switch, advertised))
                }
            }
        }

        val discovered = DiscoveredCamera(result)
        val current = _discoveredCameras.value.toMutableList()
        if (current.none { it.address == discovered.address }) {
            current.add(discovered)
            _discoveredCameras.value = current
            Log.d(TAG, "[BLE SCAN] Added ${discovered.name} (${discovered.address}) to UI list")
        }
    }

    private fun logScanResult(result: ScanResult, source: String) {
        val record = result.scanRecord
        val name = result.device.name ?: "<no name>"
        val address = result.device.address ?: "<no address>"
        val serviceUuids = record?.serviceUuids?.map { it.uuid.toString() } ?: emptyList()
        Log.v(
            TAG,
            "[$source] name=$name address=$address rssi=${result.rssi} " +
                "services=$serviceUuids manufacturer=[${BleHelpers.formatManufacturerData(record)}]"
        )
    }
}
