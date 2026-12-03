package info.skyblond.nsp.service.send

/** Decides whether a sleeping camera may be woken for an automatic send. */
object WakePolicy {
    /** Minimum gap between two automatic wake attempts, so a failing wake is not retried every scan cycle. */
    const val AUTO_WAKE_THROTTLE_MS = 60_000L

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
