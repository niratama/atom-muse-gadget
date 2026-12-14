package jp.poi.atomgadget

import kotlin.system.exitProcess

/**
 * W4 JVM tests: the pure decision logic in Resilience.kt
 * (W4Policy) — boot auto-start gate, adapter-state recovery,
 * capture abort targeting, Wi-Fi network-follow actions, and the
 * PTT-seen-since-boot indicator. Android side effects are in
 * GadgetRuntime / BootReceiver and are judged on device.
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

private fun bootTests() {
    check("boot: set up starts",
        W4Policy.shouldAutoStartOnBoot(paired = true, accessTokenPresent = true))
    check("boot: never paired stays quiet",
        !W4Policy.shouldAutoStartOnBoot(paired = false, accessTokenPresent = false))
    check("boot: paired flag without token stays quiet",
        !W4Policy.shouldAutoStartOnBoot(paired = true, accessTokenPresent = false))
    check("boot: token without paired flag stays quiet",
        !W4Policy.shouldAutoStartOnBoot(paired = false, accessTokenPresent = true))
}

private fun adapterTests() {
    val off = W4Policy.BT_STATE_OFF
    val on = W4Policy.BT_STATE_ON
    // The 2026-12-13 incident shape: running, adapter goes off,
    // then on — teardown, then re-open.
    check("adapter: OFF while running tears down",
        W4Policy.adapterAction(off, bleRunning = true, adapterWasOff = false) ==
            W4Policy.AdapterAction.TEARDOWN)
    check("adapter: ON after OFF re-opens",
        W4Policy.adapterAction(on, bleRunning = false, adapterWasOff = true) ==
            W4Policy.AdapterAction.REOPEN)
    // ON with stale objects still looking live (OFF missed):
    // adapterWasOff forces the re-open instead of a duplicate
    // dismissal.
    check("adapter: ON after OFF re-opens even if stale state looks live",
        W4Policy.adapterAction(on, bleRunning = true, adapterWasOff = true) ==
            W4Policy.AdapterAction.REOPEN)
    // Boot / service start with Bluetooth off, then enabled:
    // nothing running, ON re-opens.
    check("adapter: ON with nothing running re-opens",
        W4Policy.adapterAction(on, bleRunning = false, adapterWasOff = false) ==
            W4Policy.AdapterAction.REOPEN)
    // Duplicate ON while healthy: leave the frozen run alone.
    check("adapter: duplicate ON while running is a no-op",
        W4Policy.adapterAction(on, bleRunning = true, adapterWasOff = false) ==
            W4Policy.AdapterAction.NONE)
    // Repeated OFF after teardown: nothing left to tear down.
    check("adapter: repeated OFF is a no-op",
        W4Policy.adapterAction(off, bleRunning = false, adapterWasOff = true) ==
            W4Policy.AdapterAction.NONE)
    // First OFF seen while nothing was running (e.g. toggled
    // before the service started BLE): still record the teardown
    // so the following ON is handled as a recovery.
    check("adapter: first OFF tears down even if idle",
        W4Policy.adapterAction(off, bleRunning = false, adapterWasOff = false) ==
            W4Policy.AdapterAction.TEARDOWN)
    // Transitional states never drive action.
    check("adapter: TURNING_ON is log-only",
        W4Policy.adapterAction(
            W4Policy.BT_STATE_TURNING_ON, bleRunning = false, adapterWasOff = true
        ) == W4Policy.AdapterAction.NONE)
    check("adapter: TURNING_OFF is log-only",
        W4Policy.adapterAction(
            W4Policy.BT_STATE_TURNING_OFF, bleRunning = true, adapterWasOff = false
        ) == W4Policy.AdapterAction.NONE)
    check("adapter: unknown state is log-only",
        W4Policy.adapterAction(99, bleRunning = true, adapterWasOff = false) ==
            W4Policy.AdapterAction.NONE)
}

private fun captureAbortTests() {
    check("abort: same connection aborts",
        W4Policy.captureAbortNeeded("AA:BB", "AA:BB"))
    check("abort: other connection does not abort this capture",
        !W4Policy.captureAbortNeeded("AA:BB", "CC:DD"))
    check("abort: no capture running",
        !W4Policy.captureAbortNeeded(null, "AA:BB"))
}

private fun networkTests() {
    // Wi-Fi returns while the supervisor backs off: wake it.
    check("net: available + backing off wakes",
        W4Policy.networkAction(
            available = true, setUp = true,
            supervisorRunning = true, sessionUp = false
        ) == W4Policy.NetworkAction.WAKE)
    // Wi-Fi returns after the supervisor gave up: restart it.
    check("net: available + supervisor stopped starts",
        W4Policy.networkAction(
            available = true, setUp = true,
            supervisorRunning = false, sessionUp = false
        ) == W4Policy.NetworkAction.START)
    // A live session is not disturbed (roam overlap, duplicate
    // onAvailable at registration).
    check("net: available + session up is a no-op",
        W4Policy.networkAction(
            available = true, setUp = true,
            supervisorRunning = true, sessionUp = true
        ) == W4Policy.NetworkAction.NONE)
    // Not set up: no session to follow with.
    check("net: available + not set up is a no-op",
        W4Policy.networkAction(
            available = true, setUp = false,
            supervisorRunning = false, sessionUp = false
        ) == W4Policy.NetworkAction.NONE)
    // Last Wi-Fi network lost: mark down at once, whatever the
    // supervisor state.
    check("net: lost marks down",
        W4Policy.networkAction(
            available = false, setUp = true,
            supervisorRunning = true, sessionUp = true
        ) == W4Policy.NetworkAction.MARK_DOWN)
    check("net: lost marks down even when already down",
        W4Policy.networkAction(
            available = false, setUp = true,
            supervisorRunning = true, sessionUp = false
        ) == W4Policy.NetworkAction.MARK_DOWN)
}

private fun pttTests() {
    // Seen earlier this boot: last elapsed within [1, now].
    check("ptt: seen this boot",
        W4Policy.pttSeenThisBoot(lastPttElapsedMs = 60_000, nowElapsedMs = 120_000))
    check("ptt: seen just now",
        W4Policy.pttSeenThisBoot(lastPttElapsedMs = 120_000, nowElapsedMs = 120_000))
    // Never seen: absent (0).
    check("ptt: never seen",
        !W4Policy.pttSeenThisBoot(lastPttElapsedMs = 0, nowElapsedMs = 120_000))
    // Seen last boot: the persisted elapsed exceeds this boot's
    // elapsed clock after a reboot.
    check("ptt: previous boot value is not this boot",
        !W4Policy.pttSeenThisBoot(lastPttElapsedMs = 86_400_000, nowElapsedMs = 120_000))
    // Warning only when set up and unseen since boot.
    check("ptt: warning when set up and unseen",
        W4Policy.pttWarning(setUp = true, lastPttElapsedMs = 0, nowElapsedMs = 120_000))
    check("ptt: no warning once seen",
        !W4Policy.pttWarning(setUp = true, lastPttElapsedMs = 60_000, nowElapsedMs = 120_000))
    check("ptt: no warning before setup",
        !W4Policy.pttWarning(setUp = false, lastPttElapsedMs = 0, nowElapsedMs = 120_000))
    check("ptt: warning after reboot until first press",
        W4Policy.pttWarning(
            setUp = true, lastPttElapsedMs = 86_400_000, nowElapsedMs = 120_000
        ))
}

private fun tokenKeyTests() {
    // The wifi_* pair must be exactly the keys the Wi-Fi config
    // lookup and refresh store use, so provision/forget clearing
    // cannot drift from them.
    check("tokens: wifi pair keys",
        W4Policy.WIFI_TOKEN_KEYS ==
            listOf("wifi_access_token", "wifi_refresh_token"))
}

private fun reviewFixTests() {
    // BOOT_COUNT-strict PTT check (review, low): previous boot's
    // small elapsed must not read as seen after a long uptime.
    check("ptt bootcount: same boot seen",
        W4Policy.pttSeenThisBoot(60_000, 3_600_000, lastBootCount = 5, nowBootCount = 5))
    check("ptt bootcount: previous boot not seen despite uptime",
        !W4Policy.pttSeenThisBoot(60_000, 3_600_000, lastBootCount = 4, nowBootCount = 5))
    check("ptt bootcount: unknown counts fall back to elapsed",
        W4Policy.pttSeenThisBoot(60_000, 120_000, lastBootCount = -1, nowBootCount = -1))
    check("ptt bootcount: warning after reboot",
        W4Policy.pttWarning(true, 60_000, 3_600_000, lastBootCount = 4, nowBootCount = 5))

    // Refresh failure classification (review #4).
    check("refresh: 401 is auth", WifiSessionPolicy.refreshFailureIsAuth(401))
    check("refresh: 403 is auth", WifiSessionPolicy.refreshFailureIsAuth(403))
    check("refresh: 500 is transient", !WifiSessionPolicy.refreshFailureIsAuth(500))
    check("refresh: transport failure is transient",
        !WifiSessionPolicy.refreshFailureIsAuth(null))
    check("refresh: 200 is not auth failure",
        !WifiSessionPolicy.refreshFailureIsAuth(200))

    // wifi_scan shaping: dummy first, dedupe strongest, sort,
    // hidden/label collision dropped, secure from capabilities.
    val shaped = WifiScanPolicy.shape(
        "Use current connection",
        listOf(
            WifiScanPolicy.Raw("home", -70, "[WPA2-PSK-CCMP][ESS]"),
            WifiScanPolicy.Raw("home", -50, "[WPA2-PSK-CCMP][ESS]"),
            WifiScanPolicy.Raw("cafe", -60, "[ESS]"),
            WifiScanPolicy.Raw("", -40, "[WPA2-PSK-CCMP][ESS]"),
            WifiScanPolicy.Raw("Use current connection", -30, "[ESS]"),
            WifiScanPolicy.Raw("office", -80, "[WPA2-EAP-CCMP][ESS]")
        )
    )
    check("scan: dummy first",
        shaped.first().ssid == "Use current connection" &&
            shaped.first().rssi == -40 && !shaped.first().secure)
    check("scan: dedupe+sort+drop",
        shaped.map { it.ssid } ==
            listOf("Use current connection", "home", "cafe", "office"))
    check("scan: strongest BSS wins", shaped[1].rssi == -50)
    check("scan: secure flags",
        shaped[1].secure && !shaped[2].secure && shaped[3].secure)
    val many = WifiScanPolicy.shape(
        "Use current connection",
        (1..40).map { WifiScanPolicy.Raw("net$it", -it, "[ESS]") }
    )
    check("scan: capped at ESP32 max", many.size == WifiScanPolicy.MAX_ENTRIES)
    check("scan: empty cache is dummy only",
        WifiScanPolicy.shape("Use current connection", emptyList()).size == 1)
}

fun notifySignalTests() {
    // Condition already clear at entry: no wait, even with a long
    // timeout (the lost-wakeup guard).
    val sig = NotifySignal()
    val t0 = System.currentTimeMillis()
    check("signal: clear condition returns at once",
        sig.awaitChange(5_000) { false } &&
            System.currentTimeMillis() - t0 < 1_000)

    // A signal wakes a waiter promptly, long before its timeout.
    val waiting = java.util.concurrent.atomic.AtomicBoolean(true)
    val waiter = Thread {
        sig.awaitChange(10_000) { waiting.get() }
    }
    val t1 = System.currentTimeMillis()
    waiter.start()
    Thread.sleep(100)
    waiting.set(false)
    sig.signal()
    waiter.join(2_000)
    check("signal: waiter wakes on signal",
        !waiter.isAlive && System.currentTimeMillis() - t1 < 2_000)

    // No signal: the wait ends at its timeout, not before/never.
    val t2 = System.currentTimeMillis()
    val ok = sig.awaitChange(150) { true }
    val elapsed = System.currentTimeMillis() - t2
    check("signal: timeout bounds the wait", ok && elapsed in 100..2_000)
}

fun main() {
    bootTests()
    reviewFixTests()
    adapterTests()
    captureAbortTests()
    networkTests()
    pttTests()
    tokenKeyTests()
    notifySignalTests()
    println("W4Test: checks=$checks failures=$failures")
    if (failures > 0) exitProcess(1)
}
