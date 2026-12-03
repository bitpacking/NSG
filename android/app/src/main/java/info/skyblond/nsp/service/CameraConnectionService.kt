package info.skyblond.nsp.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import info.skyblond.nsp.ble.GeoPayloadGenerator
import info.skyblond.nsp.data.DiscoveredCamera
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.R
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.ui.formatTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "CameraConnectionService"

/**
 * Foreground service shell: owns the lifecycle, the observable state,
 * and on-demand location fetches. All Bluetooth pairing logic lives in
 * [NikonPairingSession].
 */
@SuppressLint("MissingPermission")
class CameraConnectionService : Service(), NikonPairingSession.Host {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val binder = LocalBinder()

    private lateinit var settingsRepository: SettingsRepository
    private lateinit var pairingSession: NikonPairingSession

    private var keepAliveJob: Job? = null
    private var geoTimeoutJob: Job? = null
    private var sendJob: Job? = null
    private var sendChime: Ringtone? = null
    private var pendingManualSend = false
    /** A manual send is waiting on the camera to wake and connect. */
    private var pendingWakeSend = false
    private var wakeSendTimeoutJob: Job? = null

    private val locationMutex = Mutex()

    private var lastSentTime: Long = 0L

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<LogEntry>(extraBufferCapacity = 10)
    val events: MutableSharedFlow<LogEntry> = _events

    private val _gpsState = MutableStateFlow(GpsState())
    val gpsState: StateFlow<GpsState> = _gpsState.asStateFlow()

    private val _savedCameras = MutableStateFlow<List<PairedCamera>>(emptyList())
    val savedCameras: StateFlow<List<PairedCamera>> = _savedCameras.asStateFlow()

    private val _defaultCameraName = MutableStateFlow<String?>(null)
    val defaultCameraName: StateFlow<String?> = _defaultCameraName.asStateFlow()

    val discoveredCameras: StateFlow<List<DiscoveredCamera>>
        get() = pairingSession.discoveredCameras

