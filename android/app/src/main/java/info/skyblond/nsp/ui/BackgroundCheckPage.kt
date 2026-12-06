package info.skyblond.nsp.ui

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.skyblond.nsp.R
import info.skyblond.nsp.SettingHint
import info.skyblond.nsp.SettingsSectionCard
import info.skyblond.nsp.service.NotificationHelper

internal data class BackgroundCheckState(
    val notificationsEnabled: Boolean,
    val backgroundLocationGranted: Boolean,
    val batteryUnrestricted: Boolean,
    val backgroundUnrestricted: Boolean,
)

internal fun readBackgroundCheckState(context: Context): BackgroundCheckState {
    val activityManager = context.getSystemService(ActivityManager::class.java)
    val restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        activityManager?.isBackgroundRestricted == true
    return BackgroundCheckState(
        notificationsEnabled = notificationsEnabled(context),
        backgroundLocationGranted = RequiredPermissions.backgroundLocationGranted(context),
        batteryUnrestricted = context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true,
        backgroundUnrestricted = !restricted,
    )
}

private fun notificationsEnabled(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel = manager.getNotificationChannel(NotificationHelper.CHANNEL_ID)
        // The channel is created when the service starts; a missing channel cannot be disabled.
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return false
        }
    }
    return true
}

internal fun batteryOptimizationIntent(context: Context): Intent =
    Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    )

internal fun batteryOptimizationFallbackIntent(): Intent =
    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

private fun notificationSettingsIntent(context: Context): Intent =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else {
        appDetailsSettingsIntent(context)
    }

@Composable
fun BackgroundCheckPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(readBackgroundCheckState(context)) }
    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { state = readBackgroundCheckState(context) }

    fun openSettings(primary: Intent, fallback: Intent = appDetailsSettingsIntent(context)) {
        try {
            settingsLauncher.launch(primary)
        } catch (_: Exception) {
            runCatching { settingsLauncher.launch(fallback) }
        }
    }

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
                    text = stringResource(R.string.background_check_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
            }
            SettingsSectionCard(title = stringResource(R.string.background_check_section)) {
                BackgroundCheckRow(
                    title = stringResource(R.string.background_check_notifications_title),
                    ok = state.notificationsEnabled,
                    okText = stringResource(R.string.background_check_notifications_ok),
                    missingText = stringResource(R.string.background_check_notifications_missing),
                    hint = stringResource(R.string.background_check_notifications_hint),
                    onAction = { openSettings(notificationSettingsIntent(context)) }
                )
                HorizontalDivider()
                if (RequiredPermissions.backgroundLocationRequired()) {
                    BackgroundCheckRow(
                        title = stringResource(R.string.background_check_location_title),
                        ok = state.backgroundLocationGranted,
                        okText = stringResource(R.string.background_check_location_ok),
                        missingText = stringResource(R.string.background_check_location_missing),
                        hint = stringResource(R.string.background_check_location_hint),
                        onAction = { openSettings(appDetailsSettingsIntent(context)) }
                    )
                    HorizontalDivider()
                }
                BackgroundCheckRow(
                    title = stringResource(R.string.background_check_battery_title),
                    ok = state.batteryUnrestricted,
                    okText = stringResource(R.string.background_check_battery_ok),
                    missingText = stringResource(R.string.background_check_battery_missing),
                    hint = stringResource(R.string.background_check_battery_hint),
                    onAction = {
                        // The exemption request dialog is a no-op once the app is
                        // already exempt, so show the optimization list instead.
                        if (state.batteryUnrestricted) {
                            openSettings(batteryOptimizationFallbackIntent())
                        } else {
                            openSettings(
                                batteryOptimizationIntent(context),
                                batteryOptimizationFallbackIntent()
                            )
                        }
                    }
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HorizontalDivider()
                    BackgroundCheckRow(
                        title = stringResource(R.string.background_check_restriction_title),
                        ok = state.backgroundUnrestricted,
                        okText = stringResource(R.string.background_check_restriction_ok),
                        missingText = stringResource(R.string.background_check_restriction_missing),
                        hint = stringResource(R.string.background_check_restriction_hint),
                        onAction = { openSettings(appDetailsSettingsIntent(context)) }
                    )
                }
            }
            if (isColorOsFamily()) {
                SettingsSectionCard(title = stringResource(R.string.background_check_oem_section)) {
                    OemHintRow(
                        title = stringResource(R.string.background_check_autostart_title),
                        hint = stringResource(R.string.background_check_autostart_hint)
                    )
                    HorizontalDivider()
                    OemHintRow(
                        title = stringResource(R.string.background_check_power_title),
                        hint = stringResource(R.string.background_check_power_hint)
                    )
                }
            }
            Text(
                text = stringResource(R.string.background_check_footer),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

// Vendor switches such as auto-start have no public API, so they are shown as
// text-only steps for the ColorOS family, whose menu paths this app targets.
private fun isColorOsFamily(): Boolean {
    val vendors = listOf(Build.MANUFACTURER, Build.BRAND)
    return vendors.any {
        val name = it.lowercase()
        name == "oppo" || name == "oneplus" || name == "realme"
    }
}

@Composable
private fun OemHintRow(title: String, hint: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        SettingHint(hint)
    }
}

@Composable
private fun BackgroundCheckRow(
    title: String,
    ok: Boolean,
    okText: String,
    missingText: String,
    hint: String,
    onAction: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = if (ok) okText else missingText,
                style = MaterialTheme.typography.bodyMedium,
                color = if (ok) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
        }
        SettingHint(hint)
        TextButton(onClick = onAction) {
            Text(stringResource(R.string.permission_open_settings))
        }
    }
}
