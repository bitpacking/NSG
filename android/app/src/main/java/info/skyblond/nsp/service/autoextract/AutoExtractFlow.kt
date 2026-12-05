package info.skyblond.nsp.service.autoextract

import android.annotation.SuppressLint
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import info.skyblond.nsp.R
import info.skyblond.nsp.ble.protocol.SnapBridgeIdSolver
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.BleHelpers
import info.skyblond.nsp.service.ScanController
import info.skyblond.nsp.service.ScanLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "AutoExtractFlow"
private const val SNAPBRIDGE_PACKAGE = "com.nikon.snapbridge.cmru"
private const val SEED_SCAN_TIMEOUT_MS = 30_000L

/**
 * Recovers the SnapBridge device ID that the camera has stored. SnapBridge seeds
 * its 8-byte DeviceID with `new Random(System.currentTimeMillis())` at first launch
 * (see SnapBridgeIdSolver); the camera advertises the first 4 bytes, so the seed
 * timestamps can be enumerated and tried as candidate identities until the camera
 * accepts one.
 */
@SuppressLint("MissingPermission")
class AutoExtractFlow(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsRepository,
    private val scanController: ScanController,
    private val host: Host
) {
    interface Host {
        fun log(message: String)

        /** Publishes the advertisement seed-scan start. */
        fun onAutoExtractScanStarted()

        /** The extraction scan or candidate pass ended without a link. */
        fun onAutoExtractScanEnded()

        fun onAutoExtractScanFailed(reason: String)

        /** Marks the owner as targeting this camera for SnapBridge ID recovery. */
        fun beginAutoExtractFor(camera: PairedCamera)

        /** Opens the link using the candidate just written to the fixed ID setting. */
        fun connectAutoExtractCandidate(camera: PairedCamera)

        /** Stops the owner's reconnect scan; the BLE scanner is shared and only one scan may run. */
        fun stopReconnectScan()
    }

    private var camera: PairedCamera? = null
    private val queue = ArrayDeque<SnapBridgeIdSolver.Candidate>()
    private var originalFixedId: String? = null

    @Volatile
    private var seedLease: ScanLease? = null
    private var rejectJob: Job? = null

    var isActive: Boolean = false
        private set

    /** True while the advertisement scan that seeds the candidate list is running. */
    val isScanning: Boolean get() = seedLease?.isActive == true

    /** True when SnapBridge is installed, so its device ID seeds can be recovered. */
    fun canExtract(): Boolean = snapBridgeInstallTime() != null

    fun start(camera: PairedCamera) {
        scope.launch {
            if (isActive) {
                host.log(context.getString(R.string.log_autoextract_in_progress))
                return@launch
            }
            val installTime = snapBridgeInstallTime()
            if (installTime == null) {
                host.log(context.getString(R.string.log_snapbridge_not_found_cannot_extract, SNAPBRIDGE_PACKAGE))
                host.onAutoExtractScanFailed(context.getString(R.string.error_snapbridge_not_installed))
                return@launch
            }
            beginSession(camera)
            host.log(
                context.getString(
                    R.string.log_snapbridge_install_time_scanning,
                    BleHelpers.formatTimestamp(installTime)
                )
            )
            scanFor(camera)
        }
    }

    /** Seeds the candidate list from an advertisement that is already in hand. */
    fun startFor(camera: PairedCamera, advertisedDevice: Long) {
        val installTime = snapBridgeInstallTime()
        if (installTime == null) {
            isActive = false
            originalFixedId = null
            host.log(
                context.getString(R.string.log_snapbridge_not_found_install_first, SNAPBRIDGE_PACKAGE)
            )
            host.onAutoExtractScanFailed(context.getString(R.string.error_snapbridge_not_installed))
            return
        }
        // Marking the flow active here covers both callers (the standalone extraction
        // command and camera selection): candidate rejection must advance to the next
        // candidate, and ordinary disconnect retries must not reconnect forever with a
        // rejected identity.
        beginSession(camera)
        val now = System.currentTimeMillis()
        host.log(context.getString(R.string.log_camera_advertises_id_solving, advertisedDevice))
        val candidates = SnapBridgeIdSolver.candidatesFor(advertisedDevice, installTime, now)
        if (candidates.isEmpty()) {
            host.log(context.getString(R.string.log_no_candidates_try_alltime))
            val all = SnapBridgeIdSolver.candidatesFor(advertisedDevice, 1_420_070_400_000L, now)
            if (all.isEmpty()) {
                host.log(context.getString(R.string.log_no_candidates_failed))
                isActive = false
                host.onAutoExtractScanFailed(context.getString(R.string.error_no_candidate_device_id))
                return
            }
            host.log(context.getString(R.string.log_alltime_candidates_count, all.size))
            queue.addAll(all)
        } else {
            host.log(context.getString(R.string.log_candidates_found, candidates.size))
            queue.addAll(candidates)
        }
        testNextCandidate()
    }

    /**
     * Marks the flow active for [camera] and records the identity to restore. Capturing
     * the fixed ID at session start (not only when candidates are seeded) keeps a
     * cancel during the advertisement scan from clearing a user-configured value.
     */
    private fun beginSession(camera: PairedCamera) {
        host.beginAutoExtractFor(camera)
        this.camera = camera
        originalFixedId = settings.fixedDeviceIdRaw()
        rejectJob?.cancel()
        rejectJob = null
        queue.clear()
        isActive = true
    }

    fun onAccepted() {
        rejectJob?.cancel()
        rejectJob = null
        isActive = false
        queue.clear()
        originalFixedId = null
        val fixed = settings.fixedDeviceIdRaw()
        Log.d(TAG, "Auto-extract: camera accepted candidate $fixed")
        host.log(
            context.getString(
                R.string.log_autoextract_success,
                fixed?.uppercase() ?: "?"
            )
        )
    }

    fun onRejected() {
        if (!isActive) return
        rejectJob?.cancel()
        rejectJob = scope.launch {
            delay(1_500)
            testNextCandidate()
        }
    }

    /** Stops the scan and restores the pre-extraction fixed ID. */
    fun cancel() {
        // A rejection waiting to advance must not run after the flow is torn down:
        // it would overwrite the restored fixed ID with the cleared original.
        rejectJob?.cancel()
        rejectJob = null
        seedLease?.release()
        seedLease = null
        if (!isActive) return
        isActive = false
        queue.clear()
        settings.setFixedDeviceId(originalFixedId)
        originalFixedId = null
    }

    /** SnapBridge install time (milliseconds), or null if SnapBridge is not installed. */
    private fun snapBridgeInstallTime(): Long? = try {
        context.packageManager.getPackageInfo(SNAPBRIDGE_PACKAGE, 0).firstInstallTime
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun scanFor(camera: PairedCamera) {
        if (!scanController.isAvailable) {
            host.log(context.getString(R.string.log_bluetooth_scanner_unavailable))
            isActive = false
            return
        }
        host.onAutoExtractScanStarted()
        host.stopReconnectScan()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                if (!scanController.isActive(this)) return
                result ?: return
                val name = result.device.name
                val advertised = BleHelpers.extractAdvertisedDeviceId(result.scanRecord)
                val nameMatch = name != null && name == camera.name
                if (advertised == null && !nameMatch) {
                    return
                }
                Log.d(TAG, "Auto-extract scan found: ${result.device.address} name=$name advertised=$advertised")
                scanController.stop(this)
                seedLease = null
                startFor(
                    camera = camera.copy(address = result.device.address),
                    advertisedDevice = advertised ?: camera.device
                )
            }

            override fun onScanFailed(errorCode: Int) {
                if (!scanController.isActive(this)) return
                Log.w(TAG, "Auto-extract scan failed: $errorCode")
                host.log(context.getString(R.string.log_autoextract_scan_failed, errorCode))
                scanController.stop(this)
                seedLease = null
                isActive = false
                host.onAutoExtractScanFailed(context.getString(R.string.log_scan_failed, errorCode))
            }
        }
        val scanSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            seedLease = scanController.start(
                filters = emptyList(),
                settings = scanSettings,
                callback = callback,
                timeoutMs = SEED_SCAN_TIMEOUT_MS,
                onTimeout = {
                    seedLease = null
                    isActive = false
                    host.log(context.getString(R.string.log_autoextract_no_advertisement))
                    host.onAutoExtractScanEnded()
                },
            )
        } catch (e: SecurityException) {
            host.log(context.getString(R.string.log_autoextract_missing_bt_permission))
            isActive = false
            seedLease = null
            host.onAutoExtractScanFailed(context.getString(R.string.error_missing_bt_permission))
        } catch (e: Exception) {
            host.log(context.getString(R.string.log_autoextract_scan_start_failed, e.message))
            isActive = false
            seedLease = null
        }
    }

    private fun testNextCandidate() {
        // A delayed rejection can fire after a cancel/new flow; only the active flow
        // may touch the candidate queue and the fixed ID.
        if (!isActive) return
        val candidate = queue.removeFirstOrNull()
        val current = camera
        if (candidate == null || current == null) {
            isActive = false
            // Restore the previous identity so a failed extraction does not leave a
            // wrong fixed ID behind that would break future connections.
            settings.setFixedDeviceId(originalFixedId)
            originalFixedId = null
            host.log(context.getString(R.string.log_all_candidates_rejected))
            host.onAutoExtractScanEnded()
            return
        }
        host.log(
            context.getString(
                R.string.log_testing_candidate,
                candidate.fixedIdentityHex,
                BleHelpers.formatTimestamp(candidate.seed)
            )
        )
        settings.setFixedDeviceId(candidate.deviceIdHex)
        host.connectAutoExtractCandidate(current)
    }
}
