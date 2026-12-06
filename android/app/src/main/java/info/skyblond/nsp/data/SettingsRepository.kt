package info.skyblond.nsp.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * Lightweight persistence for paired cameras. Stores a JSON string per camera.
 */
class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private class CachedCameras(
        val source: Set<String>,
        val cameras: List<PairedCamera>,
    )

    private val cameraCacheLock = Any()
    private var cameraCache: CachedCameras? = null

    fun loadSavedCameras(): List<PairedCamera> {
        val source = prefs.getStringSet(KEY_CAMERAS, emptySet()) ?: emptySet()
        synchronized(cameraCacheLock) {
            cameraCache?.takeIf { it.source == source }?.let { return it.cameras }
            // Legacy or interrupted writes can leave malformed entries behind; one bad
            // entry must not break service startup or the camera list.
            val cameras = source.mapNotNull { raw ->
                runCatching { PairedCamera.fromJson(raw) }
                    .onFailure { Log.w(TAG, "Skipping malformed saved camera: ${it.message}") }
                    .getOrNull()
            }.sortedBy { it.name }
            cameraCache = CachedCameras(source, cameras)
            return cameras
        }
    }

    fun setLastUsedCamera(name: String) {
        prefs.edit().putString(KEY_LAST_USED, name).apply()
    }

    fun lastUsedCamera(): PairedCamera? {
        val name = prefs.getString(KEY_LAST_USED, null) ?: return null
        return loadSavedCameras().firstOrNull { it.name == name }
    }

    /** Camera name auto-connected at startup; null if none is set. */
    fun defaultConnectCameraName(): String? =
        prefs.getString(KEY_DEFAULT_CONNECT, null)?.takeIf { it.isNotBlank() }

    fun setDefaultConnectCameraName(name: String?) {
        prefs.edit()
            .putString(KEY_DEFAULT_CONNECT, name?.takeIf { it.isNotBlank() })
            .apply()
    }

    fun clearLastUsedCamera() {
        prefs.edit().remove(KEY_LAST_USED).apply()
    }
    fun saveCamera(camera: PairedCamera) {
        val current = loadSavedCameras().toMutableList()
        // The camera name is the stable identifier; the BLE address is random and changes
        // between sessions, so replace any existing entry with the same name.
        current.removeAll { it.name == camera.name }
        current.add(camera)
        setLastUsedCamera(camera.name)
        store(current)
    }

    /**
     * Optional controller name used to disguise this app as another SnapBridge
     * device on the camera. Leave null/blank to use the default name.
     * The camera identifies a paired controller by the 32-byte ASCII name written
     * to the ID characteristic; using the same name as SnapBridge lets the camera
     * treat this app as the same device, so switching apps no longer requires
     * deleting the pairing record on both sides.
     */
    fun spoofControllerName(): String? =
        prefs.getString(KEY_SPOOF_NAME, null)?.takeIf { it.isNotBlank() }

    fun setSpoofControllerName(name: String?) {
        prefs.edit()
            .putString(KEY_SPOOF_NAME, name?.takeIf { it.isNotBlank() })
            .apply()
    }

    /**
     * Optional fixed controller identity (SnapBridge-compatible).
     * Accepts 8 hex digits (device ID only) or 16 hex digits (device + nonce).
     * When set, this identity is used for all connections instead of the
     * camera-advertised or saved ID, so the camera treats this app as the same
     * device as SnapBridge.
     */
    fun fixedIdentity(): FixedIdentity? {
        val raw = prefs.getString(KEY_FIXED_DEVICE_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val hex = raw.removePrefix("0x").removePrefix("0X")
        if (hex.length == 8) {
            // Same byte-order semantics as the 16-hex form below: the hex string spells
            // out the wire bytes in the order the camera advertises them (e.g. 445D4B24),
            // so reverse the bytes to get the little-endian uint32 stored on the wire.
            val dev = reverseHex(hex).toLongOrNull(16)?.and(0xFFFFFFFFL) ?: return null
            return FixedIdentity(dev, null)
        }
        if (hex.length == 16) {
            // The 16 hex digits spell out the 8-byte DeviceID byte array in the same order
            // the camera advertises it (e.g. 445D4B24...). Our uint32 fields are stored
            // little-endian on the wire, so reverse each 4-byte half to reproduce those
            // bytes exactly.
            val dev = reverseHex(hex.substring(0, 8)).toLongOrNull(16)?.and(0xFFFFFFFFL) ?: return null
            val nonce = reverseHex(hex.substring(8, 16)).toLongOrNull(16)?.and(0xFFFFFFFFL) ?: return null
            return FixedIdentity(dev, nonce)
        }
        return null
    }

    private fun reverseHex(h: String): String = h.chunked(2).reversed().joinToString("")

    fun fixedDeviceId(): Long? = fixedIdentity()?.device

    fun fixedDeviceIdRaw(): String? =
        prefs.getString(KEY_FIXED_DEVICE_ID, null)?.takeIf { it.isNotBlank() }

    fun setFixedDeviceId(hex: String?) {
        prefs.edit()
            .putString(KEY_FIXED_DEVICE_ID, hex?.takeIf { it.isNotBlank() })
            .apply()
    }

    /** When true, the send chime plays only for manual sends; automatic sends stay silent. */
    fun chimeManualOnly(): Boolean = prefs.getBoolean(KEY_CHIME_MANUAL_ONLY, false)

    fun setChimeManualOnly(onlyManual: Boolean) {
        prefs.edit().putBoolean(KEY_CHIME_MANUAL_ONLY, onlyManual).apply()
    }

    /** Custom send-chime ringtone URI; null means the system default notification sound. */
    fun chimeSoundUri(): String? =
        prefs.getString(KEY_CHIME_SOUND_URI, null)?.takeIf { it.isNotBlank() }

    fun setChimeSoundUri(uri: String?) {
        prefs.edit()
            .putString(KEY_CHIME_SOUND_URI, uri?.takeIf { it.isNotBlank() })
            .apply()
    }

    /** Auto-send interval in seconds while connected, clamped to a sane range. */
    fun autoSendIntervalSeconds(): Int =
        prefs.getInt(KEY_AUTO_SEND_INTERVAL, DEFAULT_AUTO_SEND_INTERVAL_SECONDS)
            .coerceIn(MIN_AUTO_SEND_INTERVAL_SECONDS, MAX_AUTO_SEND_INTERVAL_SECONDS)

    fun setAutoSendIntervalSeconds(seconds: Int) {
        prefs.edit().putInt(KEY_AUTO_SEND_INTERVAL, seconds).apply()
    }

    /** Whether the foreground notification shows the exit action. */
    fun notificationExitButtonEnabled(): Boolean =
        prefs.getBoolean(KEY_NOTIFICATION_EXIT_BUTTON, true)

    fun setNotificationExitButtonEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFICATION_EXIT_BUTTON, enabled).apply()
    }

    /** Reconnect scanning pauses below this battery percentage while unplugged; 0 disables it. */
    fun scanPauseBatteryThreshold(): Int =
        prefs.getInt(KEY_SCAN_PAUSE_BATTERY, DEFAULT_SCAN_PAUSE_BATTERY)
            .coerceIn(0, 100)

    fun setScanPauseBatteryThreshold(percent: Int) {
        prefs.edit().putInt(KEY_SCAN_PAUSE_BATTERY, percent.coerceIn(0, 100)).apply()
    }

    /**
     * When true, a camera that advertises deep sleep is woken by connecting at the
     * auto-send interval. When false, the app leaves a sleeping camera alone.
     */
    fun wakeInDeepSleep(): Boolean = prefs.getBoolean(KEY_WAKE_IN_DEEP_SLEEP, false)

    fun setWakeInDeepSleep(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WAKE_IN_DEEP_SLEEP, enabled).apply()
    }

    /**
     * When true, a freshly connected camera receives a coordinate update right away,
     * even if the next automatic send is not due yet. Enabled by default so the camera
     * is current whenever it connects; the minimum-age check still prevents a quick
     * reconnect from writing twice.
     */
    fun sendOnConnect(): Boolean = prefs.getBoolean(KEY_SEND_ON_CONNECT, true)

    fun setSendOnConnect(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SEND_ON_CONNECT, enabled).apply()
    }

    /**
     * Wall-clock time of the last queued GNSS write, or 0 when none has happened.
     * Persisted so a restarted service does not treat a recent send as never sent
     * and fire a catch-up right after reconnecting.
     */
    fun lastSentAtMillis(): Long = prefs.getLong(KEY_LAST_SENT_AT, 0L)

    fun setLastSentAtMillis(millis: Long) {
        prefs.edit().putLong(KEY_LAST_SENT_AT, millis).apply()
    }

    fun removeCamera(camera: PairedCamera) {
        val current = loadSavedCameras().toMutableList()
        current.removeAll { it.name == camera.name }
        if (defaultConnectCameraName() == camera.name) {
            setDefaultConnectCameraName(null)
        }
        if (lastUsedCamera()?.name == camera.name) {
            clearLastUsedCamera()
        }
        store(current)
    }

    private fun store(cameras: List<PairedCamera>) {
        val source = cameras.map { it.toJson() }.toSet()
        prefs.edit()
            .putStringSet(KEY_CAMERAS, source)
            .apply()
        val sorted = cameras.sortedBy { it.name }
        synchronized(cameraCacheLock) {
            cameraCache = CachedCameras(source, sorted)
        }
    }

    companion object {
        private const val TAG = "SettingsRepository"
        private const val PREFS_NAME = "nsg_camera_prefs"
        private const val KEY_CAMERAS = "paired_cameras"
        private const val KEY_LAST_USED = "last_used_camera"
        private const val KEY_DEFAULT_CONNECT = "default_connect_camera"
        private const val KEY_SPOOF_NAME = "spoof_controller_name"
        private const val KEY_FIXED_DEVICE_ID = "fixed_device_id"
        private const val KEY_CHIME_MANUAL_ONLY = "chime_manual_only"
        private const val KEY_CHIME_SOUND_URI = "chime_sound_uri"
        private const val KEY_AUTO_SEND_INTERVAL = "auto_send_interval_seconds"
        private const val DEFAULT_AUTO_SEND_INTERVAL_SECONDS = 120
        private const val MIN_AUTO_SEND_INTERVAL_SECONDS = 10
        private const val MAX_AUTO_SEND_INTERVAL_SECONDS = 3600
        private const val KEY_SCAN_PAUSE_BATTERY = "scan_pause_battery_percent"
        private const val KEY_NOTIFICATION_EXIT_BUTTON = "notification_exit_button"
        private const val KEY_WAKE_IN_DEEP_SLEEP = "wake_in_deep_sleep"
        private const val KEY_SEND_ON_CONNECT = "send_on_connect"
        private const val KEY_LAST_SENT_AT = "last_sent_at_millis"
        private const val DEFAULT_SCAN_PAUSE_BATTERY = 20
    }
}

/** Fixed controller identity: [device] (4 bytes) and optional [nonce] (4 bytes). */
data class FixedIdentity(val device: Long, val nonce: Long?)
