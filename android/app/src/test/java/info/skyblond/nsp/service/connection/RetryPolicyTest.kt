package info.skyblond.nsp.service.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryPolicyTest {

    @Test
    fun classifiesGattStatuses() {
        assertEquals(GattFailure.DEVICE_ID_REJECTED, RetryPolicy.classify(133))
        assertEquals(GattFailure.LINK_DROPPED, RetryPolicy.classify(8))
        assertEquals(GattFailure.LINK_DROPPED, RetryPolicy.classify(19))
        assertEquals(GattFailure.OTHER, RetryPolicy.classify(5))
        assertEquals(GattFailure.OTHER, RetryPolicy.classify(0))
        assertEquals(GattFailure.OTHER, RetryPolicy.classify(null))
    }

    @Test
    fun onlyADeviceIdRejectionWithinTheLimitMayAdoptTheAdvertisedId() {
        assertTrue(RetryPolicy.shouldAdoptBroadcastId(133, 0))
        assertTrue(RetryPolicy.shouldAdoptBroadcastId(133, 1))
        assertFalse(RetryPolicy.shouldAdoptBroadcastId(133, RetryPolicy.MAX_ID_ADOPT_RETRIES))
        assertFalse(RetryPolicy.shouldAdoptBroadcastId(8, 0))
        assertFalse(RetryPolicy.shouldAdoptBroadcastId(19, 0))
        assertFalse(RetryPolicy.shouldAdoptBroadcastId(null, 0))
    }

    @Test
    fun onlyTimeoutAndPeerTerminationCountAsExpectedWakeDrops() {
        assertTrue(RetryPolicy.isExpectedWakeDrop(8))
        assertTrue(RetryPolicy.isExpectedWakeDrop(19))
        assertFalse(RetryPolicy.isExpectedWakeDrop(133))
        assertFalse(RetryPolicy.isExpectedWakeDrop(5))
        assertFalse(RetryPolicy.isExpectedWakeDrop(null))
    }
}
