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
}
