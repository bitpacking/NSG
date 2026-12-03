package info.skyblond.nsp.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import info.skyblond.nsp.R
import info.skyblond.nsp.ble.BleEvent
import info.skyblond.nsp.ble.CameraBleManager
import info.skyblond.nsp.ble.protocol.SnapBridgeIdSolver
import info.skyblond.nsp.data.DiscoveredCamera
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.connection.ConnectIntent
import info.skyblond.nsp.service.connection.ConnectionProjector
import info.skyblond.nsp.service.connection.ConnectionStateMachine
import info.skyblond.nsp.service.connection.DeepSleepAction
import info.skyblond.nsp.service.connection.ErrorAction
import info.skyblond.nsp.service.connection.LinkUiState
import info.skyblond.nsp.service.connection.ScanCycleAction
import info.skyblond.nsp.service.connection.ScanMode
import info.skyblond.nsp.service.connection.ScanPolicy
import info.skyblond.nsp.service.connection.WakeIntent
import info.skyblond.nsp.service.pairing.ClassicBonding
import info.skyblond.nsp.service.pairing.NikonHandshake
import info.skyblond.nsp.service.send.WakePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TAG = "ConnectionController"

/**
 * Owns the Bluetooth connection state machine: BLE scanning, the Nikon handshake,
 * classic discovery/bonding, saved-camera reconnects and SnapBridge ID
 * auto-extraction. The service stays a thin shell around it.
 */
