package info.skyblond.nsp.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val UNKNOWN_VALUE = "—"

internal fun formatLatitude(latitude: Double?): String {
    if (latitude == null) return UNKNOWN_VALUE
    val hemisphere = if (latitude < 0) "S" else "N"
    return String.format(Locale.US, "%.6f° %s", abs(latitude), hemisphere)
}

internal fun formatLongitude(longitude: Double?): String {
    if (longitude == null) return UNKNOWN_VALUE
    val hemisphere = if (longitude < 0) "W" else "E"
    return String.format(Locale.US, "%.6f° %s", abs(longitude), hemisphere)
}

internal fun formatAccuracy(accuracyMeters: Float?): String =
    accuracyMeters?.let { String.format(Locale.US, "±%d m", it.roundToInt()) } ?: UNKNOWN_VALUE

internal fun formatAltitude(altitudeMeters: Float?): String =
    altitudeMeters?.let { String.format(Locale.US, "%d m", it.roundToInt()) } ?: UNKNOWN_VALUE

internal fun formatTime(epochMillis: Long?): String {
    if (epochMillis == null) return UNKNOWN_VALUE
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(epochMillis))
}

internal enum class FixAgeUnit { JUST_NOW, SECONDS, MINUTES, HOURS, DAYS }

internal data class FixAge(val value: Long, val unit: FixAgeUnit)

internal fun fixAge(nowMillis: Long, fixMillis: Long): FixAge {
    val ageMillis = (nowMillis - fixMillis).coerceAtLeast(0L)
    return when {
        ageMillis < 5_000L -> FixAge(0L, FixAgeUnit.JUST_NOW)
        ageMillis < 60_000L -> FixAge(ageMillis / 1_000L, FixAgeUnit.SECONDS)
        ageMillis < 3_600_000L -> FixAge(ageMillis / 60_000L, FixAgeUnit.MINUTES)
        ageMillis < 86_400_000L -> FixAge(ageMillis / 3_600_000L, FixAgeUnit.HOURS)
        else -> FixAge(ageMillis / 86_400_000L, FixAgeUnit.DAYS)
    }
}
