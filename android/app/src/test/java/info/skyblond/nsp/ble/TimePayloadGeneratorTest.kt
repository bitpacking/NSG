package info.skyblond.nsp.ble

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TimePayloadGeneratorTest {

    @Test
    fun payloadIsTenBytes() {
        val payload = TimePayloadGenerator.build(
            Instant.parse("2026-12-04T04:34:56Z"),
            ZoneId.of("Asia/Shanghai")
        )
        assertEquals(10, payload.size)
    }

    @Test
    fun utcTimeAndZoneAreEncoded() {
        val payload = TimePayloadGenerator.build(
            Instant.parse("2026-12-04T04:34:56Z"),
            ZoneId.of("Asia/Shanghai")
        )
        val expected = byteArrayOf(
            0xEA.toByte(), 0x07.toByte(), // year 2026 little-endian
            0x0C.toByte(), 0x04.toByte(), // month, day
            0x04.toByte(), 0x22.toByte(), 0x38.toByte(), // 04:34:56 UTC
            0x00.toByte(), // DST
            0x08.toByte(), // UTC+8
            0x00.toByte() // offset minutes
        )
        assertArrayEquals(expected, payload)
    }

    @Test
    fun halfHourOffsetKeepsTheMinutePart() {
        val payload = TimePayloadGenerator.build(
            Instant.parse("2026-12-04T00:00:00Z"),
            ZoneId.of("Asia/Kolkata")
        )
        assertEquals(5, payload[8].toInt())
        assertEquals(30, payload[9].toInt())
    }

    @Test
    fun negativeOffsetUsesSignedHoursAndAbsoluteMinutes() {
        val payload = TimePayloadGenerator.build(
            Instant.parse("2026-12-04T17:34:56Z"),
            ZoneId.of("America/New_York")
        )
        // The time fields stay UTC; the standard offset carries UTC-5.
        assertEquals(17, payload[4].toInt())
        assertEquals(0, payload[7].toInt())
        assertEquals(-5, payload[8].toInt())
        assertEquals(0, payload[9].toInt())
    }

    @Test
    fun daylightSavingIsEncodedSeparately() {
        val payload = TimePayloadGenerator.build(
            Instant.parse("2026-07-01T16:00:00Z"),
            ZoneId.of("America/New_York")
        )
        // The time fields stay UTC; the standard offset stays UTC-5 and DST is 60 minutes.
        assertEquals(16, payload[4].toInt())
        assertEquals(4, payload[7].toInt())
        assertEquals(-5, payload[8].toInt())
        assertEquals(0, payload[9].toInt())
    }

    @Test
    fun utcFieldsDoNotFollowTheLocalDate() {
        val payload = TimePayloadGenerator.build(
            Instant.parse("2026-12-04T16:34:56Z"),
            ZoneId.of("Asia/Shanghai")
        )
        // Local time is already the next day in UTC+8, but the fields stay UTC.
        assertEquals(4, payload[3].toInt())
        assertEquals(16, payload[4].toInt())
        assertEquals(34, payload[5].toInt())
        assertEquals(56, payload[6].toInt())
    }

    @Test
    fun dstCodeMapsKnownDurations() {
        assertEquals(0, TimePayloadGenerator.dstCode(0L).toInt())
        assertEquals(2, TimePayloadGenerator.dstCode(1_800L).toInt())
        assertEquals(4, TimePayloadGenerator.dstCode(3_600L).toInt())
        assertEquals(8, TimePayloadGenerator.dstCode(7_200L).toInt())
        assertEquals(0xFF.toByte(), TimePayloadGenerator.dstCode(2_700L))
    }
}
