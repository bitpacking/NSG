package info.skyblond.nsp.service.tile

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService

/**
 * Persists whether a tile-initiated send is in progress. The pref survives the
 * tile being unbound; the broadcast repaints an open panel, and the framework
 * request repaints a panel that is not currently bound.
 */
object SendNowTileState {
    private const val PREFS_NAME = "send_now_tile"
    private const val KEY_ACTIVE = "active"

    const val ACTION_STATE_CHANGED = "info.skyblond.nsp.TILE_STATE_CHANGED"

    fun isActive(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, false)

    fun setActive(context: Context, active: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ACTIVE, false) == active) return
        prefs.edit().putBoolean(KEY_ACTIVE, active).commit()
        // requestListeningState is ignored while the panel already holds the tile,
        // so tell a bound tile directly as well.
        context.sendBroadcast(
            Intent(ACTION_STATE_CHANGED).setPackage(context.packageName)
        )
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, SendNowTileService::class.java)
            )
        }
    }
}
