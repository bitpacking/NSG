package info.skyblond.nsp.service

import android.bluetooth.le.ScanRecord
import android.os.Build
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Random

/**
 * Parsed Nikon (company 0x0399) manufacturer data: the controller device ID the camera
 * expects plus the LSS status flags byte that follows it.
 */
data class NikonAdvertisement(
    val deviceId: Long,
    private val flags: Byte?
) {
    /** LSS flags bit0: the camera is in deep sleep. */
    val deepSleep: Boolean get() = flags != null && (flags.toInt() and 0x01) != 0

    /** LSS flags bit3: the camera can be woken by a plain connection. */
    val quickWakeUp: Boolean get() = flags != null && (flags.toInt() and 0x08) != 0
}

private const val NIKON_COMPANY_ID = 0x0399

/** Small, dependency-free helpers shared by the pairing session and the service. */
object BleHelpers {
    const val DEFAULT_CONTROLLER_NAME = "nsg-poc"

    /**
     * Case-insensitive exact match, or one name being a prefix of the other (some ROMs
     * truncate device names over classic discovery). A bare contains() check could match
     * an unrelated device whose name merely embeds the target string.
     */
    fun namesMatch(foundName: String?, targetName: String?): Boolean {
        if (foundName.isNullOrBlank() || targetName.isNullOrBlank()) return false
        val a = foundName.trim().lowercase(Locale.ROOT)
        val b = targetName.trim().lowercase(Locale.ROOT)
        val (shorter, longer) = if (a.length <= b.length) a to b else b to a
        return a == b || (shorter.length >= 4 && longer.startsWith(shorter))
    }

    /**
     * SnapBridge-style controller name: "Android_" + sanitized Build.MODEL + "_%04d".
     */
    fun generateSnapBridgeControllerName(): String {
        val model = Build.MODEL.replace(Regex("[^\\x21-\\x7e]"), "_")
        val suffix = String.format(Locale.US, "_%04d", Random().nextInt(10000))
        val clientName = if (model.length > 31 - suffix.length) {
            model.substring(0, 31 - suffix.length) + suffix
        } else {
            model + suffix
        }
        return "Android_" + clientName
    }

    fun formatTimestamp(ms: Long): String {
        return try {
            Instant.ofEpochMilli(ms)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        } catch (_: Exception) {
            ms.toString()
        }
    }

    fun formatManufacturerData(record: ScanRecord?): String {
        val data = record?.manufacturerSpecificData ?: return ""
        if (data.size() == 0) return "none"
        val sb = StringBuilder()
        for (i in 0 until data.size()) {
            val key = data.keyAt(i)
            val bytes = data.get(key) ?: continue
            sb.append("company=0x%04X ".format(key))
            sb.append(bytes.joinToString(" ") { "%02x".format(it) })
            if (i < data.size() - 1) sb.append("; ")
        }
        return sb.toString()
    }

    /**
     * Nikon cameras advertise the controller device ID they expect in manufacturer data:
     * company 0x0399 (Nikon) + 4-byte little-endian device ID, optionally followed by the
     * LSS flags byte. ScanRecord strips the company ID, so the payload starts at the ID.
     * Returns null when absent.
     */
    fun parseNikonAdvertisement(record: ScanRecord?): NikonAdvertisement? {
        val data = record?.manufacturerSpecificData ?: return null
        for (i in 0 until data.size()) {
            if (data.keyAt(i) != NIKON_COMPANY_ID) continue
            val bytes = data.get(data.keyAt(i)) ?: continue
            return parseAdvertisement(bytes, deviceIdOffset = 0, flagsOffset = 4)
        }
        return null
    }

    /** Parses the flattened manufacturer data held by [info.skyblond.nsp.data.DiscoveredCamera]. */
    fun parseNikonAdvertisement(data: ByteArray?): NikonAdvertisement? {
        if (data == null || data.size < 6) return null
        val company = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        if (company != NIKON_COMPANY_ID) return null
        return parseAdvertisement(data, deviceIdOffset = 2, flagsOffset = 6)
    }

    private fun parseAdvertisement(
        data: ByteArray,
        deviceIdOffset: Int,
        flagsOffset: Int
    ): NikonAdvertisement? {
        if (data.size < deviceIdOffset + 4) return null
        val id = ((data[deviceIdOffset].toLong() and 0xFF) or
                ((data[deviceIdOffset + 1].toLong() and 0xFF) shl 8) or
                ((data[deviceIdOffset + 2].toLong() and 0xFF) shl 16) or
                ((data[deviceIdOffset + 3].toLong() and 0xFF) shl 24)) and 0xFFFFFFFFL
        val flags = if (data.size > flagsOffset) data[flagsOffset] else null
        return NikonAdvertisement(id, flags)
    }

    fun extractAdvertisedDeviceId(record: ScanRecord?): Long? =
        parseNikonAdvertisement(record)?.deviceId

    fun extractAdvertisedDeviceId(data: ByteArray?): Long? =
        parseNikonAdvertisement(data)?.deviceId
}

fun ByteArray.toHex(): String =
    joinToString(" ") { "%02x".format(it) }

fun Long.toHexString(): String =
    "0x%016x".format(this)
