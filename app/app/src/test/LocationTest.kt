package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

private fun fix(
    provider: String, ageS: Long, accuracyM: Float?, nowMs: Long
) = DeviceLocation.Fix(
    latitude = 35.0, longitude = 139.0, accuracyM = accuracyM,
    altitudeM = null, speedMps = null, bearingDeg = null,
    provider = provider, timeMs = nowMs - ageS * 1000L
)

fun main() {
    val now = 1_800_000_000_000L

    // commands_v2 spec: no parameters.
    val spec = DeviceLocation.spec()
    check("command name", DeviceLocation.COMMAND == "device.location")
    check("spec description",
        (spec["description"] as? String)?.isNotEmpty() == true)
    check("spec required empty",
        (spec["required"] as? Map<*, *>)?.isEmpty() == true)
    check("spec optional empty",
        (spec["optional"] as? Map<*, *>)?.isEmpty() == true)

    // Best-fix choice: age dominates, accuracy breaks near-ties.
    check("best of none", DeviceLocation.bestFix(emptyList(), now) == null)
    val freshCoarse = fix("network", 0, 500f, now)
    val minutePrecise = fix("gps", 60, 10f, now)
    check("minute precise beats fresh coarse",
        DeviceLocation.bestFix(listOf(freshCoarse, minutePrecise), now)
            == minutePrecise)
    val freshPrecise = fix("gps", 5, 10f, now)
    val oldPrecise = fix("gps", 600, 5f, now)
    check("fresh beats old precise",
        DeviceLocation.bestFix(listOf(oldPrecise, freshPrecise), now)
            == freshPrecise)
    val noAccuracy = fix("passive", 0, null, now)
    check("missing accuracy penalized",
        DeviceLocation.bestFix(listOf(noAccuracy, minutePrecise), now)
            == minutePrecise)

    // Payload with a fix: coordinates, accuracy, age, flags.
    val full = DeviceLocation.Fix(
        latitude = 35.68, longitude = 139.76, accuracyM = 12f,
        altitudeM = 40.0, speedMps = 1.5f, bearingDeg = 90f,
        provider = "gps", timeMs = now - 45_000L
    )
    val p = DeviceLocation.payload(full, now, true, true, true)
    check("payload ok", p["ok"] == true)
    check("payload latitude", p["latitude"] == 35.68)
    check("payload longitude", p["longitude"] == 139.76)
    check("payload accuracy", p["accuracy_m"] == 12.0)
    check("payload age", p["age_s"] == 45L)
    check("payload fix time", p["fix_time_ms"] == now - 45_000L)
    check("payload provider", p["provider"] == "gps")
    check("payload altitude", p["altitude_m"] == 40.0)
    check("payload fresh requested", p["fresh_fix_requested"] == true)
    check("payload permission", p["permission"] == "granted")

    // Optional fields omitted when absent.
    val bare = DeviceLocation.payload(
        fix("network", 3, null, now), now, false, true, true
    )
    check("bare ok", bare["ok"] == true)
    check("bare no accuracy", "accuracy_m" !in bare)
    check("bare no altitude", "altitude_m" !in bare)
    check("bare age", bare["age_s"] == 3L)

    // Future fix time (clock skew) clamps age to zero.
    val future = DeviceLocation.payload(
        fix("gps", -30, 10f, now), now, false, true, true
    )
    check("future age clamped", future["age_s"] == 0L)

    // Error payloads.
    val denied = DeviceLocation.payload(null, now, false, false, true)
    check("denied ok false", denied["ok"] == false)
    check("denied error", denied["error"] == "permission_denied")
    check("denied no coordinates", "latitude" !in denied)
    val noFix = DeviceLocation.payload(null, now, true, true, true)
    check("no fix error", noFix["error"] == "no_fix_yet")
    check("no fix kicked", noFix["fresh_fix_requested"] == true)
    val disabled = DeviceLocation.payload(null, now, false, true, false)
    check("disabled error", disabled["error"] == "location_disabled")
    check("disabled flag", disabled["location_enabled"] == false)

    println("location checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
