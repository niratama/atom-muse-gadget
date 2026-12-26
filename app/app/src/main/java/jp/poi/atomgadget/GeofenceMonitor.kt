package jp.poi.atomgadget

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock

/**
 * Android side of the geofence reminder (0.18.12, record
 * 71; invoke registration 0.18.17, record 77). Subscribes to gps/network only while at least one
 * reminder is enabled (plan: no enabled area, no tracking
 * — battery), at a distance-dependent cadence (far
 * 60 s/100 m, near 15 s/25 m, re-subscribing when the
 * band or the enabled-provider set changes). Each fix is
 * judged by the pure-JVM [Geofence.evaluate]; state
 * changes are persisted through the callbacks so a service
 * restart / reboot resumes with the inside/fired state
 * intact.
 *
 * Lifecycle (record 83 #7): stopped until [start], and
 * [stop] is terminal until the next [start] — queued
 * location/provider callbacks landing after stop() must
 * not re-subscribe on a dead service (Android 9 does not
 * purge already-queued main-looper messages on
 * removeUpdates). While an area is enabled, a
 * PROVIDERS_CHANGED receiver stays registered even with
 * no provider currently enabled, so turning location on
 * later starts monitoring; subscribing only to whatever
 * providers were on at registration time left it
 * permanently unmonitored, and a provider enabled later
 * never joined an existing subscription.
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
    private val onFire: (Geofence.Entry, Geofence.Transition) -> Boolean
) {
    // All mutable state below is guarded by this object's
    // monitor: every entry point is @Synchronized, and the
    // listener/receiver callbacks funnel into refresh() /
    // onFix(), which are too.
    private var stopped = true
    private var subscribed = false
    private var subscribedNear: Boolean? = null
    private var subscribedProviders: Set<String> = emptySet()
    private var providersReceiverRegistered = false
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

        override fun onProviderDisabled(provider: String) {
            // Keep subscribedProviders truthful so the
            // provider re-joining later is a set change.
            refresh()
        }
    }

    /**
     * Location toggled on/off system-wide. Registered
     * while any area is enabled, including when no
     * provider is currently enabled and there is no
     * subscription for onProviderEnabled to arrive on
     * (record 83 #7).
     */
    private val providersReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refresh()
        }
    }

    private fun permissionGranted(): Boolean =
        appContext.checkSelfPermission(
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private fun locationManager(): LocationManager? =
        appContext.getSystemService(
            Context.LOCATION_SERVICE
        ) as? LocationManager

    /** Service start: clear the stopped guard and reconcile. */
    @Synchronized
    fun start() {
        stopped = false
        refresh()
    }

    /**
     * Reconcile the subscription with the registry: call on
     * service start and after every registration edit.
     * Idempotent; safe with no permission / no providers
     * (logs once per call, stays unsubscribed, but keeps
     * the PROVIDERS_CHANGED receiver so a later location
     * toggle-on starts monitoring). No-op once stopped.
     */
    @Synchronized
    fun refresh() {
        if (stopped) return
        val enabled = loadEntries().count { it.enabled }
        if (enabled == 0) {
            // No enabled area: the remembered nearest
            // distance belongs to a registry that no
            // longer applies (record 83 low).
            nearestDistanceM = null
            unsubscribe("no enabled reminders")
            unregisterProvidersReceiver()
            return
        }
        registerProvidersReceiver()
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

    private fun registerProvidersReceiver() {
        if (providersReceiverRegistered) return
        try {
            appContext.registerReceiver(
                providersReceiver,
                IntentFilter(
                    LocationManager.PROVIDERS_CHANGED_ACTION
                )
            )
            providersReceiverRegistered = true
        } catch (e: Exception) {
            log(
                "geofence: providers receiver failed: " +
                    e.javaClass.simpleName
            )
        }
    }

    private fun unregisterProvidersReceiver() {
        if (!providersReceiverRegistered) return
        providersReceiverRegistered = false
        try {
            appContext.unregisterReceiver(providersReceiver)
        } catch (e: Exception) {
            // Already gone; stop/refresh already ran.
        }
    }

    /**
     * Serialized registry update for invoke registration
     * (geofence.set/cancel): [transform] runs under the
     * same lock as fix evaluation, so a fix cannot load
     * the old registry and overwrite a just-registered
     * entry when it persists state. Saves and reconciles
     * the subscription before returning the transform's
     * result. After [stop] the save still lands (the next
     * [start] picks it up) but refresh() is suppressed, so
     * a queued geofence.set cannot resurrect monitoring.
     */
    @Synchronized
    fun <T> updateEntries(
        transform: (List<Geofence.Entry>) ->
            Pair<List<Geofence.Entry>, T>
    ): T {
        val before = loadEntries()
        val (updated, result) = transform(before)
        if (updated != before) {
            // Registry edited (record 83 low): the
            // remembered nearest distance was measured
            // against the old areas — after deleting the
            // near area it kept the 15 s/25 m cadence
            // until the next fix even with only far
            // areas left. Unknown = far cadence until
            // the next fix re-measures.
            nearestDistanceM = null
        }
        saveEntries(updated)
        refresh()
        return result
    }

    /**
     * Service stop: drop the subscription at once and
     * suppress every later callback/refresh until [start]
     * (record 83 #7).
     */
    @Synchronized
    fun stop() {
        stopped = true
        unsubscribe("service stop")
        unregisterProvidersReceiver()
        nearestDistanceM = null
    }

    private fun subscribe(lm: LocationManager, enabled: Int) {
        // Hysteresis (record 83 low): the band the
        // current subscription runs at decides which
        // threshold applies, so fixes alternating around
        // 1 km no longer re-subscribe on every fix.
        val near = Geofence.cadenceNear(
            nearestDistanceM, subscribedNear
        )
        val enabledProviders = PROVIDERS.filter { provider ->
            try {
                lm.isProviderEnabled(provider)
            } catch (e: Exception) {
                // Provider does not exist on this device.
                false
            }
        }.toSet()
        // Re-subscribe when the cadence band OR the enabled
        // provider set changes (record 83 #7): a provider
        // enabled after subscribing (GPS toggled on while
        // network-only) must join, not be blocked by the
        // unchanged band.
        if (subscribed && subscribedNear == near &&
            subscribedProviders == enabledProviders
        ) return
        // Remove first so the old cadence/provider set
        // cannot linger alongside the new one.
        removeUpdatesQuietly(lm)
        val (minTimeMs, minDistanceM) =
            Geofence.cadence(nearestDistanceM, subscribedNear)
        val nowSubscribed = mutableSetOf<String>()
        for (provider in enabledProviders) {
            try {
                lm.requestLocationUpdates(
                    provider, minTimeMs, minDistanceM,
                    listener, Looper.getMainLooper()
                )
                nowSubscribed.add(provider)
            } catch (e: SecurityException) {
                log("geofence: subscribe denied provider=$provider")
            } catch (e: IllegalArgumentException) {
                // Provider vanished between check and request.
            }
        }
        subscribed = nowSubscribed.isNotEmpty()
        subscribedNear = if (subscribed) near else null
        subscribedProviders = nowSubscribed
        log(
            "geofence: monitoring enabled=$enabled " +
                "cadence=${minTimeMs / 1000}s/${minDistanceM.toInt()}m " +
                "subscribed=$subscribed " +
                "providers=${nowSubscribed.sorted()}"
        )
    }

    private fun unsubscribe(reason: String) {
        if (!subscribed) return
        locationManager()?.let { removeUpdatesQuietly(it) }
        subscribed = false
        subscribedNear = null
        subscribedProviders = emptySet()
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
        // Queued callback landing after stop(): judging it
        // would end in refresh() re-subscribing GPS/network
        // on a dead service (record 83 #7).
        if (stopped) return
        // Stale cache fix (record 83 #8): a position taken
        // minutes ago must not fire, reset a candidate run,
        // or exit. elapsedRealtimeNanos is monotonic, so
        // wall-clock changes cannot fake freshness; 0 means
        // the provider did not stamp it — judge normally.
        val fixElapsedNs = location.elapsedRealtimeNanos
        if (fixElapsedNs > 0) {
            val ageMs = (SystemClock.elapsedRealtimeNanos() -
                fixElapsedNs) / 1_000_000L
            if (Geofence.isStaleFix(ageMs)) {
                log(
                    "geofence: stale fix ignored " +
                        "provider=${location.provider} " +
                        "age=${ageMs / 1000}s"
                )
                refresh()
                return
            }
        }
        val entries = loadEntries()
        val enabled = entries.filter { it.enabled }
        if (enabled.isEmpty()) {
            // Via refresh(): also drops the providers
            // receiver, not just the subscription.
            refresh()
            return
        }
        val accuracy = if (location.hasAccuracy()) {
            location.accuracy.toDouble()
        } else {
            null
        }
        // Coarse fix (record 83 #8): evaluate() ignores it
        // for entry/candidate judgement (certain-exit
        // aside); its distance is likewise too ambiguous
        // to move the cadence band.
        val coarse = Geofence.isCoarseFix(accuracy)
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
                    onFire(entry, outcome.fired ?: Geofence.Transition.ENTER)
                } catch (e: Exception) {
                    log("geofence: fire send failed: ${e.javaClass.simpleName}")
                    false
                }
                if (!accepted) {
                    // Refused (Wi-Fi down / queue full): stay
                    // armed so the next fixes retry instead
                    // of losing a once-only reminder.
                    next = Geofence.rearmAfterRefused(entry, outcome.fired)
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
        if (!coarse) nearestDistanceM = nearest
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
