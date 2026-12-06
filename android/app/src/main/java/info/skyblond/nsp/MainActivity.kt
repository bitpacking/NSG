package info.skyblond.nsp

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.BleHelpers
import info.skyblond.nsp.service.CameraConnectionService
import info.skyblond.nsp.service.connection.ConnectionState
import info.skyblond.nsp.service.GpsState
import info.skyblond.nsp.service.LogEntry
import info.skyblond.nsp.ui.BackgroundLocationPrompt
import info.skyblond.nsp.ui.BluetoothEnableGate
import info.skyblond.nsp.ui.DiscoveredCameraDialog
import info.skyblond.nsp.ui.MainViewModel
import info.skyblond.nsp.ui.PermissionHandler
import info.skyblond.nsp.ui.RequiredPermissions
import info.skyblond.nsp.ui.SavedCameraDialog
import info.skyblond.nsp.ui.TimeSyncHint
import info.skyblond.nsp.ui.UNKNOWN_VALUE
import info.skyblond.nsp.ui.fixAgeText
import info.skyblond.nsp.ui.formatAccuracy
import info.skyblond.nsp.ui.formatAltitude
import info.skyblond.nsp.ui.formatLatitude
import info.skyblond.nsp.ui.formatLongitude
import info.skyblond.nsp.ui.formatTime
import info.skyblond.nsp.ui.theme.NikonSmartGPSTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    /** Set when a background entry point asked for a fix without the background permission. */
    private var showBackgroundLocationPrompt by mutableStateOf(false)

    /** Closes the UI when the notification's exit action stops the service underneath it. */
    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CameraConnectionService.ACTION_EXIT_UI) return
            // The service already stopped itself; close the task so the UI's binding
            // cannot keep the service alive after the exit.
            stopService(Intent(this@MainActivity, CameraConnectionService::class.java))
            finishAndRemoveTask()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A fresh manual launch re-enables the normal keep-alive behavior after an
        // explicit exit from the menu.
        CameraConnectionService.userExitRequested = false
        if (savedInstanceState == null) {
            handleBackgroundLocationPrompt(intent)
        }
        enableEdgeToEdge()
        setContent {
            NikonSmartGPSTheme {
                var permissionsGranted by remember {
                    mutableStateOf(RequiredPermissions.runtimeGranted(this@MainActivity))
                }
                PermissionHandler(
                    onPermissionsGranted = {
                        permissionsGranted = true
                        viewModel.startAndBindService()
                    }
                ) {
                    BluetoothEnableGate {
                        MainScreen(
                            viewModel = viewModel,
                            onExit = ::exitApp,
                            permissionsGranted = permissionsGranted
                        )
                    }
                }
                if (showBackgroundLocationPrompt) {
                    BackgroundLocationPrompt(
                        onDismiss = { showBackgroundLocationPrompt = false }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleBackgroundLocationPrompt(intent)
    }

    /**
     * A quick-settings tile tap that could not send directly brings us here; ask for
     * "allow all the time" only when it actually needs a background location fix.
     */
    private fun handleBackgroundLocationPrompt(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_BACKGROUND_LOCATION_PROMPT, false) != true) return
        intent.removeExtra(EXTRA_BACKGROUND_LOCATION_PROMPT)
        if (!RequiredPermissions.backgroundLocationRequired()) return
        if (RequiredPermissions.backgroundLocationGranted(this)) return
        showBackgroundLocationPrompt = true
    }

    /** Stops the foreground service for good, then closes the UI out of the task list. */
    private fun exitApp() {
        CameraConnectionService.userExitRequested = true
        stopService(Intent(this, CameraConnectionService::class.java))
        finishAndRemoveTask()
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            exitReceiver,
            IntentFilter(CameraConnectionService.ACTION_EXIT_UI),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // Android 14+ requires the runtime permissions to be held before the
        // foreground service can call startForeground() with the connectedDevice
        // / location types; starting it without them crashes (SecurityException).
        if (RequiredPermissions.runtimeGranted(this)) {
            viewModel.startAndBindService()
        }
    }

    override fun onStop() {
        unregisterReceiver(exitReceiver)
        super.onStop()
        viewModel.unbindService()
    }

    companion object {
        /** Opened by a background action that needs "allow all the time" location. */
        const val EXTRA_BACKGROUND_LOCATION_PROMPT =
            "info.skyblond.nsp.BACKGROUND_LOCATION_PROMPT"
    }
}

