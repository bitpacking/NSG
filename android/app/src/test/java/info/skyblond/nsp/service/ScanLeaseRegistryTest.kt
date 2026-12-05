package info.skyblond.nsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ScanLeaseRegistryTest {

    private class FakeScheduler : TimeoutScheduler {
        class Task(val delayMs: Long, val action: () -> Unit) {
            var canceled = false
        }

        val tasks = mutableListOf<Task>()

        override fun schedule(delayMs: Long, action: () -> Unit): Cancellable {
            val task = Task(delayMs, action)
            tasks += task
            return Cancellable {
                task.canceled = true
                tasks.remove(task)
            }
        }
    }

    private val scheduler = FakeScheduler()
    private val detached = mutableListOf<Any>()
    private val registry = ScanLeaseRegistry(scheduler) { detached += it }

    @Test
    fun acquiringReplacesAndDetachesThePreviousLease() {
        val first = registry.acquire("first")
        val second = registry.acquire("second")

        assertFalse(first.isActive)
        assertTrue(second.isActive)
        assertEquals(listOf<Any>("first"), detached)
        assertTrue(registry.isActive("second"))
    }

    @Test
    fun explicitReleaseDetachesWithoutFiringTheTimeout() {
        var timedOut = false
        val lease = registry.acquire("owner", timeoutMs = 100L) { timedOut = true }
        val task = scheduler.tasks.single()

        lease.release()

        assertFalse(lease.isActive)
        assertFalse(registry.isActive("owner"))
        assertEquals(listOf<Any>("owner"), detached)
        assertFalse(timedOut)
        assertTrue(task.canceled)
    }

    @Test
    fun timeoutDetachesThenFiresOnlyOnce() {
        var fired = 0
        val lease = registry.acquire("owner", timeoutMs = 100L) { fired++ }
        val task = scheduler.tasks.single()

        task.action()
        task.action()

        assertEquals(1, fired)
        assertFalse(lease.isActive)
        assertEquals(listOf<Any>("owner"), detached)
        assertEquals(100L, task.delayMs)
    }

    @Test
    fun aTimeoutThatLostTheLeaseDoesNothing() {
        var timedOut = false
        val lease = registry.acquire("owner", timeoutMs = 100L) { timedOut = true }
        val task = scheduler.tasks.single()

        lease.release()
        task.action()

        assertFalse(timedOut)
        assertEquals(listOf<Any>("owner"), detached)
    }

    @Test
    fun aStaleTimeoutCannotDisturbTheNextLease() {
        registry.acquire("old", timeoutMs = 100L) { fail("stale timeout fired") }
        val oldTask = scheduler.tasks.single()
        val next = registry.acquire("new", timeoutMs = 100L) {}

        oldTask.action()

        assertTrue(next.isActive)
        assertEquals(listOf<Any>("old"), detached)
    }

    @Test
    fun releaseCurrentDetachesOnlyTheCurrentLease() {
        assertFalse(registry.releaseCurrent())

        var timedOut = false
        val lease = registry.acquire("owner", timeoutMs = 100L) { timedOut = true }
        val task = scheduler.tasks.single()

        assertTrue(registry.releaseCurrent())

        assertFalse(lease.isActive)
        assertFalse(registry.isActive("owner"))
        assertEquals(listOf<Any>("owner"), detached)
        assertFalse(timedOut)
        assertTrue(task.canceled)
        assertFalse(registry.releaseCurrent())
    }

    @Test
    fun ownerLookupsAndReleaseMatchOnlyTheCurrentOwner() {
        val first = registry.acquire("first")
        assertTrue(registry.isActive("first"))
        assertFalse(registry.isActive("second"))

        val second = registry.acquire("second")

        assertFalse(registry.isActive("first"))
        assertTrue(registry.isActive("second"))
        assertFalse(registry.release(first))
        assertFalse(registry.release("first"))
        assertTrue(second.isActive)
        assertTrue(registry.release("second"))
        assertFalse(registry.isActive("second"))
    }
}
