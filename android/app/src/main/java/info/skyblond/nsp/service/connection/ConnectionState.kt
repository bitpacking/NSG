package info.skyblond.nsp.service.connection

import android.content.Context
import info.skyblond.nsp.R

/** What the user sees the connection doing. Written only by [ConnectionSession]. */
sealed class ConnectionState {
    data object Idle : ConnectionState()
    data object Scanning : ConnectionState()

    /** A deeply sleeping camera is being woken with short knock connections. */
    data object Waking : ConnectionState()

    /** Reconnect scanning is paused because the battery is below the configured level. */
    data object Paused : ConnectionState()
    data object Connecting : ConnectionState()
    data object Discovering : ConnectionState()
    data object Pairing : ConnectionState()
    data object Bonding : ConnectionState()
    data object Ready : ConnectionState()
    data object Busy : ConnectionState()

    /** Camera advertises deep sleep and wake-in-sleep is disabled; waiting for it to wake. */
    data object Sleeping : ConnectionState()
    data class Error(val reason: String) : ConnectionState()

    fun label(context: Context): String = when (this) {
        is Idle -> context.getString(R.string.state_idle)
        is Scanning -> context.getString(R.string.state_scanning)
        is Waking -> context.getString(R.string.state_waking)
        is Paused -> context.getString(R.string.state_paused)
        is Connecting -> context.getString(R.string.state_connecting)
        is Discovering -> context.getString(R.string.state_discovering)
        is Pairing -> context.getString(R.string.state_pairing)
        is Bonding -> context.getString(R.string.state_bonding)
        is Ready -> context.getString(R.string.state_ready)
        is Busy -> context.getString(R.string.state_busy)
        is Sleeping -> context.getString(R.string.state_sleeping)
        is Error -> context.getString(R.string.state_error_prefix) + reason
    }
}
