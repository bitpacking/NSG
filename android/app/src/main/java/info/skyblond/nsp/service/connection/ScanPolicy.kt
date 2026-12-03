package info.skyblond.nsp.service.connection

/** Scan profile for one reconnect scan cycle. */
enum class ScanMode { LOW_LATENCY, BALANCED }

object ScanPolicy {
    /** How long one scan cycle runs before it is stopped and rescheduled. */
    const val SCAN_TIMEOUT_MS = 5_000L

    /** Pause between background scan cycles; a manual wake rescans immediately. */
    const val RETRY_DELAY_MS = 5_000L

    /** Cooldown before scanning resumes while the battery-saving pause is active. */
    const val BATTERY_RECHECK_MS = 60_000L

    /** A background scan miss is logged on the first cycle, then once every this many cycles. */
    const val RETRY_LOG_EVERY = 6

    /** A manual wake is a foreground action and scans aggressively; background stays balanced. */
    fun scanMode(isManualWake: Boolean): ScanMode =
        if (isManualWake) ScanMode.LOW_LATENCY else ScanMode.BALANCED

    /** A manual wake rescans immediately; background waits out the power-saving delay. */
    fun retryDelayMs(isManualWake: Boolean): Long =
        if (isManualWake) 0L else RETRY_DELAY_MS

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
