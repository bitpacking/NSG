package info.skyblond.nsp.service.reconnect

import android.annotation.SuppressLint
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import info.skyblond.nsp.R
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.BatteryStatus
import info.skyblond.nsp.service.BleHelpers
import info.skyblond.nsp.service.connection.ConnectionState
import info.skyblond.nsp.service.NikonAdvertisement
import info.skyblond.nsp.service.ScanController
import info.skyblond.nsp.service.ScanLease
import info.skyblond.nsp.service.connection.ScanCycle
import info.skyblond.nsp.service.connection.ScanCycleAction
import info.skyblond.nsp.service.connection.ScanMode
import info.skyblond.nsp.service.connection.ScanPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

private const val TAG = "ReconnectScanFlow"

/** What the flow should do after the controller observed the target camera. */
enum class CameraSeenAction {
    /** Keep scanning; the camera is asleep and wake is not authorised yet. */
    KEEP_SCANNING,
    /** The controller takes over (knock or plain connect); stop scanning. */
    CONNECT,
    /** The wake budget is exhausted; stop scanning and retry after the wake delay. */
    RETRY_WAKE,
}

/**
 * Runs the saved-camera reconnect scan: one exclusive scan lease at a time, a
 * 5-second window, retry scheduling, the low-battery pause and the wait for
 * Bluetooth to come back. The owner decides what a discovered advertisement
 * means and performs the connection.
 */