@Composable
private fun MainScreen(
    viewModel: MainViewModel,
    onExit: () -> Unit,
    permissionsGranted: Boolean
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val settingsRepo = remember { SettingsRepository(context) }
    var spoofName by remember { mutableStateOf(settingsRepo.spoofControllerName() ?: "") }
    var fixedDeviceId by remember { mutableStateOf(settingsRepo.fixedDeviceIdRaw() ?: "") }
    var chimeManualOnly by remember { mutableStateOf(settingsRepo.chimeManualOnly()) }
    var autoSendIntervalSeconds by remember { mutableStateOf(settingsRepo.autoSendIntervalSeconds()) }
    var scanPauseBatteryPercent by remember { mutableStateOf(settingsRepo.scanPauseBatteryThreshold()) }
    var wakeInDeepSleep by remember { mutableStateOf(settingsRepo.wakeInDeepSleep()) }
    var sendOnConnect by remember { mutableStateOf(settingsRepo.sendOnConnect()) }
    var notificationExitButton by remember { mutableStateOf(settingsRepo.notificationExitButtonEnabled()) }
    var chimeSoundUri by remember { mutableStateOf(settingsRepo.chimeSoundUri()) }
    val chimeSoundName = remember(chimeSoundUri) {
        val uri = chimeSoundUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: Settings.System.DEFAULT_NOTIFICATION_URI
        runCatching { RingtoneManager.getRingtone(context, uri)?.getTitle(context) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.chime_sound_default)
    }
    val chimePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val picked = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            chimeSoundUri = picked?.toString()
            settingsRepo.setChimeSoundUri(picked?.toString())
        }
    }
    val onPickChimeSound: () -> Unit = {
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            // Silent is not offered: this row picks which sound plays.
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            putExtra(
                RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                chimeSoundUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    ?: Settings.System.DEFAULT_NOTIFICATION_URI
            )
            putExtra(
                RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI,
                Settings.System.DEFAULT_NOTIFICATION_URI
            )
        }
        try {
            chimePickerLauncher.launch(intent)
        } catch (_: Exception) {
        }
    }
    var showAdvancedSettingsPage by remember { mutableStateOf(false) }
    var showLogsPage by remember { mutableStateOf(false) }
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val batteryExempt = powerManager.isIgnoringBatteryOptimizations(context.packageName)
    val onBatteryClick = {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
    val onSpoofNameChange: (String) -> Unit = { value ->
        val sanitized = value.filter { c -> c.code < 128 }.take(32)
        spoofName = sanitized
        settingsRepo.setSpoofControllerName(sanitized)
    }
    val onFixedDeviceIdChange: (String) -> Unit = { value ->
        val sanitized = value.filter { c -> c.code < 128 }.take(16)
        fixedDeviceId = sanitized
        settingsRepo.setFixedDeviceId(sanitized)
    }

    // Check the battery-optimization exemption on startup and request it if missing.
    // Wait for the permissions: launching system settings over the permission dialog
    // would dismiss it before the user answers.
    LaunchedEffect(permissionsGranted) {
        if (!permissionsGranted) return@LaunchedEffect
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            )
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    val connected = uiState.connectionState is ConnectionState.Ready ||
        uiState.connectionState is ConnectionState.Busy
    val connectionInProgress = uiState.connectionState is ConnectionState.Scanning ||
        uiState.connectionState is ConnectionState.Waking ||
        uiState.connectionState is ConnectionState.Connecting ||
        uiState.connectionState is ConnectionState.Discovering ||
        uiState.connectionState is ConnectionState.Pairing ||
        uiState.connectionState is ConnectionState.Bonding
    val pairingButtonsEnabled = !connected && !connectionInProgress
    // A manual send wakes and reconnects a disconnected camera, so scanning states
    // must not block it. Only an in-flight write or the link/handshake setup does.
    val sendEnabled = uiState.connectionState !is ConnectionState.Busy &&
        uiState.connectionState !is ConnectionState.Connecting &&
        uiState.connectionState !is ConnectionState.Discovering &&
        uiState.connectionState !is ConnectionState.Pairing &&
        uiState.connectionState !is ConnectionState.Bonding
    val timeSyncEnabled = uiState.connectionState is ConnectionState.Ready

    // BackHandler: the system back key returns from a sub-page to the main screen
    BackHandler(enabled = showAdvancedSettingsPage || showLogsPage) {
        showAdvancedSettingsPage = false
        showLogsPage = false
    }

    if (showAdvancedSettingsPage) {
        AdvancedSettingsPage(
            spoofName = spoofName,
            onSpoofNameChange = onSpoofNameChange,
            fixedDeviceId = fixedDeviceId,
            onFixedDeviceIdChange = onFixedDeviceIdChange,
            chimeManualOnly = chimeManualOnly,
            onChimeManualOnlyChange = { onlyManual ->
                chimeManualOnly = onlyManual
                settingsRepo.setChimeManualOnly(onlyManual)
            },
            chimeSoundName = chimeSoundName,
            onPickChimeSound = onPickChimeSound,
            autoSendIntervalSeconds = autoSendIntervalSeconds,
            onAutoSendIntervalChange = { seconds ->
                autoSendIntervalSeconds = seconds
                settingsRepo.setAutoSendIntervalSeconds(seconds)
            },
            scanPauseBatteryPercent = scanPauseBatteryPercent,
            onScanPauseBatteryChange = { percent ->
                scanPauseBatteryPercent = percent
                settingsRepo.setScanPauseBatteryThreshold(percent)
            },
            wakeInDeepSleep = wakeInDeepSleep,
            onWakeInDeepSleepChange = { enabled ->
                wakeInDeepSleep = enabled
                settingsRepo.setWakeInDeepSleep(enabled)
                viewModel.onWakeInDeepSleepChanged()
            },
            sendOnConnect = sendOnConnect,
            onSendOnConnectChange = { enabled ->
                sendOnConnect = enabled
                settingsRepo.setSendOnConnect(enabled)
            },
            notificationExitButton = notificationExitButton,
            onNotificationExitButtonChange = { enabled ->
                notificationExitButton = enabled
                settingsRepo.setNotificationExitButtonEnabled(enabled)
                viewModel.refreshNotification()
            },
            onBack = { showAdvancedSettingsPage = false }
        )
        return
    }

    if (showLogsPage) {
        LogsPage(
            events = uiState.lastEvents,
            onBack = { showLogsPage = false }
        )
        return
    }

    val titleRow: @Composable () -> Unit = {
        TitleRow(
            batteryExempt = batteryExempt,
            connected = connected,
            connectionInProgress = connectionInProgress,
            pairingButtonsEnabled = pairingButtonsEnabled,
            timeSyncEnabled = timeSyncEnabled,
            onPairClicked = { viewModel.onPairClicked() },
            onConnectClicked = { viewModel.onConnectClicked() },
            onSyncTimeClicked = { viewModel.onSyncTimeClicked() },
            onDisconnectClicked = { viewModel.onDisconnectClicked() },
            onBatteryClick = onBatteryClick,
            onOpenLogs = { showLogsPage = true },
            onOpenAdvanced = { showAdvancedSettingsPage = true },
            onExit = onExit
        )
    }
    val cameraCard: @Composable (Modifier) -> Unit = { modifier ->
        CameraCard(
            cameraName = uiState.currentCameraName,
            connectionState = uiState.connectionState,
            timeSyncHint = uiState.timeSyncHint,
            onSelectCamera = { viewModel.onConnectClicked() },
            onOpenLogs = { showLogsPage = true },
            modifier = modifier
        )
    }
    val gnssCard: @Composable (Modifier) -> Unit = { modifier ->
        GnssCard(
            gps = uiState.gpsState,
            onRefresh = { viewModel.onRefreshLocationClicked() },
            modifier = modifier
        )
    }
    val sendCard: @Composable (Modifier) -> Unit = { modifier ->
        SendCard(
            gps = uiState.gpsState,
            sendEnabled = sendEnabled,
            onSend = { viewModel.onSendClicked() },
            modifier = modifier
        )
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val isLandscape = maxWidth > maxHeight
            if (isLandscape) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    titleRow()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SectionHeader(stringResource(R.string.section_my_camera))
                            cameraCard(Modifier.fillMaxWidth())
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SectionHeader(stringResource(R.string.section_gnss_position))
                            gnssCard(Modifier.fillMaxWidth())
                            SectionHeader(stringResource(R.string.section_send))
                            sendCard(Modifier.fillMaxWidth())
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    titleRow()
                    Spacer(modifier = Modifier.height(8.dp))
                    SectionHeader(stringResource(R.string.section_my_camera))
                    cameraCard(Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(8.dp))
                    SectionHeader(stringResource(R.string.section_gnss_position))
                    gnssCard(Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(8.dp))
                    SectionHeader(stringResource(R.string.section_send))
                    sendCard(Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }

    if (uiState.showDiscoveredDialog) {
        DiscoveredCameraDialog(
            cameras = uiState.discoveredCameras,
            onSelect = { viewModel.onDiscoveredCameraSelected(it) },
            onDismiss = { viewModel.onDismissDiscoveredDialog() }
        )
    }

    if (uiState.showSavedDialog) {
        SavedCameraDialog(
            cameras = uiState.savedCameras,
            onSelect = { viewModel.onSavedCameraSelected(it) },
            onAutoExtract = { viewModel.onAutoExtractClicked(it) },
            onSetDefault = { viewModel.onSetDefaultCamera(it) },
            onDelete = { viewModel.onDeleteCamera(it) },
            defaultCameraName = uiState.defaultCameraName,
            onDismiss = { viewModel.onDismissSavedDialog() }
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp)
    )
}

@Composable
private fun CameraCard(
    cameraName: String?,
    connectionState: ConnectionState,
    timeSyncHint: TimeSyncHint?,
    onSelectCamera: () -> Unit,
    onOpenLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val statusColor = connectionStatusColor(connectionState)
    val hasCamera = !cameraName.isNullOrBlank()
    Card(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable(
                        onClickLabel = stringResource(R.string.cd_select_camera),
                        role = Role.Button,
                        onClick = onSelectCamera
                    )
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = if (hasCamera) cameraName!! else stringResource(R.string.camera_none_selected),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (hasCamera) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable(
                        onClickLabel = stringResource(R.string.cd_open_logs),
                        role = Role.Button,
                        onClick = onOpenLogs
                    )
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(statusColor, CircleShape)
                        )
                        Text(
                            text = connectionState.label(context),
                            style = MaterialTheme.typography.titleMedium,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (timeSyncHint != null) {
                        Text(
                            text = stringResource(
                                when (timeSyncHint) {
                                    TimeSyncHint.Running -> R.string.log_time_sync_started
                                    TimeSyncHint.Succeeded -> R.string.log_time_sync_success
                                    TimeSyncHint.Failed -> R.string.log_time_sync_failed
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = when (timeSyncHint) {
                                TimeSyncHint.Running -> MaterialTheme.colorScheme.onSurfaceVariant
                                TimeSyncHint.Succeeded -> successColor()
                                TimeSyncHint.Failed -> MaterialTheme.colorScheme.error
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GnssCard(
    gps: GpsState,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    val statusColor = if (gps.hasFix) successColor() else MaterialTheme.colorScheme.onSurfaceVariant
    val statusText = when {
        gps.hasFix -> stringResource(R.string.gps_fix_acquired)
        gps.locating -> stringResource(R.string.gps_locating)
        else -> stringResource(R.string.gps_no_fix)
    }
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.cd_refresh_location),
                        onClick = onRefresh
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.LocationOn,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.titleMedium,
                        color = statusColor
                    )
                }
                val fixTime = gps.lastFixTime
                if (gps.hasFix && fixTime != null) {
                    RelativeTimeLabel(epochMillis = fixTime)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ValueRow(
                    label = stringResource(R.string.label_latitude),
                    value = formatLatitude(gps.latitude)
                )
                ValueRow(
                    label = stringResource(R.string.label_longitude),
                    value = formatLongitude(gps.longitude)
                )
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                MetricColumn(
                    label = stringResource(R.string.label_accuracy),
                    value = formatAccuracy(gps.accuracyMeters),
                    modifier = Modifier.weight(1f)
                )
                MetricColumn(
                    label = stringResource(R.string.label_altitude),
                    value = formatAltitude(gps.altitudeMeters),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun RelativeTimeLabel(
    epochMillis: Long,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    var now by remember(epochMillis) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(epochMillis) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    Text(
        text = fixAgeText(LocalContext.current, now, epochMillis),
        style = style,
        color = color
    )
}

@Composable
private fun SendCard(
    gps: GpsState,
    sendEnabled: Boolean,
    onSend: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.label_last_sent),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                val lastSent = gps.lastSentTime
                when {
                    gps.lastSendFailed -> Text(
                        text = stringResource(R.string.last_send_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    lastSent != null -> RelativeTimeLabel(
                        epochMillis = lastSent,
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalContentColor.current
                    )
                    else -> Text(
                        text = UNKNOWN_VALUE,
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalContentColor.current
                    )
                }
            }
            Button(
                onClick = onSend,
                enabled = sendEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
            ) {
                Text(
                    text = stringResource(R.string.btn_send_gps_now),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }
    }
}

@Composable
private fun ValueRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall
        )
    }
}

@Composable
private fun MetricColumn(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge
        )
    }
}

@Composable
private fun connectionStatusColor(state: ConnectionState): Color = when (state) {
    is ConnectionState.Ready -> successColor()
    is ConnectionState.Error -> MaterialTheme.colorScheme.error
    is ConnectionState.Busy -> MaterialTheme.colorScheme.primary
    is ConnectionState.Idle -> MaterialTheme.colorScheme.outline
    is ConnectionState.Sleeping -> MaterialTheme.colorScheme.outline
    is ConnectionState.Paused -> MaterialTheme.colorScheme.outline
    else -> inProgressColor()
}

@Composable
private fun successColor(): Color =
    if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)

@Composable
private fun inProgressColor(): Color =
    if (isSystemInDarkTheme()) Color(0xFFFFB74D) else Color(0xFFB26A00)

@Composable
private fun LogsPage(events: List<LogEntry>, onBack: () -> Unit) {
    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back)
                    )
                }
                Text(
                    text = stringResource(R.string.events_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
            }
            if (events.isEmpty()) {
                Text(
                    text = stringResource(R.string.events_empty),
                    style = MaterialTheme.typography.bodyMedium
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    items(events) { event ->
                        Text(
                            text = "${formatTime(event.timestamp)}  ${event.message}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TitleRow(
    batteryExempt: Boolean,
    connected: Boolean,
    connectionInProgress: Boolean,
    pairingButtonsEnabled: Boolean,
    timeSyncEnabled: Boolean,
    onPairClicked: () -> Unit,
    onConnectClicked: () -> Unit,
    onSyncTimeClicked: () -> Unit,
    onDisconnectClicked: () -> Unit,
    onBatteryClick: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenAdvanced: () -> Unit,
    onExit: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.app_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f)
        )
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(
                    imageVector = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.cd_more)
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.btn_pair_new_camera)) },
                    enabled = pairingButtonsEnabled,
                    onClick = {
                        menuOpen = false
                        onPairClicked()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.btn_connect_saved)) },
                    enabled = pairingButtonsEnabled,
                    onClick = {
                        menuOpen = false
                        onConnectClicked()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.menu_calibrate_camera_clock)) },
                    enabled = timeSyncEnabled,
                    onClick = {
                        menuOpen = false
                        onSyncTimeClicked()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_disconnect)) },
                    enabled = connected || connectionInProgress,
                    onClick = {
                        menuOpen = false
                        onDisconnectClicked()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.events_title)) },
                    onClick = {
                        menuOpen = false
                        onOpenLogs()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.menu_advanced_settings_hint)) },
                    onClick = {
                        menuOpen = false
                        onOpenAdvanced()
                    }
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (batteryExempt) {
                                    R.string.battery_exempt
                                } else {
                                    R.string.battery_not_exempt
                                }
                            )
                        )
                    },
                    onClick = {
                        menuOpen = false
                        onBatteryClick()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_exit_app)) },
                    onClick = {
                        menuOpen = false
                        onExit()
                    }
                )
            }
        }
    }
}

