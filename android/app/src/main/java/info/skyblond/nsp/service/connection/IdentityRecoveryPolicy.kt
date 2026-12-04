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
}
