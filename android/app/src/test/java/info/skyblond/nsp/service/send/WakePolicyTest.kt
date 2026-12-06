package info.skyblond.nsp.service.send

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakePolicyTest {

    @Test
    fun disabledSettingNeverWakes() {
        assertFalse(
            WakePolicy.shouldWakeAutomatically(
                wakeInDeepSleep = false,
                autoSendDue = true,
                nowMillis = 120_000L,
                lastAutoWakeMillis = 0L
            )
        )
    }

    @Test
    fun nothingWakesWhenNoSendIsDue() {
        assertFalse(
            WakePolicy.shouldWakeAutomatically(
                wakeInDeepSleep = true,
                autoSendDue = false,
                nowMillis = 120_000L,
                lastAutoWakeMillis = 0L
            )
        )
    }

    @Test
    fun throttleBlocksAWakeUntilTheWindowElapses() {
        assertFalse(
            WakePolicy.shouldWakeAutomatically(
                wakeInDeepSleep = true,
                autoSendDue = true,
                nowMillis = 60_000L + WakePolicy.AUTO_WAKE_THROTTLE_MS - 1,
                lastAutoWakeMillis = 60_000L
            )
        )
        assertTrue(
            WakePolicy.shouldWakeAutomatically(
                wakeInDeepSleep = true,
                autoSendDue = true,
                nowMillis = 60_000L + WakePolicy.AUTO_WAKE_THROTTLE_MS,
                lastAutoWakeMillis = 60_000L
            )
        )
    }

    @Test
    fun aDueSendWakesOnceTheInitialThrottleHasPassed() {
        assertTrue(
            WakePolicy.shouldWakeAutomatically(
                wakeInDeepSleep = true,
                autoSendDue = true,
                nowMillis = WakePolicy.AUTO_WAKE_THROTTLE_MS,
                lastAutoWakeMillis = 0L
            )
        )
    }

    @Test
    fun graceAllowsAWakeShortlyBeforeTheIntervalElapses() {
        val interval = 60_000L
        val lastSent = 1_000_000L
        val dueAt = lastSent + interval
        assertTrue(
            WakePolicy.isSendDueWithin(
                intervalMillis = interval,
                lastSentMillis = lastSent,
                nowMillis = dueAt - WakePolicy.AUTO_WAKE_DUE_GRACE_MS,
                graceMillis = WakePolicy.AUTO_WAKE_DUE_GRACE_MS
            )
        )
        assertFalse(
            WakePolicy.isSendDueWithin(
                intervalMillis = interval,
                lastSentMillis = lastSent,
                nowMillis = dueAt - WakePolicy.AUTO_WAKE_DUE_GRACE_MS - 1,
                graceMillis = WakePolicy.AUTO_WAKE_DUE_GRACE_MS
            )
        )
    }

    @Test
    fun zeroGraceKeepsTheStrictDueCheck() {
        val interval = 60_000L
        val lastSent = 1_000_000L
        assertFalse(
            WakePolicy.isSendDueWithin(
                intervalMillis = interval,
                lastSentMillis = lastSent,
                nowMillis = lastSent + interval - 1,
                graceMillis = 0L
            )
        )
        assertTrue(
            WakePolicy.isSendDueWithin(
                intervalMillis = interval,
                lastSentMillis = lastSent,
                nowMillis = lastSent + interval,
                graceMillis = 0L
            )
        )
    }

    @Test
    fun neverSentIsAlwaysDue() {
        assertTrue(
            WakePolicy.isSendDueWithin(
                intervalMillis = 60_000L,
                lastSentMillis = 0L,
                nowMillis = 1L,
                graceMillis = WakePolicy.AUTO_WAKE_DUE_GRACE_MS
            )
        )
    }
}