    val currentCameraName: StateFlow<String?>
        get() = pairingSession.currentCameraName

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(this)
        pairingSession = NikonPairingSession(this, serviceScope, settingsRepository, this)
        pairingSession.registerReceivers()
        _defaultCameraName.value = settingsRepository.defaultConnectCameraName()
        refreshSavedCameras()
        NotificationHelper.createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == NotificationHelper.ACTION_EXIT) {
            userExitRequested = true
            disconnect()
            return START_NOT_STICKY
        }
        if (intent?.action == NotificationHelper.ACTION_SEND_NOW) {
            sendGeoOnce()
            return START_STICKY
        }
        // Any normal start (e.g. the UI starting the service again) re-enables the
        // keep-alive behavior after an explicit exit.
        userExitRequested = false
        startForegroundCompat()
        autoReconnectLastCamera()
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // A deliberate exit (menu action) must not resurrect the service;
        // the normal swipe-away keeps it running for continuous GPS feeding.
        if (userExitRequested) {
            stopSelf()
            return
        }
        try {
            startService(Intent(this, CameraConnectionService::class.java))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        pairingSession.dispose()
        keepAliveJob?.cancel()
        wakeSendTimeoutJob?.cancel()
        sendChime?.stop()
        serviceScope.cancel()
    }

    // -------------------------------------------------------------------------
    // NikonPairingSession.Host
    // -------------------------------------------------------------------------

    override fun currentState(): ConnectionState = state.value

    override fun updateState(state: ConnectionState) {
        updateServiceState(state)
    }

    override fun log(message: String) {
        logEvent(message)
    }

    override fun refreshSavedCameras() {
        _savedCameras.value = settingsRepository.loadSavedCameras()
    }

    override fun onSessionReady() {
        startKeepAlive()
        // A manual wake, or an auto wake that was due when the camera was sleeping,
        // must send right away: the minimum-age check only protects plain catch-up.
        val dueAutoSend = !pendingWakeSend &&
            settingsRepository.wakeInDeepSleep() && isAutoSendDue()
        if (pendingWakeSend || dueAutoSend) {
            serviceScope.launch {
                val location = fetchLocation(LOCATION_TIMEOUT_MS)
                if (location != null && state.value == ConnectionState.Ready &&
                    (pendingWakeSend || dueAutoSend)
                ) {
                    sendGeo(location, manual = pendingWakeSend)
                    if (pendingWakeSend) logEvent(getString(R.string.log_gps_sent_manually))
                } else if (pendingWakeSend) {
                    // The wake timeout may have already failed this send; only report
                    // again when the pending flag is still set (no fix or early drop).
                    failPendingWakeSend()
                }
            }
            return
        }
        // Catch up a send missed while disconnected, unless the camera was just
        // fed (manually or automatically); the keep-alive loop covers that case.
        if (sentRecently()) return
        serviceScope.launch {
            val location = fetchLocation(LOCATION_TIMEOUT_MS)
            if (location != null && state.value == ConnectionState.Ready && !sentRecently()) {
                sendGeo(location)
            }
        }
    }

    override fun onSessionDisconnected() {
        stopKeepAlive()
        // Keep the last fix and last-sent time visible after the camera disconnects.
        _gpsState.update { it.copy(locating = false) }
    }

    override fun onGeoWriteSuccess() {
        val manual = pendingManualSend
        pendingManualSend = false
        // The wake-then-send flow is complete; stop the wake timeout and clear the
        // session's manual-wake intent.
        if (pendingWakeSend) {
            pendingWakeSend = false
            wakeSendTimeoutJob?.cancel()
            pairingSession.cancelManualWake()
        }
        if (settingsRepository.chimeManualOnly() && !manual) return
        playSendChime()
    }

    override fun isAutoSendDue(): Boolean {
        val intervalMs = settingsRepository.autoSendIntervalSeconds() * 1_000L
        return lastSentTime == 0L ||
            System.currentTimeMillis() - lastSentTime >= intervalMs
    }

    // -------------------------------------------------------------------------
    // Public commands (delegated to the pairing session)
    // -------------------------------------------------------------------------

    fun startPairingScan() = pairingSession.startPairingScan()

    fun stopScan() = pairingSession.stopScan()

    fun selectDiscoveredCamera(camera: DiscoveredCamera) = pairingSession.selectDiscoveredCamera(camera)

    fun connectToSavedCamera(camera: PairedCamera, manual: Boolean = false) =
        pairingSession.connectToSavedCamera(camera, manual)

    /** Re-evaluates a camera left in [ConnectionState.Sleeping] after a settings change. */
    fun onWakeSettingChanged() = pairingSession.onWakeSettingChanged()

    fun startAutoExtract(camera: PairedCamera) = pairingSession.startAutoExtract(camera)

    fun disconnect() {
        serviceScope.launch {
            pairingSession.disconnect()
            geoTimeoutJob?.cancel()
            updateServiceState(ConnectionState.Idle)
            keepAliveJob?.cancel()
            sendJob?.cancel()
            pendingManualSend = false
            pendingWakeSend = false
            wakeSendTimeoutJob?.cancel()
            _gpsState.update { it.copy(locating = false) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Fetch one fresh fix for display; triggered on app foreground and on tapping the status. */
    fun refreshLocationOnce() {
        serviceScope.launch {
            if (_gpsState.value.locating) return@launch
            fetchLocation(LOCATION_TIMEOUT_MS)
        }
    }

    fun sendGeoOnce() {
        if (sendJob?.isActive == true) return
        sendJob = serviceScope.launch {
            if (state.value == ConnectionState.Ready) {
                // Always fetch a fresh fix first; a stale cached fix is not good enough.
                val location = fetchLocation(LOCATION_TIMEOUT_MS)
                if (state.value != ConnectionState.Ready) {
                    logEvent(getString(R.string.log_not_ready_cannot_send_gps))
                    return@launch
                }
                if (location != null) {
                    sendGeo(location, manual = true)
                    logEvent(getString(R.string.log_gps_sent_manually))
                } else {
                    logEvent(getString(R.string.log_gps_send_failed_no_fix))
                    markSendFailed()
                }
            } else if (state.value !is ConnectionState.Busy) {
                // Not connected: a manual send always attempts a wake, even when
                // wake-in-deep-sleep is off. A dead camera surfaces as a timeout.
                beginManualWake()
            }
        }
    }

    /**
     * Starts a user-initiated wake-and-send. The session scans/connects with the
     * manual-wake flag set, and [onSessionReady] sends as soon as the camera is up.
     * If nothing connects within [WAKE_SEND_TIMEOUT_MS] the send is reported failed.
     */
    private fun beginManualWake() {
        if (pendingWakeSend) return
        if (!pairingSession.requestManualWake()) {
            logEvent(getString(R.string.log_no_saved_camera_to_wake))
            markSendFailed()
            return
        }
        pendingWakeSend = true
        logEvent(getString(R.string.log_manual_send_waking))
        wakeSendTimeoutJob?.cancel()
        wakeSendTimeoutJob = serviceScope.launch {
            delay(WAKE_SEND_TIMEOUT_MS)
            if (pendingWakeSend) {
                pendingWakeSend = false
                pairingSession.cancelManualWake()
                logEvent(getString(R.string.log_manual_send_wake_timeout))
                markSendFailed()
            }
        }
    }

    /** Aborts a pending wake-send after the camera connected but no send followed. */
    private fun failPendingWakeSend() {
        if (!pendingWakeSend) return
        pendingWakeSend = false
        wakeSendTimeoutJob?.cancel()
        pairingSession.cancelManualWake()
        val reason = if (state.value == ConnectionState.Ready) {
            R.string.log_gps_send_failed_no_fix
        } else {
            R.string.log_not_ready_cannot_send_gps
        }
        logEvent(getString(reason))
        markSendFailed()
    }

    /** Set or clear the startup default camera. */
    fun setDefaultCamera(camera: PairedCamera) {
        serviceScope.launch {
            val isDefault = settingsRepository.defaultConnectCameraName() == camera.name
            if (isDefault) {
                settingsRepository.setDefaultConnectCameraName(null)
                logEvent(getString(R.string.log_removed_startup_default, camera.name))
            } else {
                settingsRepository.setDefaultConnectCameraName(camera.name)
                logEvent(getString(R.string.log_set_startup_default, camera.name))
            }
            _defaultCameraName.value = settingsRepository.defaultConnectCameraName()
        }
    }

    /** Delete a camera from the saved list. */
    fun deleteCamera(camera: PairedCamera) {
        serviceScope.launch {
            settingsRepository.removeCamera(camera)
            _defaultCameraName.value = settingsRepository.defaultConnectCameraName()
            refreshSavedCameras()
            logEvent(getString(R.string.log_deleted_camera, camera.name))
        }
    }

    // -------------------------------------------------------------------------
    // Location / GPS (on-demand)
    // -------------------------------------------------------------------------

    private fun updateFixState(location: Location) {
        _gpsState.update {
            it.copy(
                hasFix = true,
                latitude = location.latitude,
                longitude = location.longitude,
                accuracyMeters = location.accuracy,
                altitudeMeters = if (location.hasAltitude()) location.altitude.toFloat() else it.altitudeMeters,
                lastFixTime = if (location.time > 0) location.time else System.currentTimeMillis()
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun latestLastKnownLocation(lm: LocationManager, providers: List<String>): Location? =
        providers.mapNotNull { provider ->
            try {
                lm.getLastKnownLocation(provider)
            } catch (_: Exception) {
                null
            }
        }.maxByOrNull { it.time }

    /**
     * Requests a single fresh fix from the first provider that answers. The
     * caller decides what to do with it; no listener stays registered.
     */
    private suspend fun fetchLocation(timeoutMs: Long): Location? {
        if (!hasLocationPermission()) {
            logEvent(getString(R.string.log_missing_location_permission))
            return null
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOfNotNull(
            LocationManager.GPS_PROVIDER.takeIf { lm.getProvider(it) != null },
            LocationManager.NETWORK_PROVIDER.takeIf { lm.getProvider(it) != null }
        )
        if (providers.isEmpty()) {
            logEvent(getString(R.string.log_no_location_source))
            return null
        }
        return locationMutex.withLock {
            // Show the cached position immediately, with its real age, while the fresh fix is pending.
            if (!_gpsState.value.hasFix) {
                latestLastKnownLocation(lm, providers)?.let(::updateFixState)
            }
            _gpsState.update { it.copy(locating = true) }
            val location = try {
                awaitSingleLocation(lm, providers, timeoutMs)
            } finally {
                _gpsState.update { it.copy(locating = false) }
            }
            location?.let(::updateFixState)
            location
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun awaitSingleLocation(
        lm: LocationManager,
        providers: List<String>,
        timeoutMs: Long
    ): Location? {
        var listener: LocationListener? = null
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { continuation ->
                    val singleListener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (continuation.isActive) continuation.resume(location)
                        }
                    }
                    listener = singleListener
                    continuation.invokeOnCancellation {
                        try {
                            lm.removeUpdates(singleListener)
                        } catch (_: Exception) {
                        }
                    }
                    providers.forEach { provider ->
                        try {
                            // Deprecated on API 30+, but supported on every API level we target.
                            lm.requestSingleUpdate(provider, singleListener, Looper.getMainLooper())
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } finally {
            listener?.let {
                try {
                    lm.removeUpdates(it)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun sendGeo(location: Location, manual: Boolean = false) {
        if (state.value != ConnectionState.Ready) return
        val payload = GeoPayloadGenerator.build(
            latitude = location.latitude,
            longitude = location.longitude,
            altitude = location.altitude,
            timestamp = ZonedDateTime.now(ZoneOffset.UTC)
        )
        writeGeoPayload(payload, manual)
        logEvent(getString(R.string.log_gps_sent_coords, location.latitude, location.longitude))
    }

    /** Whether a send (manual or automatic) happened within [RECONNECT_CATCH_UP_MIN_AGE_MS]. */
    private fun sentRecently(): Boolean =
        lastSentTime != 0L &&
            System.currentTimeMillis() - lastSentTime < RECONNECT_CATCH_UP_MIN_AGE_MS

    /** Flags the last send as failed; callers log the reason at the point they know it. */
    private fun markSendFailed() {
        _gpsState.update { it.copy(lastSendFailed = true) }
        refreshNotification()
    }

    private fun writeGeoPayload(payload: ByteArray, manual: Boolean) {
        if (state.value != ConnectionState.Ready) return
        if (!pairingSession.writeGeo(payload)) {
            // The link refused the write outright, so no callback or timeout will ever
            // report it. The session may already have recovered from an emitted BLE
            // error; otherwise treat the link as dead here.
            pendingManualSend = false
            logEvent(getString(R.string.log_gps_write_not_queued))
            if (state.value == ConnectionState.Ready) {
                pairingSession.handleGeoWriteTimeout()
            }
            return
        }
        pendingManualSend = manual
        lastSentTime = System.currentTimeMillis()
        _gpsState.update { it.copy(lastSentTime = lastSentTime, lastSendFailed = false) }
        updateServiceState(ConnectionState.Busy)
        geoTimeoutJob?.cancel()
        geoTimeoutJob = serviceScope.launch {
            delay(WRITE_TIMEOUT_MS)
            if (state.value is ConnectionState.Busy) {
                pendingManualSend = false
                logEvent(getString(R.string.log_gps_write_timeout))
                // A silent write usually means the link is half-dead; let the session
                // tear it down and start the reconnect scan instead of flipping back to
                // Ready, which would just retry forever on the same dead link.
                if (!pairingSession.handleGeoWriteTimeout()) {
                    updateServiceState(ConnectionState.Ready)
                }
            }
        }
    }

    private fun startKeepAlive() {
        stopKeepAlive()
        keepAliveJob = serviceScope.launch {
            while (isActive) {
                // Read each cycle so a changed interval applies on the next round.
                val intervalMs = settingsRepository.autoSendIntervalSeconds() * 1_000L
                delay(intervalMs)
                val minAgeMs = (intervalMs - KEEP_ALIVE_MIN_AGE_MARGIN_MS).coerceAtLeast(1_000L)
                if (state.value == ConnectionState.Ready &&
                    System.currentTimeMillis() - lastSentTime > minAgeMs
                ) {
                    val location = fetchLocation(LOCATION_TIMEOUT_MS)
                    if (location != null && state.value == ConnectionState.Ready) {
                        sendGeo(location)
                    }
                }
            }
        }
    }

    private fun stopKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = null
    }

    // -------------------------------------------------------------------------
    // Startup auto-reconnect
    // -------------------------------------------------------------------------

    private fun autoReconnectLastCamera() {
        if (state.value != ConnectionState.Idle) return
        if (!hasBluetoothPermission()) return
        val cameras = settingsRepository.loadSavedCameras()
        val defaultName = settingsRepository.defaultConnectCameraName()
        val camera = defaultName?.let { name -> cameras.firstOrNull { it.name == name } }
            ?: if (cameras.size == 1) cameras.first() else null
            ?: run {
                if (cameras.size > 1) {
                    logEvent(getString(R.string.log_multiple_cameras_no_default))
                }
                return
            }
        logEvent(getString(R.string.log_service_reconnect, camera.name))
        connectToSavedCamera(camera)
    }

    private fun hasBluetoothPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    // -------------------------------------------------------------------------
    // Foreground service
    // -------------------------------------------------------------------------

    /**
     * Start the foreground service without crashing on Android 14+ when the
     * runtime permission for a declared type has not been granted yet: the
     * location type is only attached when the location permission is held, and
     * any SecurityException falls back to the bare connectedDevice type before
     * giving up.
     */
    private fun startForegroundCompat() {
        val notification = NotificationHelper.build(
            this,
            notificationTitle(),
            state.value.label(this),
            settingsRepository.notificationExitButtonEnabled()
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NotificationHelper.NOTIFICATION_ID, notification)
            return
        }
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (hasLocationPermission()) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        try {
            startForeground(NotificationHelper.NOTIFICATION_ID, notification, type)
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground(type=$type) failed: ${e.message}")
            try {
                startForeground(
                    NotificationHelper.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } catch (e2: SecurityException) {
                Log.w(TAG, "startForeground(connectedDevice) failed too: ${e2.message}")
                stopSelf()
            }
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED ||
            coarse == PackageManager.PERMISSION_GRANTED
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun updateServiceState(newState: ConnectionState) {
        val previous = _state.value
        _state.value = newState
        if (previous != newState) {
            NotificationHelper.update(
                this,
                notificationTitle(),
                newState.label(this),
                settingsRepository.notificationExitButtonEnabled()
            )
        }
    }

    /** Rebuilds the notification, e.g. after the exit-button setting changed. */
    fun refreshNotification() {
        NotificationHelper.update(
            this,
            notificationTitle(),
            state.value.label(this),
            settingsRepository.notificationExitButtonEnabled()
        )
    }

    /** Notification title: when the last send happened, else a fallback. */
    private fun notificationTitle(): String {
        val gps = _gpsState.value
        return when {
            gps.lastSendFailed -> getString(R.string.last_send_failed)
            gps.lastSentTime != null ->
                getString(R.string.notification_title_last_sent, formatTime(gps.lastSentTime))
            else -> getString(R.string.notification_title_never_sent)
        }
    }

    private fun logEvent(message: String) {
        _events.tryEmit(LogEntry(System.currentTimeMillis(), message))
    }

    /** Play the chosen sound on a confirmed write; skipped in silent/vibrate mode. */
    private fun playSendChime() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val ringtone = resolveSendChime() ?: return
        try {
            sendChime?.stop()
            ringtone.play()
            sendChime = ringtone
        } catch (_: Exception) {
        }
    }

    /** The user-selected ringtone, falling back to the system default when unset or unreadable. */
    private fun resolveSendChime(): Ringtone? {
        val custom = settingsRepository.chimeSoundUri()?.let { raw ->
            runCatching { RingtoneManager.getRingtone(this, Uri.parse(raw)) }.getOrNull()
        }
        return custom ?: runCatching {
            RingtoneManager.getRingtone(this, Settings.System.DEFAULT_NOTIFICATION_URI)
        }.getOrNull()
    }

    inner class LocalBinder : Binder() {
        val service: CameraConnectionService
            get() = this@CameraConnectionService
    }

    companion object {
        /**
         * Set while the user is exiting the app on purpose so [onTaskRemoved] does
         * not restart the service. Cleared on the next manual launch.
         */
        @Volatile
        var userExitRequested: Boolean = false

        private const val LOCATION_TIMEOUT_MS = 10_000L
        private const val WRITE_TIMEOUT_MS = 10_000L
        private const val KEEP_ALIVE_MIN_AGE_MARGIN_MS = 5_000L

        /** Skip the catch-up send on reconnect when a send happened within this window. */
        private const val RECONNECT_CATCH_UP_MIN_AGE_MS = 15_000L

        /** How long a manual send waits for the camera to wake and connect before failing. */
        private const val WAKE_SEND_TIMEOUT_MS = 45_000L
    }
}