/** Standalone advanced-settings page with grouped cards and a back button. */
@Composable
private fun AdvancedSettingsPage(
    spoofName: String,
    onSpoofNameChange: (String) -> Unit,
    fixedDeviceId: String,
    onFixedDeviceIdChange: (String) -> Unit,
    chimeManualOnly: Boolean,
    onChimeManualOnlyChange: (Boolean) -> Unit,
    chimeSoundName: String,
    onPickChimeSound: () -> Unit,
    autoSendIntervalSeconds: Int,
    onAutoSendIntervalChange: (Int) -> Unit,
    scanPauseBatteryPercent: Int,
    onScanPauseBatteryChange: (Int) -> Unit,
    wakeInDeepSleep: Boolean,
    onWakeInDeepSleepChange: (Boolean) -> Unit,
    sendOnConnect: Boolean,
    onSendOnConnectChange: (Boolean) -> Unit,
    notificationExitButton: Boolean,
    onNotificationExitButtonChange: (Boolean) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val versionName = remember(context) { packageVersionName(context) }
    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back)
                    )
                }
                Text(
                    text = stringResource(R.string.advanced_settings_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
            }
            SettingsSectionCard(title = stringResource(R.string.settings_section_chime_send)) {
                ChimeSettingRow(
                    manualOnly = chimeManualOnly,
                    onManualOnlyChange = onChimeManualOnlyChange,
                    modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                ChimeSoundRow(
                    soundName = chimeSoundName,
                    onPick = onPickChimeSound,
                    modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                AutoSendIntervalRow(
                    selectedSeconds = autoSendIntervalSeconds,
                    onSelected = onAutoSendIntervalChange,
                    modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                SendOnConnectSettingRow(
                    enabled = sendOnConnect,
                    onEnabledChange = onSendOnConnectChange,
                    modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                NotificationExitSettingRow(
                    enabled = notificationExitButton,
                    onEnabledChange = onNotificationExitButtonChange,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            SettingsSectionCard(title = stringResource(R.string.settings_section_scan_battery)) {
                WakeInDeepSleepSettingRow(
                    enabled = wakeInDeepSleep,
                    onEnabledChange = onWakeInDeepSleepChange,
                    modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                ScanPauseBatteryRow(
                    selectedPercent = scanPauseBatteryPercent,
                    onSelected = onScanPauseBatteryChange,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            SettingsSectionCard(title = stringResource(R.string.settings_section_device_identity)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SpoofNameField(
                        value = spoofName,
                        onValueChange = onSpoofNameChange,
                        modifier = Modifier.fillMaxWidth()
                    )
                    SettingHint(stringResource(R.string.spoof_name_support))
                }
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FixedDeviceIdField(
                        value = fixedDeviceId,
                        onValueChange = onFixedDeviceIdChange,
                        modifier = Modifier.fillMaxWidth()
                    )
                    SettingHint(stringResource(R.string.fixed_device_id_support))
                }
            }
            Text(
                text = stringResource(R.string.settings_version, versionName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
            )
        }
    }
}

@Suppress("DEPRECATION")
private fun packageVersionName(context: Context): String =
    runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val debugBuild = ((info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        "${info.versionName.orEmpty()} ${if (debugBuild) "debug" else "release"}"
    }.getOrNull().orEmpty()

@Composable
private fun SettingsSectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}

private val AUTO_SEND_INTERVAL_OPTIONS = listOf(30, 60, 120, 300, 600, 1200, 3600)

@Composable
private fun AutoSendIntervalRow(
    selectedSeconds: Int,
    onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = stringResource(R.string.auto_send_interval_label),
            style = MaterialTheme.typography.bodyLarge
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AUTO_SEND_INTERVAL_OPTIONS.forEach { seconds ->
                FilterChip(
                    selected = selectedSeconds == seconds,
                    onClick = { onSelected(seconds) },
                    label = {
                        Text(
                            when {
                                seconds < 60 -> stringResource(R.string.interval_seconds, seconds)
                                seconds % 3600 == 0 ->
                                    stringResource(R.string.interval_hours, seconds / 3600)
                                else -> stringResource(R.string.interval_minutes, seconds / 60)
                            }
                        )
                    }
                )
            }
        }
        SettingHint(stringResource(R.string.auto_send_interval_support))
    }
}

private val SCAN_PAUSE_BATTERY_OPTIONS = listOf(0, 10, 20, 30)

@Composable
private fun ScanPauseBatteryRow(
    selectedPercent: Int,
    onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = stringResource(R.string.scan_pause_battery_label),
            style = MaterialTheme.typography.bodyLarge
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SCAN_PAUSE_BATTERY_OPTIONS.forEach { percent ->
                FilterChip(
                    selected = selectedPercent == percent,
                    onClick = { onSelected(percent) },
                    label = {
                        Text(
                            if (percent == 0) {
                                stringResource(R.string.scan_pause_battery_off)
                            } else {
                                stringResource(R.string.battery_percent, percent)
                            }
                        )
                    }
                )
            }
        }
        SettingHint(stringResource(R.string.scan_pause_battery_support))
    }
}

@Composable
private fun SettingHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun ChimeSettingRow(
    manualOnly: Boolean,
    onManualOnlyChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.chime_manual_only_label),
                style = MaterialTheme.typography.bodyLarge
            )
            SettingHint(stringResource(R.string.chime_manual_only_support))
        }
        Switch(checked = manualOnly, onCheckedChange = onManualOnlyChange)
    }
}

