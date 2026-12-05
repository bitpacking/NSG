package info.skyblond.nsp.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import info.skyblond.nsp.R
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fetches a single location fix from the system [LocationManager]. Owns the
 * permission check, provider selection, timeout and last-known lookup so the
 * service only deals with the resulting fix.
 */
@SuppressLint("MissingPermission")
class LocationSource(
    context: Context,
    private val log: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val manager: LocationManager?
        get() = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    /** True when either location permission is granted. */
    val hasPermission: Boolean
        get() {
            val fine = appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            val coarse = appContext.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
            return fine == PackageManager.PERMISSION_GRANTED ||
                coarse == PackageManager.PERMISSION_GRANTED
        }

    /** Newest cached position from any available provider, for display only. */
    fun lastKnownFix(): Location? {
        if (!hasPermission) return null
        val lm = manager ?: return null
        return availableProviders(lm)
            .mapNotNull { provider ->
                try {
                    lm.getLastKnownLocation(provider)
                } catch (_: Exception) {
                    null
                }
            }
            .maxByOrNull { it.time }
    }

    /**
     * Requests a single fresh fix from the first provider that answers within
     * [timeoutMs]. Returns null when the permission is missing, no provider is
     * available, or nothing arrives in time. No listener stays registered.
     */
    suspend fun fetchFix(timeoutMs: Long): Location? {
        if (!hasPermission) {
            log(appContext.getString(R.string.log_missing_location_permission))
            return null
        }
        val lm = manager ?: return null
        val providers = availableProviders(lm)
        if (providers.isEmpty()) {
            log(appContext.getString(R.string.log_no_location_source))
            return null
        }
        return awaitSingleLocation(lm, providers, timeoutMs)
    }

    private fun availableProviders(lm: LocationManager): List<String> = listOfNotNull(
        LocationManager.GPS_PROVIDER.takeIf { lm.getProvider(it) != null },
        LocationManager.NETWORK_PROVIDER.takeIf { lm.getProvider(it) != null }
    )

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
}
