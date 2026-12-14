package jp.poi.atomgadget

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock

/**
 * Android side of device.location (0.16.0). current() never
 * blocks: it merges the system's last-known locations with the
 * cache from earlier single-shot fixes, returns the best one
 * immediately, and (throttled) kicks requestSingleUpdate on the
 * enabled providers so the next call sees a fresher fix.
 * ACCESS_FINE_LOCATION is already declared and requested for
 * wifi_scan; no continuous tracking, single-shot only.
 *
 * Logs carry accuracy and age only, never coordinates.
 */
class LocationFetcher(
    private val appContext: Context,
    private val log: (String) -> Unit
) {
    @Volatile private var cachedFix: DeviceLocation.Fix? = null
    @Volatile private var lastKickElapsedMs: Long = 0L

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val fix = location.toFix()
            cachedFix = fix
            log(
                "location: fresh fix provider=${fix.provider} " +
                    "accuracy=${fix.accuracyM?.toInt()}m"
            )
        }

        override fun onStatusChanged(
            provider: String, status: Int, extras: Bundle?
        ) = Unit

        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    fun permissionGranted(): Boolean =
        appContext.checkSelfPermission(
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    /** Synchronous payload for the link.invoke handler. */
    fun current(): Map<String, Any?> {
        val nowMs = System.currentTimeMillis()
        val granted = permissionGranted()
        val lm = appContext.getSystemService(
            Context.LOCATION_SERVICE
        ) as? LocationManager
        val enabledProviders = if (lm == null || !granted) {
            emptyList()
        } else {
            PROVIDERS.filter { provider ->
                try {
                    lm.isProviderEnabled(provider)
                } catch (e: Exception) {
                    false
                }
            }
        }
        val locationEnabled = enabledProviders.isNotEmpty()

        val candidates = mutableListOf<DeviceLocation.Fix>()
        cachedFix?.let { candidates.add(it) }
        if (lm != null && granted) {
            for (provider in PROVIDERS + LocationManager.PASSIVE_PROVIDER) {
                try {
                    lm.getLastKnownLocation(provider)
                        ?.let { candidates.add(it.toFix()) }
                } catch (e: SecurityException) {
                    // Permission revoked between check and read.
                } catch (e: IllegalArgumentException) {
                    // Provider does not exist on this device.
                }
            }
        }
        val best = DeviceLocation.bestFix(candidates, nowMs)

        var kicked = false
        if (lm != null && granted && locationEnabled &&
            (best == null || best.ageSeconds(nowMs) > STALE_AFTER_S)
        ) {
            kicked = kickSingleFix(lm, enabledProviders)
        }
        log(
            "location: invoke ok=${best != null} " +
                "age=${best?.ageSeconds(nowMs)}s " +
                "accuracy=${best?.accuracyM?.toInt()}m " +
                "provider=${best?.provider} kicked=$kicked"
        )
        return DeviceLocation.payload(
            fix = best,
            nowMs = nowMs,
            freshFixRequested = kicked,
            permissionGranted = granted,
            locationEnabled = locationEnabled
        )
    }

    /** Throttled single-shot fix on each enabled provider. */
    private fun kickSingleFix(
        lm: LocationManager,
        providers: List<String>
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKickElapsedMs < KICK_THROTTLE_MS) return false
        lastKickElapsedMs = now
        var kicked = false
        for (provider in providers) {
            try {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(
                    provider, listener, Looper.getMainLooper()
                )
                kicked = true
            } catch (e: SecurityException) {
                // Permission revoked; payload already says so.
            } catch (e: IllegalArgumentException) {
                // Provider vanished; skip it.
            }
        }
        return kicked
    }

    private fun Location.toFix(): DeviceLocation.Fix =
        DeviceLocation.Fix(
            latitude = latitude,
            longitude = longitude,
            accuracyM = if (hasAccuracy()) accuracy else null,
            altitudeM = if (hasAltitude()) altitude else null,
            speedMps = if (hasSpeed()) speed else null,
            bearingDeg = if (hasBearing()) bearing else null,
            provider = provider,
            timeMs = time
        )

    companion object {
        private val PROVIDERS = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        )
        /** Kick a fresh fix when the best one is older than this. */
        private const val STALE_AFTER_S = 30L
        /** At most one single-shot round per this interval. */
        private const val KICK_THROTTLE_MS = 20_000L
    }
}
