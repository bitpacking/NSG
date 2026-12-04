package info.skyblond.nsp.service.tile

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import info.skyblond.nsp.MainActivity
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.CameraConnectionService
import info.skyblond.nsp.service.NotificationHelper

/**
 * Quick settings tile that asks the foreground service to send a fresh GNSS fix.
 * When the prerequisites are missing, tapping it opens the app so the user can
 * grant permissions or pair a camera.
 */
@SuppressLint("MissingPermission")
class SendNowTileService : TileService() {

    private var stateReceiver: BroadcastReceiver? = null

    override fun onStartListening() {
        super.onStartListening()
        registerStateReceiver()
        render(SendNowTileState.isActive(this))
    }

    override fun onStopListening() {
        super.onStopListening()
        unregisterStateReceiver()
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        unregisterStateReceiver()
    }

    override fun onDestroy() {
        unregisterStateReceiver()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (!canSendDirectly()) {
            // If background location is the only missing piece, explain it once the
            // app is open instead of failing silently.
            openApp(
                promptBackgroundLocation =
                    hasLocationPermission() && !hasBackgroundLocationPermission()
            )
            return
        }
        SendNowTileState.setActive(this, true)
        // Paint the tapped tile right away instead of waiting for onStartListening.
        render(true)
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, CameraConnectionService::class.java).apply {
                    action = NotificationHelper.ACTION_SEND_NOW
                }
            )
        } catch (_: Exception) {
            // A foreground start can be refused (e.g. background restrictions); let
            // the user finish the action with the app in front.
            SendNowTileState.setActive(this, false)
            render(false)
            openApp()
        }
    }

    /**
     * While the panel is open the framework keeps the tile bound and skips
     * onStartListening, so changes arrive by broadcast and repaint directly.
     */
    private fun registerStateReceiver() {
        if (stateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != SendNowTileState.ACTION_STATE_CHANGED) return
                render(SendNowTileState.isActive(this@SendNowTileService))
            }
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(SendNowTileState.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        stateReceiver = receiver
    }

    private fun unregisterStateReceiver() {
        stateReceiver?.let { runCatching { unregisterReceiver(it) } }
        stateReceiver = null
    }

    private fun render(active: Boolean) {
        qsTile?.apply {
            state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    private fun canSendDirectly(): Boolean {
        val bluetoothPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_CONNECT
        } else {
            Manifest.permission.BLUETOOTH
        }
        // The tile starts the service from the background, so a fix can only be
        // fetched with the "allow all the time" location permission.
        if (!granted(bluetoothPermission) || !hasLocationPermission() ||
            !hasBackgroundLocationPermission()
        ) return false
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter?.isEnabled != true) return false
        return SettingsRepository(this).loadSavedCameras().isNotEmpty()
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasLocationPermission(): Boolean =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun hasBackgroundLocationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    private fun openApp(promptBackgroundLocation: Boolean = false) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (promptBackgroundLocation) {
                putExtra(MainActivity.EXTRA_BACKGROUND_LOCATION_PROMPT, true)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
