package info.skyblond.nsp.service.connection

/** How a GATT failure should be treated by the reconnect flow. */
enum class GattFailure {
    /** The camera rejected the link because it expects a different controller device ID. */
    DEVICE_ID_REJECTED,

    /** The link dropped while the camera was waking up or going back to sleep. */
    LINK_DROPPED,

    /** Any other GATT error; report it instead of retrying silently. */
    OTHER
}

object RetryPolicy {
    /** How many times a device-ID rejection may trigger a rescan to adopt the advertised ID. */
    const val MAX_ID_ADOPT_RETRIES = 2

    private const val GATT_ERROR = 133
    private const val GATT_CONN_TIMEOUT = 8
    private const val GATT_CONN_TERMINATE_PEER_USER = 19

    fun classify(status: Int?): GattFailure = when (status) {
        GATT_ERROR -> GattFailure.DEVICE_ID_REJECTED
        GATT_CONN_TIMEOUT, GATT_CONN_TERMINATE_PEER_USER -> GattFailure.LINK_DROPPED
        else -> GattFailure.OTHER
    }

    /** True while a device-ID rejection may still be resolved by adopting the advertised ID. */
    fun shouldAdoptBroadcastId(status: Int?, retriesUsed: Int): Boolean =
        classify(status) == GattFailure.DEVICE_ID_REJECTED &&
            retriesUsed < MAX_ID_ADOPT_RETRIES

    /** True for a link drop that is expected while the camera wakes or returns to sleep. */
    fun isExpectedWakeDrop(status: Int?): Boolean =
        classify(status) == GattFailure.LINK_DROPPED
}
