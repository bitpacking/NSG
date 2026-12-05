package info.skyblond.nsp.service.connection

/** Lifecycle of a saved-camera reconnect. */
sealed interface LinkState {
    data object Idle : LinkState
    data class Scanning(val attempt: Int) : LinkState
    data object Sleeping : LinkState
    data class Knocking(val attempt: Int) : LinkState
    data class Connecting(val wakeProbe: Boolean) : LinkState
    data class Discovering(val wakeProbe: Boolean) : LinkState
    data object Handshaking : LinkState
    data object Ready : LinkState
    data object Sending : LinkState
    data class Backoff(val untilMillis: Long) : LinkState
    data object BatteryPaused : LinkState
    data class Failed(val reason: String) : LinkState
}

/** What to do when a scan cycle finishes without finding the camera. */
enum class ScanCycleAction { RESCAN_NOW, RESCAN_AFTER_DELAY }

/** What to do after a deep-sleep advertisement. */
enum class DeepSleepAction { STAY_SLEEPING, KNOCK, CONNECT, GIVE_UP }

/** What to do when a scan could not start or run. */
enum class ScanUnavailableAction { FALLBACK_CONNECT, RETRY_AFTER_DELAY }

/** How to handle a GATT failure during a reconnect. */
enum class ErrorAction {
    ADOPT_BROADCAST_ID,
    RECOVER_DEAD_LINK,
    RETRY_NOW,
    RETRY_AFTER_DELAY,
    REPORT
}

/** What to do after the BLE link dropped without a deliberate disconnect. */
enum class DisconnectAction { IGNORE, RECONNECT_AFTER_DELAY }

/** One finished scan cycle: the new attempt number, the rescan decision and its pause. */
data class ScanCycle(val attempt: Int, val action: ScanCycleAction, val delayMs: Long)

/**
 * Explicit state machine for the saved-camera reconnect path. It tracks the
 * lifecycle and decides how scan cycles and GATT failures should be handled;
 * the session still performs the scan, transport and handshake work.
 */
class ConnectionStateMachine(private val now: () -> Long = System::currentTimeMillis) {

    var state: LinkState = LinkState.Idle
        private set

    var wake: WakeIntent = WakeIntent.NONE
        private set

    /** Completed scan cycles since the camera was last found. */
    var scanningAttempt: Int = 0
        private set

    /** Device-ID adoption attempts; shared with the handshake's stage-1 retry budget. */
    var retriesUsed: Int = 0
        private set

    /** Brief wake connections made since the current wake session started. */
    var knockAttempts: Int = 0
        private set

    val isManualWake: Boolean get() = wake == WakeIntent.MANUAL
    val isSleeping: Boolean get() = state is LinkState.Sleeping
    val isKnocking: Boolean get() = state is LinkState.Knocking

    /** True once a wake sequence has begun and has not yet finished. */
    val wakeInProgress: Boolean get() = knockAttempts > 0

    /** Starts a reconnect: scans from attempt 0. */
    fun begin(wake: WakeIntent, resetRetries: Boolean) {
        this.wake = wake
        if (resetRetries) retriesUsed = 0
        scanningAttempt = 0
        knockAttempts = 0
        state = LinkState.Scanning(scanningAttempt)
    }

    fun resetRetries() {
        retriesUsed = 0
    }

    fun bumpRetry(): Int = ++retriesUsed

    fun updateWake(wake: WakeIntent) {
        this.wake = wake
    }

    /** Marks a scan cycle as running; a sleeping camera stays asleep until it wakes. */
    fun onScanStarted() {
        if (state is LinkState.Sleeping) return
        state = LinkState.Scanning(scanningAttempt)
    }

    /** The low-battery pause keeps a sleeping camera's projected state unchanged. */
    fun onBatteryPaused() {
        if (state !is LinkState.Sleeping) state = LinkState.BatteryPaused
    }

    /**
     * A scan cycle ended without connecting: advance the attempt and pick a rescan delay.
     * [sawCameraInWindow] tells whether the camera advertised during the finished window.
     */
    fun onScanCycleEnded(sawCameraInWindow: Boolean = false): ScanCycle {
        scanningAttempt++
        if (state !is LinkState.Sleeping) state = LinkState.Scanning(scanningAttempt)
        return ScanCycle(
            attempt = scanningAttempt,
            action = if (isManualWake) ScanCycleAction.RESCAN_NOW
            else ScanCycleAction.RESCAN_AFTER_DELAY,
            delayMs = ScanPolicy.retryDelayMs(isManualWake, sawCameraInWindow)
        )
    }

