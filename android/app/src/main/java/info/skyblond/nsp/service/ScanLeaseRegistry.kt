package info.skyblond.nsp.service

/** A scheduled action that can be cancelled before it runs. */
fun interface Cancellable {
    fun cancel()
}

/** Schedules the lease timeouts. Production backs this with the service coroutine scope. */
fun interface TimeoutScheduler {
    fun schedule(delayMs: Long, action: () -> Unit): Cancellable
}

/**
 * One owner's exclusive right to use the shared scanner. Identity is the lease object,
 * not [owner]: a late callback or timeout can only affect the lease it was created for.
 */
class ScanLease internal constructor(
    private val registry: ScanLeaseRegistry,
    internal val owner: Any,
) {
    val isActive: Boolean get() = registry.isActive(this)

    fun release() {
        registry.release(this)
    }
}

/**
 * Tracks which owner may use the shared scanner. Acquiring a lease detaches the current
 * one first, so callers never have to stop each other's scans. Only the lease that is
 * still current can be released or time out; stale timeouts are ignored.
 */
class ScanLeaseRegistry(
    private val scheduler: TimeoutScheduler,
    private val onDetach: (owner: Any) -> Unit,
) {
    private class Active(val lease: ScanLease, var timeout: Cancellable? = null)

    private val lock = Any()
    private var active: Active? = null

    /**
     * Installs [owner] as the scanner's sole user, detaching the previous one, and
     * optionally arms a timeout. [onTimeout] runs only if this lease is still current
     * when the timeout fires; it runs after the lease has been detached.
     */
    fun acquire(
        owner: Any,
        timeoutMs: Long? = null,
        onTimeout: (() -> Unit)? = null,
    ): ScanLease {
        val lease = ScanLease(this, owner)
        val entry = Active(lease)
        val previous: Active?
        synchronized(lock) {
            previous = active
            active = entry
            previous?.timeout?.cancel()
        }
        previous?.let { onDetach(it.lease.owner) }
        if (timeoutMs != null && onTimeout != null) {
            val timeout = scheduler.schedule(timeoutMs) {
                if (detachIfCurrent(lease, cancelTimeout = false)) onTimeout()
            }
            synchronized(lock) {
                if (active?.lease === lease) {
                    entry.timeout = timeout
                } else {
                    // The lease was released (or replaced) before the timeout was armed.
                    timeout.cancel()
                }
            }
        }
        return lease
    }

    /** Detaches [lease] only when it is still current. Explicit release never times out. */
    fun release(lease: ScanLease): Boolean {
        val entry = synchronized(lock) {
            val current = active ?: return false
            if (current.lease !== lease) return false
            active = null
            current
        }
        entry.timeout?.cancel()
        onDetach(lease.owner)
        return true
    }

    /** Detaches whichever lease is owned by [owner], if any. */
    fun release(owner: Any): Boolean {
        val lease = synchronized(lock) {
            active?.lease?.takeIf { it.owner === owner }
        } ?: return false
        return release(lease)
    }

    /** Detaches the current lease, if any. */
    fun releaseCurrent(): Boolean {
        val current = synchronized(lock) { active?.lease } ?: return false
        return release(current)
    }

    fun isActive(lease: ScanLease): Boolean = synchronized(lock) { active?.lease === lease }

    fun isActive(owner: Any): Boolean = synchronized(lock) { active?.lease?.owner === owner }

    val hasActive: Boolean get() = synchronized(lock) { active != null }

    private fun detachIfCurrent(lease: ScanLease, cancelTimeout: Boolean): Boolean {
        val entry = synchronized(lock) {
            val current = active ?: return false
            if (current.lease !== lease) return false
            active = null
            current
        }
        if (cancelTimeout) entry.timeout?.cancel()
        onDetach(lease.owner)
        return true
    }
}
