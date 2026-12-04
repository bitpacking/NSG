package info.skyblond.nsp.service.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanPolicyTest {

    @Test
    fun manualWakeScansAggressivelyAndImmediately() {
        assertEquals(ScanMode.LOW_LATENCY, ScanPolicy.scanMode(isManualWake = true))
        assertEquals(0L, ScanPolicy.retryDelayMs(isManualWake = true, sawCameraInWindow = false))
        assertEquals(ScanMode.BALANCED, ScanPolicy.scanMode(isManualWake = false))
        assertEquals(
            ScanPolicy.RETRY_DELAY_MS,
            ScanPolicy.retryDelayMs(isManualWake = false, sawCameraInWindow = true)
        )
    }

    @Test
    fun backgroundMissesUseAJitteredPauseAroundTheMean() {
        val delays = List(200) {
            ScanPolicy.retryDelayMs(isManualWake = false, sawCameraInWindow = false)
        }
        delays.forEach {
            assertTrue(it in ScanPolicy.RETRY_DELAY_MS / 2..ScanPolicy.RETRY_DELAY_MS * 3 / 2)
        }
        assertTrue(delays.toSet().size > 1)
    }

    @Test
    fun batteryPauseOnlyAppliesBelowThresholdWhileUnplugged() {
        val low = 10
        assertTrue(ScanPolicy.shouldPauseForBattery(false, 20, low, isCharging = false))
        assertFalse(ScanPolicy.shouldPauseForBattery(false, 20, 20, isCharging = false))
        assertFalse(ScanPolicy.shouldPauseForBattery(false, 20, low, isCharging = true))
        assertFalse(ScanPolicy.shouldPauseForBattery(false, 0, low, isCharging = false))
        // An unknown battery level is reported as -1 and must not pause the scan.
        assertFalse(ScanPolicy.shouldPauseForBattery(false, 20, -1, isCharging = false))
        // A manual wake must always get a scan attempt.
        assertFalse(ScanPolicy.shouldPauseForBattery(true, 20, low, isCharging = false))
    }

    @Test
    fun backgroundMissesAreLoggedOnTheFirstThenEverySixthCycle() {
        assertTrue(ScanPolicy.shouldLogRetryMiss(1, isSleeping = false))
        assertFalse(ScanPolicy.shouldLogRetryMiss(2, isSleeping = false))
        assertFalse(ScanPolicy.shouldLogRetryMiss(5, isSleeping = false))
        assertTrue(ScanPolicy.shouldLogRetryMiss(6, isSleeping = false))
        assertFalse(ScanPolicy.shouldLogRetryMiss(7, isSleeping = false))
        assertTrue(ScanPolicy.shouldLogRetryMiss(12, isSleeping = false))
        // A sleeping camera was found on purpose; "not found" would be misleading.
        assertFalse(ScanPolicy.shouldLogRetryMiss(1, isSleeping = true))
        assertFalse(ScanPolicy.shouldLogRetryMiss(6, isSleeping = true))
    }
}
