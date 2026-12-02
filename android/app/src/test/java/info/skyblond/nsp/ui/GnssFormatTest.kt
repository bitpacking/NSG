package info.skyblond.nsp.ui

import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class GnssFormatTest {

    @Test
    fun latitudeUsesHemisphere() {
        assertEquals("33.801417° N", formatLatitude(33.801417))
        assertEquals("0.500000° S", formatLatitude(-0.5))
    }

    @Test
    fun longitudeUsesHemisphere() {
        assertEquals("104.247358° E", formatLongitude(104.247358))
        assertEquals("104.247358° W", formatLongitude(-104.247358))
    }

    @Test
    fun missingCoordinatesShowPlaceholder() {
        assertEquals(UNKNOWN_VALUE, formatLatitude(null))
        assertEquals(UNKNOWN_VALUE, formatLongitude(null))
    }

    @Test
    fun accuracyRoundsToWholeMeters() {
        assertEquals("±40 m", formatAccuracy(40.4f))
        assertEquals("±41 m", formatAccuracy(40.6f))
        assertEquals(UNKNOWN_VALUE, formatAccuracy(null))
    }

    @Test
    fun altitudeRoundsToWholeMeters() {
        assertEquals("0 m", formatAltitude(0f))
        assertEquals("12 m", formatAltitude(12.4f))
        assertEquals(UNKNOWN_VALUE, formatAltitude(null))
    }

    @Test
    fun timeShowsHoursMinutesSeconds() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("00:00:00", formatTime(0L))
            assertEquals("01:02:03", formatTime(3_723_000L))
            assertEquals(UNKNOWN_VALUE, formatTime(null))
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
