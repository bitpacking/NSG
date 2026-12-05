package info.skyblond.nsp.ui

import android.annotation.SuppressLint
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import info.skyblond.nsp.data.DiscoveredCamera
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.service.CameraConnectionService
import info.skyblond.nsp.service.GpsState
import info.skyblond.nsp.service.connection.ConnectionState
import info.skyblond.nsp.service.LogEntry
import info.skyblond.nsp.service.TimeSyncEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TIME_SYNC_HINT_DURATION_MS = 2_500L

enum class TimeSyncHint { Running, Succeeded, Failed }

@SuppressLint("StaticFieldLeak")
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private var service: CameraConnectionService? = null

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var timeSyncHintJob: Job? = null

    private var startedService = false
    private var bound = false
    private val serviceJobs = mutableListOf<Job>()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? CameraConnectionService.LocalBinder ?: return
            service = localBinder.service
            collectServiceData()
            // Refresh the GNSS card whenever the app enters or returns to the foreground.
            service?.refreshLocationOnce()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            serviceJobs.forEach { it.cancel() }
            serviceJobs.clear()
        }
    }

    fun startAndBindService() {
        val context = getApplication<Application>()
        if (!startedService) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CameraConnectionService::class.java)
            )
            startedService = true
        }
        // Permission changes can bring us here while a binding already exists (onStart
        // runs before the settings deep link returns), so bind only once per session.
        if (!bound) {
            bound = context.bindService(
                Intent(context, CameraConnectionService::class.java),
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )
        }
    }

    fun unbindService() {
        if (!bound) return
        bound = false
        val context = getApplication<Application>()
        try {
            context.unbindService(serviceConnection)
        } catch (_: IllegalArgumentException) {
            // already unbound
        }
    }

    private fun collectServiceData() {
        val svc = service ?: return
        serviceJobs.forEach { it.cancel() }
        serviceJobs.clear()

        svc.state
            .onEach { state -> _uiState.update { it.copy(connectionState = state) } }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }

        svc.discoveredCameras
            .onEach { list -> _uiState.update { it.copy(discoveredCameras = list) } }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }

        svc.savedCameras
            .onEach { list -> _uiState.update { it.copy(savedCameras = list) } }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }

        svc.defaultCameraName
            .onEach { name -> _uiState.update { it.copy(defaultCameraName = name) } }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }

        svc.currentCameraName
            .onEach { name -> _uiState.update { it.copy(currentCameraName = name) } }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }

        svc.gpsState
            .onEach { gps -> _uiState.update { it.copy(gpsState = gps) } }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }
        svc.events
            .onEach { entries -> _uiState.update { it.copy(lastEvents = entries) } }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }

        svc.timeSyncEvents
            .onEach { event -> onTimeSyncEvent(event) }
            .launchIn(viewModelScope)
            .also { serviceJobs.add(it) }
    }

    private fun onTimeSyncEvent(event: TimeSyncEvent) {
        timeSyncHintJob?.cancel()
        val hint = when (event) {
            TimeSyncEvent.Started -> TimeSyncHint.Running
            TimeSyncEvent.Succeeded -> TimeSyncHint.Succeeded
            TimeSyncEvent.Failed -> TimeSyncHint.Failed
            is TimeSyncEvent.Rejected -> TimeSyncHint.Failed
        }
        _uiState.update { it.copy(timeSyncHint = hint) }
        if (hint == TimeSyncHint.Running) return
        timeSyncHintJob = viewModelScope.launch {
            delay(TIME_SYNC_HINT_DURATION_MS)
            _uiState.update { it.copy(timeSyncHint = null) }
        }
    }

    fun onPairClicked() {
        service?.startPairingScan()
        _uiState.update { it.copy(showDiscoveredDialog = true) }
    }

    fun onConnectClicked() {
        _uiState.update { it.copy(showSavedDialog = true) }
    }

    fun onSendClicked() {
        service?.sendGeoOnce()
    }

    fun onSyncTimeClicked() {
        service?.syncTime()
    }

    fun onRefreshLocationClicked() {
        service?.refreshLocationOnce()
    }

    fun refreshNotification() {
        service?.refreshNotification()
    }

    /** Called after the wake-in-deep-sleep setting changes so the service reacts at once. */
    fun onWakeInDeepSleepChanged() {
        service?.onWakeSettingChanged()
    }

    fun onDisconnectClicked() {
        service?.disconnect()
        startedService = false
    }

    fun onDiscoveredCameraSelected(camera: DiscoveredCamera) {
        service?.selectDiscoveredCamera(camera)
        _uiState.update { it.copy(showDiscoveredDialog = false) }
    }

    private fun ensureServiceStarted() {
        val context = getApplication<Application>()
        ContextCompat.startForegroundService(
            context,
            Intent(context, CameraConnectionService::class.java)
        )
        startedService = true
    }

    fun onSavedCameraSelected(camera: PairedCamera) {
        ensureServiceStarted()
        // The user picked this camera, so a sleeping one should be woken.
        service?.connectToSavedCamera(camera, manual = true)
        _uiState.update { it.copy(showSavedDialog = false) }
    }

    fun onAutoExtractClicked(camera: PairedCamera) {
        service?.startAutoExtract(camera)
        _uiState.update { it.copy(showSavedDialog = false) }
    }

    fun onSetDefaultCamera(camera: PairedCamera) {
        service?.setDefaultCamera(camera)
    }

    fun onDeleteCamera(camera: PairedCamera) {
        service?.deleteCamera(camera)
    }

    fun onDismissDiscoveredDialog() {
        service?.stopScan()
        _uiState.update { it.copy(showDiscoveredDialog = false) }
    }

    fun onDismissSavedDialog() {
        _uiState.update { it.copy(showSavedDialog = false) }
    }

    data class UiState(
        val connectionState: ConnectionState = ConnectionState.Idle,
        val currentCameraName: String? = null,
        val discoveredCameras: List<DiscoveredCamera> = emptyList(),
        val savedCameras: List<PairedCamera> = emptyList(),
        val showDiscoveredDialog: Boolean = false,
        val showSavedDialog: Boolean = false,
        val defaultCameraName: String? = null,
        val lastEvents: List<LogEntry> = emptyList(),
        val gpsState: GpsState = GpsState(),
        val timeSyncHint: TimeSyncHint? = null
    )
}
