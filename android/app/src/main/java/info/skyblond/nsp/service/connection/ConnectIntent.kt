package info.skyblond.nsp.service.connection

import info.skyblond.nsp.data.PairedCamera

/** Why the session is working on a BLE link; chosen once at the entry point. */
sealed interface ConnectIntent {
    /** Pair a new camera; no saved identity is trusted yet. */
    data object PairNew : ConnectIntent

    /** Reconnect to a saved camera. */
    data class Reconnect(val camera: PairedCamera, val wake: WakeIntent) : ConnectIntent

    /** Recover the SnapBridge device ID a camera expects. */
    data class AutoExtract(val camera: PairedCamera) : ConnectIntent
}

/** Whether a reconnect may wake a sleeping camera, and on whose behalf. */
enum class WakeIntent {
    /** Background reconnect: a sleeping camera stays asleep. */
    NONE,

    /** The user is sending or connecting: wake the camera regardless of settings and battery. */
    MANUAL,

    /** Wake-in-sleep is enabled and an automatic send is due. */
    AUTO
}
