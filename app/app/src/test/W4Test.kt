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

    // Interrupt (record 83 low): returns false AND the
    // interrupt flag wait() cleared is restored.
    Thread.currentThread().interrupt()
    val interrupted = sig.awaitChange(5_000) { true }
    check("signal: interrupt returns false", !interrupted)
    check("signal: interrupt flag restored",
        Thread.interrupted()) // also clears it again
}

private fun wifiLinkStateTests() {
    // Record 83 #6: structured state + failure
    // classification. The 2026-12-16 shape: DNS failure
    // during backoff must read as reconnecting with the
    // reason, never as connecting.
    check("wifi: DNS classified",
        WifiLinkStates.classifyFailure(
            java.net.UnknownHostException("api.muse.ai")
        ) == WifiFailureReason.DNS)
    check("wifi: wrapped DNS classified",
        WifiLinkStates.classifyFailure(
            java.io.IOException(
                "wrap",
                java.net.UnknownHostException("api.muse.ai")
            )
        ) == WifiFailureReason.DNS)
    check("wifi: timeout classified",
        WifiLinkStates.classifyFailure(
            java.net.SocketTimeoutException("read timed out")
        ) == WifiFailureReason.TIMEOUT)
    check("wifi: connect refused is network",
        WifiLinkStates.classifyFailure(
            java.net.ConnectException("refused")
        ) == WifiFailureReason.NETWORK)
    check("wifi: socket reset is network",
        WifiLinkStates.classifyFailure(
            java.net.SocketException("reset")
        ) == WifiFailureReason.NETWORK)
    check("wifi: EOF is network",
        WifiLinkStates.classifyFailure(
            java.io.EOFException()
        ) == WifiFailureReason.NETWORK)
    check("wifi: other is unknown",
        WifiLinkStates.classifyFailure(
            IllegalStateException("x")
        ) == WifiFailureReason.UNKNOWN)
    check("wifi: http 401/403 auth",
        WifiLinkStates.classifyHttpStatus(401) ==
            WifiFailureReason.AUTH &&
            WifiLinkStates.classifyHttpStatus(403) ==
            WifiFailureReason.AUTH)
    check("wifi: http 503 server",
        WifiLinkStates.classifyHttpStatus(503) ==
            WifiFailureReason.SERVER)
    check("wifi: http none is network",
        WifiLinkStates.classifyHttpStatus(null) ==
            WifiFailureReason.NETWORK &&
            WifiLinkStates.classifyHttpStatus(-1) ==
            WifiFailureReason.NETWORK)

    // WORKING face only while an attempt is in flight:
    // not during the retry wait, not when disconnected
    // (incl. network lost), not when up.
    check("wifi: connecting face only for Connecting",
        WifiLinkStates.isConnectingFace(
            WifiLinkState.Connecting
        ) && !WifiLinkStates.isConnectingFace(
            WifiLinkState.Reconnecting(
                3, 20, WifiFailureReason.DNS, 20_000
            )
        ) && !WifiLinkStates.isConnectingFace(
            WifiLinkState.Disconnected(
                WifiFailureReason.NETWORK
            )
        ) && !WifiLinkStates.isConnectingFace(
            WifiLinkState.Up
        ))

    // Summaries carry attempt / reason / next retry.
    val retry = WifiLinkStates.summaryJa(
        WifiLinkState.Reconnecting(
            3, 20, WifiFailureReason.DNS, 20_000
        )
    )
    check("wifi: reconnecting summary",
        retry.contains("DNS失敗") &&
            retry.contains("3/20") &&
            retry.contains("20秒後") &&
            !retry.startsWith("接続中"))
    check("wifi: reconnecting now summary",
        WifiLinkStates.summaryJa(
            WifiLinkState.Reconnecting(
                1, 20, WifiFailureReason.TIMEOUT, 0
            )
        ).contains("まもなく再試行"))
    check("wifi: up summary",
        WifiLinkStates.summaryJa(WifiLinkState.Up)
            .contains("接続中"))
    check("wifi: connecting summary",
        WifiLinkStates.summaryJa(WifiLinkState.Connecting)
            .startsWith("接続中…"))
    check("wifi: auth summary says re-pair",
        WifiLinkStates.summaryJa(
            WifiLinkState.Disconnected(WifiFailureReason.AUTH)
        ).contains("再ペアリング"))
    check("wifi: no-creds summary",
        WifiLinkStates.summaryJa(
            WifiLinkState.Disconnected(
                WifiFailureReason.NO_CREDENTIALS
            )
        ).contains("認証情報なし"))
    check("wifi: stopped summary is not-started",
        WifiLinkStates.summaryJa(
            WifiLinkState.Disconnected(
                WifiFailureReason.STOPPED
            )
        ) == "未開始")
    check("wifi: network-lost summary",
        WifiLinkStates.summaryJa(
            WifiLinkState.Disconnected(
                WifiFailureReason.NETWORK
            )
        ).contains("ネットワーク切断"))

    // Main-screen label: hidden when up, reason otherwise.
    check("wifi: main label hidden when up",
        WifiLinkStates.mainLabelJa(WifiLinkState.Up) == null)
    check("wifi: main label connecting",
        WifiLinkStates.mainLabelJa(
            WifiLinkState.Connecting
        ) == "接続中…")
    check("wifi: main label reconnecting has reason",
        WifiLinkStates.mainLabelJa(
            WifiLinkState.Reconnecting(
                3, 20, WifiFailureReason.DNS, 20_000
            )
        ) == "未接続（DNS失敗・再試行待ち）")
    check("wifi: main label disconnected has reason",
        WifiLinkStates.mainLabelJa(
            WifiLinkState.Disconnected(WifiFailureReason.AUTH)
        ) == "未接続（認証失敗）")
    check("wifi: main label stopped is plain",
        WifiLinkStates.mainLabelJa(
            WifiLinkState.Disconnected(
                WifiFailureReason.STOPPED
            )
        ) == "未接続")

    // Auth / no-credentials exit: network return must not
    // wake or start the supervisor (manual start only),
    // whether it is still winding down or already gone.
    check("net: manual-restart-only blocks wake",
        W4Policy.networkAction(
            available = true, setUp = true,
            supervisorRunning = true, sessionUp = false,
            manualRestartOnly = true
        ) == W4Policy.NetworkAction.NONE)
    check("net: manual-restart-only blocks start",
        W4Policy.networkAction(
            available = true, setUp = true,
            supervisorRunning = false, sessionUp = false,
            manualRestartOnly = true
        ) == W4Policy.NetworkAction.NONE)
    check("net: give-up still restarts on network return",
        W4Policy.networkAction(
            available = true, setUp = true,
            supervisorRunning = false, sessionUp = false,
            manualRestartOnly = false
        ) == W4Policy.NetworkAction.START)
}

