package info.skyblond.nsp.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.math.abs

/**
 * Encodes the 10-byte TIME payload written to the camera's 0x2006 characteristic.
 *
 * The date and time fields are UTC. The camera converts them to local time using
 * the offset fields; the daylight-saving part is encoded separately.
 */
object TimePayloadGenerator {

    fun build(instant: Instant, zone: ZoneId): ByteArray {
        val utc = ZonedDateTime.ofInstant(instant, ZoneOffset.UTC)
        val totalOffsetSeconds = zone.rules.getOffset(instant).totalSeconds.toLong()
        val dstSeconds = zone.rules.getDaylightSavings(instant).seconds
        val standardOffsetSeconds = totalOffsetSeconds - dstSeconds
        val offsetHours = (standardOffsetSeconds / 3_600).toInt()
        val offsetMinutes = abs(((standardOffsetSeconds % 3_600) / 60).toInt())

        val buffer = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(utc.year.toShort())
        buffer.put(utc.monthValue.toByte())
        buffer.put(utc.dayOfMonth.toByte())
        buffer.put(utc.hour.toByte())
        buffer.put(utc.minute.toByte())
        buffer.put(utc.second.toByte())
        buffer.put(dstCode(dstSeconds))
        buffer.put(offsetHours.toByte())
        buffer.put(offsetMinutes.toByte())
        return buffer.array()
    }

    internal fun dstCode(daylightSavingsSeconds: Long): Byte = when (daylightSavingsSeconds) {
        0L -> 0
        1_800L -> 2
        3_600L -> 4
        7_200L -> 8
        else -> 0xFF.toByte()
    }
}