@SuppressLint("MissingPermission")
class ReconnectScanFlow(
    private val context: Context,
    private val scope: CoroutineScope,
    private val scanController: ScanController,
    private val settings: SettingsRepository,
    private val host: Host,
) {
    /** Callbacks the controller implements to make connection decisions. */
    interface Host {
        fun currentState(): ConnectionState
        fun log(message: String)

        /** The reconnect scan cannot run because Bluetooth is off or permission is missing. */
        fun onScanError(reason: String)

        /** True when the current intent allows a reconnect scan. */
        fun isScanAllowed(): Boolean

        /** True when [camera] is still the session's saved camera. */
        fun isCurrentCamera(camera: PairedCamera): Boolean

        /** True while a manual wake is in flight. */
        fun isManualWakeRequested(): Boolean

        /** A scan cycle is about to start: advance the state machine and refresh the UI. */
        fun onScanStarted()

        /** The low-battery pause skipped a cycle. */
        fun onBatteryPaused()

        /** The target camera advertised. The flow still owns the scanner at this point. */
        fun onCameraSeen(
            camera: PairedCamera,
            result: ScanResult,
            advertisement: NikonAdvertisement?,
        ): CameraSeenAction

        /** A scan window ended without connecting; returns the next-cycle decision. */
        fun onScanCycleEnded(camera: PairedCamera, sawCameraInWindow: Boolean): ScanCycle

        /** The scan could not start or run; null means the controller took over. */
        fun onScanUnavailable(camera: PairedCamera): ScanCycle?
    }

    @Volatile
    private var lease: ScanLease? = null

    /** One cancellable delayed scan; retries and restarts keep separate slots. */
    private class ScheduledJob {
        var job: Job? = null
    }

    private val retrySlot = ScheduledJob()
    private val restartSlot = ScheduledJob()
    private var pendingScanCamera: PairedCamera? = null
    private var pausedLogged = false
    private var sawCameraInWindow = false
    private var adapterStateJob: Job? = null

    init {
        adapterStateJob = scope.launch {
            scanController.adapterStateChanges.filter { it }.collect {
                resumeScanAfterBluetoothEnabled()
            }
        }
    }

    /** True while a reconnect scan cycle is running. */
    val isScanning: Boolean get() = lease?.isActive == true

    /** True while a scan restart scheduled after a link loss or knock is still waiting. */
    val hasPendingRestart: Boolean get() = restartSlot.job?.isActive == true

    /** Starts or replaces a scan cycle; stops any pending retry first. */
    fun start(camera: PairedCamera) {
        // A deliberate start supersedes any restart still waiting out its delay.
        restartSlot.job?.cancel()
        restartSlot.job = null
        if (!host.isScanAllowed()) return
        if (shouldPauseForBattery()) {
            host.onBatteryPaused()
            if (!pausedLogged) {
                pausedLogged = true
                host.log(context.getString(R.string.log_reconnect_scan_battery_paused))
            }
            stop()
            scheduleBatteryRetry(camera)
            return
        }
        pausedLogged = false
        if (!scanController.isAvailable) {
            if (!scanController.isEnabled) {
                // A GATT connect cannot succeed while the adapter is off. Wait for
                // the adapterStateChanges flow to resume this scan.
                pendingScanCamera = camera
                Log.w(TAG, "Bluetooth is off; waiting for it to be enabled")
                host.log(context.getString(R.string.log_waiting_for_bluetooth))
                host.onScanError(context.getString(R.string.error_bluetooth_disabled))
                return
            }
            Log.e(TAG, "BluetoothLeScanner is null, cannot start reconnect scan")
            handleScanUnavailable(camera)
            return
        }
        pendingScanCamera = null
        host.onScanStarted()
        stop()
        sawCameraInWindow = false

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                // A result delivered while this callback no longer owns the scanner
                // belongs to a session that has already moved on.
                if (!scanController.isActive(this)) return
                result ?: return

                // Check the name too: we filtered for the manufacturer, so a mismatch
                // means this is another Nikon device, not our camera.
                val name = result.device.name
                if (name != camera.name) {
                    Log.d(TAG, "Reconnect scan (other): ${result.device.address} name=$name rssi=${result.rssi}")
                    return
                }

                sawCameraInWindow = true
                Log.d(
                    TAG,
                    "Reconnect scan candidate: ${result.device.address} name=$name rssi=${result.rssi} " +
                        "manufacturer=[${BleHelpers.formatManufacturerData(result.scanRecord)}]"
                )

                val advertisement = BleHelpers.parseNikonAdvertisement(result.scanRecord)
                when (host.onCameraSeen(camera, result, advertisement)) {
                    CameraSeenAction.KEEP_SCANNING -> Unit
                    CameraSeenAction.CONNECT -> stop()
                    CameraSeenAction.RETRY_WAKE -> {
                        stop()
                        scheduleWakeRetry(camera)
                    }
                }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!scanController.isActive(this)) return
                Log.w(TAG, "Reconnect scan failed: errorCode=$errorCode")
                handleScanUnavailable(camera)
            }
        }
        // A manual wake is a foreground action that should find the camera quickly;
        // background reconnects stay on the power-saving balanced mode.
        val scanSettings = ScanSettings.Builder()
            .setScanMode(
                when (ScanPolicy.scanMode(host.isManualWakeRequested())) {
                    ScanMode.LOW_LATENCY -> ScanSettings.SCAN_MODE_LOW_LATENCY
                    ScanMode.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
                }
            )
            .build()
        try {
            // No service-UUID filter: the camera uses a fresh random BLE address between
            // sessions and may not always include the service UUID in its advertisement.
            // We filter on anything Nikon so we're allowed to scan while the screen is off.
            // We then match the advertised name in the callback to find this camera.
            val filter = ScanFilter.Builder()
                .setManufacturerData(
                    0x0399,
                    byteArrayOf(0),
                    byteArrayOf(0)
                )
                .build()
            // Scanning runs in cycles so a powered-off camera does not keep the radio
            // scanning continuously; each cycle re-scans until the camera shows up.
            // The lease timeout fires only while this scan still owns the scanner.
            lease = scanController.start(
                filters = listOf(filter),
                settings = scanSettings,
                callback = callback,
                timeoutMs = ScanPolicy.SCAN_TIMEOUT_MS,
                onTimeout = {
                    lease = null
                    scheduleRetry(
                        camera,
                        host.onScanCycleEnded(camera, sawCameraInWindow)
                    )
                },
            )
        } catch (e: SecurityException) {
            host.onScanError(context.getString(R.string.error_missing_bt_permission))
        } catch (e: Exception) {
            Log.w(TAG, "Reconnect scan start failed: ${e.message}", e)
            handleScanUnavailable(camera)
        }
    }

    /**
     * Stops the scan and its pending retry, and forgets a camera that was waiting
     * for Bluetooth. Stops by the current ownership rather than a stored callback,
     * so a result delivered during startScan (before the returned lease has been
     * stored) still stops the scan it belongs to.
     */
    fun stop() {
        scanController.stopCurrent()
        lease = null
        retrySlot.job?.cancel()
        retrySlot.job = null
        restartSlot.job?.cancel()
        restartSlot.job = null
        pendingScanCamera = null
    }

    /** Stops everything and re-arms the battery-pause log for a fresh session. */
    fun reset() {
        stop()
        pausedLogged = false
    }

    /**
     * Restarts the scan a moment after an unexpected link loss, so the camera can
     * advertise its fresh address. Runs only while the session is still in Error.
     */
    fun startAfterDisconnect(camera: PairedCamera) =
        scheduleRestart(ScanPolicy.RECONNECT_AFTER_DISCONNECT_DELAY_MS, camera) {
            host.currentState() is ConnectionState.Error
        }

    /**
     * Rescans a moment after a wake knock so the camera advertises its new state.
     * No state guard: a duplicate disconnect during the delay must not strand the wake.
     */
    fun startAfterKnock(camera: PairedCamera) =
        scheduleRestart(ScanPolicy.KNOCK_RESCAN_DELAY_MS, camera) { true }

    /** Cancels the adapter subscription; the controller calls this when it is disposed. */
    fun dispose() {
        adapterStateJob?.cancel()
        adapterStateJob = null
        stop()
    }

    /**
     * Logs a finished scan cycle when the user should hear about it, then schedules
     * the next one. A manual wake rescans immediately; background scans wait out the
     * pause the state machine computed.
     */
    private fun scheduleRetry(camera: PairedCamera, cycle: ScanCycle) {
        if (cycle.action == ScanCycleAction.RESCAN_NOW) {
            // Keep the user informed for the whole wake window, and rescan
            // immediately instead of applying the battery-saving pause.
            host.log(
                context.getString(
                    R.string.log_manual_wake_scan_retry,
                    cycle.attempt
                )
            )
        } else if (cycle.delayMs > 0L && ScanPolicy.shouldLogRetryMiss(
                cycle.attempt,
                isSleeping = host.currentState() is ConnectionState.Sleeping
            )
        ) {
            // Log the first miss, then once a minute, so a powered-off camera
            // does not flood the log buffer. A sleeping camera was found on
            // purpose, so the "not found" message would be misleading.
            host.log(
                context.getString(
                    R.string.log_reconnect_scan_retry,
                    ((cycle.delayMs + 500) / 1000).toInt(),
                    cycle.attempt
                )
            )
        }
        scheduleRetryAfter(cycle.delayMs, camera) { isWaitingForCamera() }
    }

    /** Retries the scan after the wake budget ran out. */
    private fun scheduleWakeRetry(camera: PairedCamera) {
        scheduleRetryAfter(ScanPolicy.RETRY_DELAY_MS, camera) {
            host.currentState() is ConnectionState.Error
        }
    }

    /**
     * Skips the scan cycle while the battery is low: keeps the connection state and
     * re-checks after a cooldown instead of waking the radio every few seconds.
     */
    private fun scheduleBatteryRetry(camera: PairedCamera) {
        scheduleRetryAfter(ScanPolicy.BATTERY_RECHECK_MS, camera) { isWaitingForCamera() }
    }

    /**
     * Retries the scan after [delayMs], replacing any pending retry. The scan runs only
     * if the session still wants it and [shouldStart] holds at fire time.
     */
    private fun scheduleRetryAfter(
        delayMs: Long,
        camera: PairedCamera,
        shouldStart: () -> Boolean,
    ) = scheduleIn(retrySlot, delayMs, camera, shouldStart)

    /**
     * Starts a scan after [delayMs], replacing any restart already scheduled. The scan
     * runs only if the session still wants it and [stillWaiting] holds at fire time.
     */
    private fun scheduleRestart(
        delayMs: Long,
        camera: PairedCamera,
        stillWaiting: () -> Boolean,
    ) = scheduleIn(restartSlot, delayMs, camera, stillWaiting)

    /**
     * Runs one delayed scan in [slot], cancelling the previous one. The scan starts only
     * if the session still wants it and [shouldStart] holds at fire time. Retry and
     * restart use separate slots so a late disconnect cannot cancel a pending retry.
     */
    private fun scheduleIn(
        slot: ScheduledJob,
        delayMs: Long,
        camera: PairedCamera,
        shouldStart: () -> Boolean,
    ) {
        slot.job?.cancel()
        slot.job = scope.launch {
            delay(delayMs)
            slot.job = null
            if (host.isScanAllowed() && host.isCurrentCamera(camera) && shouldStart()) {
                start(camera)
            }
        }
    }

    /** Handles a scan cycle that could not start or run; the owner may connect blind. */
    private fun handleScanUnavailable(camera: PairedCamera) {
        stop()
        val cycle = host.onScanUnavailable(camera) ?: return
        scheduleRetry(camera, cycle)
    }

    /**
     * Starts the reconnect scan that was waiting for the adapter. Only a scan that
     * found Bluetooth off is resumed; other sessions are left untouched.
     */
    private fun resumeScanAfterBluetoothEnabled() {
        val camera = pendingScanCamera ?: return
        pendingScanCamera = null
        if (!host.isScanAllowed()) return
        if (!host.isCurrentCamera(camera)) return
        Log.d(TAG, "Bluetooth enabled; resuming the reconnect scan for ${camera.name}")
        host.log(context.getString(R.string.log_bluetooth_enabled_rescan))
        start(camera)
    }

    /** True while the session is waiting on camera advertisements instead of a live link. */
    private fun isWaitingForCamera(): Boolean {
        val state = host.currentState()
        return state is ConnectionState.Scanning ||
            state is ConnectionState.Paused ||
            state is ConnectionState.Sleeping
    }

    /** True when a threshold is set and the phone is below it while unplugged. */
    private fun shouldPauseForBattery(): Boolean =
        ScanPolicy.shouldPauseForBattery(
            isManualWake = host.isManualWakeRequested(),
            threshold = settings.scanPauseBatteryThreshold(),
            batteryPercent = BatteryStatus.percent(context),
            isCharging = BatteryStatus.isCharging(context)
        )
}
