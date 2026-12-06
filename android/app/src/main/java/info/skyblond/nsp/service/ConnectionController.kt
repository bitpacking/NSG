package info.skyblond.nsp.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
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
import info.skyblond.nsp.service.connection.ConnectionSession
import info.skyblond.nsp.service.connection.ConnectionState
import info.skyblond.nsp.service.connection.ConnectionStateMachine
import info.skyblond.nsp.service.connection.DeepSleepAction
import info.skyblond.nsp.service.connection.ErrorAction
import info.skyblond.nsp.service.connection.IdentityRecoveryPolicy
import info.skyblond.nsp.service.connection.ScanCycle
import info.skyblond.nsp.service.connection.ScanUnavailableAction
import info.skyblond.nsp.service.connection.WakeIntent
import info.skyblond.nsp.service.pairing.ClassicBonding
import info.skyblond.nsp.service.pairing.NikonHandshake
import info.skyblond.nsp.service.pairing.PairingFlow
import info.skyblond.nsp.service.reconnect.CameraSeenAction
import info.skyblond.nsp.service.reconnect.ReconnectScanFlow
import info.skyblond.nsp.service.send.WakePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    AutoExtractFlow.Host, ReconnectScanFlow.Host {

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
         * True when an automatic send is due. [graceMs] lets a sleeping camera be woken
         * shortly before the interval elapses so its link is ready in time; the actual
         * send still uses the strict due check.
         */
        fun isAutoSendDue(graceMs: Long): Boolean

        /**
         * True inside the lead window before the next automatic send. The reconnect
         * scan then listens continuously instead of pausing between windows.
         */
        fun isAutoSendApproaching(): Boolean
    }

    private val scanController = ScanController(context, scope)
    private val session = ConnectionSession(
        onStateChanged = { host.updateState(it) },
        initialControllerName = BleHelpers.DEFAULT_CONTROLLER_NAME,
    )
    private val transport = BleTransport(context, this)
    private val handshake = NikonHandshake(context, scope, settings, this)
    private val bonding = ClassicBonding(context, scope, scanController, this)
    private val pairingFlow = PairingFlow(context, scope, settings, scanController, this)
    private val autoExtractFlow = AutoExtractFlow(context, scope, settings, scanController, this)
    private val reconnectScanFlow = ReconnectScanFlow(context, scope, scanController, settings, this)

    private var currentDevice: BluetoothDevice? = null
    private var knockTimeoutJob: Job? = null
    private var batteryReadRequested = false
    private var cameraInfoLogged = false
    private var linkReady = false
    private var pendingTimeWrite: CompletableDeferred<Int?>? = null

    val discoveredCameras: StateFlow<List<DiscoveredCamera>>
        get() = pairingFlow.discoveredCameras

    private val _currentCameraName = MutableStateFlow<String?>(null)
    val currentCameraName: StateFlow<String?> = _currentCameraName.asStateFlow()

    fun registerReceivers() {
        bonding.register()
    }

    fun dispose() {
        autoExtractFlow.cancel()
        pairingFlow.dispose()
        reconnectScanFlow.dispose()
        bonding.dispose()
        transport.close()
    }

    // -------------------------------------------------------------------------
    // Host callbacks for the handshake and bonding helpers
    // -------------------------------------------------------------------------

    override fun currentSavedCamera(): PairedCamera? = session.savedCamera

    override fun currentAdoptedDeviceId(): Long? = session.adoptedDeviceId

    override fun currentControllerName(): String = session.controllerName

    // Derived from the session intent rather than the shared flow: a PairNew link must
    // not be mistaken for a candidate test just because an extraction is still winding down.
    override fun isAutoExtracting(): Boolean = session.intent is ConnectIntent.AutoExtract

    override fun currentReconnectRetryCount(): Int = session.retriesUsed

    override fun bumpReconnectRetryCount(): Int = session.bumpRetry()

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
        val camera = session.savedCamera ?: return false
        val advertised = session.lastAdvertisedDevice ?: return false
        val shouldRecover = IdentityRecoveryPolicy.shouldReextract(
            isReconnect = session.intent is ConnectIntent.Reconnect,
            alreadyAttempted = session.identityRecoveryAttempted,
            extractionActive = autoExtractFlow.isActive,
            extractionAvailable = autoExtractFlow.canExtract()
        )
        if (!shouldRecover) return false
        session.beginIdentityRecovery()
        host.log(
            context.getString(R.string.log_fixed_identity_rejected_reextract, advertised)
        )
        autoExtractFlow.startFor(camera, advertised)
        return true
    }

    override fun onScanError(reason: String) = session.showError(reason)

    override fun onPairingScanStarted() = session.pairingScanStarted()

    override fun onPairingScanEnded(): Boolean = session.pairingScanEnded()

    override fun onPairingScanFailed(reason: String) = session.pairingScanFailed(reason)

    override fun onAutoExtractScanStarted() = session.autoExtractScanStarted()

    override fun onAutoExtractScanEnded() = session.autoExtractScanEnded()

    override fun onAutoExtractScanFailed(reason: String) = session.autoExtractFailed(reason)

    override fun onBondingStarted() = session.bondingStarted()

    override fun onBondingFailed(reason: String) = session.bondingFailed(reason)

    override fun onHandshakeFailed(reason: String) = session.handshakeFailed(reason)

    override fun log(message: String) = host.log(message)

    override fun onAutoExtractAccepted() = autoExtractFlow.onAccepted()

    override fun onAutoExtractCandidateRejected() = autoExtractFlow.onRejected()

    // ReconnectScanFlow.Host

    override fun isScanAllowed(): Boolean =
        session.intent is ConnectIntent.Reconnect && !autoExtractFlow.isActive &&
            !session.disconnectRequested

    override fun isCurrentCamera(camera: PairedCamera): Boolean =
        session.savedCamera?.address == camera.address

    override fun isManualWakeRequested(): Boolean = session.isManualWake

    override fun onScanStarted() {
        session.onScanStarted()
        if (session.scanningAttempt == 0) {
            host.log(context.getString(R.string.log_scanning_saved_camera))
        }
    }

    override fun onBatteryPaused() = session.onBatteryPaused()

    override fun onScanCycleEnded(camera: PairedCamera, sawCameraInWindow: Boolean): ScanCycle {
        val cycle = session.onScanCycleEnded(sawCameraInWindow)
        // With wake-in-sleep on, listen without the pause shortly before an
        // automatic send is due so the sparse advertisement closest to the due
        // time is not missed. A manual wake already rescans immediately, and an
        // already-due send keeps the normal cycle so a silent camera does not
        // keep the radio scanning at full duty.
        return if (settings.wakeInDeepSleep() && host.isAutoSendApproaching()) {
            cycle.copy(delayMs = 0L)
        } else {
            cycle
        }
    }

    override fun onScanUnavailable(camera: PairedCamera): ScanCycle? {
        if (session.onScanUnavailable(isWakeAuthorized()) == ScanUnavailableAction.FALLBACK_CONNECT) {
            session.noteAutoWakeAttempt()
            currentDevice = remoteDevice(camera.address)
            connectCurrentDevice()
            return null
        }
        return session.onScanCycleEnded(sawCameraInWindow = false)
    }

    override fun onCameraSeen(
        camera: PairedCamera,
        result: ScanResult,
        advertisement: NikonAdvertisement?,
    ): CameraSeenAction {
        val advertised = advertisement?.deviceId
        if (advertised != null) {
            // The camera advertises the device ID it expects when a pairing record
            // exists. Adopting it makes the camera treat this app as that device,
            // so switching between SnapBridge and this app needs no record deletion.
            if (session.noteAdvertisedDevice(advertised)) {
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
                session.updateSavedCamera(adopted)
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
            val wasSleeping = session.state is ConnectionState.Sleeping
            when (session.onDeepSleep(isWakeAuthorized(), advertisement.quickWakeUp)) {
                DeepSleepAction.STAY_SLEEPING -> {
                    if (!wasSleeping) {
                        host.log(
                            context.getString(
                                if (settings.wakeInDeepSleep()) {
                                    R.string.log_camera_sleep_waiting
                                } else {
                                    R.string.log_camera_deep_sleep
                                }
                            )
                        )
                    }
                    return CameraSeenAction.KEEP_SCANNING
                }
                DeepSleepAction.GIVE_UP -> {
                    // The camera ignored every knock; stop hammering it and
                    // fall back to the normal wake-in-sleep policy.
                    session.updateWake(WakeIntent.NONE)
                    session.showError(
                        context.getString(
                            R.string.log_camera_wake_failed,
                            ConnectionStateMachine.MAX_KNOCK_ATTEMPTS
                        )
                    )
                    return CameraSeenAction.RETRY_WAKE
                }
                DeepSleepAction.KNOCK -> {
                    knock = true
                    Log.d(TAG, "Knocking on deep-sleep camera (attempt ${session.knockAttempts})")
                    host.log(
                        context.getString(
                            R.string.log_camera_wake_knock,
                            session.knockAttempts,
                            ConnectionStateMachine.MAX_KNOCK_ATTEMPTS
                        )
                    )
                }
                DeepSleepAction.CONNECT -> {
                    host.log(context.getString(R.string.log_camera_quick_wake))
                }
            }
            session.noteAutoWakeAttempt()
        }

        if (!knock) {
            session.onFound(wakeProbe = advertisement?.deepSleep == true)
        }
        Log.d(TAG, "Reconnect scan found current BLE address: ${result.device.address} (saved was ${camera.address})")
        // Update the persisted address so next time we can try directly first.
        val updated = (session.savedCamera ?: camera).copy(address = result.device.address)
        settings.saveCamera(updated)
        host.refreshSavedCameras()
        session.updateSavedCamera(updated)
        currentDevice = result.device
        if (knock) {
            beginKnockConnection()
        } else {
            connectCurrentDevice()
        }
        return CameraSeenAction.CONNECT
    }

    override fun onHandshakeFinished() = checkBondedAndFinish()

    override fun currentState(): ConnectionState = session.state

    override fun currentBleDevice(): BluetoothDevice? = currentDevice

    override fun isNewPairing(): Boolean = session.intent is ConnectIntent.PairNew

    override fun isHandshakeFinished(): Boolean = handshake.isFinished

    override fun disconnectBleForPairing() = transport.disconnect()

    // PairingFlow.Host

    override fun isPairingIntent(): Boolean = session.intent is ConnectIntent.PairNew

    override fun beginPairingSelection(cameraName: String?) {
        // Pairing takes over the session and the shared scanner; a background identity
        // recovery must not keep testing candidates into the new pairing link.
        autoExtractFlow.cancel()
        stopReconnectScan()
        session.onKnockDisconnected()
        if (cameraName != null) _currentCameraName.value = cameraName
        session.beginPairing()
    }

    override fun resetConnectionRetries() = session.resetRetries()

    override fun beginPairingConnection(
        device: BluetoothDevice?,
        adoptedDeviceId: Long?,
        controllerName: String
    ) {
        if (adoptedDeviceId != null) {
            host.log(context.getString(R.string.log_paired_record_adopt, adoptedDeviceId))
        }
        currentDevice = device
        session.beginPairingConnection(adoptedDeviceId, controllerName)
        connectCurrentDevice()
    }

    /** A saved camera's recorded name wins; otherwise the configured or default spoof name. */
    private fun preferredControllerName(camera: PairedCamera? = null): String =
        camera?.controllerName?.takeIf { it.isNotBlank() }
            ?: settings.spoofControllerName()
            ?: BleHelpers.DEFAULT_CONTROLLER_NAME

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
        if (queued) session.onWriteStarted()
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
        if (session.state !is ConnectionState.Ready) return null
        val deferred = CompletableDeferred<Int?>()
        pendingTimeWrite = deferred
        if (!transport.writeTime(payload)) {
            pendingTimeWrite = null
            return null
        }
        session.onWriteStarted()
        val status = withTimeoutOrNull(TIME_WRITE_TIMEOUT_MS) { deferred.await() }
        if (status == null) {
            pendingTimeWrite = null
            if (session.state is ConnectionState.Busy) {
                session.onWriteFinished()
            }
        }
        return status
    }

    /** Resolves an in-flight time-write wait when the link can no longer answer. */
    private fun clearPendingTimeWrite() {
        pendingTimeWrite?.complete(null)
        pendingTimeWrite = null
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
     * Ready and keep retrying on a link that never reports Disconnected. When there
     * is nothing to recover (user disconnect, auto-extract, or no saved camera), the
     * session returns to Ready.
     */
    fun handleGeoWriteTimeout() {
        if (session.disconnectRequested || autoExtractFlow.isActive) {
            session.showReady()
            return
        }
        val camera = session.savedCamera
        if (camera == null) {
            session.showReady()
            return
        }
        Log.w(TAG, "GEO write timed out; treating the link as dead and reconnecting")
        recoverFromDeadLink(camera)
    }

    /**
     * Starts (or continues) a user-initiated wake so the service can send. Manual sends
     * always wake the camera, regardless of the wake-in-deep-sleep setting. Returns false
     * when no saved camera is available to wake.
     */
    fun requestManualWake(): Boolean {
        val current = session.state
        if (current is ConnectionState.Ready || current is ConnectionState.Busy) return true
        val camera = session.savedCamera ?: settings.lastUsedCamera()
        if (camera == null) return false
        val midHandshake = current is ConnectionState.Waking ||
            current is ConnectionState.Connecting ||
            current is ConnectionState.Discovering ||
            current is ConnectionState.Pairing ||
            current is ConnectionState.Bonding
        if (midHandshake) {
            session.updateWake(WakeIntent.MANUAL)
            return true
        }
        // A foreground wake takes over the scanner; a background extraction would
        // otherwise block the reconnect scan and keep overwriting the fixed identity.
        autoExtractFlow.cancel()
        // Record the manual wake before the coroutine runs, so a scan callback that
        // lands in between already sees this camera and its wake mode.
        session.beginReconnect(
            camera = camera,
            wake = WakeIntent.MANUAL,
            controllerName = session.controllerName,
            resetRetries = false,
        )
        scope.launch {
            knockTimeoutJob?.cancel()
            knockTimeoutJob = null
            _currentCameraName.value = camera.name
            reconnectScanFlow.start(camera)
        }
        return true
    }

    /** Clears a pending manual wake once the service gives up or finishes the send. */
    fun cancelManualWake() {
        session.updateWake(WakeIntent.NONE)
    }

    /** Re-evaluates a sleeping camera after the wake-in-deep-sleep setting changed. */
    fun onWakeSettingChanged() {
        if (!settings.wakeInDeepSleep()) return
        if (session.state !is ConnectionState.Sleeping) return
        val camera = session.savedCamera ?: return
        reconnectScanFlow.start(camera)
    }

    /**
     * Connects to a saved camera. [manual] is true when the user picked it explicitly,
     * in which case a sleeping camera is woken even if wake-in-deep-sleep is off.
     */
    fun connectToSavedCamera(camera: PairedCamera, manual: Boolean = false) {
        // A user-chosen camera takes over from any background identity recovery.
        autoExtractFlow.cancel()
        // Record the target before the coroutine runs, so a scan callback that lands
        // in between already sees this camera and its wake mode.
        session.beginReconnect(
            camera = camera,
            wake = if (manual) WakeIntent.MANUAL else WakeIntent.NONE,
            controllerName = preferredControllerName(camera),
            resetRetries = true,
        )
        session.clearAdoptedDeviceId()
        scope.launch {
            Log.d(TAG, "connectToSavedCamera: ${camera.name} [${camera.address}]")
            knockTimeoutJob?.cancel()
            knockTimeoutJob = null
            _currentCameraName.value = camera.name
            reconnectScanFlow.reset()
            // The camera changes its BLE (random) address between sessions. Scan for the
            // current advertisement by name before connecting; if the scan fails, fall
            // back to the saved address.
            reconnectScanFlow.start(camera)
        }
    }

    /** Starts SnapBridge device ID recovery for the given camera. */
    fun startAutoExtract(camera: PairedCamera) {
        // Identity recovery owns the shared scanner while it runs.
        stopReconnectScan()
        pairingFlow.dispose()
        autoExtractFlow.start(camera)
    }

    override fun startAutoExtractFor(camera: PairedCamera, advertisedDevice: Long) =
        autoExtractFlow.startFor(camera, advertisedDevice)

    override fun canAutoExtractIdentity(): Boolean = autoExtractFlow.canExtract()

    // AutoExtractFlow.Host

    override fun beginAutoExtractFor(camera: PairedCamera) {
        _currentCameraName.value = camera.name
        session.beginAutoExtract()
    }

    override fun connectAutoExtractCandidate(camera: PairedCamera) {
        session.useAutoExtractCandidate(camera, preferredControllerName())
        currentDevice = remoteDevice(camera.address)
        connectCurrentDevice()
    }

    override fun stopReconnectScan() {
        knockTimeoutJob?.cancel()
        knockTimeoutJob = null
        reconnectScanFlow.stop()
    }

    /** True when a pending wake authorises connecting without an advertisement. */
    private fun isWakeAuthorized(): Boolean =
        session.isManualWake || session.wakeInProgress ||
            session.shouldAutoWake(
                settings.wakeInDeepSleep(),
                host.isAutoSendDue(WakePolicy.AUTO_WAKE_DUE_GRACE_MS)
            )

    /**
     * Restarts the reconnect scan after the link unexpectedly dropped (camera powered
     * off, out of range, radio glitch). Skipped when the user disconnected on purpose.
     */
    private fun scheduleReconnectAfterDisconnect(camera: PairedCamera) {
        host.log(context.getString(R.string.log_camera_lost_reconnecting))
        reconnectScanFlow.startAfterDisconnect(camera)
    }

    /**
     * Presumes the GATT link is dead without waiting for a Disconnected event:
     * tears the link down, reports the camera as disconnected, and restarts the
     * reconnect scan.
     */
    private fun recoverFromDeadLink(camera: PairedCamera) {
        linkReady = false
        clearPendingTimeWrite()
        transport.disconnect()
        transport.close()
        currentDevice = null
        handshake.reset()
        session.onDeadLink()
        session.showError(context.getString(R.string.error_camera_disconnected))
        host.onSessionDisconnected()
        scheduleReconnectAfterDisconnect(camera)
    }

    /** Tears down the session (BLE, scans, timers); the service keeps its own cleanup. */
    fun disconnect() {
        session.requestDisconnect()
        session.updateWake(WakeIntent.NONE)
        clearPendingTimeWrite()
        knockTimeoutJob?.cancel()
        knockTimeoutJob = null
        autoExtractFlow.cancel()
        reconnectScanFlow.reset()
        session.reset()
        bonding.cancel()
        pairingFlow.dispose()
        _currentCameraName.value = null
        transport.disconnect()
        transport.close()
        currentDevice = null
        linkReady = false
        handshake.reset()
        session.showIdle()
    }

    private fun remoteDevice(address: String): BluetoothDevice? =
        scanController.adapter?.getRemoteDevice(address)

    // -------------------------------------------------------------------------
    // BLE callbacks
    // -------------------------------------------------------------------------

    override fun onEvent(event: BleEvent) {
        scope.launch {
            when (event) {
                is BleEvent.Connected -> handleConnected()
                is BleEvent.ServicesDiscovered -> handleServicesDiscovered()
                is BleEvent.SubscriptionsEnabled -> handleSubscriptionsEnabled()
                is BleEvent.MtuChanged -> handleMtuChanged(event.mtu)
                is BleEvent.BatteryLevel -> handleBatteryLevel(event.percent)
                is BleEvent.CharacteristicValue -> handleCharacteristicValue(event.uuid, event.value)
                is BleEvent.PairIndication -> handlePairIndication(event.data)
                is BleEvent.Not1Notification -> handleNot1Notification(event.data)
                is BleEvent.WriteDone -> handleWriteDone(event.uuid, event.status)
                is BleEvent.Disconnected -> handleDisconnected()
                is BleEvent.Error ->
                    handleBleError(event.message, event.gattStatus, event.connectionStateChange)
            }
        }
    }

    private fun handleConnected() {
        Log.d(TAG, "onEvent: Connected")
        if (session.intent is ConnectIntent.Reconnect) {
            session.onConnected()
        } else {
            session.showDiscovering()
        }
    }

    private fun handleServicesDiscovered() {
        Log.d(TAG, "onEvent: ServicesDiscovered")
        transport.prepare()
    }

    private fun handleSubscriptionsEnabled() {
        Log.d(TAG, "onEvent: SubscriptionsEnabled")
        linkReady = true
        if (session.intent is ConnectIntent.Reconnect) {
            session.onSubscriptionsEnabled()
        } else {
            session.showPairing()
        }
        handshake.begin()
    }

    private fun handleMtuChanged(mtu: Int) {
        Log.d(TAG, "onEvent: MtuChanged mtu=$mtu")
        if (isNewPairing()) host.log(context.getString(R.string.log_mtu_set, mtu))
    }

    private fun handleBatteryLevel(percent: Int) {
        Log.d(TAG, "onEvent: BatteryLevel $percent%")
        host.log(context.getString(R.string.log_battery_level, percent))
        host.onCameraBattery(percent)
    }

    private fun handleCharacteristicValue(uuid: java.util.UUID, value: ByteArray) {
        Log.d(TAG, "onEvent: CharacteristicValue $uuid (${value.size} bytes)")
        logCameraInfo(uuid, value)
    }

    private fun handlePairIndication(data: ByteArray) {
        Log.d(TAG, "onEvent: PairIndication ${data.size} bytes")
        handshake.onPairIndication(data)
    }

    private fun handleNot1Notification(data: ByteArray) {
        Log.d(TAG, "onEvent: Not1Notification ${data.size} bytes")
        handshake.onNot1Notification(data)
    }

    private fun handleDisconnected() {
        Log.d(TAG, "onEvent: Disconnected")
        linkReady = false
        // A TIME acknowledgement will never arrive on a dead link.
        clearPendingTimeWrite()
        if (bonding.isAwaitingBond) {
            Log.d(TAG, "Disconnected while waiting for classic bond - keeping state")
        } else if (hasManagedScan()) {
            Log.d(TAG, "Disconnected while a managed scan is in flight - keeping state")
        } else if (session.isKnocking) {
            // The wake link was dropped on purpose; rescan shortly so the
            // camera advertises its fresh address and new sleep state.
            Log.d(TAG, "Knock link closed; rescanning to complete the wake")
            knockTimeoutJob?.cancel()
            knockTimeoutJob = null
            closeKnockLink()
        } else {
            if (session.intent is ConnectIntent.Reconnect) {
                session.onDisconnected()
            }
            session.showError(context.getString(R.string.error_camera_disconnected))
            val camera = session.savedCamera
            if (!session.disconnectRequested && camera != null &&
                !autoExtractFlow.isActive && !reconnectScanFlow.hasPendingRestart
            ) {
                scheduleReconnectAfterDisconnect(camera)
            }
        }
        host.onSessionDisconnected()
    }

    private fun handleBleError(
        message: String,
        gattStatus: Int?,
        connectionStateChange: Boolean,
    ) {
        Log.e(TAG, "onEvent: Error $message")
        if (bonding.isAwaitingBond) {
            Log.d(TAG, "Ignoring BLE error while waiting for classic bond: $message")
            return
        }
        if (session.isKnocking) {
            // A knock link is expected to be dropped by the camera; the
            // disconnect path decides what happens next.
            Log.d(TAG, "Ignoring BLE error during a wake knock: $message")
            return
        }
        if (session.intent is ConnectIntent.Reconnect) {
            handleReconnectGattError(message, gattStatus, connectionStateChange)
        } else {
            reportBleError(message, connectionStateChange)
        }
    }

    private fun handleReconnectGattError(
        message: String,
        gattStatus: Int?,
        connectionStateChange: Boolean,
    ) {
        val camera = session.savedCamera
        val previous = session.state
        val wasEstablished = previous is ConnectionState.Ready ||
            previous is ConnectionState.Busy
        val canRetry = camera != null && !session.disconnectRequested &&
            !autoExtractFlow.isActive
        val action = session.onGattError(
            status = gattStatus,
            wasEstablished = wasEstablished && canRetry,
            canAdoptBroadcastId = connectionStateChange && canRetry
        )
        when {
            action == ErrorAction.ADOPT_BROADCAST_ID -> {
                // The camera rejected the connection because it expects a
                // different device ID (status 133, e.g. SnapBridge's). Rescan:
                // the camera advertises the ID it expects, and we adopt it.
                host.log(
                    context.getString(
                        R.string.log_connection_rejected_rescan,
                        session.retriesUsed
                    )
                )
                camera?.let { reconnectScanFlow.start(it) }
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
                session.showError(context.getString(R.string.error_ble_generic, message))
                host.log(context.getString(R.string.log_connection_dropped_waking))
                if (!reconnectScanFlow.isScanning) reconnectScanFlow.start(camera!!)
            }
            action == ErrorAction.RETRY_AFTER_DELAY && canRetry -> {
                // The camera drops the first link while waking from deep
                // sleep or while going back to sleep; keep retrying.
                session.showError(context.getString(R.string.error_ble_generic, message))
                host.log(context.getString(R.string.log_connection_dropped_waking))
                scheduleReconnectAfterDisconnect(camera!!)
            }
            else -> reportBleError(message, connectionStateChange)
        }
    }

    private fun reportBleError(message: String, connectionStateChange: Boolean) {
        session.showError(context.getString(R.string.error_ble_generic, message))
        host.log(context.getString(R.string.log_bluetooth_error, message))
        if (connectionStateChange) {
            host.log(context.getString(R.string.log_cannot_connect_hint))
        }
    }

    private fun connectCurrentDevice(knock: Boolean = false) {
        val device = currentDevice ?: run {
            Log.w(TAG, "connectCurrentDevice: no current device")
            return
        }
        batteryReadRequested = false
        linkReady = false
        bonding.resetAttempt()
        reconnectScanFlow.stop()
        handshake.resetStage1Attempts()
        if (!knock) {
            knockTimeoutJob?.cancel()
            knockTimeoutJob = null
            // Any wake knock is obsolete once a real connection is opened; a late
            // drop event must not be mistaken for a knock ending.
            session.onKnockDisconnected()
        }
        Log.d(TAG, "connectCurrentDevice: ${device.address} (${device.name ?: "no name"}) bondState=${device.bondState} knock=$knock")
        session.showConnecting()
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
            if (!session.isKnocking || session.intent !is ConnectIntent.Reconnect) return@launch
            Log.w(TAG, "Knock link did not close in time; rescanning")
            // This coroutine is the timeout itself; clear it without cancelling.
            knockTimeoutJob = null
            closeKnockLink()
        }
    }

    /** Drops the spent wake link and rescans so the camera advertises its wake state. */
    private fun closeKnockLink() {
        transport.close()
        currentDevice = null
        session.onKnockDisconnected()
        session.savedCamera?.let { reconnectScanFlow.startAfterKnock(it) }
    }

    private fun handleWriteDone(uuid: java.util.UUID, status: Int) {
        Log.d(TAG, "handleWriteDone: uuid=$uuid status=$status")
        if (uuid == CameraBleManager.TIME_UUID) {
            val pending = pendingTimeWrite
            pendingTimeWrite = null
            if (session.state is ConnectionState.Busy) {
                session.onWriteFinished()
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
            val camera = session.savedCamera
            if (camera != null && !session.disconnectRequested && !autoExtractFlow.isActive &&
                session.state is ConnectionState.Busy
            ) {
                recoverFromDeadLink(camera)
            }
            return
        }
        // Only a Busy session can complete a GEO write; a late acknowledgement
        // arriving after a timeout-triggered recovery must not resurrect Ready.
        if (session.state is ConnectionState.Busy) {
            session.onWriteFinished()
            host.onGeoWriteSuccess()
        }
    }

    private fun checkBondedAndFinish() {
        val bleDevice = currentDevice ?: return
        val classicBonded = bonding.hasClassicBond()
        Log.d(TAG, "checkBondedAndFinish: intent=${session.intent} bleBondState=${bleDevice.bondState} classicBonded=$classicBonded")
        if (bleDevice.bondState == BluetoothDevice.BOND_BONDED || classicBonded) {
            onBonded()
            return
        }
        // The camera may already be paired with the OS under its classic Bluetooth
        // address (from SnapBridge or a previous session). The camera's classic name is
        // the controller name (e.g. "Android_MRR-W29_4909"), so match against it too.
        // Look it up in the bonded-device list before starting a fresh classic pairing.
        if (bonding.adoptExistingBond(bleDevice.name, session.savedCamera?.name, session.controllerName)) {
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
        Log.d(TAG, "onBonded: intent=${session.intent}")
        val device = currentDevice
        val stage1 = handshake.stage1
        if (device != null && stage1 != null) {
            val camera = PairedCamera(
                name = device.name ?: "Nikon",
                address = device.address,
                addressType = device.type,
                device = stage1.device,
                nonce = stage1.nonce,
                controllerName = session.controllerName
            )
            settings.saveCamera(camera)
            host.refreshSavedCameras()
            Log.d(TAG, "Saved paired camera: ${camera.name} [${camera.address}]")
            if (isNewPairing()) {
                host.log(context.getString(R.string.log_camera_saved, camera.name))
            }
        }
        session.onReady()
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
            controllerName = session.controllerName
        )
        // Preserve an in-flight manual wake; a new pairing has no wake to carry over.
        val wasNewPairing = session.intent is ConnectIntent.PairNew
        session.adoptReconnectCamera(newCamera)
        settings.saveCamera(newCamera)
        host.refreshSavedCameras()
        if (wasNewPairing) host.log(context.getString(R.string.log_camera_saved, newCamera.name))
        connectCurrentDevice()
        bonding.markClassicBondComplete()
    }

    /** True while a managed scan (reconnect or auto-extract) holds the shared scanner. */
    private fun hasManagedScan(): Boolean =
        reconnectScanFlow.isScanning || autoExtractFlow.isScanning

    private companion object {
        const val KNOCK_TIMEOUT_MS = 2_000L
    }
}