@SuppressLint("MissingPermission")
class ConnectionController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsRepository,
    private val host: Host
) : CameraBleManager.BleListener, NikonHandshake.Host, ClassicBonding.Host {

    /** Callbacks the session uses to poke the owning service. */
    interface Host {
        fun currentState(): ConnectionState
        fun updateState(state: ConnectionState)
        fun log(message: String)
        fun refreshSavedCameras()
        fun onSessionReady()
        fun onSessionDisconnected()
        fun onGeoWriteSuccess()

        /**
         * True when an automatic send is due (the auto-send interval has elapsed since
         * the last send). Used to decide whether to wake a sleeping camera for it.
         */
        fun isAutoSendDue(): Boolean
    }

    private val scanController = ScanController(context)
    private val transport = BleTransport(context, this)
    private val handshake = NikonHandshake(context, scope, settings, this)
    private val bonding = ClassicBonding(context, scope, scanController, this)
    private val connection = ConnectionStateMachine()

    private var currentDevice: BluetoothDevice? = null
    private var savedCamera: PairedCamera? = null
    private var controllerName: String = BleHelpers.DEFAULT_CONTROLLER_NAME
    private var intent: ConnectIntent = ConnectIntent.PairNew
    private var reconnectScanCallback: ScanCallback? = null
    private var reconnectScanTimeoutJob: Job? = null
    private var reconnectScanRetryJob: Job? = null
    private var reconnectScanPausedLogged = false
    private var disconnectReconnectJob: Job? = null
    private var disconnectRequested = false
    private var adoptedDeviceId: Long? = null
    private var lastAdvertisedDevice: Long? = null
    private var autoExtractActive = false
    private var autoExtractCamera: PairedCamera? = null
    private val autoExtractQueue = ArrayDeque<SnapBridgeIdSolver.Candidate>()
    private var autoExtractOriginalFixedId: String? = null
    private var lastAutoWakeAttempt = 0L

    private val _discoveredCameras = MutableStateFlow<List<DiscoveredCamera>>(emptyList())
    val discoveredCameras: StateFlow<List<DiscoveredCamera>> = _discoveredCameras.asStateFlow()

    private val _currentCameraName = MutableStateFlow<String?>(null)
    val currentCameraName: StateFlow<String?> = _currentCameraName.asStateFlow()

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
            host.log(context.getString(R.string.log_scan_failed, errorCode))
            host.updateState(ConnectionState.Error("Scan failed: $errorCode"))
        }
    }

    fun registerReceivers() {
        bonding.register()
    }

    fun dispose() {
        bonding.dispose()
        transport.close()
    }

    // -------------------------------------------------------------------------
    // Host callbacks for the handshake and bonding helpers
    // -------------------------------------------------------------------------

    override fun currentSavedCamera(): PairedCamera? = savedCamera

    override fun currentAdoptedDeviceId(): Long? = adoptedDeviceId

    override fun currentControllerName(): String = controllerName

    override fun isAutoExtracting(): Boolean = autoExtractActive

    override fun currentReconnectRetryCount(): Int = connection.retriesUsed

    override fun bumpReconnectRetryCount(): Int = connection.bumpRetry()

    override fun linkBondState(): Int =
        currentDevice?.bondState ?: BluetoothDevice.BOND_NONE

    override fun writePair(bytes: ByteArray) = transport.writePair(bytes)

    override fun writeId(bytes: ByteArray) = transport.writeId(bytes)

    override fun isLinkConnected(): Boolean = transport.isConnected

    override fun reconnectLink() = connectCurrentDevice()

    override fun updateState(state: ConnectionState) = host.updateState(state)

    override fun log(message: String) = host.log(message)

    override fun onAutoExtractAccepted() {
        autoExtractActive = false
        autoExtractQueue.clear()
        autoExtractOriginalFixedId = null
        val fixed = settings.fixedDeviceIdRaw()
        Log.d(TAG, "Auto-extract: camera accepted candidate $fixed")
        host.log(
            context.getString(
                R.string.log_autoextract_success,
                fixed?.uppercase() ?: "?"
            )
        )
    }

    override fun onAutoExtractCandidateRejected() {
        scope.launch {
            delay(1_500)
            testNextAutoExtractCandidate()
        }
    }

    override fun onHandshakeFinished() = checkBondedAndFinish()

    override fun currentState(): ConnectionState = host.currentState()

    override fun currentBleDevice(): BluetoothDevice? = currentDevice

    override fun isNewPairing(): Boolean = intent is ConnectIntent.PairNew

    override fun isHandshakeFinished(): Boolean = handshake.isFinished

    override fun disconnectBleForPairing() = transport.disconnect()

    /** True while a user-initiated reconnect may wake a sleeping camera. */
    private val isManualWake: Boolean
        get() = (intent as? ConnectIntent.Reconnect)?.wake == WakeIntent.MANUAL

    /** Keeps the saved camera and the reconnect intent's camera snapshot in sync. */
    private fun updateSavedCamera(camera: PairedCamera?) {
        savedCamera = camera
        val current = intent
        if (current is ConnectIntent.Reconnect && camera != null) {
            intent = current.copy(camera = camera)
        }
    }

    /** Changes the wake mode of an in-flight reconnect; other intents are left alone. */
    private fun updateWake(wake: WakeIntent) {
        val current = intent as? ConnectIntent.Reconnect ?: return
        intent = current.copy(wake = wake)
        connection.updateWake(wake)
    }

    /** Projects the reconnect lifecycle onto the user-facing connection state. */
    private fun updateReconnectState() {
        when (ConnectionProjector.project(connection.state)) {
            LinkUiState.IDLE -> host.updateState(ConnectionState.Idle)
            LinkUiState.CONNECTING -> host.updateState(ConnectionState.Connecting)
            LinkUiState.DISCOVERING -> host.updateState(ConnectionState.Discovering)
            LinkUiState.PAIRING -> host.updateState(ConnectionState.Pairing)
            LinkUiState.READY -> host.updateState(ConnectionState.Ready)
            LinkUiState.BUSY -> host.updateState(ConnectionState.Busy)
            LinkUiState.SLEEPING -> host.updateState(ConnectionState.Sleeping)
            null -> Unit
        }
    }

    // -------------------------------------------------------------------------
    // Public commands (delegated from the service)
    // -------------------------------------------------------------------------

    fun startPairingScan() {
        scope.launch {
            disconnectReconnectJob?.cancel()
            disconnectReconnectJob = null
            disconnectRequested = false
            intent = ConnectIntent.PairNew
            savedCamera = null
            adoptedDeviceId = null
            _discoveredCameras.value = emptyList()
            host.updateState(ConnectionState.Scanning)
            if (!scanController.isAvailable) {
                host.log(context.getString(R.string.log_bluetooth_scanner_unavailable))
                host.updateState(ConnectionState.Error("Bluetooth scanner unavailable"))
                return@launch
            }
            try {
                Log.d(TAG, "Starting BLE scan with Nikon service filter")
                val filter = ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(CameraBleManager.SERVICE_UUID))
                    .build()
                val scanSettings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanController.start(listOf(filter), scanSettings, scanCallback)
                // Stop scan automatically after 15 seconds.
                scope.launch {
                    delay(15_000)
                    if (host.currentState() is ConnectionState.Scanning) {
                        stopScan()
                        host.log(context.getString(R.string.log_scan_timeout))
                    }
                }
            } catch (e: SecurityException) {
                host.updateState(ConnectionState.Error("Missing permission: ${e.message}"))
            } catch (e: Exception) {
                host.updateState(ConnectionState.Error("Scan start failed: ${e.message}"))
            }
        }
    }

    fun stopScan() {
        scope.launch {
            scanController.stop(scanCallback)
            if (host.currentState() is ConnectionState.Scanning) {
                host.updateState(ConnectionState.Idle)
            }
        }
    }

    /**
     * Writes a GEO payload through the active BLE connection (used by the service).
     * Returns false when the write could not be queued, so the service can recover
     * immediately instead of waiting for the write timeout.
     */
    fun writeGeo(payload: ByteArray): Boolean {
        val queued = transport.writeGeo(payload)
        if (queued) {
            connection.onWriteStarted()
            updateReconnectState()
        }
        return queued
    }

    /**
     * Called by the service when a GEO write is not acknowledged in time. A silent
     * write is treated as a dead link: without this, the service would flip back to
     * Ready and keep retrying on a link that never reports Disconnected.
     * Returns false when there is nothing to recover (user disconnect, auto-extract,
     * or no saved camera), letting the caller fall back to Ready.
     */
    fun handleGeoWriteTimeout(): Boolean {
        if (disconnectRequested || autoExtractActive) return false
        val camera = savedCamera ?: return false
        Log.w(TAG, "GEO write timed out; treating the link as dead and reconnecting")
        recoverFromDeadLink(camera)
        return true
    }

    /**
     * Starts (or continues) a user-initiated wake so the service can send. Manual sends
     * always wake the camera, regardless of the wake-in-deep-sleep setting. Returns false
     * when no saved camera is available to wake.
     */
    fun requestManualWake(): Boolean {
        val current = host.currentState()
        if (current is ConnectionState.Ready || current is ConnectionState.Busy) return true
        val camera = savedCamera ?: settings.lastUsedCamera()
        if (camera == null) return false
        val midHandshake = current is ConnectionState.Connecting ||
            current is ConnectionState.Discovering ||
            current is ConnectionState.Pairing ||
            current is ConnectionState.Bonding
        if (midHandshake) {
            updateWake(WakeIntent.MANUAL)
            return true
        }
        // Mark an in-flight reconnect as manual before the coroutine runs, so a
        // scan callback that lands in between already sees the wake request.
        updateWake(WakeIntent.MANUAL)
        scope.launch {
            disconnectReconnectJob?.cancel()
            disconnectReconnectJob = null
            disconnectRequested = false
            intent = ConnectIntent.Reconnect(camera, WakeIntent.MANUAL)
            updateSavedCamera(camera)
            _currentCameraName.value = camera.name
            connection.begin(WakeIntent.MANUAL, resetRetries = false)
            startReconnectScan(camera)
        }
        return true
    }

    /** Clears a pending manual wake once the service gives up or finishes the send. */
    fun cancelManualWake() {
        updateWake(WakeIntent.NONE)
    }

    /** Re-evaluates a sleeping camera after the wake-in-deep-sleep setting changed. */
    fun onWakeSettingChanged() {
        if (!settings.wakeInDeepSleep()) return
        if (host.currentState() !is ConnectionState.Sleeping) return
        val camera = savedCamera ?: return
        startReconnectScan(camera)
    }

    fun selectDiscoveredCamera(camera: DiscoveredCamera) {
        scope.launch {
            Log.d(TAG, "selectDiscoveredCamera: ${camera.name} [${camera.address}]")
            stopScan()
            disconnectReconnectJob?.cancel()
            disconnectReconnectJob = null
            disconnectRequested = false
            _currentCameraName.value = camera.name
            intent = ConnectIntent.PairNew
            savedCamera = null
            connection.resetRetries()
            ensureSpoofName()
            val advertised = camera.manufacturerData?.let { BleHelpers.extractAdvertisedDeviceId(it) }
            val fixedDevice = settings.fixedDeviceId()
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
            if (advertised != null && settings.fixedDeviceId() == null) {
                // The camera already has a pairing record (it advertises the device ID it
                // expects) - most likely SnapBridge's. Auto-crack the full SnapBridge
                // DeviceID and connect with it, so no record deletion is needed.
                host.log(
                    context.getString(R.string.log_paired_record_autocrack, advertised)
                )
                onAutoExtractCameraFound(
                    camera = PairedCamera(
                        name = camera.name,
                        address = camera.address,
                        addressType = BluetoothDevice.DEVICE_TYPE_LE,
                        device = advertised,
                        nonce = 0L,
                        controllerName = settings.spoofControllerName() ?: BleHelpers.DEFAULT_CONTROLLER_NAME
                    ),
                    advertisedDevice = advertised
                )
                return@launch
            }
            adoptedDeviceId = advertised
            if (advertised != null) {
                host.log(context.getString(R.string.log_paired_record_adopt, advertised))
            }
            currentDevice = remoteDevice(camera.address)
            controllerName = settings.spoofControllerName() ?: BleHelpers.DEFAULT_CONTROLLER_NAME
            connectCurrentDevice()
        }
    }

    /**
     * Connects to a saved camera. [manual] is true when the user picked it explicitly,
     * in which case a sleeping camera is woken even if wake-in-deep-sleep is off.
     */
    fun connectToSavedCamera(camera: PairedCamera, manual: Boolean = false) {
        intent = ConnectIntent.Reconnect(
            camera,
            if (manual) WakeIntent.MANUAL else WakeIntent.NONE
        )
        scope.launch {
            Log.d(TAG, "connectToSavedCamera: ${camera.name} [${camera.address}]")
            disconnectReconnectJob?.cancel()
            disconnectReconnectJob = null
            disconnectRequested = false
            _currentCameraName.value = camera.name
            updateSavedCamera(camera)
            adoptedDeviceId = null
            reconnectScanPausedLogged = false
            ensureSpoofName()
            controllerName = camera.controllerName.ifBlank {
                settings.spoofControllerName() ?: BleHelpers.DEFAULT_CONTROLLER_NAME
            }
            // The camera changes its BLE (random) address between sessions. Scan for the
            // current advertisement by name before connecting; if the scan fails, fall
            // back to the saved address.
            val wake = (intent as? ConnectIntent.Reconnect)?.wake ?: WakeIntent.NONE
            connection.begin(wake, resetRetries = true)
            startReconnectScan(camera)
        }
    }

    /**
     * Automatically fill the controller name the camera will display, using the exact
     * SnapBridge algorithm: "Android_" + sanitized Build.MODEL + "_%04d" random suffix.
     * Only generates once (persists), so it stays stable across sessions like SnapBridge.
     */
    private fun ensureSpoofName() {
        if (!settings.spoofControllerName().isNullOrBlank()) return
        val name = BleHelpers.generateSnapBridgeControllerName()
        settings.setSpoofControllerName(name)
        host.log(context.getString(R.string.log_controller_name_generated, name))
    }

    /**
     * Automatically recover the SnapBridge DeviceID that the camera has stored.
     *
     * SnapBridge seeds its 8-byte DeviceID with `new Random(System.currentTimeMillis())`
     * at first launch (see SnapBridgeIdSolver). The camera advertises the first 4 bytes,
     * which lets us invert the LCG and enumerate all possible seed timestamps. We then
     * connect to the camera with each candidate identity until the camera accepts one.
     */
    fun startAutoExtract(camera: PairedCamera) {
        scope.launch {
            if (autoExtractActive) {
                host.log(context.getString(R.string.log_autoextract_in_progress))
                return@launch
            }
            val installTime = snapBridgeInstallTime()
            if (installTime == null) {
                host.log(context.getString(R.string.log_snapbridge_not_found_cannot_extract, SNAPBRIDGE_PACKAGE))
                host.updateState(ConnectionState.Error(context.getString(R.string.error_snapbridge_not_installed)))
                return@launch
            }
            _currentCameraName.value = camera.name
            intent = ConnectIntent.AutoExtract(camera)
            autoExtractCamera = camera
            autoExtractActive = true
            autoExtractQueue.clear()
            host.log(context.getString(R.string.log_snapbridge_install_time_scanning, BleHelpers.formatTimestamp(installTime)))
            scanForAutoExtract(camera)
        }
    }

    /** SnapBridge install time (milliseconds), or null if SnapBridge is not installed. */
    private fun snapBridgeInstallTime(): Long? = try {
        context.packageManager.getPackageInfo(SNAPBRIDGE_PACKAGE, 0).firstInstallTime
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun scanForAutoExtract(camera: PairedCamera) {
        if (!scanController.isAvailable) {
            host.log(context.getString(R.string.log_bluetooth_scanner_unavailable))
            autoExtractActive = false
            return
        }
        host.updateState(ConnectionState.Scanning)
        scanController.stop(reconnectScanCallback)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                result ?: return
                val name = result.device.name
                val advertised = BleHelpers.extractAdvertisedDeviceId(result.scanRecord)
                val nameMatch = name != null && name == camera.name
                if (advertised == null && !nameMatch) {
                    return
                }
                Log.d(TAG, "Auto-extract scan found: ${result.device.address} name=$name advertised=$advertised")
                scanController.stop(this)
                reconnectScanCallback = null
                onAutoExtractCameraFound(
                    camera = camera.copy(address = result.device.address),
                    advertisedDevice = advertised ?: camera.device
                )
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "Auto-extract scan failed: $errorCode")
                host.log(context.getString(R.string.log_autoextract_scan_failed, errorCode))
                autoExtractActive = false
                host.updateState(ConnectionState.Error(context.getString(R.string.log_scan_failed, errorCode)))
            }
        }
        reconnectScanCallback = callback
        val scanSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanController.start(emptyList(), scanSettings, callback)
            scope.launch {
                delay(30_000)
                if (autoExtractActive && reconnectScanCallback === callback) {
                    scanController.stop(callback)
                    reconnectScanCallback = null
                    autoExtractActive = false
                    host.log(context.getString(R.string.log_autoextract_no_advertisement))
                    host.updateState(ConnectionState.Idle)
                }
            }
        } catch (e: SecurityException) {
            host.log(context.getString(R.string.log_autoextract_missing_bt_permission))
            autoExtractActive = false
            host.updateState(ConnectionState.Error(context.getString(R.string.error_missing_bt_permission)))
        } catch (e: Exception) {
            host.log(context.getString(R.string.log_autoextract_scan_start_failed, e.message))
            autoExtractActive = false
        }
    }

    private fun onAutoExtractCameraFound(camera: PairedCamera, advertisedDevice: Long) {
        val installTime = snapBridgeInstallTime()
        if (installTime == null) {
            autoExtractActive = false
            autoExtractOriginalFixedId = null
            host.log(
                context.getString(R.string.log_snapbridge_not_found_install_first, SNAPBRIDGE_PACKAGE)
            )
            host.updateState(
                ConnectionState.Error(
                    context.getString(R.string.error_snapbridge_not_installed)
                )
            )
            return
        }
        intent = ConnectIntent.AutoExtract(camera)
        // Remember the previous fixed ID so we can restore it if every candidate is rejected.
        autoExtractOriginalFixedId = settings.fixedDeviceIdRaw()
        autoExtractQueue.clear()
        // Mark the session as auto-extracting regardless of whether the caller is the
        // standalone extraction command or camera selection. This makes candidate
        // rejection advance to the next candidate and stops ordinary disconnect retries
        // from reconnecting forever with a rejected identity.
        autoExtractActive = true
        val now = System.currentTimeMillis()
        host.log(context.getString(R.string.log_camera_advertises_id_solving, advertisedDevice))
        val candidates = SnapBridgeIdSolver.candidatesFor(advertisedDevice, installTime, now)
        if (candidates.isEmpty()) {
            host.log(context.getString(R.string.log_no_candidates_try_alltime))
            val all = SnapBridgeIdSolver.candidatesFor(advertisedDevice, 1_420_070_400_000L, now)
            if (all.isEmpty()) {
                host.log(context.getString(R.string.log_no_candidates_failed))
                autoExtractActive = false
                host.updateState(ConnectionState.Error(context.getString(R.string.error_no_candidate_device_id)))
                return
            }
            host.log(context.getString(R.string.log_alltime_candidates_count, all.size))
            autoExtractQueue.addAll(all)
        } else {
            host.log(context.getString(R.string.log_candidates_found, candidates.size))
            autoExtractQueue.addAll(candidates)
        }
        autoExtractCamera = camera
        currentDevice = remoteDevice(camera.address)
        savedCamera = camera
        testNextAutoExtractCandidate()
    }

    private fun testNextAutoExtractCandidate() {
        val candidate = autoExtractQueue.removeFirstOrNull()
        val camera = autoExtractCamera
        if (candidate == null || camera == null) {
            autoExtractActive = false
            // Restore the previous identity so a failed extraction does not leave a
            // wrong fixed ID behind that would break future connections.
            settings.setFixedDeviceId(autoExtractOriginalFixedId)
            autoExtractOriginalFixedId = null
            host.log(context.getString(R.string.log_all_candidates_rejected))
            host.updateState(ConnectionState.Idle)
            return
        }
        host.log(context.getString(R.string.log_testing_candidate, candidate.fixedIdentityHex, BleHelpers.formatTimestamp(candidate.seed)))
        settings.setFixedDeviceId(candidate.deviceIdHex)
        val wake = (intent as? ConnectIntent.Reconnect)?.wake ?: WakeIntent.NONE
        intent = ConnectIntent.Reconnect(camera, wake)
        updateSavedCamera(camera)
        adoptedDeviceId = null
        controllerName = settings.spoofControllerName() ?: BleHelpers.DEFAULT_CONTROLLER_NAME
        currentDevice = remoteDevice(camera.address)
        connectCurrentDevice()
    }

    /** Wake a sleeping camera only when policy allows it and the last attempt is past the throttle. */
    private fun autoWakeAllowed(): Boolean =
        WakePolicy.shouldWakeAutomatically(
            wakeInDeepSleep = settings.wakeInDeepSleep(),
            autoSendDue = host.isAutoSendDue(),
            nowMillis = System.currentTimeMillis(),
            lastAutoWakeMillis = lastAutoWakeAttempt
        )

    /** True when a threshold is set and the phone is below it while unplugged. */
    private fun shouldPauseScanForBattery(): Boolean =
        ScanPolicy.shouldPauseForBattery(
            isManualWake = this.isManualWake,
            threshold = settings.scanPauseBatteryThreshold(),
            batteryPercent = BatteryStatus.percent(context),
            isCharging = BatteryStatus.isCharging(context)
        )

    /**
     * Skips the scan cycle while the battery is low: keeps the connection state and
     * re-checks after a cooldown instead of waking the radio every few seconds.
     */
    private fun startBatteryPausedRetry(camera: PairedCamera) {
        updateReconnectState()
        if (!reconnectScanPausedLogged) {
            reconnectScanPausedLogged = true
            host.log(context.getString(R.string.log_reconnect_scan_battery_paused))
        }
        reconnectScanTimeoutJob?.cancel()
        reconnectScanRetryJob?.cancel()
        reconnectScanRetryJob = scope.launch {
            delay(ScanPolicy.BATTERY_RECHECK_MS)
            if ((host.currentState() is ConnectionState.Connecting ||
                    host.currentState() is ConnectionState.Sleeping) &&
                savedCamera?.address == camera.address
            ) {
                startReconnectScan(camera)
            }
        }
    }

    /**
     * Restarts the reconnect scan after the link unexpectedly dropped (camera powered
     * off, out of range, radio glitch). Skipped when the user disconnected on purpose.
     */
    private fun scheduleReconnectAfterDisconnect(camera: PairedCamera) {
        disconnectReconnectJob?.cancel()
        host.log(context.getString(R.string.log_camera_lost_reconnecting))
        disconnectReconnectJob = scope.launch {
            delay(RECONNECT_AFTER_DISCONNECT_DELAY_MS)
            if (disconnectRequested) return@launch
            if (savedCamera?.address != camera.address) return@launch
            if (host.currentState() !is ConnectionState.Error) return@launch
            startReconnectScan(camera)
        }
    }

    /**
     * Presumes the GATT link is dead without waiting for a Disconnected event:
     * tears the link down, reports the camera as disconnected, and restarts the
     * reconnect scan.
     */
    private fun recoverFromDeadLink(camera: PairedCamera) {
        disconnectReconnectJob?.cancel()
        transport.disconnect()
        transport.close()
        currentDevice = null
        handshake.reset()
        connection.onDeadLink()
        host.updateState(ConnectionState.Error(context.getString(R.string.error_camera_disconnected)))
        host.onSessionDisconnected()
        scheduleReconnectAfterDisconnect(camera)
    }

    @SuppressLint("MissingPermission")
    private fun startReconnectScan(camera: PairedCamera) {
        // An explicit user action (manual send or manual connect) must not be
        // throttled by the battery-saving scan pause; it should get one chance to
        // reach the camera before the caller's own timeout gives up.
        if (shouldPauseScanForBattery()) {
            connection.onBatteryPaused()
            startBatteryPausedRetry(camera)
            return
        }
        reconnectScanPausedLogged = false
        if (!scanController.isAvailable) {
            Log.e(TAG, "BluetoothLeScanner is null, cannot start reconnect scan")
            connection.onScanFallback()
            currentDevice = remoteDevice(camera.address)
            connectCurrentDevice()
            return
        }
        // Keep showing "sleeping" while the camera stays asleep instead of flickering
        // to "connecting" on every scan cycle.
        connection.onScanStarted()
        updateReconnectState()
        if (connection.scanningAttempt == 0) {
            host.log(context.getString(R.string.log_scanning_saved_camera))
        }
        reconnectScanTimeoutJob?.cancel()
        reconnectScanRetryJob?.cancel()
        scanController.stop(reconnectScanCallback)

        lastAdvertisedDevice = null
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                result ?: return
                if (reconnectScanCallback !== this) return

                // Check name, we've already filtered for the manufacturer so if it doesn't match this is not our camera
                val name = result.device.name
                if (name != camera.name) {
                    Log.d(TAG, "Reconnect scan (other): ${result.device.address} name=$name rssi=${result.rssi}")
                    return
                }

                Log.d(
                    TAG,
                    "Reconnect scan candidate: ${result.device.address} name=$name rssi=${result.rssi} " +
                        "manufacturer=[${BleHelpers.formatManufacturerData(result.scanRecord)}]"
                )

                val advertisement = BleHelpers.parseNikonAdvertisement(result.scanRecord)
                val advertised = advertisement?.deviceId
                if (advertised != null) {
                    // The camera advertises the device ID it expects when a pairing record
                    // exists. Adopting it makes the camera treat this app as that device,
                    // so switching between SnapBridge and this app needs no record deletion.
                    if (advertised != lastAdvertisedDevice) {
                        lastAdvertisedDevice = advertised
                        host.log(
                            context.getString(
                                R.string.log_camera_found_expects_id,
                                advertised,
                                result.device.address,
                                result.rssi
                            )
                        )
                    }
                    if (settings.fixedDeviceId() != null) {
                        Log.d(TAG, "Fixed device ID configured, ignoring advertised ID $advertised")
                    } else if (advertised != camera.device) {
                        Log.d(
                            TAG,
                            "Adopting advertised device ID 0x%08X (saved was 0x%08X)".format(advertised, camera.device)
                        )
                        host.log(
                            context.getString(
                                R.string.log_device_id_mismatch_adopt,
                                camera.device,
                                advertised
                            )
                        )
                        val adopted = camera.copy(device = advertised)
                        settings.saveCamera(adopted)
                        host.refreshSavedCameras()
                        updateSavedCamera(adopted)
                    }
                }

                // Deep-sleep gate. With wake-in-sleep off, a sleeping camera is left
                // alone; it is only woken when the user asked for it or an automatic
                // send is due with wake-in-sleep on. Otherwise keep scanning until it
                // wakes on its own. A plain connection wakes the camera whether or not
                // it supports quick-wake, so both fall through to the normal connect path.
                if (advertisement != null && advertisement.deepSleep) {
                    val allowWake = isManualWake || autoWakeAllowed()
                    if (connection.onDeepSleep(allowWake) == DeepSleepAction.STAY_SLEEPING) {
                        if (host.currentState() !is ConnectionState.Sleeping) {
                            host.log(context.getString(R.string.log_camera_deep_sleep))
                            updateReconnectState()
                        }
                        return
                    }
                    if (!isManualWake) lastAutoWakeAttempt = System.currentTimeMillis()
                }

                connection.onFound(wakeProbe = advertisement?.deepSleep == true)
                reconnectScanTimeoutJob?.cancel()
                reconnectScanRetryJob?.cancel()
                Log.d(TAG, "Reconnect scan found current BLE address: ${result.device.address} (saved was ${camera.address})")
                scanController.stop(reconnectScanCallback)
                reconnectScanCallback = null
                // Update the persisted address so next time we can try directly first.
                val updated = (savedCamera ?: camera).copy(address = result.device.address)
                settings.saveCamera(updated)
                host.refreshSavedCameras()
                updateSavedCamera(updated)
                currentDevice = result.device
                connectCurrentDevice()
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "Reconnect scan failed: errorCode=$errorCode")
                reconnectScanTimeoutJob?.cancel()
                reconnectScanRetryJob?.cancel()
                reconnectScanCallback = null
                connection.onScanFallback()
                currentDevice = remoteDevice(camera.address)
                connectCurrentDevice()
            }
        }
        reconnectScanCallback = callback
        // A manual wake is a foreground action that should find the camera quickly;
        // background reconnects stay on the power-saving balanced mode.
        val scanSettings = ScanSettings.Builder()
            .setScanMode(
                when (ScanPolicy.scanMode(isManualWake)) {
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
            scanController.start(listOf(filter), scanSettings, callback)
            // Keep scanning in cycles so a powered-off camera does not keep the radio
            // scanning continuously; each cycle re-scans until the camera shows up.
            reconnectScanTimeoutJob = scope.launch {
                delay(ScanPolicy.SCAN_TIMEOUT_MS)
                if (reconnectScanCallback !== callback) return@launch
                scanController.stop(callback)
                reconnectScanCallback = null
                val cycle = connection.onScanCycleEnded()
                if (cycle.action == ScanCycleAction.RESCAN_NOW) {
                    // Keep the user informed for the whole wake window, and rescan
                    // immediately instead of applying the battery-saving pause.
                    host.log(
                        context.getString(
                            R.string.log_manual_wake_scan_retry,
                            cycle.attempt
                        )
                    )
                } else if (ScanPolicy.shouldLogRetryMiss(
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
                            ScanPolicy.RETRY_DELAY_MS / 1000,
                            cycle.attempt
                        )
                    )
                }
                reconnectScanRetryJob = scope.launch {
                    delay(cycle.delayMs)
                    if ((host.currentState() is ConnectionState.Connecting ||
                            host.currentState() is ConnectionState.Sleeping) &&
                        savedCamera?.address == camera.address
                    ) {
                        startReconnectScan(camera)
                    }
                }
            }
        } catch (e: SecurityException) {
            host.updateState(ConnectionState.Error("Missing permission: ${e.message}"))
        } catch (e: Exception) {
            Log.w(TAG, "Reconnect scan start failed: ${e.message}", e)
            currentDevice = remoteDevice(camera.address)
            connectCurrentDevice()
        }
    }

    /** Tears down the session (BLE, scans, timers); the service keeps its own cleanup. */
    fun disconnect() {
        disconnectRequested = true
        updateWake(WakeIntent.NONE)
        disconnectReconnectJob?.cancel()
        disconnectReconnectJob = null
        if (autoExtractActive) {
            autoExtractActive = false
            autoExtractQueue.clear()
            settings.setFixedDeviceId(autoExtractOriginalFixedId)
            autoExtractOriginalFixedId = null
        }
        reconnectScanTimeoutJob?.cancel()
        reconnectScanRetryJob?.cancel()
        connection.reset()
        reconnectScanPausedLogged = false
        scanController.stop(reconnectScanCallback)
        reconnectScanCallback = null
        bonding.cancel()
        stopScan()
        _currentCameraName.value = null
        transport.disconnect()
        transport.close()
        currentDevice = null
        handshake.reset()
    }

    private fun remoteDevice(address: String): BluetoothDevice? =
        scanController.adapter?.getRemoteDevice(address)

    // -------------------------------------------------------------------------
    // BLE callbacks
    // -------------------------------------------------------------------------

    override fun onEvent(event: BleEvent) {
        scope.launch {
            when (event) {
                is BleEvent.Connected -> {
                    Log.d(TAG, "onEvent: Connected")
                    if (intent is ConnectIntent.Reconnect) {
                        connection.onConnected()
                        updateReconnectState()
                    } else {
                        host.updateState(ConnectionState.Discovering)
                    }
                }
                is BleEvent.ServicesDiscovered -> {
                    Log.d(TAG, "onEvent: ServicesDiscovered")
                    transport.prepare()
                }
                is BleEvent.SubscriptionsEnabled -> {
                    Log.d(TAG, "onEvent: SubscriptionsEnabled")
                    if (intent is ConnectIntent.Reconnect) {
                        connection.onSubscriptionsEnabled()
                        updateReconnectState()
                    } else {
                        host.updateState(ConnectionState.Pairing)
                    }
                    handshake.begin()
                }

                is BleEvent.MtuChanged -> {
                    Log.d(TAG, "onEvent: MtuChanged mtu=${event.mtu}")
                    host.log(context.getString(R.string.log_mtu_set, event.mtu))
                }
                is BleEvent.PairIndication -> {
                    Log.d(TAG, "onEvent: PairIndication ${event.data.size} bytes")
                    handshake.onPairIndication(event.data)
                }
                is BleEvent.Not1Notification -> {
                    Log.d(TAG, "onEvent: Not1Notification ${event.data.size} bytes")
                    handshake.onNot1Notification(event.data)
                }
                is BleEvent.WriteDone -> {
                    Log.d(TAG, "onEvent: WriteDone uuid=${event.uuid} status=${event.status}")
                    handleWriteDone(event.uuid, event.status)
                }
                is BleEvent.Disconnected -> {
                    Log.d(TAG, "onEvent: Disconnected")
                    if (bonding.isAwaitingBond) {
                        Log.d(TAG, "Disconnected while waiting for classic bond - keeping state")
                    } else if (reconnectScanCallback != null) {
                        Log.d(TAG, "Disconnected while reconnect scan in flight - keeping state")
                    } else {
                        if (intent is ConnectIntent.Reconnect) {
                            connection.onDisconnected()
                        }
                        host.updateState(ConnectionState.Error(context.getString(R.string.error_camera_disconnected)))
                        val camera = savedCamera
                        if (!disconnectRequested && camera != null && !autoExtractActive &&
                            disconnectReconnectJob?.isActive != true
                        ) {
                            scheduleReconnectAfterDisconnect(camera)
                        }
                    }
                    host.onSessionDisconnected()
                }
                is BleEvent.Error -> {
                    Log.e(TAG, "onEvent: Error ${event.message}")
                    if (bonding.isAwaitingBond) {
                        Log.d(TAG, "Ignoring BLE error while waiting for classic bond: ${event.message}")
                    } else {
                        val camera = savedCamera
                        val previous = host.currentState()
                        val wasEstablished = previous is ConnectionState.Ready ||
                            previous is ConnectionState.Busy
                        val canRetry = camera != null && !disconnectRequested &&
                            !autoExtractActive && intent is ConnectIntent.Reconnect
                        val action = if (intent is ConnectIntent.Reconnect) {
                            connection.onGattError(
                                status = gattStatusOf(event.message),
                                wasEstablished = wasEstablished && canRetry,
                                canAdoptBroadcastId =
                                    event.message.contains("Connection state change") && camera != null
                            )
                        } else {
                            ErrorAction.REPORT
                        }
                        when {
                            action == ErrorAction.ADOPT_BROADCAST_ID -> {
                                // The camera rejected the connection because it expects a
                                // different device ID (status 133, e.g. SnapBridge's). Rescan:
                                // the camera advertises the ID it expects, and we adopt it.
                                host.log(
                                    context.getString(
                                        R.string.log_connection_rejected_rescan,
                                        connection.retriesUsed
                                    )
                                )
                                camera?.let { startReconnectScan(it) }
                            }
                            action == ErrorAction.RECOVER_DEAD_LINK && canRetry -> {
                                // An established session died on an ordinary BLE error.
                                // Start the reconnect scan ourselves, since a half-dead
                                // link may never deliver a Disconnected event.
                                recoverFromDeadLink(camera!!)
                            }
                            action == ErrorAction.RETRY_NOW && canRetry -> {
                                // A user-initiated wake must not wait out the normal
                                // disconnect delay; spend its window connecting.
                                host.updateState(ConnectionState.Error(event.message))
                                host.log(context.getString(R.string.log_connection_dropped_waking))
                                if (reconnectScanCallback == null) startReconnectScan(camera!!)
                            }
                            action == ErrorAction.RETRY_AFTER_DELAY && canRetry -> {
                                // The camera drops the first link while waking from deep
                                // sleep or while going back to sleep; keep retrying.
                                host.updateState(ConnectionState.Error(event.message))
                                host.log(context.getString(R.string.log_connection_dropped_waking))
                                scheduleReconnectAfterDisconnect(camera!!)
                            }
                            else -> {
                                host.updateState(ConnectionState.Error(event.message))
                                host.log(context.getString(R.string.log_bluetooth_error, event.message))
                                if (event.message.contains("Connection state change")) {
                                    host.log(context.getString(R.string.log_cannot_connect_hint))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** Extracts the GATT status from a "Connection state change error: status=N" message. */
    private fun gattStatusOf(message: String): Int? =
        Regex("status=(\\d+)").find(message)?.groupValues?.get(1)?.toIntOrNull()

    private fun connectCurrentDevice() {
        val device = currentDevice ?: run {
            Log.w(TAG, "connectCurrentDevice: no current device")
            return
        }
        bonding.resetAttempt()
        scanController.stop(reconnectScanCallback)
        reconnectScanCallback = null
        handshake.resetStage1Attempts()
        Log.d(TAG, "connectCurrentDevice: ${device.address} (${device.name ?: "no name"}) bondState=${device.bondState}")
        host.updateState(ConnectionState.Connecting)
        transport.connect(device)
    }

    private fun handleWriteDone(uuid: java.util.UUID, status: Int) {
        Log.d(TAG, "handleWriteDone: uuid=$uuid status=$status")
        if (uuid != CameraBleManager.GEO_UUID) {
            handshake.onWriteDone(uuid, status)
            return
        }
        if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "Write failed on $uuid: status=$status")
            host.log(context.getString(R.string.log_write_failed, status))
            // A rejected GEO write on an established session means the link cannot
            // be trusted; recover now instead of waiting for the write timeout.
            val camera = savedCamera
            if (camera != null && !disconnectRequested && !autoExtractActive &&
                host.currentState() is ConnectionState.Busy
            ) {
                recoverFromDeadLink(camera)
            }
            return
        }
        // Only a Busy session can complete a GEO write; a late acknowledgement
        // arriving after a timeout-triggered recovery must not resurrect Ready.
        if (host.currentState() is ConnectionState.Busy) {
            connection.onWriteFinished()
            host.updateState(ConnectionState.Ready)
            host.log(context.getString(R.string.log_gps_write_success))
            host.onGeoWriteSuccess()
        }
    }

    private fun checkBondedAndFinish() {
        val bleDevice = currentDevice ?: return
        val classicBonded = bonding.hasClassicBond()
        Log.d(TAG, "checkBondedAndFinish: intent=$intent bleBondState=${bleDevice.bondState} classicBonded=$classicBonded")
        if (bleDevice.bondState == BluetoothDevice.BOND_BONDED || classicBonded) {
            onBonded()
            return
        }
        // The camera may already be paired with the OS under its classic Bluetooth
        // address (from SnapBridge or a previous session). The camera's classic name is
        // the controller name (e.g. "Android_MRR-W29_4909"), so match against it too.
        // Look it up in the bonded-device list before starting a fresh classic pairing.
        if (bonding.adoptExistingBond(bleDevice.name, savedCamera?.name, controllerName)) {
            onBonded()
            return
        }
        Log.d(TAG, "No bonded classic device found, running classic pairing")
        // The camera's classic Bluetooth address is usually different from its BLE address.
        // We start classic discovery during the handshake and disconnect the BLE GATT after
        // the handshake so the classic pairing/system dialog can proceed. When the classic
        // device bonds, we reconnect on the BLE address and complete the flow.
        bonding.beginBonding()
    }

    override fun onBonded() {
        bonding.onBonded()
        Log.d(TAG, "onBonded: intent=$intent")
        val device = currentDevice
        val stage1 = handshake.stage1
        if (device != null && stage1 != null) {
            val camera = PairedCamera(
                name = device.name ?: "Nikon",
                address = device.address,
                addressType = device.type,
                device = stage1.device,
                nonce = stage1.nonce,
                controllerName = controllerName
            )
            settings.saveCamera(camera)
            host.refreshSavedCameras()
            Log.d(TAG, "Saved paired camera: ${camera.name} [${camera.address}]")
        }
        // The wake (if any) has served its purpose; later drops follow the wake-in-sleep setting.
        updateWake(WakeIntent.NONE)
        if (intent is ConnectIntent.Reconnect) {
            connection.onReady()
        }
        host.updateState(ConnectionState.Ready)
        host.onSessionReady()
        host.log(context.getString(R.string.log_camera_ready))
    }

    @SuppressLint("MissingPermission")
    override fun reconnectAfterBonding() {
        val device = currentDevice ?: run {
            Log.w(TAG, "reconnectAfterBonding: no current device")
            return
        }
        val stage1 = handshake.stage1 ?: run {
            Log.w(TAG, "reconnectAfterBonding: no stage 1 data")
            return
        }
        Log.d(TAG, "reconnectAfterBonding: ${device.address} using saved stage 1 data")
        val newCamera = PairedCamera(
            name = device.name ?: "Nikon",
            address = device.address,
            addressType = device.type,
            device = stage1.device,
            nonce = stage1.nonce,
            controllerName = controllerName
        )
        // Preserve an in-flight manual wake; a new pairing has no wake to carry over.
        val wake = (intent as? ConnectIntent.Reconnect)?.wake ?: WakeIntent.NONE
        intent = ConnectIntent.Reconnect(newCamera, wake)
        updateSavedCamera(newCamera)
        settings.saveCamera(newCamera)
        host.refreshSavedCameras()
        connectCurrentDevice()
        bonding.markClassicBondComplete()
    }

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

        val saved = settings.loadSavedCameras()
        val isNew = saved.none { it.address == result.device.address }
        val hasManData = (record?.manufacturerSpecificData?.size() ?: 0) > 0

        if (hasManData) {
            val advertised = BleHelpers.extractAdvertisedDeviceId(record)
            if (advertised != null && advertised != lastAdvertisedDevice) {
                lastAdvertisedDevice = advertised
                Log.d(TAG, "[BLE SCAN] Camera $address advertises known device ID=0x%08X".format(advertised))
                if (intent is ConnectIntent.PairNew) {
                    host.log(context.getString(R.string.log_found_paired_camera_switch, advertised))
                }
            }
        }

        val discovered = DiscoveredCamera(result, isNew)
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

    private companion object {
        const val SNAPBRIDGE_PACKAGE = "com.nikon.snapbridge.cmru"
        const val RECONNECT_AFTER_DISCONNECT_DELAY_MS = 2_000L
    }
}
