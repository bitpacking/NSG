package info.skyblond.nsp.service.send

/** Why a GEO payload is being sent. */
enum class SendReason { MANUAL, AUTO, CATCH_UP, ON_CONNECT }

/** Why a send attempt stopped before completing. */
enum class SendFailure { NO_FIX, NOT_READY, WRITE_REJECTED, WRITE_TIMEOUT, WAKE_TIMEOUT }

/** Lifecycle of one send attempt, from wake request to write acknowledgement. */
sealed interface SendState {
    data object Idle : SendState
    /** A manual send is waiting for the camera to wake and connect. */
    data class AwaitingWake(val reason: SendReason) : SendState
    /** The link is ready; waiting for a fix or for the payload to be queued. */
    data class AwaitingFix(val reason: SendReason) : SendState
    /** The payload was queued; waiting for the acknowledgement. */
    data class Writing(val reason: SendReason) : SendState
    data class Failed(val reason: SendReason, val cause: SendFailure) : SendState
}

/**
 * Tracks the send/wake lifecycle so the service does not have to keep several
 * flags in sync. Coroutines, timers and Android APIs stay in the service; this
 * class only decides what should happen next.
 */
class SendCoordinator(
    private val now: () -> Long = System::currentTimeMillis,
    initialLastSentAtMillis: Long = 0L,
) {

    var state: SendState = SendState.Idle
        private set

    /** When the last payload was queued, used for auto-send due checks and catch-up suppression. */
    var lastSentAtMillis: Long = initialLastSentAtMillis
        private set

    /** True from a manual wake request until that send completes or times out. */
    var isWakeSendActive: Boolean = false
        private set

    /** Starts a manual wake-and-send. False when a send is already in flight. */
    fun beginManualWake(): Boolean {
        if (isWakeSendActive) return false
        when (state) {
            is SendState.AwaitingFix,
            is SendState.Writing -> return false
            else -> Unit
        }
        isWakeSendActive = true
        state = SendState.AwaitingWake(SendReason.MANUAL)
        return true
    }

    /**
     * The wake window elapsed without a confirmed send. Unlike the earlier states,
     * the budget spans the whole wake-and-send, so this also fires when the link
     * dropped after the payload was queued.
     */
    fun onWakeTimedOut(): SendReason? {
        if (!isWakeSendActive && state !is SendState.AwaitingWake) return null
        isWakeSendActive = false
        state = SendState.Failed(SendReason.MANUAL, SendFailure.WAKE_TIMEOUT)
        return SendReason.MANUAL
    }

    /**
     * The link became ready; decides what to send now. A pending manual wake wins,
     * then a due automatic send with wake-in-sleep on, then a catch-up for an
     * interval that elapsed while disconnected, then an optional send on every
     * connect. Null when nothing is due.
     */
    fun onLinkReady(
        autoSendDue: Boolean,
        autoWakeEnabled: Boolean,
        sendOnConnect: Boolean = false,
    ): SendReason? {
        when (state) {
            is SendState.AwaitingFix,
            is SendState.Writing -> return null
            else -> Unit
        }
        val reason = when {
            state is SendState.AwaitingWake -> SendReason.MANUAL
            autoSendDue && autoWakeEnabled -> SendReason.AUTO
            // Catch up only a send that was actually missed: a reconnect before the
            // next send is due must not push an extra payload.
            autoSendDue && !sentRecently() -> SendReason.CATCH_UP
            // A send-on-connect only fires while the next send is not yet due, so it
            // never duplicates a catch-up. The minimum-age check keeps a flapping link
            // from pushing a payload on every quick reconnect.
            sendOnConnect && !sentRecently() -> SendReason.ON_CONNECT
            else -> null
        } ?: return null
        state = SendState.AwaitingFix(reason)
        return reason
    }

    /** Marks a send as ready to write. Existing [AwaitingFix] state keeps its reason. */
    fun beginSend(reason: SendReason): Boolean {
        when (state) {
            is SendState.AwaitingFix -> return true
            SendState.Idle, is SendState.Failed -> {
                state = SendState.AwaitingFix(reason)
                return true
            }
            else -> return false
        }
    }

    /** The fetched fix is in hand and the payload is about to be written. */
    fun beginWrite(): SendReason? {
        val current = state as? SendState.AwaitingFix ?: return null
        state = SendState.Writing(current.reason)
        return current.reason
    }

    /** The transport accepted the write; record the time and start waiting for the ack. */
    fun onWriteQueued() {
        if (state !is SendState.Writing) return
        lastSentAtMillis = now()
    }

    fun onWriteSucceeded(): SendReason? {
        val current = state as? SendState.Writing ?: return null
        isWakeSendActive = false
        state = SendState.Idle
        return current.reason
    }

    fun onWriteFailed(cause: SendFailure): SendReason? {
        val current = state as? SendState.Writing ?: return null
        state = SendState.Failed(current.reason, cause)
        return current.reason
    }

    /** No fix was available. Returns the reason only when the failure should be reported. */
    fun onFixMissing(): SendReason? {
        val current = state as? SendState.AwaitingFix ?: return null
        if (current.reason == SendReason.MANUAL) isWakeSendActive = false
        state = SendState.Failed(current.reason, SendFailure.NO_FIX)
        return current.reason.takeIf { it == SendReason.MANUAL }
    }

    /** The link dropped before the payload could be written. */
    fun onLinkLostBeforeWrite(): SendReason? {
        val current = state as? SendState.AwaitingFix ?: return null
        if (current.reason == SendReason.MANUAL) isWakeSendActive = false
        state = SendState.Failed(current.reason, SendFailure.NOT_READY)
        return current.reason.takeIf { it == SendReason.MANUAL }
    }

    /**
     * A link drop is expected during a wake (the camera drops the first probe), so a
     * pending wake survives it; an interrupted write does not.
     */
    fun onDisconnected() {
        when (state) {
            is SendState.AwaitingWake, is SendState.AwaitingFix -> Unit
            else -> state = SendState.Idle
        }
    }

    fun sentRecently(windowMillis: Long = CATCH_UP_MIN_AGE_MS): Boolean =
        lastSentAtMillis != 0L && now() - lastSentAtMillis < windowMillis

    fun reset() {
        state = SendState.Idle
        isWakeSendActive = false
        lastSentAtMillis = 0L
    }

    companion object {
        /** Skip a due catch-up send when a send happened within this window, even for short intervals. */
        const val CATCH_UP_MIN_AGE_MS = 15_000L

        /** Budget for a manual wake-and-send, including the deep-sleep broadcast wait and the fix. */
        const val MANUAL_WAKE_SEND_TIMEOUT_MS = 60_000L
    }
}