@Composable
private fun WakeInDeepSleepSettingRow(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.wake_in_deep_sleep_label),
                style = MaterialTheme.typography.bodyLarge
            )
            SettingHint(stringResource(R.string.wake_in_deep_sleep_support))
        }
        Switch(checked = enabled, onCheckedChange = onEnabledChange)
    }
}

@Composable
private fun SendOnConnectSettingRow(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.send_on_connect_label),
                style = MaterialTheme.typography.bodyLarge
            )
            SettingHint(stringResource(R.string.send_on_connect_support))
        }
        Switch(checked = enabled, onCheckedChange = onEnabledChange)
    }
}

@Composable
private fun NotificationExitSettingRow(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.notification_exit_button_label),
                style = MaterialTheme.typography.bodyLarge
            )
            SettingHint(stringResource(R.string.notification_exit_button_support))
        }
        Switch(checked = enabled, onCheckedChange = onEnabledChange)
    }
}

@Composable
private fun ChimeSoundRow(
    soundName: String,
    onPick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.chime_sound_label),
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = soundName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = onPick) {
                Text(stringResource(R.string.chime_sound_pick))
            }
        }
        SettingHint(stringResource(R.string.chime_sound_support))
    }
}

@Composable
private fun SpoofNameField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(R.string.spoof_name_label)) },
        placeholder = {
            Text(
                stringResource(
                    R.string.spoof_name_placeholder,
                    BleHelpers.DEFAULT_CONTROLLER_NAME
                )
            )
        },
        singleLine = true,
        modifier = modifier
    )
}

@Composable
private fun FixedDeviceIdField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(R.string.fixed_device_id_label)) },
        placeholder = { Text(stringResource(R.string.fixed_device_id_placeholder)) },
        singleLine = true,
        modifier = modifier
    )
}
