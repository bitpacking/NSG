package info.skyblond.nsp.service.connection

/**
 * Decides whether a stage-1 rejection during a saved-camera reconnect should trigger
 * one automatic SnapBridge identity re-extraction. The camera advertises only the
 * device half of its stored identity, so a stale nonce cannot be detected from the
 * advertisement; re-extracting from the advertised device ID recovers it.
 */
object IdentityRecoveryPolicy {
    fun shouldReextract(
        isReconnect: Boolean,
        alreadyAttempted: Boolean,
        extractionActive: Boolean,
        extractionAvailable: Boolean
    ): Boolean = isReconnect && !alreadyAttempted && !extractionActive && extractionAvailable

    /**
     * Decides how to pair a selected camera whose advertisement already carries a
     * stored device ID while this app has no fixed identity. With SnapBridge installed,
     * the full identity can be recovered from its install-time seed; without it, the
     * stored identity is out of reach, so the camera is paired as a new device instead.
     */
    fun shouldAutoExtractOnPairing(
        advertisedDevice: Long?,
        fixedDevice: Long?,
        snapBridgeInstalled: Boolean,
    ): Boolean = advertisedDevice != null && fixedDevice == null && snapBridgeInstalled
}
