package jp.poi.atomgadget

import kotlin.system.exitProcess

/**
 * AEC probe JVM tests: the pure formatting in AecProbe.kt.
 * Whether the effect exists / works is judged on device
 * (record 120).
 */
private var checks = 0
private var failures = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

fun main() {
    val all = AecProbe.Availability(true, true, true)
    check("avail log: all",
        AecProbe.availabilityLog(all) ==
            "aec: available aec=true ns=true agc=true")
    val none = AecProbe.Availability(false, false, false)
    check("avail log: none",
        AecProbe.availabilityLog(none) ==
            "aec: available aec=false ns=false agc=false")
    val mixed = AecProbe.Availability(true, false, true)
    check("avail log: mixed",
        AecProbe.availabilityLog(mixed) ==
            "aec: available aec=true ns=false agc=true")
    check("summary: all",
        AecProbe.availabilitySummary(all) ==
            "AEC 可 / NS 可 / AGC 可")
    check("summary: mixed",
        AecProbe.availabilitySummary(mixed) ==
            "AEC 可 / NS 不可 / AGC 可")
    check("summary: none",
        AecProbe.availabilitySummary(none) ==
            "AEC 不可 / NS 不可 / AGC 不可")

    check("create log: ok",
        AecProbe.createLog(
            true, true, true,
            "Acoustic Echo Canceler", "The Android Open Source Project",
            null
        ) == "aec: create ok enabledSet=true enabled=true " +
            "name=Acoustic Echo Canceler " +
            "implementor=The Android Open Source Project")
    check("create log: enabled read-back false",
        AecProbe.createLog(true, false, false, "AEC", "MTK", null)
            .contains("enabledSet=false enabled=false"))
    check("create log: null descriptor",
        AecProbe.createLog(true, true, true, null, null, null)
            .endsWith("name=- implementor=-"))
    check("create log: failed with error",
        AecProbe.createLog(false, null, null, null, null, "returned null") ==
            "aec: create failed (returned null)")
    check("create log: failed without error",
        AecProbe.createLog(false, null, null, null, null, null) ==
            "aec: create failed")
    check("create log: failed empty error",
        AecProbe.createLog(false, null, null, null, null, "") ==
            "aec: create failed")

    check("sanitize: null", AecProbe.sanitize(null) == "-")
    check("sanitize: empty", AecProbe.sanitize("") == "-")
    check("sanitize: newline flattened",
        AecProbe.sanitize("AEC\nv2") == "AEC_v2")
    check("sanitize: non-ascii flattened",
        AecProbe.sanitize("エコー") == "___")
    check("sanitize: trimmed",
        AecProbe.sanitize("  AEC  ") == "AEC")
    check("sanitize: bounded",
        AecProbe.sanitize("x".repeat(100)).length == 64)

    println("checks=$checks failures=$failures")
    if (failures > 0) exitProcess(1)
}
