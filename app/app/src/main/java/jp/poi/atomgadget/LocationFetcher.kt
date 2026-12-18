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
 * Lifecycle (record 83 #7): stopped until [start], and
 * [stop] is terminal until the next [start] — a queued
 * device.location invoke or location callback landing
 * after stop() must not register a fresh single-shot fix
 * on a dead service.
 *
 * Logs carry accuracy and age only, never coordinates.
 */
class LocationFetcher(
    private val appContext: Context,
    private val log: (String) -> Unit
) {
    // Written under pendingLock in start()/stop(), read
    // lock-free in current()/callbacks.
    @Volatile private var stopped = true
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
    //
    // Record 83 #20: every state transition (kick,
    // timeout, callback, stop) runs under pendingLock,
    // and each kick bumps kickGeneration. The throttle
    // (20 s) is shorter than the timeout (45 s), so a
    // second kick can land while the first round is
    // still pending: the generation check makes the old
    // round's timeout a no-op even if it was already
    // dequeued and waiting on the lock when the new
    // round registered, and removeUpdates runs under
    // the lock so a timeout/stop can never unregister
    // a newer round that slipped in after it.
    private val pendingLock = Any()
    private val pendingProviders = mutableSetOf<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    // Guarded by pendingLock.
    private var kickGeneration = 0
    private var activeTimeout: Runnable? = null

    /** Timeout for one kick round; stale rounds no-op. */
    private fun kickTimeout(generation: Int) = Runnable {
        val dropped = synchronized(pendingLock) {
            if (stopped || generation != kickGeneration) {
                // stop() already removed updates, or a
                // newer kick superseded this round: must
                // not log or touch LocationManager.
                0
            } else {
                val n = pendingProviders.size
                pendingProviders.clear()
                activeTimeout = null
                if (n > 0) removeUpdatesQuietly()
                n
            }
        }
        if (dropped > 0) {
            log("location: single-shot fix timed out, removed $dropped provider(s)")
        }
    }

    /** Cancel the posted timeout; caller holds pendingLock. */
    private fun cancelTimeoutLocked() {
        activeTimeout?.let { mainHandler.removeCallbacks(it) }
        activeTimeout = null
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val fix = location.toFix()
            synchronized(pendingLock) {
                // Queued callback after stop(): ignore it
                // whole, cache included (record 83 #7).
                if (stopped) return
                // Keep the better fix (record 83 #20): a
                // coarse Network fix landing after a
                // precise GPS one must not degrade the
                // cache. bestFix scores age + accuracy.
                cachedFix = DeviceLocation.bestFix(
                    listOfNotNull(cachedFix, fix),
                    System.currentTimeMillis()
                )
                pendingProviders.remove(location.provider)
                if (pendingProviders.isEmpty()) {
                    cancelTimeoutLocked()
                }
            }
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
        if (!stopped && lm != null && granted && locationEnabled &&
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

    /** Service start: clear the stopped guard. */
    fun start() {
        synchronized(pendingLock) { stopped = false }
    }

    /** Throttled single-shot fix on each enabled provider. */
    private fun kickSingleFix(
        lm: LocationManager,
        providers: List<String>
    ): Boolean {
        var kicked = false
        // Stopped check, throttle, registration and pending
        // bookkeeping are one atomic step against stop()
        // (record 83 #7): a kick that passed the check
        // before stop() cannot register after stop() has
        // removed updates, and vice versa. The listener
        // callback only waits on this lock briefly.
        synchronized(pendingLock) {
            if (stopped) return false
            val now = SystemClock.elapsedRealtime()
            val last = lastKickElapsedMs
            if (last != null &&
                now - last < KICK_THROTTLE_MS
            ) return false
            lastKickElapsedMs = now
            // Supersede the previous round before
            // registering (record 83 #20): bumping the
            // generation and cancelling its timeout here,
            // under the lock, means an old timeout that
            // fires mid-registration can no longer cancel
            // this round.
            val generation = ++kickGeneration
            cancelTimeoutLocked()
            for (provider in providers) {
                // Pending bookkeeping BEFORE the request:
                // an instant cached Network callback must
                // find (and remove) its entry, not leave a
                // stale one behind for a false timeout.
                // The callback waits on pendingLock, so it
                // also sees the timeout posted below.
                pendingProviders.add(provider)
                try {
                    @Suppress("DEPRECATION")
                    lm.requestSingleUpdate(
                        provider, listener, Looper.getMainLooper()
                    )
                    kicked = true
                } catch (e: SecurityException) {
                    // Permission revoked; payload already says so.
                    pendingProviders.remove(provider)
                } catch (e: IllegalArgumentException) {
                    // Provider vanished; skip it.
                    pendingProviders.remove(provider)
                }
            }
            if (pendingProviders.isNotEmpty()) {
                // Also when this round registered nothing
                // new but an older round is still pending:
                // its timeout was just superseded, so post
                // a fresh one for the same generation.
                val timeout = kickTimeout(generation)
                activeTimeout = timeout
                mainHandler.postDelayed(timeout, KICK_TIMEOUT_MS)
            } else if (!kicked) {
                // Nothing pending and nothing registered:
                // drop any listener registration a failed
                // re-kick may have left behind.
                removeUpdatesQuietly()
            }
        }
        return kicked
    }

    /**
     * Remove any pending single-shot fix (service stop)
     * and suppress every later kick/callback until
     * [start] (record 83 #7).
     */
    fun stop() {
        // removeUpdates under the lock too (record 83
        // #20): outside it, a start()+kick landing
        // between the clear and the removal would have
        // its fresh registration unregistered by this
        // stop. The generation bump also neutralizes a
        // timeout already dequeued and waiting.
        synchronized(pendingLock) {
            stopped = true
            kickGeneration++
            pendingProviders.clear()
            cancelTimeoutLocked()
            removeUpdatesQuietly()
        }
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
