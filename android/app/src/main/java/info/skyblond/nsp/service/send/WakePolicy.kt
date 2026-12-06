package info.skyblond.nsp.service.send

/** Decides whether a sleeping camera may be woken for an automatic send. */
object WakePolicy {
    /** Minimum gap between two automatic wake attempts, so a failing wake is not retried every scan cycle. */
    const val AUTO_WAKE_THROTTLE_MS = 60_000L

    /**
     * How early a sleeping camera may be woken for an automatic send. A knock takes
     * about half a minute to reach a ready link, so an advertisement seen within this
     * window still has the camera awake by the due time; waking earlier only keeps it
     * awake without sending any sooner.
     */
    const val AUTO_WAKE_DUE_GRACE_MS = 30_000L

    /**
     * True when the send interval has elapsed, allowing [graceMillis] of lead time.
     * Only wake decisions use a grace; gating the actual send must pass zero.
     */
    fun isSendDueWithin(
        intervalMillis: Long,
        lastSentMillis: Long,
        nowMillis: Long,
        graceMillis: Long,
    ): Boolean {
        if (lastSentMillis == 0L) return true
        return nowMillis - lastSentMillis >= (intervalMillis - graceMillis).coerceAtLeast(0L)
    }

    fun shouldWakeAutomatically(
        wakeInDeepSleep: Boolean,
        autoSendDue: Boolean,
        nowMillis: Long,
        lastAutoWakeMillis: Long
    ): Boolean {
        if (!wakeInDeepSleep) return false
        if (!autoSendDue) return false
        return nowMillis - lastAutoWakeMillis >= AUTO_WAKE_THROTTLE_MS
    }
}
