package info.skyblond.nsp.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothGatt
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
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import info.skyblond.nsp.ble.GeoPayloadGenerator
import info.skyblond.nsp.ble.TimePayloadGenerator
import info.skyblond.nsp.data.DiscoveredCamera
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.R
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.send.SendCoordinator
import info.skyblond.nsp.service.send.SendFailure
import info.skyblond.nsp.service.send.SendReason
import info.skyblond.nsp.service.tile.SendNowTileState
import info.skyblond.nsp.ui.fixAgeText
import java.time.Instant
import java.time.ZoneId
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
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "CameraConnectionService"

/** How often the relative "last sent" time in the notification is refreshed. */
private const val NOTIFICATION_REFRESH_INTERVAL_MS = 60_000L

/**
 * Foreground service shell: owns the lifecycle, the observable state,
 * and on-demand location fetches. All Bluetooth pairing logic lives in
 * [ConnectionController].
 */
@SuppressLint("MissingPermission")
class CameraConnectionService : Service(), ConnectionController.Host {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val binder = LocalBinder()

    private lateinit var settingsRepository: SettingsRepository
    private lateinit var connectionController: ConnectionController

    private var keepAliveJob: Job? = null
    private var geoTimeoutJob: Job? = null
    private var sendJob: Job? = null
    private var timeSyncJob: Job? = null
    private var sendChime: Ringtone? = null
    private var wakeSendTimeoutJob: Job? = null
    private var tileSendTimeoutJob: Job? = null
    private var tileSendPending = false

    /** Coordinates of the queued write, logged once the camera acknowledges it. */
    private var pendingSendCoords: Pair<Double, Double>? = null

    /** Fix fetched before a manual wake, reused when still fresh once the link is up. */
    private var pendingWakeFix: Location? = null
    private var pendingWakeFixAt: Long = 0L

    private val locationMutex = Mutex()

    private lateinit var sendCoordinator: SendCoordinator

    /** Last battery percentage reported by the camera, or null before the first reading. */
    private var cameraBatteryPercent: Int? = null

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _events = MutableStateFlow<List<LogEntry>>(emptyList())
    val events: StateFlow<List<LogEntry>> = _events.asStateFlow()

    private val _timeSyncEvents = MutableSharedFlow<TimeSyncEvent>(extraBufferCapacity = 4)
    val timeSyncEvents: SharedFlow<TimeSyncEvent> = _timeSyncEvents.asSharedFlow()

    private val _gpsState = MutableStateFlow(GpsState())
    val gpsState: StateFlow<GpsState> = _gpsState.asStateFlow()

    private val _savedCameras = MutableStateFlow<List<PairedCamera>>(emptyList())
    val savedCameras: StateFlow<List<PairedCamera>> = _savedCameras.asStateFlow()

    private val _defaultCameraName = MutableStateFlow<String?>(null)
    val defaultCameraName: StateFlow<String?> = _defaultCameraName.asStateFlow()

    val discoveredCameras: StateFlow<List<DiscoveredCamera>>
        get() = connectionController.discoveredCameras

    val currentCameraName: StateFlow<String?>
        get() = connectionController.currentCameraName

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(this)
        val lastSent = settingsRepository.lastSentAtMillis()
        sendCoordinator = SendCoordinator(initialLastSentAtMillis = lastSent)
        if (lastSent > 0L) {
            _gpsState.update { it.copy(lastSentTime = lastSent) }
        }
        connectionController = ConnectionController(this, serviceScope, settingsRepository, this)
        connectionController.registerReceivers()
        _defaultCameraName.value = settingsRepository.defaultConnectCameraName()
        refreshSavedCameras()
        NotificationHelper.createChannel(this)
        serviceScope.launch {
            while (isActive) {
                delay(NOTIFICATION_REFRESH_INTERVAL_MS)
                if (_gpsState.value.lastSentTime != null) refreshNotification()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == NotificationHelper.ACTION_EXIT) {
            userExitRequested = true
            // A visible activity holds a binding to this service, so stopSelf() alone
            // would leave it alive and the UI on screen. Ask the UI to close itself.
            sendBroadcast(Intent(ACTION_EXIT_UI).setPackage(packageName))
            disconnect()
            return START_NOT_STICKY
        }
        if (intent?.action == NotificationHelper.ACTION_SEND_NOW) {
            // A tile tap can cold-start the service, so enter the foreground before
            // doing any work; this is also safe when the service is already running.
            userExitRequested = false
            startForegroundCompat()
            beginTileSend()
            sendGeoOnce()
            return START_STICKY
        }
        // Any normal start (e.g. the UI starting the service again) re-enables the
        // keep-alive behavior after an explicit exit.
        userExitRequested = false
        // A send interrupted by process death must not leave the tile highlighted.
        if (!tileSendPending) SendNowTileState.setActive(this, false)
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
        connectionController.dispose()
        keepAliveJob?.cancel()
        wakeSendTimeoutJob?.cancel()
        clearTileSend()
        sendChime?.stop()
        serviceScope.cancel()
    }