    /**
     * A deeply sleeping camera was found. Cameras that advertise quick wake can be
     * woken and kept awake by a plain connection; the others need a brief knock
     * connection, which is repeated until the camera stops reporting deep sleep.
     */
    fun onDeepSleep(allowWake: Boolean, quickWakeUp: Boolean): DeepSleepAction {
        if (!allowWake) {
            state = LinkState.Sleeping
            return DeepSleepAction.STAY_SLEEPING
        }
        if (quickWakeUp) {
            knockAttempts = 0
            state = LinkState.Connecting(wakeProbe = true)
            return DeepSleepAction.CONNECT
        }
        if (knockAttempts >= MAX_KNOCK_ATTEMPTS) {
            knockAttempts = 0
            state = LinkState.Failed("wake failed")
            return DeepSleepAction.GIVE_UP
        }
        knockAttempts++
        state = LinkState.Knocking(knockAttempts)
        return DeepSleepAction.KNOCK
    }

    /** The knock link was dropped; the next scan decides whether the camera woke. */
    fun onKnockDisconnected() {
        if (state is LinkState.Knocking) state = LinkState.Scanning(scanningAttempt)
    }

    fun onFound(wakeProbe: Boolean) {
        retriesUsed = 0
        scanningAttempt = 0
        knockAttempts = 0
        state = LinkState.Connecting(wakeProbe)
    }

    /**
     * The scan could not start or run. [allowWake] is true when a manual wake or a
     * permitted automatic wake already authorised connecting. Otherwise retrying the
     * scan is the only safe move: the camera may be asleep, and the connection itself
     * would wake it.
     */
    fun onScanUnavailable(allowWake: Boolean): ScanUnavailableAction {
        if (!allowWake) return ScanUnavailableAction.RETRY_AFTER_DELAY
        state = LinkState.Connecting(wakeProbe = false)
        return ScanUnavailableAction.FALLBACK_CONNECT
    }

    fun onConnected(): LinkState {
        val probe = (state as? LinkState.Connecting)?.wakeProbe == true
        state = LinkState.Discovering(probe)
        return state
    }

    fun onSubscriptionsEnabled() {
        state = LinkState.Handshaking
    }

    fun onReady() {
        state = LinkState.Ready
    }

    fun onWriteStarted() {
        state = LinkState.Sending
    }

    fun onWriteFinished() {
        state = LinkState.Ready
    }

    fun onDisconnected(): DisconnectAction {
        return when (state) {
            is LinkState.Scanning, is LinkState.Knocking, LinkState.BatteryPaused,
            LinkState.Sleeping -> DisconnectAction.IGNORE
            else -> {
                state = LinkState.Backoff(now() + RECONNECT_BACKOFF_MS)
                DisconnectAction.RECONNECT_AFTER_DELAY
            }
        }
    }

    /**
     * Classifies a GATT failure. A 133 rejection first tries to adopt the advertised
     * device ID; an established link is recovered; a wake-time drop is retried; any
     * other error is reported.
     */
    fun onGattError(
        status: Int?,
        wasEstablished: Boolean,
        canAdoptBroadcastId: Boolean = true
    ): ErrorAction {
        if (canAdoptBroadcastId && RetryPolicy.shouldAdoptBroadcastId(status, retriesUsed)) {
            retriesUsed++
            scanningAttempt = 0
            state = LinkState.Scanning(scanningAttempt)
            return ErrorAction.ADOPT_BROADCAST_ID
        }
        if (wasEstablished) {
            state = LinkState.Failed("link lost")
            return ErrorAction.RECOVER_DEAD_LINK
        }
        if (RetryPolicy.isExpectedWakeDrop(status)) {
            scanningAttempt = 0
            state = LinkState.Scanning(scanningAttempt)
            return if (isManualWake) ErrorAction.RETRY_NOW else ErrorAction.RETRY_AFTER_DELAY
        }
        state = LinkState.Failed("gatt error")
        return ErrorAction.REPORT
    }

    /** The link is presumed dead without a Disconnected event. */
    fun onDeadLink() {
        scanningAttempt = 0
        state = LinkState.Backoff(now() + RECONNECT_BACKOFF_MS)
    }

    /** Re-checks a sleeping camera after wake-in-sleep was enabled. */
    fun onWakeSettingEnabled(): Boolean = isSleeping

    fun reset() {
        state = LinkState.Idle
        wake = WakeIntent.NONE
        scanningAttempt = 0
        retriesUsed = 0
        knockAttempts = 0
    }

    companion object {
        const val RECONNECT_BACKOFF_MS = 2_000L
        const val MAX_KNOCK_ATTEMPTS = 6
    }
}
