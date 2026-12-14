package jp.poi.atomgadget

/**
 * device.location (0.16.0): Muse asks where the Atom is via
 * link.invoke. The invoke handler runs synchronously on the
 * control-stream read loop, so it must never block on a GPS
 * fix: it answers immediately with the last known location
 * plus its accuracy and age, and kicks a single-shot fix in
 * the background to refresh the cache for the next call
 * (LocationFetcher). Freshness is explicit so Muse can judge
 * whether the fix is good enough or ask again shortly.
 *
 * This file is pure JVM (spec, payload shape, best-fix choice)
 * so it is unit-tested without Android (test-location.sh).
 * Coordinates are returned to Muse over the session but never
 * written to the device log (accuracy and age only).
 */
object DeviceLocation {
    const val COMMAND = "device.location"

    /** One location fix, provider-agnostic. */
    data class Fix(
        val latitude: Double,
        val longitude: Double,
        val accuracyM: Float?,
        val altitudeM: Double?,
        val speedMps: Float?,
        val bearingDeg: Float?,
        val provider: String?,
        val timeMs: Long
    ) {
        fun ageSeconds(nowMs: Long): Long =
            maxOf(0L, (nowMs - timeMs) / 1000L)
    }

    /** commands_v2 declaration. No parameters. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Last known location of this device (latitude, " +
            "longitude, accuracy in meters, fix age in seconds). " +
            "Returns immediately; a fresh single-shot fix is " +
            "started in the background, so calling again after " +
            "a short wait may return a newer, more accurate fix.",
        "required" to emptyMap<String, Any?>(),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    /**
     * Picks the most useful fix: age dominates, accuracy breaks
     * near-ties. Score is age in seconds plus accuracy/5, so a
     * 10 m fix 60 s old beats a 500 m fix from just now, but a
     * fresh fix beats a minutes-old precise one.
     */
    fun bestFix(candidates: List<Fix>, nowMs: Long): Fix? =
        candidates.minByOrNull { fix ->
            fix.ageSeconds(nowMs).toDouble() +
                (fix.accuracyM?.toDouble() ?: 1000.0) / 5.0
        }

    /** link.result payload for a device.location invoke. */
    fun payload(
        fix: Fix?,
        nowMs: Long,
        freshFixRequested: Boolean,
        permissionGranted: Boolean,
        locationEnabled: Boolean
    ): Map<String, Any?> {
        if (!permissionGranted) {
            return linkedMapOf(
                "ok" to false,
                "error" to "permission_denied",
                "permission" to "denied",
                "location_enabled" to locationEnabled,
                "fresh_fix_requested" to false
            )
        }
        if (fix == null) {
            return linkedMapOf(
                "ok" to false,
                "error" to if (locationEnabled) {
                    "no_fix_yet"
                } else {
                    "location_disabled"
                },
                "permission" to "granted",
                "location_enabled" to locationEnabled,
                "fresh_fix_requested" to freshFixRequested
            )
        }
        val out = linkedMapOf<String, Any?>(
            "ok" to true,
            "latitude" to fix.latitude,
            "longitude" to fix.longitude,
            "fix_time_ms" to fix.timeMs,
            "age_s" to fix.ageSeconds(nowMs),
            "permission" to "granted",
            "location_enabled" to locationEnabled,
            "fresh_fix_requested" to freshFixRequested
        )
        fix.accuracyM?.let { out["accuracy_m"] = it.toDouble() }
        fix.altitudeM?.let { out["altitude_m"] = it }
        fix.speedMps?.let { out["speed_mps"] = it.toDouble() }
        fix.bearingDeg?.let { out["bearing_deg"] = it.toDouble() }
        fix.provider?.let { out["provider"] = it }
        return out
    }
}
