package jp.poi.atomgadget

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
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
    // Null until the first kick: 0L would throttle the
    // first call within 20 s of boot (elapsedRealtime is
    // small then), 0.16.1 review low.
    @Volatile private var lastKickElapsedMs: Long? = null

    // Pending single-shot registrations (0.16.1 review
    // #3): requestSingleUpdate has no timeout of its own,
    // so indoors the GPS request (and the listener
    // reference) could live indefinitely. A main-looper
    // timeout removes whatever is still pending; stop()
    // removes immediately.
    private val pendingLock = Any()
    private val pendingProviders = mutableSetOf<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val kickTimeout = Runnable {
        val dropped = synchronized(pendingLock) {
            val n = pendingProviders.size
            pendingProviders.clear()
            n
        }
        if (dropped > 0) {
            removeUpdatesQuietly()
            log("location: single-shot fix timed out, removed $dropped provider(s)")
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val fix = location.toFix()
            cachedFix = fix
            val done = synchronized(pendingLock) {
                pendingProviders.remove(location.provider)
                pendingProviders.isEmpty()
            }
            if (done) mainHandler.removeCallbacks(kickTimeout)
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
        // isProviderEnabled needs no permission, so report
        // the real system setting even when permission is
        // denied (0.16.1 review low); only reads/kicks are
        // permission-gated below.
        val enabledProviders = if (lm == null) {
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
        val last = lastKickElapsedMs
        if (last != null && now - last < KICK_THROTTLE_MS) return false
        lastKickElapsedMs = now
        var kicked = false
        for (provider in providers) {
            try {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(
                    provider, listener, Looper.getMainLooper()
                )
                synchronized(pendingLock) {
                    pendingProviders.add(provider)
                }
                kicked = true
            } catch (e: SecurityException) {
                // Permission revoked; payload already says so.
            } catch (e: IllegalArgumentException) {
                // Provider vanished; skip it.
            }
        }
        if (kicked) {
            mainHandler.removeCallbacks(kickTimeout)
            mainHandler.postDelayed(kickTimeout, KICK_TIMEOUT_MS)
        }
        return kicked
    }

    /** Remove any pending single-shot fix (service stop). */
    fun stop() {
        mainHandler.removeCallbacks(kickTimeout)
        synchronized(pendingLock) { pendingProviders.clear() }
        removeUpdatesQuietly()
    }

    private fun removeUpdatesQuietly() {
        try {
            val lm = appContext.getSystemService(
                Context.LOCATION_SERVICE
            ) as? LocationManager
            lm?.removeUpdates(listener)
        } catch (e: Exception) {
            // Best effort; the timeout/stop already ran.
        }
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
        /** Give up a single-shot round after this (review #3). */
        private const val KICK_TIMEOUT_MS = 45_000L
    }
}