private fun bleLifecycleGateTests() {
    // Record 83 #12: BLE lifecycle TOCTOU. The gate is
    // the atomic started/serverOpen/generation state;
    // GadgetRuntime inserts into its connection map only
    // through register() and destroys it under gate.lock,
    // modelled here with a plain map.
    val gate = BleLifecycleGate()
    val conns = mutableMapOf<String, String>()
    fun connFor(addr: String, gen: Long? = null): String? =
        gate.register(gen) { conns.getOrPut(addr) { "conn-$addr" } }
    fun teardown() {
        synchronized(gate.lock) {
            gate.markServerClosed()
            conns.clear()
        }
    }

    // Before start: nothing opens, nothing registers.
    check("ble gate: cannot open before start",
        !gate.canOpenServer(serverPresent = false))
    check("ble gate: no capture before start",
        gate.captureGeneration() == null)
    check("ble gate: register refused before start",
        connFor("AA") == null && conns.isEmpty())
    check("ble gate: stop before start is a no-op",
        !gate.markStopped())

    check("ble gate: first start wins", gate.markStarted())
    check("ble gate: repeated start is a no-op",
        !gate.markStarted())
    // Started but server not open yet (adapter off /
    // opening): registration still refused.
    check("ble gate: register refused while server closed",
        connFor("AA") == null && conns.isEmpty())
    check("ble gate: can open once started, no server",
        gate.canOpenServer(serverPresent = false))
    check("ble gate: cannot open over a live server",
        !gate.canOpenServer(serverPresent = true))

    gate.markServerOpen()
    val gen1 = gate.captureGeneration()
    check("ble gate: capture while open", gen1 != null)
    check("ble gate: register while open",
        connFor("AA", gen1) == "conn-AA" && conns.size == 1)
    check("ble gate: generation live while open",
        gen1 != null && gate.isGenerationLive(gen1))

    // Adapter-off teardown clears the map; a write task
    // queued before it (stamped gen1) must not resurrect
    // the connection afterwards — the zombie/WakeLock
    // leak shape.
    teardown()
    check("ble gate: teardown clears conns", conns.isEmpty())
    check("ble gate: queued task refused after teardown",
        connFor("AA", gen1) == null && conns.isEmpty())
    check("ble gate: unstamped register refused after teardown",
        connFor("AA") == null && conns.isEmpty())
    check("ble gate: old generation not live after teardown",
        gen1 != null && !gate.isGenerationLive(gen1))
    check("ble gate: no capture after teardown",
        gate.captureGeneration() == null)

    // Re-open (adapter back on): serverOpen is true
    // again, but the dead run's stamp still must not
    // register; fresh work in the new generation does.
    gate.markServerOpen()
    val gen2 = gate.captureGeneration()
    check("ble gate: reopen bumps generation",
        gen2 != null && gen2 != gen1)
    check("ble gate: dead-run task refused after reopen",
        connFor("AA", gen1) == null && conns.isEmpty())
    check("ble gate: fresh register after reopen",
        connFor("BB", gen2) == "conn-BB" && conns.size == 1)

    // stop(): the gate closes atomically, so a queued
    // retryBle/REOPEN cannot re-open and no task can
    // register, even before stop()'s destroy runs.
    check("ble gate: stop wins once", gate.markStopped())
    check("ble gate: repeated stop is a no-op",
        !gate.markStopped())
    check("ble gate: cannot open after stop",
        !gate.canOpenServer(serverPresent = false))
    check("ble gate: register refused after stop",
        connFor("CC", gen2) == null)
    check("ble gate: capture refused after stop",
        gate.captureGeneration() == null)
    check("ble gate: generation dead after stop",
        gen2 != null && !gate.isGenerationLive(gen2))
    // markServerOpen after stop (a startBle that lost
    // the race) must not resurrect serverOpen.
    gate.markServerOpen()
    check("ble gate: server stays closed after stop",
        !gate.serverOpen)

    // Race shape: registrations hammering while teardown
    // runs under the lock. Whatever interleaving wins,
    // once teardown has completed no registration may
    // land in the cleared map afterwards.
    val raceGate = BleLifecycleGate()
    raceGate.markStarted()
    raceGate.markServerOpen()
    val raceGen = raceGate.captureGeneration()
    val raceConns = mutableMapOf<String, Int>()
    val stopFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    val workers = (1..4).map { n ->
        Thread {
            var i = 0
            while (!stopFlag.get()) {
                raceGate.register(raceGen) {
                    synchronized(raceConns) {
                        raceConns["w$n-${i++}"] = i
                    }
                }
            }
        }.apply { start() }
    }
    Thread.sleep(50)
    synchronized(raceGate.lock) {
        raceGate.markServerClosed()
        synchronized(raceConns) { raceConns.clear() }
    }
    // Let the workers run against the closed gate, then
    // stop them: the map must still be empty.
    Thread.sleep(50)
    stopFlag.set(true)
    workers.forEach { it.join(2_000) }
    check("ble gate: no zombie registration races teardown",
        synchronized(raceConns) { raceConns.isEmpty() } &&
            workers.none { it.isAlive })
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
    wifiLinkStateTests()
    bleLifecycleGateTests()
    println("W4Test: checks=$checks failures=$failures")
    if (failures > 0) exitProcess(1)
}
