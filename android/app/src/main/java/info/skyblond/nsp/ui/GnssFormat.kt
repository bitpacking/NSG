package info.skyblond.nsp.ui

import android.content.Context
import info.skyblond.nsp.R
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

internal enum class FixAgeUnit { JUST_NOW, SECONDS, MINUTES, HOURS, DAYS, YEARS }

internal data class FixAge(val value: Long, val unit: FixAgeUnit)

private const val DAYS_PER_YEAR = 365L
private const val MILLIS_PER_DAY = 86_400_000L

internal fun fixAge(nowMillis: Long, fixMillis: Long): FixAge {
    val ageMillis = (nowMillis - fixMillis).coerceAtLeast(0L)
    val yearMillis = DAYS_PER_YEAR * MILLIS_PER_DAY
    return when {
        ageMillis < 5_000L -> FixAge(0L, FixAgeUnit.JUST_NOW)
        ageMillis < 60_000L -> FixAge(ageMillis / 1_000L, FixAgeUnit.SECONDS)
        ageMillis < 3_600_000L -> FixAge(ageMillis / 60_000L, FixAgeUnit.MINUTES)
        ageMillis < MILLIS_PER_DAY -> FixAge(ageMillis / 3_600_000L, FixAgeUnit.HOURS)
        ageMillis < yearMillis -> FixAge(ageMillis / MILLIS_PER_DAY, FixAgeUnit.DAYS)
        else -> FixAge(ageMillis / yearMillis, FixAgeUnit.YEARS)
    }
}

internal fun fixAgeText(context: Context, nowMillis: Long, thenMillis: Long): String {
    val age = fixAge(nowMillis, thenMillis)
    return when (age.unit) {
        FixAgeUnit.JUST_NOW -> context.getString(R.string.location_age_just_now)
        FixAgeUnit.SECONDS -> context.getString(R.string.location_age_seconds, age.value)
        FixAgeUnit.MINUTES -> context.getString(R.string.location_age_minutes, age.value)
        FixAgeUnit.HOURS -> context.getString(R.string.location_age_hours, age.value)
        FixAgeUnit.DAYS -> context.getString(R.string.location_age_days, age.value)
        FixAgeUnit.YEARS -> context.getString(R.string.location_age_years, age.value)
    }
}
