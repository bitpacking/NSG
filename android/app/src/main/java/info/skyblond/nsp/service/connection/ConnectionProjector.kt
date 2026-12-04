package info.skyblond.nsp.service.connection

/** User-facing connection state derived from a [LinkState]. */
enum class LinkUiState {
    IDLE, SCANNING, WAKING, PAUSED, CONNECTING, DISCOVERING, PAIRING, READY, BUSY, SLEEPING
}

object ConnectionProjector {
    /** Failed states carry a message the caller reports separately, so they project to null. */
    fun project(state: LinkState): LinkUiState? = when (state) {
        LinkState.Idle -> LinkUiState.IDLE
        is LinkState.Scanning -> LinkUiState.SCANNING
        is LinkState.Knocking -> LinkUiState.WAKING
        LinkState.BatteryPaused -> LinkUiState.PAUSED
        is LinkState.Connecting,
        is LinkState.Backoff -> LinkUiState.CONNECTING
        LinkState.Sleeping -> LinkUiState.SLEEPING
        is LinkState.Discovering -> LinkUiState.DISCOVERING
        LinkState.Handshaking -> LinkUiState.PAIRING
        LinkState.Ready -> LinkUiState.READY
        LinkState.Sending -> LinkUiState.BUSY
        is LinkState.Failed -> null
    }
}
