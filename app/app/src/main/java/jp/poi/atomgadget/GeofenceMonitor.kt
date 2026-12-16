package jp.poi.atomgadget

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper

/**
 * Android side of the geofence reminder (0.18.12, record
 * 71; invoke registration 0.18.17, record 77). Subscribes to gps/network only while at least one
 * reminder is enabled (plan: no enabled area, no tracking
 * — battery), at a distance-dependent cadence (far
 * 60 s/100 m, near 15 s/25 m, re-subscribing when the
 * band changes). Each fix is judged by the pure-JVM
 * [Geofence.evaluate]; state changes are persisted through
 * the callbacks so a service restart / reboot resumes
 * with the inside/fired state intact.
 *
 * Runs in the foreground service (GadgetRuntime), so it
 * keeps working screen-off; how much Android 9 / Doze
 * throttles the subscription there is the experiment's
 * open question (plan: addProximityAlert is the fallback
 * if the delay is too large).
 *
 * Logs carry distance band / accuracy / decision only,
 * never coordinates or the area name.
 */
class GeofenceMonitor(
    private val appContext: Context,
    private val log: (String) -> Unit,
    private val loadEntries: () -> List<Geofence.Entry>,
    private val saveEntries: (List<Geofence.Entry>) -> Unit,
    /**
     * Send the canned text for a fired entry. Returns true
     * when accepted (sent or queued); false (refused, e.g.
     * Wi-Fi down) re-arms the entry so a later fix retries.
     */
    private val onFire: (Geofence.Entry) -> Boolean
) {
    private var subscribed = false
    private var subscribedNear: Boolean? = null
    private var nearestDistanceM: Double? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onFix(location)
        }

        override fun onStatusChanged(
            provider: String, status: Int, extras: Bundle?
        ) = Unit

        override fun onProviderEnabled(provider: String) {
            // A provider coming back (location toggled on)
            // should join the subscription.
            refresh()
        }

        override fun onProviderDisabled(provider: String) = Unit
    }

    private fun permissionGranted(): Boolean =
        appContext.checkSelfPermission(
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private fun locationManager(): LocationManager? =
        appContext.getSystemService(
            Context.LOCATION_SERVICE
        ) as? LocationManager

    /**
     * Reconcile the subscription with the registry: call on
     * service start and after every registration edit.
     * Idempotent; safe with no permission / no providers
     * (logs once per call, stays unsubscribed).
     */
    @Synchronized
    fun refresh() {
        val enabled = loadEntries().count { it.enabled }
        if (enabled == 0) {
            unsubscribe("no enabled reminders")
            return
        }
        if (!permissionGranted()) {
            log("geofence: location permission missing; not monitoring")
            unsubscribe("permission missing")
            return
        }
        val lm = locationManager()
        if (lm == null) {
            log("geofence: no LocationManager; not monitoring")
            return
        }
        subscribe(lm, enabled)
    }

    /**
     * Serialized registry update for invoke registration
     * (geofence.set/cancel): [transform] runs under the
     * same lock as fix evaluation, so a fix cannot load
     * the old registry and overwrite a just-registered
     * entry when it persists state. Saves and reconciles
     * the subscription before returning the transform's
     * result.
     */
    @Synchronized
    fun <T> updateEntries(
        transform: (List<Geofence.Entry>) ->
            Pair<List<Geofence.Entry>, T>
    ): T {
        val (updated, result) = transform(loadEntries())
        saveEntries(updated)
        refresh()
        return result
    }

    /** Service stop: drop the subscription at once. */
    @Synchronized
    fun stop() {
        unsubscribe("service stop")
        nearestDistanceM = null
    }

    private fun subscribe(lm: LocationManager, enabled: Int) {
        val near = nearestDistanceM?.let {
            it <= Geofence.NEAR_DISTANCE_M
        } ?: false
        if (subscribed && subscribedNear == near) return
        // Re-subscribe on band change: remove first so the
        // old cadence cannot linger alongside the new one.
        removeUpdatesQuietly(lm)
        val (minTimeMs, minDistanceM) =
            Geofence.cadence(nearestDistanceM)
        var any = false
        for (provider in PROVIDERS) {
            try {
                if (!lm.isProviderEnabled(provider)) continue
                lm.requestLocationUpdates(
                    provider, minTimeMs, minDistanceM,
                    listener, Looper.getMainLooper()
                )
                any = true
            } catch (e: SecurityException) {
                log("geofence: subscribe denied provider=$provider")
            } catch (e: IllegalArgumentException) {
                // Provider does not exist on this device.
            }
        }
        subscribed = any
        subscribedNear = if (any) near else null
        log(
            "geofence: monitoring enabled=$enabled " +
                "cadence=${minTimeMs / 1000}s/${minDistanceM.toInt()}m " +
                "subscribed=$any"
        )
    }

    private fun unsubscribe(reason: String) {
        if (!subscribed) return
        locationManager()?.let { removeUpdatesQuietly(it) }
        subscribed = false
        subscribedNear = null
        log("geofence: monitoring stopped ($reason)")
    }

    private fun removeUpdatesQuietly(lm: LocationManager) {
        try {
            lm.removeUpdates(listener)
        } catch (e: Exception) {
            // Best effort; refresh/stop already ran.
        }
    }

    /**
     * One fix: judge every enabled entry, persist any state
     * change, fire (send) on confirmed entry. Main-looper
     * callback; evaluation is trivial and the send goes
     * through the runtime's thread-safe send queue.
     */
    @Synchronized
    private fun onFix(location: Location) {
        val entries = loadEntries()
        val enabled = entries.filter { it.enabled }
        if (enabled.isEmpty()) {
            unsubscribe("no enabled reminders")
            return
        }
        val accuracy = if (location.hasAccuracy()) {
            location.accuracy.toDouble()
        } else {
            null
        }
        var nearest: Double? = null
        var worst = Geofence.Decision.NONE
        var updated = entries
        var changed = false
        for (entry in enabled) {
            val distance = Geofence.distanceM(
                location.latitude, location.longitude,
                entry.latitude, entry.longitude
            )
            if (nearest == null || distance < nearest) {
                nearest = distance
            }
            val outcome = Geofence.evaluate(entry, distance, accuracy)
            var next = outcome.entry
            if (outcome.decision == Geofence.Decision.FIRE) {
                val accepted = try {
                    onFire(entry)
                } catch (e: Exception) {
                    log("geofence: fire send failed: ${e.javaClass.simpleName}")
                    false
                }
                if (!accepted) {
                    // Refused (Wi-Fi down / queue full): stay
                    // armed so the next fixes retry instead
                    // of losing a once-only reminder.
                    next = Geofence.rearmAfterRefused(entry)
                }
            }
            if (next != entry) {
                updated = Geofence.upsert(updated, next)
                changed = true
            }
            if (outcome.decision.ordinal > worst.ordinal) {
                worst = outcome.decision
            }
        }
        if (changed) saveEntries(updated)
        nearestDistanceM = nearest
        log(
            Geofence.fixLogLine(
                location.provider, nearest, accuracy,
                enabled.size, worst
            )
        )
        // Cadence follows distance; also stops the
        // subscription when the last once-only fired.
        refresh()
    }

    companion object {
        private val PROVIDERS = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        )
    }
}