    // -------------------------------------------------------------------------
    // ConnectionController.Host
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
        val reason = sendCoordinator.onLinkReady(
            autoSendDue = isAutoSendDue(),
            autoWakeEnabled = settingsRepository.wakeInDeepSleep()
        )
        if (reason == null) {
            clearPendingWakeFix()
            // Nothing to send, so the link is idle and safe for the battery read.
            connectionController.readBattery()
            return
        }
        serviceScope.launch {
            // A manual wake fetches its fix up front; reuse it while it is still
            // fresh, otherwise the write would carry stale coordinates.
            val location = takePendingWakeFix() ?: fetchLocation(LOCATION_TIMEOUT_MS)
            if (location != null && state.value == ConnectionState.Ready) {
                val sent = sendGeo(location, reason)
                // A queued write reads the battery on its acknowledgement; only a
                // refused one leaves the link idle right now.
                if (!sent) {
                    clearTileSend()
                    connectionController.readBattery()
                }
            } else {
                val failed = if (location == null) {
                    sendCoordinator.onFixMissing()
                } else {
                    sendCoordinator.onLinkLostBeforeWrite()
                }
                // A manual miss has its own failure path; an automatic one only gets
                // a log line so the user can see why nothing was sent.
                if (failed != null) {
                    reportSendFailure()
                } else {
                    logEvent(
                        getString(
                            if (location == null) R.string.log_auto_send_failed_no_fix
                            else R.string.log_auto_send_failed_link_lost
                        )
                    )
                }
                connectionController.readBattery()
            }
        }
    }

    override fun onSessionDisconnected() {
        stopKeepAlive()
        pendingSendCoords = null
        // The pre-wake fix survives a probe disconnect: the camera commonly drops
        // the first link during a wake, and the age check discards it if too old.
        sendCoordinator.onDisconnected()
        // A linked manual send cannot complete once the link drops; a pending wake
        // survives the disconnect and keeps its tile highlight.
        if (!sendCoordinator.isWakeSendActive) clearTileSend()
        // Keep the last fix and last-sent time visible after the camera disconnects.
        _gpsState.update { it.copy(locating = false) }
    }

    override fun onGeoWriteSuccess() {
        clearTileSend()
        val reason = sendCoordinator.onWriteSucceeded()
        pendingSendCoords?.let { (lat, lon) ->
            logEvent(
                getString(
                    if (reason == SendReason.MANUAL) R.string.log_gps_sent_manual_coords
                    else R.string.log_gps_sent_auto_coords,
                    lat,
                    lon
                )
            )
        }
        pendingSendCoords = null
        // The wake-then-send flow is complete; stop the wake timeout and clear the
        // session's manual-wake intent.
        wakeSendTimeoutJob?.cancel()
        connectionController.cancelManualWake()
        // The write is acknowledged, so no GATT operation is in flight any more.
        connectionController.readBattery()
        if (settingsRepository.chimeManualOnly() && reason != SendReason.MANUAL) return
        playSendChime()
    }

    override fun onCameraBattery(percent: Int) {
        cameraBatteryPercent = percent
        refreshNotification()
    }

    override fun isAutoSendDue(): Boolean {
        val intervalMs = settingsRepository.autoSendIntervalSeconds() * 1_000L
        val lastSent = sendCoordinator.lastSentAtMillis
        return lastSent == 0L ||
            System.currentTimeMillis() - lastSent >= intervalMs
    }

    // -------------------------------------------------------------------------
    // Public commands (delegated to the pairing session)
    // -------------------------------------------------------------------------

    fun startPairingScan() = connectionController.startPairingScan()

    fun stopScan() = connectionController.stopScan()

    fun selectDiscoveredCamera(camera: DiscoveredCamera) = connectionController.selectDiscoveredCamera(camera)

    fun connectToSavedCamera(camera: PairedCamera, manual: Boolean = false) =
        connectionController.connectToSavedCamera(camera, manual)

    /** Re-evaluates a camera left in [ConnectionState.Sleeping] after a settings change. */
    fun onWakeSettingChanged() = connectionController.onWakeSettingChanged()

    fun startAutoExtract(camera: PairedCamera) = connectionController.startAutoExtract(camera)

    fun disconnect() {
        clearTileSend()
        pendingSendCoords = null
        clearPendingWakeFix()
        logEvent(getString(R.string.log_user_disconnect))
        serviceScope.launch {
            connectionController.disconnect()
            geoTimeoutJob?.cancel()
            updateServiceState(ConnectionState.Idle)
            keepAliveJob?.cancel()
            sendJob?.cancel()
            sendCoordinator.reset()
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
                    clearTileSend()
                    return@launch
                }
                if (location != null) {
                    if (!sendGeo(location, SendReason.MANUAL)) {
                        clearTileSend()
                    }
                } else {
                    logEvent(getString(R.string.log_gps_send_failed_no_fix))
                    markSendFailed()
                }
            } else if (state.value !is ConnectionState.Busy) {
                if (sendCoordinator.isWakeSendActive) return@launch
                // Fetch first: waking the camera without a fix only burns battery,
                // and a service started in the background must locate right away.
                val location = fetchLocation(LOCATION_TIMEOUT_MS)
                if (location == null) {
                    logEvent(getString(R.string.log_gps_send_failed_no_fix))
                    markSendFailed()
                    return@launch
                }
                when (state.value) {
                    // The camera linked while locating, so no wake event will fire.
                    ConnectionState.Ready -> {
                        if (!sendGeo(location, SendReason.MANUAL)) clearTileSend()
                    }
                    is ConnectionState.Busy -> clearTileSend()
                    else -> {
                        pendingWakeFix = location
                        pendingWakeFixAt = System.currentTimeMillis()
                        // A manual send always attempts a wake, even when
                        // wake-in-deep-sleep is off. A dead camera surfaces as a timeout.
                        beginManualWake()
                    }
                }
            } else {
                // A write is already in flight; nothing can be queued right now.
                clearTileSend()
            }
        }
    }

    /** Writes the phone's current local time and timezone to the camera. */
    fun syncTime() {
        if (state.value != ConnectionState.Ready) return
        if (timeSyncJob?.isActive == true) return
        timeSyncJob = serviceScope.launch {
            logEvent(getString(R.string.log_time_sync_started))
            _timeSyncEvents.emit(TimeSyncEvent.Started)
            val payload = TimePayloadGenerator.build(Instant.now(), ZoneId.systemDefault())
            when (val status = connectionController.writeTime(payload)) {
                null -> {
                    logEvent(getString(R.string.log_time_sync_failed))
                    _timeSyncEvents.emit(TimeSyncEvent.Failed)
                }
                BluetoothGatt.GATT_SUCCESS -> {
                    logEvent(getString(R.string.log_time_sync_success))
                    _timeSyncEvents.emit(TimeSyncEvent.Succeeded)
                }
                else -> {
                    logEvent(getString(R.string.log_time_sync_rejected, status))
                    _timeSyncEvents.emit(TimeSyncEvent.Rejected(status))
                }
            }
        }
    }

    /**
     * Starts a user-initiated wake-and-send; the caller has already fetched a fix.
     * The session scans/connects with the manual-wake flag set, and [onSessionReady]
     * reuses that fix while it is fresh before writing. If nothing connects within
     * [SendCoordinator.MANUAL_WAKE_SEND_TIMEOUT_MS] the send is reported failed.
     */
    private fun beginManualWake() {
        if (sendCoordinator.isWakeSendActive) return
        if (!connectionController.requestManualWake()) {
            logEvent(getString(R.string.log_no_saved_camera_to_wake))
            clearPendingWakeFix()
            markSendFailed()
            return
        }
        if (!sendCoordinator.beginManualWake()) {
            // A write is already in flight, so no wake will consume the fix.
            clearPendingWakeFix()
            return
        }
        logEvent(getString(R.string.log_manual_send_waking))
        wakeSendTimeoutJob?.cancel()
        wakeSendTimeoutJob = serviceScope.launch {
            delay(SendCoordinator.MANUAL_WAKE_SEND_TIMEOUT_MS)
            if (sendCoordinator.onWakeTimedOut() != null) {
                connectionController.cancelManualWake()
                clearPendingWakeFix()
                logEvent(getString(R.string.log_manual_send_wake_timeout))
                markSendFailed()
            }
        }
    }

    /** Reports a manual wake-send that connected but could not complete. */
    private fun reportSendFailure() {
        wakeSendTimeoutJob?.cancel()
        connectionController.cancelManualWake()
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
        // Only GNSS fixes carry a real altitude; network fixes report 0 (or no altitude)
        // and would otherwise mask the last known value with a meaningless sea level.
        val altitudeMeters =
            if (location.provider == LocationManager.GPS_PROVIDER && location.hasAltitude()) {
                location.altitude.toFloat()
            } else {
                _gpsState.value.altitudeMeters
            }
        _gpsState.update {
            it.copy(
                hasFix = true,
                latitude = location.latitude,
                longitude = location.longitude,
                accuracyMeters = location.accuracy,
                altitudeMeters = altitudeMeters,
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

                        // These are default methods at compile time but still abstract on
                        // older platforms, where the framework calls them anyway.
                        @Suppress("DEPRECATION")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                        override fun onProviderEnabled(provider: String) {}
                        override fun onProviderDisabled(provider: String) {}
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

    private fun sendGeo(location: Location, reason: SendReason): Boolean {
        if (state.value != ConnectionState.Ready) return false
        if (!sendCoordinator.beginSend(reason)) return false
        val payload = GeoPayloadGenerator.build(
            latitude = location.latitude,
            longitude = location.longitude,
            altitude = location.altitude,
            timestamp = ZonedDateTime.now(ZoneOffset.UTC)
        )
        if (!writeGeoPayload(payload)) return false
        pendingSendCoords = location.latitude to location.longitude
        return true
    }

    /** Flags the last send as failed; callers log the reason at the point they know it. */
    private fun markSendFailed() {
        clearTileSend()
        pendingSendCoords = null
        _gpsState.update { it.copy(lastSendFailed = true) }
        refreshNotification()
    }

    /** The pre-wake fix, if it is still young enough to write; always clears the cache. */
    private fun takePendingWakeFix(): Location? {
        val fix = pendingWakeFix
        val fetchedAt = pendingWakeFixAt
        clearPendingWakeFix()
        if (fix == null) return null
        return fix.takeIf { System.currentTimeMillis() - fetchedAt <= PRESEND_FIX_MAX_AGE_MS }
    }

    private fun clearPendingWakeFix() {
        pendingWakeFix = null
        pendingWakeFixAt = 0L
    }

    /** Highlights the tile and arms a fallback that clears it if nothing reports back. */
    private fun beginTileSend() {
        tileSendPending = true
        SendNowTileState.setActive(this, true)
        tileSendTimeoutJob?.cancel()
        tileSendTimeoutJob = serviceScope.launch {
            delay(TILE_SEND_TIMEOUT_MS)
            clearTileSend()
        }
    }

    private fun clearTileSend() {
        tileSendTimeoutJob?.cancel()
        tileSendTimeoutJob = null
        if (!tileSendPending) return
        tileSendPending = false
        SendNowTileState.setActive(this, false)
    }

    private fun writeGeoPayload(payload: ByteArray): Boolean {
        if (state.value != ConnectionState.Ready) return false
        if (sendCoordinator.beginWrite() == null) return false
        if (!connectionController.writeGeo(payload)) {
            // The link refused the write outright, so no callback or timeout will ever
            // report it. The session may already have recovered from an emitted BLE
            // error; otherwise treat the link as dead here.
            sendCoordinator.onWriteFailed(SendFailure.WRITE_REJECTED)
            logEvent(getString(R.string.log_gps_write_not_queued))
            if (state.value == ConnectionState.Ready) {
                connectionController.handleGeoWriteTimeout()
            }
            return false
        }
        sendCoordinator.onWriteQueued()
        val sentAt = sendCoordinator.lastSentAtMillis
        settingsRepository.setLastSentAtMillis(sentAt)
        _gpsState.update { it.copy(lastSentTime = sentAt, lastSendFailed = false) }
        // The session projects ConnectionState.Busy as soon as the write is queued.
        geoTimeoutJob?.cancel()
        geoTimeoutJob = serviceScope.launch {
            delay(WRITE_TIMEOUT_MS)
            if (state.value is ConnectionState.Busy) {
                clearTileSend()
                pendingSendCoords = null
                sendCoordinator.onWriteFailed(SendFailure.WRITE_TIMEOUT)
                logEvent(getString(R.string.log_gps_write_timeout))
                // A silent write usually means the link is half-dead; let the session
                // tear it down and start the reconnect scan instead of flipping back to
                // Ready, which would just retry forever on the same dead link.
                if (!connectionController.handleGeoWriteTimeout()) {
                    updateServiceState(ConnectionState.Ready)
                }
            }
        }
        return true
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
                    System.currentTimeMillis() - sendCoordinator.lastSentAtMillis > minAgeMs
                ) {
                    val location = fetchLocation(LOCATION_TIMEOUT_MS)
                    if (location != null && state.value == ConnectionState.Ready) {
                        sendGeo(location, SendReason.AUTO)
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

    /** Notification title: when the last send happened, else a fallback, plus the battery. */
    private fun notificationTitle(): String {
        val gps = _gpsState.value
        val title = when {
            gps.lastSendFailed -> getString(R.string.last_send_failed)
            gps.lastSentTime != null ->
                getString(
                    R.string.notification_title_last_sent,
                    fixAgeText(this, System.currentTimeMillis(), gps.lastSentTime)
                )
            else -> getString(R.string.notification_title_never_sent)
        }
        val battery = cameraBatteryPercent ?: return title
        return title + getString(R.string.notification_title_battery_suffix, battery)
    }

    private fun logEvent(message: String) {
        val entry = LogEntry(System.currentTimeMillis(), message)
        _events.update { (listOf(entry) + it).take(EVENT_LOG_LIMIT) }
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
        /** Sent to the running UI so an exit from the notification also closes the activity. */
        const val ACTION_EXIT_UI = "info.skyblond.nsp.EXIT_UI"

        /**
         * Set while the user is exiting the app on purpose so [onTaskRemoved] does
         * not restart the service. Cleared on the next manual launch.
         */
        @Volatile
        var userExitRequested: Boolean = false

        private const val LOCATION_TIMEOUT_MS = 10_000L
        private const val WRITE_TIMEOUT_MS = 10_000L
        private const val KEEP_ALIVE_MIN_AGE_MARGIN_MS = 5_000L

        /**
         * A fix fetched before a manual wake is reused only if it is this young when
         * the link becomes ready; older coordinates get a fresh fetch first.
         */
        private const val PRESEND_FIX_MAX_AGE_MS = 15_000L

        /**
         * Backstop for the tile highlight; covers the pre-fetch, wake budget, re-fetch,
         * and write, with a small margin.
         */
        private const val TILE_SEND_TIMEOUT_MS =
            SendCoordinator.MANUAL_WAKE_SEND_TIMEOUT_MS + 2 * LOCATION_TIMEOUT_MS +
                WRITE_TIMEOUT_MS + 15_000L

        /** Number of log entries kept in memory; the log survives UI unbinding. */
        private const val EVENT_LOG_LIMIT = 200
    }
}
