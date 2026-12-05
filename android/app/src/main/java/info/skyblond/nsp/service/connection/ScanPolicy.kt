package info.skyblond.nsp.service.connection

import kotlin.random.Random

/** Scan profile for one reconnect scan cycle. */
enum class ScanMode { LOW_LATENCY, BALANCED }

object ScanPolicy {
    /** How long one scan cycle runs before it is stopped and rescheduled. */
    const val SCAN_TIMEOUT_MS = 5_000L

    /** Pause between background scan cycles; a manual wake rescans immediately. */
    const val RETRY_DELAY_MS = 5_000L

    /** Half-width of the random spread applied to a background pause after a miss. */
    private const val RETRY_JITTER_MS = 2_500L

    /** Cooldown before scanning resumes while the battery-saving pause is active. */
    const val BATTERY_RECHECK_MS = 60_000L

    /** Wait before restarting the scan after the camera link dropped unexpectedly. */
    const val RECONNECT_AFTER_DISCONNECT_DELAY_MS = 2_000L

    /** Wait before rescanning after a wake knock, so the camera advertises its new state. */
    const val KNOCK_RESCAN_DELAY_MS = 1_000L

    /** A background scan miss is logged on the first cycle, then once every this many cycles. */
    const val RETRY_LOG_EVERY = 6

    /** A manual wake is a foreground action and scans aggressively; background stays balanced. */
    fun scanMode(isManualWake: Boolean): ScanMode =
        if (isManualWake) ScanMode.LOW_LATENCY else ScanMode.BALANCED

    /**
     * A manual wake rescans immediately. A background miss waits [RETRY_DELAY_MS] plus or
     * minus [RETRY_JITTER_MS]: a sleeping camera advertises sparsely, and a fixed pause can
     * keep the scan windows locked out of phase with those advertisements indefinitely.
     * Spreading the pause keeps the mean duty cycle unchanged. A camera that was seen in
     * the finished window keeps the fixed pause, because the window already overlaps it.
     */
    fun retryDelayMs(isManualWake: Boolean, sawCameraInWindow: Boolean): Long = when {
        isManualWake -> 0L
        sawCameraInWindow -> RETRY_DELAY_MS
        else -> RETRY_DELAY_MS - RETRY_JITTER_MS +
            Random.nextLong(0L, RETRY_JITTER_MS * 2 + 1)
    }

    /**
     * True when a scan cycle should be skipped because the phone is below the
     * configured battery threshold while unplugged. A manual wake always scans.
     */
    fun shouldPauseForBattery(
        isManualWake: Boolean,
        threshold: Int,
        batteryPercent: Int,
        isCharging: Boolean
    ): Boolean {
        if (isManualWake) return false
        if (threshold <= 0) return false
        if (isCharging) return false
        return batteryPercent in 0 until threshold
    }

    /** Log a background scan miss on the first cycle, then once per [RETRY_LOG_EVERY] cycles. */
    fun shouldLogRetryMiss(attempt: Int, isSleeping: Boolean): Boolean =
        !isSleeping && (attempt == 1 || attempt % RETRY_LOG_EVERY == 0)
}
