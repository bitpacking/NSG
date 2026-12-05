package info.skyblond.nsp.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import info.skyblond.nsp.R
import info.skyblond.nsp.ble.BleEvent
import info.skyblond.nsp.ble.CameraBleManager
import info.skyblond.nsp.data.DiscoveredCamera
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.autoextract.AutoExtractFlow
import info.skyblond.nsp.service.connection.ConnectIntent
import info.skyblond.nsp.service.connection.ConnectionProjector
import info.skyblond.nsp.service.connection.ConnectionStateMachine
import info.skyblond.nsp.service.connection.DeepSleepAction
import info.skyblond.nsp.service.connection.ErrorAction
import info.skyblond.nsp.service.connection.IdentityRecoveryPolicy
import info.skyblond.nsp.service.connection.LinkUiState
import info.skyblond.nsp.service.connection.ScanCycle
import info.skyblond.nsp.service.connection.ScanCycleAction
import info.skyblond.nsp.service.connection.ScanMode
import info.skyblond.nsp.service.connection.ScanPolicy
import info.skyblond.nsp.service.connection.ScanUnavailableAction
import info.skyblond.nsp.service.connection.WakeIntent
import info.skyblond.nsp.service.pairing.ClassicBonding
import info.skyblond.nsp.service.pairing.NikonHandshake
import info.skyblond.nsp.service.pairing.PairingFlow
import info.skyblond.nsp.service.send.WakePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "ConnectionController"
private const val TIME_WRITE_TIMEOUT_MS = 10_000L
// ATT error codes 0x80-0x9F are application-defined; the camera returns 0x80
// when its clock differs too much from the timestamp in the GNSS payload.
private const val GATT_APP_ERROR = 0x80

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
) : CameraBleManager.BleListener, NikonHandshake.Host, ClassicBonding.Host, PairingFlow.Host,
    AutoExtractFlow.Host {

    /** Callbacks the session uses to poke the owning service. */
    interface Host {
        fun currentState(): ConnectionState
        fun updateState(state: ConnectionState)
        fun log(message: String)
        fun refreshSavedCameras()
        fun onSessionReady()
        fun onSessionDisconnected()
        fun onGeoWriteSuccess()

        /** The camera reported its battery level in percent. */
        fun onCameraBattery(percent: Int)

        /**
         * True when an automatic send is due (the auto-send interval has elapsed since
         * the last send). Used to decide whether to wake a sleeping camera for it.
         */
        fun isAutoSendDue(): Boolean
    }

    private val scanController = ScanController(context, scope)
    private val transport = BleTransport(context, this)
    private val handshake = NikonHandshake(context, scope, settings, this)
    private val bonding = ClassicBonding(context, scope, scanController, this)
    private val connection = ConnectionStateMachine()
    private val pairingFlow = PairingFlow(context, scope, settings, scanController, this)
    private val autoExtractFlow = AutoExtractFlow(context, scope, settings, scanController, this)

    private var currentDevice: BluetoothDevice? = null
    private var savedCamera: PairedCamera? = null
    private var controllerName: String = BleHelpers.DEFAULT_CONTROLLER_NAME
    private var intent: ConnectIntent = ConnectIntent.PairNew
    @Volatile
    private var reconnectScanLease: ScanLease? = null
    private var pendingScanCamera: PairedCamera? = null
    private var adapterStateJob: Job? = null
    private var reconnectScanRetryJob: Job? = null
    private var reconnectScanPausedLogged = false
    private var disconnectReconnectJob: Job? = null
    private var knockTimeoutJob: Job? = null
    private var disconnectRequested = false
    private var adoptedDeviceId: Long? = null
    private var lastAdvertisedDevice: Long? = null
    private var scanWindowSawCamera = false
    private var lastAutoWakeAttempt = 0L
    private var batteryReadRequested = false
    private var cameraInfoLogged = false
    private var linkReady = false
    private var identityRecoveryAttempted = false
    private var pendingTimeWrite: CompletableDeferred<Int>? = null

    val discoveredCameras: StateFlow<List<DiscoveredCamera>>
        get() = pairingFlow.discoveredCameras

    private val _currentCameraName = MutableStateFlow<String?>(null)
    val currentCameraName: StateFlow<String?> = _currentCameraName.asStateFlow()

    fun registerReceivers() {
        bonding.register()
        adapterStateJob = scope.launch {
            scanController.adapterStateChanges.filter { it }.collect {
                resumeScanAfterBluetoothEnabled()
            }
        }
    }

    fun dispose() {
        adapterStateJob?.cancel()
        adapterStateJob = null
        bonding.dispose()
        transport.close()
    }

    // -------------------------------------------------------------------------
    // Host callbacks for the handshake and bonding helpers
    // -------------------------------------------------------------------------

    override fun currentSavedCamera(): PairedCamera? = savedCamera

    override fun currentAdoptedDeviceId(): Long? = adoptedDeviceId

    override fun currentControllerName(): String = controllerName

    override fun isAutoExtracting(): Boolean = autoExtractFlow.isActive

    override fun currentReconnectRetryCount(): Int = connection.retriesUsed

    override fun bumpReconnectRetryCount(): Int = connection.bumpRetry()

    override fun linkBondState(): Int =
        currentDevice?.bondState ?: BluetoothDevice.BOND_NONE

    override fun writePair(bytes: ByteArray) = transport.writePair(bytes)

    override fun writeId(bytes: ByteArray) = transport.writeId(bytes)

    override fun isLinkConnected(): Boolean = transport.isConnected

    override fun isLinkReady(): Boolean = linkReady

    override fun reconnectLink() = connectCurrentDevice()

    /**
     * A rejected stage-1 identity during a reconnect usually means the camera's stored
     * SnapBridge identity changed, and the advertisement only reveals the device half.
     * Re-extract the full identity once from that advertisement instead of looping.
     */
    override fun onPairingIdentityRejected(): Boolean {
        val camera = savedCamera ?: return false
        val advertised = lastAdvertisedDevice ?: return false
        val shouldRecover = IdentityRecoveryPolicy.shouldReextract(
            isReconnect = intent is ConnectIntent.Reconnect,
            alreadyAttempted = identityRecoveryAttempted,
            extractionActive = autoExtractFlow.isActive,
            extractionAvailable = autoExtractFlow.canExtract()
        )
        if (!shouldRecover) return false
        identityRecoveryAttempted = true
        host.log(
            context.getString(R.string.log_fixed_identity_rejected_reextract, advertised)
        )
        autoExtractFlow.startFor(camera, advertised)
        return true
    }

    override fun updateState(state: ConnectionState) = host.updateState(state)

    override fun log(message: String) = host.log(message)

    override fun onAutoExtractAccepted() = autoExtractFlow.onAccepted()

    override fun onAutoExtractCandidateRejected() = autoExtractFlow.onRejected()

    override fun onHandshakeFinished() = checkBondedAndFinish()

    override fun currentState(): ConnectionState = host.currentState()

    override fun currentBleDevice(): BluetoothDevice? = currentDevice

    override fun isNewPairing(): Boolean = intent is ConnectIntent.PairNew

    override fun isHandshakeFinished(): Boolean = handshake.isFinished

    override fun disconnectBleForPairing() = transport.disconnect()

    // PairingFlow.Host

    override fun isPairingIntent(): Boolean = intent is ConnectIntent.PairNew

    override fun beginPairingSelection(cameraName: String?) {
        disconnectReconnectJob?.cancel()
        disconnectReconnectJob = null
        knockTimeoutJob?.cancel()
        knockTimeoutJob = null
        connection.onKnockDisconnected()
        disconnectRequested = false
        if (cameraName != null) _currentCameraName.value = cameraName
        intent = ConnectIntent.PairNew
        savedCamera = null
        adoptedDeviceId = null
        identityRecoveryAttempted = false
    }

    override fun resetConnectionRetries() = connection.resetRetries()

    override fun beginPairingConnection(
        device: BluetoothDevice?,
        adoptedDeviceId: Long?,
        controllerName: String
    ) {
        this.adoptedDeviceId = adoptedDeviceId
        if (adoptedDeviceId != null) {
            host.log(context.getString(R.string.log_paired_record_adopt, adoptedDeviceId))
        }
        currentDevice = device
        this.controllerName = controllerName
        connectCurrentDevice()
    }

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
            LinkUiState.SCANNING -> host.updateState(ConnectionState.Scanning)
            LinkUiState.WAKING -> host.updateState(ConnectionState.Waking)
            LinkUiState.PAUSED -> host.updateState(ConnectionState.Paused)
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

    fun startPairingScan() = pairingFlow.start()

    fun stopScan() = pairingFlow.stop()

    fun selectDiscoveredCamera(camera: DiscoveredCamera) = pairingFlow.select(camera)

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
     * Writes a TIME payload and waits for its GATT acknowledgement. The session stays
     * in Busy until the write completes, so a GEO write cannot overlap it.
     * Returns the GATT status, or null when the write was refused, timed out, or
     * another calibration is already pending.
     */
    suspend fun writeTime(payload: ByteArray): Int? {
        if (pendingTimeWrite != null) return null
        if (host.currentState() !is ConnectionState.Ready) return null
        val deferred = CompletableDeferred<Int>()
        pendingTimeWrite = deferred
        if (!transport.writeTime(payload)) {
            pendingTimeWrite = null
            return null
        }
        connection.onWriteStarted()
        updateReconnectState()
        val status = withTimeoutOrNull(TIME_WRITE_TIMEOUT_MS) { deferred.await() }
        if (status == null) {
            pendingTimeWrite = null
            if (host.currentState() is ConnectionState.Busy) {
                connection.onWriteFinished()
                updateReconnectState()
            }
        }
        return status
    }

    /**
     * Reads the camera battery once per link, after the handshake authenticated this
     * controller and no other GATT operation is in flight. Repeated calls are no-ops.
     */
    fun readBattery() {
        if (batteryReadRequested) return
        if (!transport.isConnected) return
        batteryReadRequested = true
        transport.readBattery()
        // Diagnostic only: read the camera name/serial/firmware/model once per service,
        // so a reconnect does not repeat the same identity lines.
        if (!cameraInfoLogged) {
            cameraInfoLogged = true
            transport.readCameraInfo()
        }
    }

    /** Diagnostic read result: prints the known camera identity fields. */
    private fun logCameraInfo(uuid: java.util.UUID, value: ByteArray) {
        val res = when (uuid) {
            CameraBleManager.CAMERA_SERIAL_UUID -> R.string.log_camera_serial
            CameraBleManager.CAMERA_NAME_UUID -> R.string.log_camera_name
            CameraBleManager.DIS_FW_REV_UUID -> R.string.log_camera_fw_version
            CameraBleManager.DIS_MODEL_UUID -> R.string.log_camera_model
            else -> return
        }
        host.log(context.getString(res, readableValue(value)))
    }

    /** Printable bytes as ASCII without trailing NUL padding; anything else as hex. */
    private fun readableValue(value: ByteArray): String {
        val end = value.indexOfLast { it != 0.toByte() } + 1
        val trimmed = value.copyOfRange(0, end)
        if (trimmed.isEmpty()) return "(empty)"
        return if (trimmed.all { it.toInt() in 0x20..0x7E }) {
            trimmed.toString(Charsets.US_ASCII)
        } else {
            trimmed.toHex()
        }
    }

    /**
     * Called by the service when a GEO write is not acknowledged in time. A silent
     * write is treated as a dead link: without this, the service would flip back to
     * Ready and keep retrying on a link that never reports Disconnected.
     * Returns false when there is nothing to recover (user disconnect, auto-extract,
     * or no saved camera), letting the caller fall back to Ready.
     */
    fun handleGeoWriteTimeout(): Boolean {
        if (disconnectRequested || autoExtractFlow.isActive) return false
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
        val midHandshake = current is ConnectionState.Waking ||
            current is ConnectionState.Connecting ||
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
            knockTimeoutJob?.cancel()
            knockTimeoutJob = null
            disconnectRequested = false
            identityRecoveryAttempted = false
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
            knockTimeoutJob?.cancel()
            knockTimeoutJob = null
            disconnectRequested = false
            identityRecoveryAttempted = false
            _currentCameraName.value = camera.name
            updateSavedCamera(camera)
            adoptedDeviceId = null
            reconnectScanPausedLogged = false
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

    /** Starts SnapBridge device ID recovery for the given camera. */
    fun startAutoExtract(camera: PairedCamera) = autoExtractFlow.start(camera)

    override fun startAutoExtractFor(camera: PairedCamera, advertisedDevice: Long) =
        autoExtractFlow.startFor(camera, advertisedDevice)

    // AutoExtractFlow.Host

    override fun beginAutoExtractFor(camera: PairedCamera) {
        _currentCameraName.value = camera.name
        intent = ConnectIntent.AutoExtract(camera)
    }

    override fun connectAutoExtractCandidate(camera: PairedCamera) {
        val wake = (intent as? ConnectIntent.Reconnect)?.wake ?: WakeIntent.NONE
        intent = ConnectIntent.Reconnect(camera, wake)
        updateSavedCamera(camera)
        adoptedDeviceId = null
        controllerName = settings.spoofControllerName() ?: BleHelpers.DEFAULT_CONTROLLER_NAME
        currentDevice = remoteDevice(camera.address)
        connectCurrentDevice()
    }

    override fun stopReconnectScan() {
        knockTimeoutJob?.cancel()
        knockTimeoutJob = null
        releaseReconnectScan()
        // Another flow now owns the scanner; a Bluetooth-enable event must not
        // resume this reconnect afterwards.
        pendingScanCamera = null
    }

    /**
     * Stops the reconnect scan and its pending retry. Passing [callback] stops by
     * identity, which also covers a result delivered during startScan before the
     * returned lease has been stored.
     */
    private fun releaseReconnectScan(callback: ScanCallback? = null) {
        if (callback != null) scanController.stop(callback)
        reconnectScanLease?.release()
        reconnectScanLease = null
        reconnectScanRetryJob?.cancel()
        reconnectScanRetryJob = null
    }

    /** Wake a sleeping camera only when policy allows it and the last attempt is past the throttle. */
    private fun autoWakeAllowed(): Boolean =
        WakePolicy.shouldWakeAutomatically(
            wakeInDeepSleep = settings.wakeInDeepSleep(),
            autoSendDue = host.isAutoSendDue(),
            nowMillis = System.currentTimeMillis(),
            lastAutoWakeMillis = lastAutoWakeAttempt
        )

    /** True when a pending wake authorises connecting without an advertisement. */
    private fun isWakeAuthorized(): Boolean =
        isManualWake || connection.wakeInProgress || autoWakeAllowed()

    /** True while the session is waiting on camera advertisements instead of a live link. */
    private fun isWaitingForCamera(): Boolean {
        val state = host.currentState()
        return state is ConnectionState.Scanning ||
            state is ConnectionState.Paused ||
            state is ConnectionState.Sleeping
    }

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
        releaseReconnectScan()
        reconnectScanRetryJob = scope.launch {
            delay(ScanPolicy.BATTERY_RECHECK_MS)
            if (isWaitingForCamera() && savedCamera?.address == camera.address) {
                startReconnectScan(camera)
            }
        }
    }

    /**
     * Logs a finished scan cycle when the user should hear about it, then schedules
     * the next one. A manual wake rescans immediately; background scans wait out the
     * pause the state machine computed.
     */
    private fun scheduleScanRetry(camera: PairedCamera, cycle: ScanCycle) {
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
                    ((cycle.delayMs + 500) / 1000).toInt(),
                    cycle.attempt
                )
            )
        }
        reconnectScanRetryJob?.cancel()
        reconnectScanRetryJob = scope.launch {
            delay(cycle.delayMs)
            if (isWaitingForCamera() && savedCamera?.address == camera.address) {
                startReconnectScan(camera)
            }
        }
    }

    /**
     * Handles a scan cycle that could not start or run. Connecting blind is only safe
     * when a wake is already authorised; otherwise the camera may be asleep and the
     * connection itself would wake it, so retry the scan instead.
     */
    private fun handleScanUnavailable(camera: PairedCamera) {
        releaseReconnectScan()
        if (connection.onScanUnavailable(isWakeAuthorized()) == ScanUnavailableAction.FALLBACK_CONNECT) {
            if (!isManualWake && connection.knockAttempts <= 1) {
                lastAutoWakeAttempt = System.currentTimeMillis()
            }
            currentDevice = remoteDevice(camera.address)
            connectCurrentDevice()
            return
        }
        scheduleScanRetry(camera, connection.onScanCycleEnded(sawCameraInWindow = false))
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
        linkReady = false
        transport.disconnect()
        transport.close()
        currentDevice = null
        handshake.reset()
        connection.onDeadLink()
        host.updateState(ConnectionState.Error(context.getString(R.string.error_camera_disconnected)))
        host.onSessionDisconnected()
        scheduleReconnectAfterDisconnect(camera)
    }

    /**
     * Starts the reconnect scan that was waiting for the adapter. Only a scan that
     * found Bluetooth off is resumed; other sessions are left untouched.
     */
    private fun resumeScanAfterBluetoothEnabled() {
        val waiting = pendingScanCamera ?: return
        pendingScanCamera = null
        if (disconnectRequested) return
        val camera = savedCamera?.takeIf { it.address == waiting.address } ?: return
        Log.d(TAG, "Bluetooth enabled; resuming the reconnect scan for ${camera.name}")
        host.log(context.getString(R.string.log_bluetooth_enabled_rescan))
        startReconnectScan(camera)
    }

    @SuppressLint("MissingPermission")
    private fun startReconnectScan(camera: PairedCamera) {
        // Only a reconnect may run this scan. Auto-extraction also connects through
        // the reconnect intent, but its candidate loop owns the scanner and must not
        // have an ordinary reconnect cycle interleaved.
        if (intent !is ConnectIntent.Reconnect || autoExtractFlow.isActive) return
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
            if (!scanController.isEnabled) {
                // A GATT connect cannot succeed while the adapter is off. Wait for
                // the adapterStateChanges flow to resume this scan.
                pendingScanCamera = camera
                Log.w(TAG, "Bluetooth is off; waiting for it to be enabled")
                host.log(context.getString(R.string.log_waiting_for_bluetooth))
                host.updateState(ConnectionState.Error(context.getString(R.string.error_bluetooth_disabled)))
                return
            }
            Log.e(TAG, "BluetoothLeScanner is null, cannot start reconnect scan")
            handleScanUnavailable(camera)
            return
        }
        pendingScanCamera = null
        // Keep showing "sleeping" while the camera stays asleep instead of flickering
        // to "connecting" on every scan cycle.
        connection.onScanStarted()
        updateReconnectState()
        if (connection.scanningAttempt == 0) {
            host.log(context.getString(R.string.log_scanning_saved_camera))
        }
        releaseReconnectScan()

        lastAdvertisedDevice = null
        scanWindowSawCamera = false
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                // A result delivered while this callback no longer owns the scanner
                // belongs to a session that has already moved on.
                if (!scanController.isActive(this)) return
                result ?: return

                // Check name, we've already filtered for the manufacturer so if it doesn't match this is not our camera
                val name = result.device.name
                if (name != camera.name) {
                    Log.d(TAG, "Reconnect scan (other): ${result.device.address} name=$name rssi=${result.rssi}")
                    return
                }

                scanWindowSawCamera = true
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
                // wakes on its own. A quick-wake camera is woken by a plain connection;
                // the others need a brief knock connection and a rescan. Once a knock
                // sequence started it runs to completion regardless of the throttle.
                var knock = false
                if (advertisement != null && advertisement.deepSleep) {
                    val allowWake = isWakeAuthorized()
                    when (connection.onDeepSleep(allowWake, advertisement.quickWakeUp)) {
                        DeepSleepAction.STAY_SLEEPING -> {
                            if (host.currentState() !is ConnectionState.Sleeping) {
                                host.log(context.getString(R.string.log_camera_deep_sleep))
                                updateReconnectState()
                            }
                            return
                        }
                        DeepSleepAction.GIVE_UP -> {
                            releaseReconnectScan(this)
                            // The camera ignored every knock; stop hammering it and
                            // fall back to the normal wake-in-sleep policy.
                            updateWake(WakeIntent.NONE)
                            host.updateState(
                                ConnectionState.Error(
                                    context.getString(
                                        R.string.log_camera_wake_failed,
                                        ConnectionStateMachine.MAX_KNOCK_ATTEMPTS
                                    )
                                )
                            )
                            reconnectScanRetryJob = scope.launch {
                                delay(ScanPolicy.RETRY_DELAY_MS)
                                if (!disconnectRequested &&
                                    savedCamera?.address == camera.address &&
                                    host.currentState() is ConnectionState.Error
                                ) {
                                    startReconnectScan(camera)
                                }
                            }
                            return
                        }
                        DeepSleepAction.KNOCK -> {
                            knock = true
                            Log.d(TAG, "Knocking on deep-sleep camera (attempt ${connection.knockAttempts})")
                            host.log(
                                context.getString(
                                    R.string.log_camera_wake_knock,
                                    connection.knockAttempts,
                                    ConnectionStateMachine.MAX_KNOCK_ATTEMPTS
                                )
                            )
                        }
                        DeepSleepAction.CONNECT -> {
                            host.log(context.getString(R.string.log_camera_quick_wake))
                        }
                    }
                    if (!isManualWake && connection.knockAttempts <= 1) {
                        lastAutoWakeAttempt = System.currentTimeMillis()
                    }
                }

                if (!knock) {
                    connection.onFound(wakeProbe = advertisement?.deepSleep == true)
                }
                Log.d(TAG, "Reconnect scan found current BLE address: ${result.device.address} (saved was ${camera.address})")
                releaseReconnectScan(this)
                // Update the persisted address so next time we can try directly first.
                val updated = (savedCamera ?: camera).copy(address = result.device.address)
                settings.saveCamera(updated)
                host.refreshSavedCameras()
                updateSavedCamera(updated)
                currentDevice = result.device
                if (knock) {
                    beginKnockConnection()
                } else {
                    connectCurrentDevice()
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
            // Scanning runs in cycles so a powered-off camera does not keep the radio
            // scanning continuously; each cycle re-scans until the camera shows up.
            // The lease timeout fires only while this scan still owns the scanner.
            reconnectScanLease = scanController.start(
                filters = listOf(filter),
                settings = scanSettings,
                callback = callback,
                timeoutMs = ScanPolicy.SCAN_TIMEOUT_MS,
                onTimeout = {
                    reconnectScanLease = null
                    scheduleScanRetry(
                        camera,
                        connection.onScanCycleEnded(sawCameraInWindow = scanWindowSawCamera)
                    )
                },
            )
        } catch (e: SecurityException) {
            host.updateState(ConnectionState.Error(context.getString(R.string.error_missing_bt_permission)))
        } catch (e: Exception) {
            Log.w(TAG, "Reconnect scan start failed: ${e.message}", e)
            handleScanUnavailable(camera)
        }
    }

    /** Tears down the session (BLE, scans, timers); the service keeps its own cleanup. */
    fun disconnect() {
        disconnectRequested = true
        updateWake(WakeIntent.NONE)
        disconnectReconnectJob?.cancel()
        disconnectReconnectJob = null
        knockTimeoutJob?.cancel()
        knockTimeoutJob = null
        autoExtractFlow.cancel()
        releaseReconnectScan()
        connection.reset()
        reconnectScanPausedLogged = false
        pendingScanCamera = null
        bonding.cancel()
        pairingFlow.dispose()
        _currentCameraName.value = null
        transport.disconnect()
        transport.close()
        currentDevice = null
        linkReady = false
        identityRecoveryAttempted = false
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
                    linkReady = true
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
                    if (isNewPairing()) host.log(context.getString(R.string.log_mtu_set, event.mtu))
                }
                is BleEvent.BatteryLevel -> {
                    Log.d(TAG, "onEvent: BatteryLevel ${event.percent}%")
                    host.log(context.getString(R.string.log_battery_level, event.percent))
                    host.onCameraBattery(event.percent)
                }
                is BleEvent.CharacteristicValue -> {
                    Log.d(
                        TAG,
                        "onEvent: CharacteristicValue ${event.uuid} (${event.value.size} bytes)"
                    )
                    logCameraInfo(event.uuid, event.value)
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
                    linkReady = false
                    if (bonding.isAwaitingBond) {
                        Log.d(TAG, "Disconnected while waiting for classic bond - keeping state")
                    } else if (hasManagedScan()) {
                        Log.d(TAG, "Disconnected while a managed scan is in flight - keeping state")
                    } else if (connection.isKnocking) {
                        // The wake link was dropped on purpose; rescan shortly so the
                        // camera advertises its fresh address and new sleep state.
                        Log.d(TAG, "Knock link closed; rescanning to complete the wake")
                        transport.close()
                        currentDevice = null
                        connection.onKnockDisconnected()
                        scheduleKnockRescan()
                    } else {
                        if (intent is ConnectIntent.Reconnect) {
                            connection.onDisconnected()
                        }
                        host.updateState(ConnectionState.Error(context.getString(R.string.error_camera_disconnected)))
                        val camera = savedCamera
                        if (!disconnectRequested && camera != null && !autoExtractFlow.isActive &&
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
                    } else if (connection.isKnocking) {
                        // A knock link is expected to be dropped by the camera; the
                        // disconnect path decides what happens next.
                        Log.d(TAG, "Ignoring BLE error during a wake knock: ${event.message}")
                    } else {
                        val camera = savedCamera
                        val previous = host.currentState()
                        val wasEstablished = previous is ConnectionState.Ready ||
                            previous is ConnectionState.Busy
                        val canRetry = camera != null && !disconnectRequested &&
                            !autoExtractFlow.isActive && intent is ConnectIntent.Reconnect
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
                                host.updateState(
                                    ConnectionState.Error(context.getString(R.string.error_ble_generic, event.message))
                                )
                                host.log(context.getString(R.string.log_connection_dropped_waking))
                                if (reconnectScanLease?.isActive != true) startReconnectScan(camera!!)
                            }
                            action == ErrorAction.RETRY_AFTER_DELAY && canRetry -> {
                                // The camera drops the first link while waking from deep
                                // sleep or while going back to sleep; keep retrying.
                                host.updateState(
                                    ConnectionState.Error(context.getString(R.string.error_ble_generic, event.message))
                                )
                                host.log(context.getString(R.string.log_connection_dropped_waking))
                                scheduleReconnectAfterDisconnect(camera!!)
                            }
                            else -> {
                                host.updateState(
                                    ConnectionState.Error(context.getString(R.string.error_ble_generic, event.message))
                                )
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

    private fun connectCurrentDevice(knock: Boolean = false) {
        val device = currentDevice ?: run {
            Log.w(TAG, "connectCurrentDevice: no current device")
            return
        }
        batteryReadRequested = false
        linkReady = false
        bonding.resetAttempt()
        releaseReconnectScan()
        handshake.resetStage1Attempts()
        if (!knock) {
            knockTimeoutJob?.cancel()
            knockTimeoutJob = null
            // Any wake knock is obsolete once a real connection is opened; a late
            // drop event must not be mistaken for a knock ending.
            connection.onKnockDisconnected()
        }
        Log.d(TAG, "connectCurrentDevice: ${device.address} (${device.name ?: "no name"}) bondState=${device.bondState} knock=$knock")
        host.updateState(ConnectionState.Connecting)
        transport.connect(device, knock)
    }

    /**
     * Opens the short wake link and arms a timeout: some cameras answer a knock with
     * an error instead of a Disconnected event, and the loop must not stall then.
     */
    private fun beginKnockConnection() {
        connectCurrentDevice(knock = true)
        knockTimeoutJob?.cancel()
        knockTimeoutJob = scope.launch {
            delay(KNOCK_TIMEOUT_MS)
            if (!connection.isKnocking || intent !is ConnectIntent.Reconnect) return@launch
            Log.w(TAG, "Knock link did not close in time; rescanning")
            transport.close()
            currentDevice = null
            connection.onKnockDisconnected()
            scheduleKnockRescan()
        }
    }

    /** Rescans a short moment after a knock so the camera can advertise its new state. */
    private fun scheduleKnockRescan() {
        knockTimeoutJob?.cancel()
        knockTimeoutJob = null
        val camera = savedCamera ?: return
        disconnectReconnectJob?.cancel()
        disconnectReconnectJob = scope.launch {
            delay(KNOCK_RESCAN_DELAY_MS)
            if (disconnectRequested) return@launch
            if (intent !is ConnectIntent.Reconnect) return@launch
            if (savedCamera?.address != camera.address) return@launch
            startReconnectScan(camera)
        }
    }

    private fun handleWriteDone(uuid: java.util.UUID, status: Int) {
        Log.d(TAG, "handleWriteDone: uuid=$uuid status=$status")
        if (uuid == CameraBleManager.TIME_UUID) {
            val pending = pendingTimeWrite
            pendingTimeWrite = null
            if (host.currentState() is ConnectionState.Busy) {
                connection.onWriteFinished()
                updateReconnectState()
            }
            pending?.complete(status)
            return
        }
        if (uuid != CameraBleManager.GEO_UUID) {
            handshake.onWriteDone(uuid, status)
            return
        }
        if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "Write failed on $uuid: status=$status")
            val messageRes = if (status == GATT_APP_ERROR) {
                R.string.log_geo_write_rejected_clock
            } else {
                R.string.log_geo_write_rejected
            }
            host.log(context.getString(messageRes, status))
            // A rejected GEO write on an established session means the link cannot
            // be trusted; recover now instead of waiting for the write timeout.
            val camera = savedCamera
            if (camera != null && !disconnectRequested && !autoExtractFlow.isActive &&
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
            if (isNewPairing()) {
                host.log(context.getString(R.string.log_camera_saved, camera.name))
            }
        }
        identityRecoveryAttempted = false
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
        val wasNewPairing = intent is ConnectIntent.PairNew
        val wake = (intent as? ConnectIntent.Reconnect)?.wake ?: WakeIntent.NONE
        intent = ConnectIntent.Reconnect(newCamera, wake)
        updateSavedCamera(newCamera)
        settings.saveCamera(newCamera)
        host.refreshSavedCameras()
        if (wasNewPairing) host.log(context.getString(R.string.log_camera_saved, newCamera.name))
        connectCurrentDevice()
        bonding.markClassicBondComplete()
    }

    /** True while a managed scan (reconnect or auto-extract) holds the shared scanner. */
    private fun hasManagedScan(): Boolean =
        reconnectScanLease?.isActive == true || autoExtractFlow.isScanning

    private companion object {
        const val RECONNECT_AFTER_DISCONNECT_DELAY_MS = 2_000L
        const val KNOCK_TIMEOUT_MS = 2_000L
        const val KNOCK_RESCAN_DELAY_MS = 1_000L
    }
}
