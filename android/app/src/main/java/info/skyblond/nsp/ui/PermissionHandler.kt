package info.skyblond.nsp.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import info.skyblond.nsp.R

object RequiredPermissions {

    val runtime: Array<String>
        get() = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.BLUETOOTH)
                add(Manifest.permission.BLUETOOTH_ADMIN)
            }
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            // POST_NOTIFICATIONS only exists as a runtime permission on API 33+.
            // Requesting it on older releases leaves checkSelfPermission() denied
            // forever, which would keep the permission gate closed.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

    fun runtimeGranted(context: Context): Boolean {
        return runtime.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * True when a missing permission can no longer be requested from the system dialog.
     * Android stops prompting after the user denies twice (or picks "don't ask again"),
     * after which [shouldShowRequestPermissionRationale] stays false. Only meaningful
     * after a request actually returned a denial: before the first request it is false
     * for every missing permission.
     */
    fun deniedForGood(context: Context): Boolean {
        val activity = context as? Activity ?: return false
        return runtime.any {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED &&
                !activity.shouldShowRequestPermissionRationale(it)
        }
    }

    /** "Allow all the time" exists (and is needed for background fixes) on Android 10+. */
    fun backgroundLocationRequired(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun backgroundLocationGranted(context: Context): Boolean {
        if (!backgroundLocationRequired()) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }
}

@Composable
fun PermissionHandler(
    onPermissionsGranted: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(RequiredPermissions.runtimeGranted(context)) }
    var permanentlyDenied by remember { mutableStateOf(false) }

    fun applyGranted(value: Boolean) {
        granted = value
        if (value) {
            permanentlyDenied = false
            onPermissionsGranted?.invoke()
        } else {
            permanentlyDenied = RequiredPermissions.deniedForGood(context)
        }
    }

    val requestLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        applyGranted(RequiredPermissions.runtimeGranted(context))
    }
    // A permission the user denied for good cannot be requested from the system
    // dialog again, so the grant button would silently do nothing. Offer the app
    // settings page as the fallback and re-check once the user comes back.
    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        applyGranted(RequiredPermissions.runtimeGranted(context))
    }

    LaunchedEffect(Unit) {
        if (!granted) {
            requestLauncher.launch(RequiredPermissions.runtime)
        }
    }

    content()
    if (!granted) {
        AlertDialog(
            onDismissRequest = {},
            text = { Text(stringResource(R.string.permission_rationale)) },
            confirmButton = {
                TextButton(onClick = {
                    if (permanentlyDenied) {
                        settingsLauncher.launch(appDetailsSettingsIntent(context))
                    } else {
                        requestLauncher.launch(RequiredPermissions.runtime)
                    }
                }) {
                    Text(
                        stringResource(
                            if (permanentlyDenied) R.string.permission_open_settings
                            else R.string.permission_grant
                        )
                    )
                }
            },
            dismissButton = if (permanentlyDenied) {
                null
            } else {
                {
                    TextButton(onClick = {
                        settingsLauncher.launch(appDetailsSettingsIntent(context))
                    }) {
                        Text(stringResource(R.string.permission_open_settings))
                    }
                }
            }
        )
    }
}

/**
 * Shown when a background entry point (the quick-settings tile) needs a location
 * fix, but the app has not been granted "allow all the time".
 */
@Composable
fun BackgroundLocationPrompt(onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.permission_background_title)) },
        text = { Text(stringResource(R.string.permission_background_rationale)) },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    context.startActivity(appDetailsSettingsIntent(context))
                }
            ) {
                Text(stringResource(R.string.permission_open_settings))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.permission_later))
            }
        }
    )
}

internal fun appDetailsSettingsIntent(context: Context): Intent =
    Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )

@Composable
fun BluetoothEnableGate(
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val adapter = remember {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }
    var enabled by remember { mutableStateOf(adapter?.isEnabled == true) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { enabled = adapter?.isEnabled == true }

    // Keep the gate in sync when Bluetooth is toggled elsewhere, e.g. from the
    // quick-settings shade while this screen is still visible.
    DisposableEffect(adapter) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                enabled = adapter?.isEnabled == true
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    content()
    if (!enabled) {
        AlertDialog(
            onDismissRequest = {},
            text = { Text(stringResource(R.string.bt_required_message)) },
            confirmButton = {
                TextButton(onClick = {
                    launcher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }) {
                    Text(stringResource(R.string.bt_enable))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }) {
                    Text(stringResource(R.string.bt_open_settings))
                }
            }
        )
    }
}
