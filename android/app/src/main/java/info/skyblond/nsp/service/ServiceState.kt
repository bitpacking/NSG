package info.skyblond.nsp.service

data class GpsState(
    val locating: Boolean = false,
    val hasFix: Boolean = false,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyMeters: Float? = null,
    val altitudeMeters: Float? = null,
    val lastFixTime: Long? = null,
    val lastSentTime: Long? = null,
    val lastSendFailed: Boolean = false
)

data class LogEntry(
    val timestamp: Long,
    val message: String
)

sealed class TimeSyncEvent {
    data object Started : TimeSyncEvent()
    data object Succeeded : TimeSyncEvent()
    data class Rejected(val status: Int) : TimeSyncEvent()
    data object Failed : TimeSyncEvent()
}
