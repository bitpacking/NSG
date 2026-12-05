package info.skyblond.nsp.service.connection

import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.service.send.WakePolicy

/**
 * Owns the user-facing [ConnectionState] and the reconnect state machine for one
 * service session. Every visible state change goes through here, so the paired
 * helpers only report what happened and this class decides what the user sees.
 *
 * The reconnect machine does not publish on every transition: a failure is silent
 * because the caller reports the terminal state with [showError] afterwards. The
 * methods that do project follow the same call sites as before, so the UI sees the
 * same sequence.
 */
class ConnectionSession(
    private val onStateChanged: (ConnectionState) -> Unit,
    initialControllerName: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val machine = ConnectionStateMachine(now)

    var state: ConnectionState = ConnectionState.Idle
        private set

    var intent: ConnectIntent = ConnectIntent.PairNew
        private set

    var savedCamera: PairedCamera? = null
        private set

    var controllerName: String = initialControllerName
        private set

    var adoptedDeviceId: Long? = null
        private set

    /** The device ID the reconnect camera advertised last; reset on each scan start. */
    var lastAdvertisedDevice: Long? = null
        private set

    var disconnectRequested: Boolean = false
        private set

    var identityRecoveryAttempted: Boolean = false
        private set

    private var lastAutoWakeAttempt = 0L

    val isManualWake: Boolean get() = machine.isManualWake
    val isKnocking: Boolean get() = machine.isKnocking
    val wakeInProgress: Boolean get() = machine.wakeInProgress
    val retriesUsed: Int get() = machine.retriesUsed
    val knockAttempts: Int get() = machine.knockAttempts
    val scanningAttempt: Int get() = machine.scanningAttempt

    fun bumpRetry(): Int = machine.bumpRetry()

    fun resetRetries() {
        machine.resetRetries()
    }

    // -------------------------------------------------------------------------
    // Reconnect lifecycle
    // -------------------------------------------------------------------------

    /** Starts a reconnect session for [camera], resetting the per-session markers. */
    fun beginReconnect(
        camera: PairedCamera,
        wake: WakeIntent,
        controllerName: String,
        resetRetries: Boolean,
    ) {
        savedCamera = camera
        intent = ConnectIntent.Reconnect
        this.controllerName = controllerName
        disconnectRequested = false
        identityRecoveryAttempted = false
        machine.begin(wake, resetRetries)
    }

    /** Changes the wake mode of an in-flight reconnect; other intents are left alone. */
    fun updateWake(wake: WakeIntent) {
        if (intent !is ConnectIntent.Reconnect) return
        machine.updateWake(wake)
    }

    fun onScanStarted() {
        machine.onScanStarted()
        publishProjection()
        lastAdvertisedDevice = null
    }

    fun onBatteryPaused() {
        machine.onBatteryPaused()
        publishProjection()
    }

    fun onScanCycleEnded(sawCameraInWindow: Boolean): ScanCycle =
        machine.onScanCycleEnded(sawCameraInWindow)

    fun onScanUnavailable(allowWake: Boolean): ScanUnavailableAction =
        machine.onScanUnavailable(allowWake)

    fun onDeepSleep(allowWake: Boolean, quickWakeUp: Boolean): DeepSleepAction {
        val action = machine.onDeepSleep(allowWake, quickWakeUp)
        if (action == DeepSleepAction.STAY_SLEEPING) publishProjection()
        return action
    }

    fun onFound(wakeProbe: Boolean) {
        machine.onFound(wakeProbe)
    }

    fun onConnected() {
        machine.onConnected()
        publishProjection()
    }

    fun onSubscriptionsEnabled() {
        machine.onSubscriptionsEnabled()
        publishProjection()
    }

    /** The handshake and bonding completed; a reconnect session finishes in Ready. */
    fun onReady() {
        identityRecoveryAttempted = false
        if (intent is ConnectIntent.Reconnect) {
            updateWake(WakeIntent.NONE)
            machine.onReady()
        }
        publish(ConnectionState.Ready)
    }

    fun onWriteStarted() {
        machine.onWriteStarted()
        publishProjection()
    }

    fun onWriteFinished() {
        machine.onWriteFinished()
        publishProjection()
    }

    fun onDisconnected(): DisconnectAction = machine.onDisconnected()

    fun onGattError(
        status: Int?,
        wasEstablished: Boolean,
        canAdoptBroadcastId: Boolean = true,
    ): ErrorAction = machine.onGattError(status, wasEstablished, canAdoptBroadcastId)

    fun onDeadLink() {
        machine.onDeadLink()
    }

    fun onKnockDisconnected() {
        machine.onKnockDisconnected()
    }

    /** Clears the reconnect lifecycle without touching the camera or controller identity. */
    fun reset() {
        machine.reset()
        identityRecoveryAttempted = false
    }

    // -------------------------------------------------------------------------
    // Pairing / extraction events
    // -------------------------------------------------------------------------

    fun pairingScanStarted() {
        publish(ConnectionState.Scanning)
    }

    /** Returns true when the session actually left Scanning. */
    fun pairingScanEnded(): Boolean {
        if (state !is ConnectionState.Scanning) return false
        publish(ConnectionState.Idle)
        return true
    }

    fun pairingScanFailed(reason: String) {
        publish(ConnectionState.Error(reason))
    }

    fun autoExtractScanStarted() {
        publish(ConnectionState.Scanning)
    }

    fun autoExtractScanEnded() {
        publish(ConnectionState.Idle)
    }

    fun autoExtractFailed(reason: String) {
        publish(ConnectionState.Error(reason))
    }

    fun bondingStarted() {
        publish(ConnectionState.Bonding)
    }

    fun bondingFailed(reason: String) {
        publish(ConnectionState.Error(reason))
    }

    fun handshakeFailed(reason: String) {
        publish(ConnectionState.Error(reason))
    }

    // -------------------------------------------------------------------------
    // Direct projections for states the reconnect machine does not model
    // -------------------------------------------------------------------------

    fun showConnecting() {
        publish(ConnectionState.Connecting)
    }

    fun showDiscovering() {
        publish(ConnectionState.Discovering)
    }

    fun showPairing() {
        publish(ConnectionState.Pairing)
    }

    fun showReady() {
        publish(ConnectionState.Ready)
    }

    fun showIdle() {
        publish(ConnectionState.Idle)
    }

    fun showError(reason: String) {
        publish(ConnectionState.Error(reason))
    }

    // -------------------------------------------------------------------------
    // Intent, camera and session markers
    // -------------------------------------------------------------------------

    fun beginPairing() {
        intent = ConnectIntent.PairNew
        savedCamera = null
        adoptedDeviceId = null
        disconnectRequested = false
        identityRecoveryAttempted = false
        machine.updateWake(WakeIntent.NONE)
    }

    fun beginPairingConnection(adoptedDeviceId: Long?, controllerName: String) {
        this.adoptedDeviceId = adoptedDeviceId
        this.controllerName = controllerName
    }

    fun beginAutoExtract(camera: PairedCamera) {
        intent = ConnectIntent.AutoExtract(camera)
    }

    /**
     * Connects blindly to the candidate that just wrote its device ID. The wake mode
     * is intentionally left untouched: a candidate connection needs no scan wake.
     */
    fun useAutoExtractCandidate(camera: PairedCamera, controllerName: String) {
        savedCamera = camera
        intent = ConnectIntent.Reconnect
        adoptedDeviceId = null
        this.controllerName = controllerName
    }

    fun updateSavedCamera(camera: PairedCamera) {
        savedCamera = camera
    }

    /** Re-targets the session at a freshly bonded camera, preserving a reconnect's wake mode. */
    fun adoptReconnectCamera(camera: PairedCamera) {
        if (intent !is ConnectIntent.Reconnect) machine.updateWake(WakeIntent.NONE)
        intent = ConnectIntent.Reconnect
        savedCamera = camera
    }

    fun clearAdoptedDeviceId() {
        adoptedDeviceId = null
    }

    fun requestDisconnect() {
        disconnectRequested = true
    }

    /** Returns false when this session already tried to recover the identity. */
    fun beginIdentityRecovery(): Boolean {
        if (identityRecoveryAttempted) return false
        identityRecoveryAttempted = true
        return true
    }

    /**
     * Records that an automatic wake is being used, throttling the next one. A manual
     * wake is not throttled, and a knock sequence past its first attempt already recorded.
     */
    fun noteAutoWakeAttempt() {
        if (!isManualWake && machine.knockAttempts <= 1) lastAutoWakeAttempt = now()
    }

    fun shouldAutoWake(wakeInDeepSleep: Boolean, autoSendDue: Boolean): Boolean =
        WakePolicy.shouldWakeAutomatically(wakeInDeepSleep, autoSendDue, now(), lastAutoWakeAttempt)

    /** Returns true when the advertised ID changed since the last scan start. */
    fun noteAdvertisedDevice(id: Long): Boolean {
        if (id == lastAdvertisedDevice) return false
        lastAdvertisedDevice = id
        return true
    }

    // -------------------------------------------------------------------------
    // Publishing
    // -------------------------------------------------------------------------

    private fun publish(newState: ConnectionState) {
        if (state == newState) return
        state = newState
        onStateChanged(newState)
    }

    private fun publishProjection() {
        when (ConnectionProjector.project(machine.state)) {
            LinkUiState.IDLE -> publish(ConnectionState.Idle)
            LinkUiState.SCANNING -> publish(ConnectionState.Scanning)
            LinkUiState.WAKING -> publish(ConnectionState.Waking)
            LinkUiState.PAUSED -> publish(ConnectionState.Paused)
            LinkUiState.CONNECTING -> publish(ConnectionState.Connecting)
            LinkUiState.DISCOVERING -> publish(ConnectionState.Discovering)
            LinkUiState.PAIRING -> publish(ConnectionState.Pairing)
            LinkUiState.READY -> publish(ConnectionState.Ready)
            LinkUiState.BUSY -> publish(ConnectionState.Busy)
            LinkUiState.SLEEPING -> publish(ConnectionState.Sleeping)
            null -> Unit
        }
    }
}
