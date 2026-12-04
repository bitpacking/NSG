package info.skyblond.nsp.service.connection

/** User-facing connection state derived from a [LinkState]. */
enum class LinkUiState { IDLE, CONNECTING, DISCOVERING, PAIRING, READY, BUSY, SLEEPING }

object ConnectionProjector {
    /** Failed states carry a message the caller reports separately, so they project to null. */
    fun project(state: LinkState): LinkUiState? = when (state) {
        LinkState.Idle -> LinkUiState.IDLE
        is LinkState.Scanning,
        is LinkState.Knocking,
        is LinkState.Connecting,
        is LinkState.Backoff,
        LinkState.BatteryPaused -> LinkUiState.CONNECTING
        LinkState.Sleeping -> LinkUiState.SLEEPING
        is LinkState.Discovering -> LinkUiState.DISCOVERING
        LinkState.Handshaking -> LinkUiState.PAIRING
        LinkState.Ready -> LinkUiState.READY
        LinkState.Sending -> LinkUiState.BUSY
        is LinkState.Failed -> null
    }
}
