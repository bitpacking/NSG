package info.skyblond.nsp.service.connection

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentityRecoveryPolicyTest {

    @Test
    fun recoversOnceOnAReconnectWhenExtractionIsAvailable() {
        assertTrue(
            IdentityRecoveryPolicy.shouldReextract(
                isReconnect = true,
                alreadyAttempted = false,
                extractionActive = false,
                extractionAvailable = true
            )
        )
    }

    @Test
    fun doesNotRecoverOutsideAReconnect() {
        assertFalse(
            IdentityRecoveryPolicy.shouldReextract(
                isReconnect = false,
                alreadyAttempted = false,
                extractionActive = false,
                extractionAvailable = true
            )
        )
    }

    @Test
    fun recoversAtMostOnce() {
        assertFalse(
            IdentityRecoveryPolicy.shouldReextract(
                isReconnect = true,
                alreadyAttempted = true,
                extractionActive = false,
                extractionAvailable = true
            )
        )
    }

    @Test
    fun doesNotStackExtractionsOrRunWithoutSnapBridge() {
        assertFalse(
            IdentityRecoveryPolicy.shouldReextract(
                isReconnect = true,
                alreadyAttempted = false,
                extractionActive = true,
                extractionAvailable = true
            )
        )
        assertFalse(
            IdentityRecoveryPolicy.shouldReextract(
                isReconnect = true,
                alreadyAttempted = false,
                extractionActive = false,
                extractionAvailable = false
            )
        )
    }

    @Test
    fun extractsOnlyWhenTheCameraHasARecordAndNoFixedIdentityIsSet() {
        assertTrue(
            IdentityRecoveryPolicy.shouldAutoExtractOnPairing(
                advertisedDevice = 0x12345678L,
                fixedDevice = null,
                snapBridgeInstalled = true
            )
        )
        assertFalse(
            IdentityRecoveryPolicy.shouldAutoExtractOnPairing(
                advertisedDevice = 0x12345678L,
                fixedDevice = 0x12345678L,
                snapBridgeInstalled = true
            )
        )
        assertFalse(
            IdentityRecoveryPolicy.shouldAutoExtractOnPairing(
                advertisedDevice = null,
                fixedDevice = null,
                snapBridgeInstalled = true
            )
        )
    }

    @Test
    fun pairsAsANewDeviceWhenSnapBridgeIsNotInstalled() {
        assertFalse(
            IdentityRecoveryPolicy.shouldAutoExtractOnPairing(
                advertisedDevice = 0x12345678L,
                fixedDevice = null,
                snapBridgeInstalled = false
            )
        )
    }
}
