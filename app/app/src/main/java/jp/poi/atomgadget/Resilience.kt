package jp.poi.atomgadget

/**
 * W4 practicality (0.10.0-w4): the decision logic behind boot
 * auto-start, Bluetooth adapter recovery, capture abort on
 * disconnect, Wi-Fi network-follow reconnect, and the PTT-setting
 * rollback indicator. Pure JVM (no Android types; adapter states
 * are the BluetoothAdapter.STATE_* ints) so every rule is unit
 * tested in W4Test.kt. GadgetRuntime / BootReceiver own the
 * Android side effects. See 031-PHASE2-W4.md.
 *
 * 0.10.1 adds the pure policy pieces of the Gemini review fixes
 * (033-gemini-review-0.10.0-w4.md): refresh-failure classification,
 * wifi_scan list shaping, and the BOOT_COUNT-strict PTT check.
 */
object W4Policy {

    // BluetoothAdapter state ints (android.bluetooth.BluetoothAdapter).
    const val BT_STATE_OFF = 10
    const val BT_STATE_TURNING_ON = 11
    const val BT_STATE_ON = 12
    const val BT_STATE_TURNING_OFF = 13

    /**
     * Boot auto-start gate: only a set-up gadget starts itself.
     * "Set up" is the runtime's isSetUp() definition — the paired
     * flag plus a stored access token — so a never-provisioned (or
     * forgotten) Atom stays quiet after reboot instead of
     * advertising a setup service nobody asked for.
     */
    fun shouldAutoStartOnBoot(paired: Boolean, accessTokenPresent: Boolean): Boolean =
        paired && accessTokenPresent

    enum class AdapterAction { TEARDOWN, REOPEN, NONE }

    /**
     * What a BluetoothAdapter.ACTION_STATE_CHANGED transition means
     * for the BLE stack. An adapter restart destroys the GATT
     * server, every connection, and the advertising sets (with
     * their RPAs) whether we act or not — the 2026-12-13 16:26
     * incident left the app holding dead objects and never
     * re-advertising. So OFF tears our state down to match reality,
     * and the following ON re-opens GATT + advertising from
     * scratch. That re-open is a new advertising run in the freeze
     * rule's sense (011-M2-FREEZE.md): the freeze protects a live
     * set's RPA from mid-run changes, and after an adapter restart
     * there is no live set and no RPA left to protect — exactly
     * like a process restart. Transitional states (TURNING_ON/OFF)
     * only log; the terminal state drives the action.
     *
     * [bleRunning] = a GATT server / connection / advertising set
     * is believed live. [adapterWasOff] remembers an OFF (or an
     * off-at-start) whose ON has not been handled yet, so an ON
     * that arrives while stale objects still look "running" still
     * re-opens instead of being dismissed as a duplicate.
     */
    fun adapterAction(
        newState: Int,
        bleRunning: Boolean,
        adapterWasOff: Boolean
    ): AdapterAction = when (newState) {
        BT_STATE_OFF ->
            if (bleRunning || !adapterWasOff) AdapterAction.TEARDOWN
            else AdapterAction.NONE
        BT_STATE_ON ->
            if (adapterWasOff || !bleRunning) AdapterAction.REOPEN
            else AdapterAction.NONE
        else -> AdapterAction.NONE
    }

    /**
     * A BLE disconnect aborts the capture bound to that connection
     * (and only that one — a second connection's turn is not this
     * disconnect's business, 014-M2-SESSION.md). A null capture
     * connection means no capture is running.
     */
    fun captureAbortNeeded(
        captureConnAddress: String?,
        disconnectedAddress: String
    ): Boolean =
        captureConnAddress != null && captureConnAddress == disconnectedAddress

    enum class NetworkAction { START, WAKE, MARK_DOWN, NONE }

    /**
     * Wi-Fi network-follow for the Noise session supervisor.
     * [available] is "at least one Wi-Fi network is available"
     * after applying the callback (the runtime tracks the set, so
     * a roam's onLost for the old network does not read as a loss
     * while the new one is up). On availability with the session
     * down: start the supervisor if it gave up / never ran, else
     * wake it out of its backoff wait instead of letting it sleep
     * through the network's return. A live session is left alone.
     * On loss of the last Wi-Fi network the session is marked down
     * at once (and its socket closed) rather than discovered dead
     * at the next ping; the supervisor's backoff still governs
     * the retries themselves.
     */
    fun networkAction(
        available: Boolean,
        setUp: Boolean,
        supervisorRunning: Boolean,
        sessionUp: Boolean,
        // Record 83 #6: after an auth / no-credentials exit
        // only a manual start respawns the supervisor; a
        // network (re)appearing must not resurrect it (the
        // credentials are dead/absent either way, and the
        // wake()-returns-false fallback would otherwise
        // start() it straight back up).
        manualRestartOnly: Boolean = false
    ): NetworkAction = when {
        !available -> NetworkAction.MARK_DOWN
        !setUp || sessionUp || manualRestartOnly ->
            NetworkAction.NONE
        supervisorRunning -> NetworkAction.WAKE
        else -> NetworkAction.START
    }

    /**
     * PTT-setting rollback indicator. The Unihertz "Use of PTT key"
     * setting has no app-readable API (vendor Settings UI only;
     * when it reverts to Zello the broadcasts simply stop), so the
     * only signal available is absence: has any PTT broadcast been
     * seen since this boot? The runtime persists the last-seen
     * SystemClock.elapsedRealtime() (ms since boot, monotonic);
     * a value from a previous boot is larger than the current
     * elapsed time once the device has rebooted (or zero/absent),
     * which is exactly how "not seen since boot" is told apart
     * from "seen earlier this boot" across process death.
     */
    fun pttSeenThisBoot(lastPttElapsedMs: Long, nowElapsedMs: Long): Boolean =
        lastPttElapsedMs in 1..nowElapsedMs

    /**
     * BOOT_COUNT-strict variant (review, low): elapsedRealtime
     * alone false-positives when this boot has run longer than
     * the previous boot's last-PTT uptime. When both boot counts
     * are known (>= 0; Settings.Global.BOOT_COUNT, API 24+), the
     * counts decide; otherwise fall back to the elapsed check.
     */
    fun pttSeenThisBoot(
        lastPttElapsedMs: Long, nowElapsedMs: Long,
        lastBootCount: Int, nowBootCount: Int
    ): Boolean =
        if (lastBootCount >= 0 && nowBootCount >= 0) {
            lastPttElapsedMs > 0 && lastBootCount == nowBootCount
        } else {
            pttSeenThisBoot(lastPttElapsedMs, nowElapsedMs)
        }

    /** Warn only when set up: before setup, no PTT is expected yet. */
    fun pttWarning(setUp: Boolean, lastPttElapsedMs: Long, nowElapsedMs: Long): Boolean =
        setUp && !pttSeenThisBoot(lastPttElapsedMs, nowElapsedMs)

    fun pttWarning(
        setUp: Boolean, lastPttElapsedMs: Long, nowElapsedMs: Long,
        lastBootCount: Int, nowBootCount: Int
    ): Boolean =
        setUp && !pttSeenThisBoot(
            lastPttElapsedMs, nowElapsedMs, lastBootCount, nowBootCount
        )

    /**
     * Prefs keys holding the Wi-Fi path's rotated token pair
     * (wifi_* are authoritative for the Wi-Fi session; the BLE
     * pair + frozen proof key K are untouched by Wi-Fi refresh —
     * see 031-PHASE2-W4.md §6). A fresh provision commit and a
     * forget must both clear these: left behind, they outrank the
     * newly provisioned pair in the Wi-Fi config lookup (stale
     * account) or keep a forgotten gadget's session credentialed.
     */
    val WIFI_TOKEN_KEYS = listOf("wifi_access_token", "wifi_refresh_token")
}

/**
 * Wi-Fi session failure classification (review #4). A token
 * refresh that fails transiently (transport error, HTTP 5xx,
 * unparseable body) must stay retryable under the supervisor
 * backoff; only an explicit auth refusal (401/403) means the
 * refresh token itself is dead and re-pairing may be required.
 * Mirrors muse_api.py returning (tokens, status).
 */
object WifiSessionPolicy {
    fun refreshFailureIsAuth(httpStatus: Int?): Boolean =
        httpStatus == 401 || httpStatus == 403
}

/**
 * Why a Wi-Fi session attempt ended (record 83 #6). The
 * 2026-12-16 incident was a DNS failure that read as
 * "connecting…" for ~17 minutes; the reason is now carried
 * in the state and shown, instead of being dropped.
 */
enum class WifiFailureReason(val labelJa: String) {
    DNS("DNS失敗"),
    NETWORK("ネットワーク切断"),
    TIMEOUT("タイムアウト"),
    AUTH("認証失敗"),
    NO_CREDENTIALS("認証情報なし"),
    SERVER("サーバーエラー"),
    UNKNOWN("接続失敗"),
    STOPPED("停止中")
}

/**
 * Structured Wi-Fi session state (record 83 #6), replacing
 * the old (up, detail) pair whose detail was discarded.
 * [Connecting] is only an attempt actually in flight;
 * [Reconnecting] is the backoff wait between attempts, so
 * the avatar's WORKING ("接続中…") face is never shown
 * while merely waiting to retry or while the network is
 * gone. [Disconnected] is terminal until a manual start
 * (auth / no credentials / give-up / stop).
 */
sealed class WifiLinkState {
    object Connecting : WifiLinkState()
    object Up : WifiLinkState()
    data class Reconnecting(
        /** Consecutive failures so far (1-based). */
        val attempt: Int,
        val maxAttempts: Int,
        val reason: WifiFailureReason,
        /** Backoff before the next attempt; 0 = now. */
        val nextRetryMs: Long
    ) : WifiLinkState()
    data class Disconnected(
        val reason: WifiFailureReason
    ) : WifiLinkState()
}

object WifiLinkStates {

    /** WORKING face only while an attempt is in flight. */
    fun isConnectingFace(state: WifiLinkState): Boolean =
        state is WifiLinkState.Connecting

    fun isUp(state: WifiLinkState): Boolean =
        state is WifiLinkState.Up

    /**
     * Classify a transport exception (cause chain included:
     * HttpURLConnection wraps some failures). Pure JVM —
     * java.net types only, no Android.
     */
    fun classifyFailure(e: Throwable?): WifiFailureReason {
        var cur: Throwable? = e
        while (cur != null) {
            when (cur) {
                is java.net.UnknownHostException ->
                    return WifiFailureReason.DNS
                is java.net.SocketTimeoutException,
                is java.io.InterruptedIOException ->
                    return WifiFailureReason.TIMEOUT
                is java.net.ConnectException,
                is java.net.NoRouteToHostException,
                is java.net.PortUnreachableException,
                is java.io.EOFException ->
                    return WifiFailureReason.NETWORK
                // A bare SocketException mid-session is the
                // socket dying under us (network lost, reset).
                is java.net.SocketException ->
                    return WifiFailureReason.NETWORK
            }
            cur = cur.cause
        }
        return WifiFailureReason.UNKNOWN
    }

    /** Classify an HTTP status (null / -1 = no response). */
    fun classifyHttpStatus(status: Int?): WifiFailureReason =
        when {
            status == null || status < 0 ->
                WifiFailureReason.NETWORK
            status == 401 || status == 403 ->
                WifiFailureReason.AUTH
            status >= 500 -> WifiFailureReason.SERVER
            else -> WifiFailureReason.UNKNOWN
        }

    /** Settings-row summary (設定＞接続＞Wi-Fiセッション). */
    fun summaryJa(state: WifiLinkState): String = when (state) {
        is WifiLinkState.Up -> "接続中（PTTはボイスメモ）"
        is WifiLinkState.Connecting -> "接続中…（PTTはBLE）"
        is WifiLinkState.Reconnecting -> {
            val next = if (state.nextRetryMs <= 0L) {
                "まもなく再試行"
            } else {
                "次回約${(state.nextRetryMs + 999) / 1000}秒後"
            }
            "切断中（${state.reason.labelJa}、" +
                "失敗${state.attempt}/${state.maxAttempts}回、" +
                "$next、PTTはBLE）"
        }
        is WifiLinkState.Disconnected -> when (state.reason) {
            WifiFailureReason.STOPPED -> "未開始"
            WifiFailureReason.AUTH ->
                "切断中（認証失敗・再ペアリングが必要、PTTはBLE）"
            WifiFailureReason.NO_CREDENTIALS ->
                "切断中（認証情報なし・ペアリングが必要、PTTはBLE）"
            else ->
                "切断中（${state.reason.labelJa}、PTTはBLE）"
        }
    }

    /**
     * Main-screen label under the avatar; null hides it
     * (connected = idle face, no label, as before).
     */
    fun mainLabelJa(state: WifiLinkState): String? = when (state) {
        is WifiLinkState.Up -> null
        is WifiLinkState.Connecting -> "接続中…"
        is WifiLinkState.Reconnecting ->
            "未接続（${state.reason.labelJa}・再試行待ち）"
        is WifiLinkState.Disconnected ->
            if (state.reason == WifiFailureReason.STOPPED) {
                "未接続"
            } else {
                "未接続（${state.reason.labelJa}）"
            }
    }
}

/**
 * wifi_scan list shaping (0.10.1 user request): real SSIDs from
 * Android's cached scan results behind the mandatory
 * "Use current connection" dummy (025-REF-IOS-LINUX.md — an empty
 * list stalls the app's picker; the dummy stays first). Shape
 * mirrors esp32 send_cached_scan_to_client: {ssid, rssi, secure},
 * capped at the ESP32's MAX_SCAN_RESULTS (25) entries total.
 * Pure JVM: GadgetRuntime maps ScanResult to [Raw] and logs
 * counts only, never SSID values.
 */
object WifiScanPolicy {
    const val MAX_ENTRIES = 25

    data class Raw(val ssid: String, val rssi: Int, val capabilities: String)
    data class Entry(val ssid: String, val rssi: Int, val secure: Boolean)

    /** ScanResult.capabilities asks for a password (ESP32 wifi_mgr_authmode_asks_password). */
    fun asksPassword(capabilities: String): Boolean {
        val caps = capabilities.uppercase()
        return "WPA" in caps || "WEP" in caps || "EAP" in caps ||
            "SAE" in caps || "OWE" in caps
    }

    /**
     * Dummy first, then deduped real networks strongest-first.
     * Hidden networks (empty SSID) and a real network colliding
     * with the dummy label are dropped; per SSID the strongest
     * BSS wins.
     */
    fun shape(dummyLabel: String, raw: List<Raw>): List<Entry> {
        val best = LinkedHashMap<String, Raw>()
        for (r in raw) {
            if (r.ssid.isEmpty() || r.ssid == dummyLabel) continue
            val prev = best[r.ssid]
            if (prev == null || r.rssi > prev.rssi) best[r.ssid] = r
        }
        val real = best.values
            .sortedByDescending { it.rssi }
            .take(MAX_ENTRIES - 1)
            .map { Entry(it.ssid, it.rssi, asksPassword(it.capabilities)) }
        return listOf(Entry(dummyLabel, -40, false)) + real
    }
}

/**
 * BLE lifecycle gate (record 83 #12): the atomic
 * started / server-open / generation state behind
 * GadgetRuntime's bleLifecycleLock. Pure JVM so the
 * transitions are unit tested in W4Test.kt; the runtime
 * owns the Android objects (GATT server, connections,
 * advertising sets) and mutates them under [lock].
 *
 * The TOCTOU this closes: a check-then-act split across
 * threads let a queued retryBle / adapter REOPEN re-open
 * the GATT server after stop() had closed it, and let a
 * queued characteristic-write task re-insert a ConnState
 * after adapter-off teardown had cleared the connection
 * map — a zombie connection that kept isConnected()
 * true forever and leaked the partial wake lock. So:
 *  - [markStopped] flips started + serverOpen and bumps
 *    [generation] atomically under [lock], before stop()
 *    touches anything else; a startBle that loses the
 *    race sees started=false inside the same lock it
 *    would open the server under, and one that wins is
 *    closed by stop()'s later destroy under that lock.
 *  - [register] runs the connection-map insertion only
 *    while started && serverOpen (and, for work queued
 *    from a binder callback, only in the [generation]
 *    captured at callback time), atomically against the
 *    teardown that clears the map under [lock]. A task
 *    that runs after teardown — or after teardown +
 *    re-open, where serverOpen is true again — is
 *    refused instead of resurrecting dead state.
 *  - [markServerClosed] bumps [generation] on every
 *    teardown/stop destroy, so captures from a dead run
 *    never match a later run.
 *
 * Side effects (UI, status, wake lock) stay outside
 * [lock] (record 52); callers re-validate with
 * [isGenerationLive] after performing one whose ordering
 * against teardown matters (the wake-lock acquire).
 */
class BleLifecycleGate {
    /** The lifecycle lock itself; the runtime serializes
     *  all BLE state destruction/creation on it. */
    val lock = Any()

    @Volatile var started = false
        private set
    /** True between openGattServer success and teardown/stop. */
    @Volatile var serverOpen = false
        private set
    @Volatile var generation = 0L
        private set

    /** False if already started (repeated service starts). */
    fun markStarted(): Boolean = synchronized(lock) {
        if (started) false else {
            started = true
            true
        }
    }

    /**
     * Terminal stop gate, taken before any other stop()
     * work. False if not started (repeated stop).
     */
    fun markStopped(): Boolean = synchronized(lock) {
        if (!started) false else {
            started = false
            serverOpen = false
            generation++
            true
        }
    }

    /**
     * May startBle open a server now? Checked under [lock]
     * by a caller already holding it (re-entrant), so the
     * check and the open are atomic against [markStopped].
     */
    fun canOpenServer(serverPresent: Boolean): Boolean =
        synchronized(lock) { started && !serverPresent }

    /** openGattServer succeeded; caller holds [lock]. */
    fun markServerOpen() {
        synchronized(lock) { if (started) serverOpen = true }
    }

    /** Teardown/stop destroy; caller holds [lock]. */
    fun markServerClosed() {
        synchronized(lock) {
            serverOpen = false
            generation++
        }
    }

    /**
     * Generation to stamp on work queued from a binder
     * callback, or null if the server is already closed
     * (the callback is stale and its work must drop).
     */
    fun captureGeneration(): Long? = synchronized(lock) {
        if (started && serverOpen) generation else null
    }

    /**
     * Run [create] (a connection-map insertion) only if
     * the run that queued it is still the live one.
     * Returns null when refused: stopped, server closed,
     * or [expectedGeneration] is from a dead run.
     */
    fun <T> register(
        expectedGeneration: Long? = null,
        create: () -> T
    ): T? = synchronized(lock) {
        if (!started || !serverOpen ||
            (expectedGeneration != null &&
                expectedGeneration != generation)
        ) {
            null
        } else {
            create()
        }
    }

    /** Is [gen] still the live, open run? */
    fun isGenerationLive(gen: Long): Boolean =
        synchronized(lock) {
            started && serverOpen && generation == gen
        }
}

/**
 * Wait/notify signal for BLE notification pacing (0.16.3, Gemini
 * proposal 27 §3): replaces the 2-5 ms Thread.sleep polling in the
 * ack waits (notifyOne drain, capture sender quiet-link + ack wait,
 * capture flush outstanding wait). Pure JVM so the wakeup semantics
 * are unit tested in W4Test.kt.
 *
 * Lost-wakeup safety: [awaitChange] re-checks [stillWaiting] while
 * holding the monitor before waiting, and signalers mutate their
 * state BEFORE calling [signal]. So a change that lands between a
 * caller's own check and the wait is seen by the re-check (no wait),
 * and a change after the re-check cannot signal before the wait
 * starts (the monitor is held until wait() releases it).
 */
class NotifySignal {
    private val monitor = Object()

    /** Wake every waiter; call AFTER the state change it announces. */
    fun signal() {
        synchronized(monitor) { monitor.notifyAll() }
    }

    /**
     * Wait up to [timeoutMs] for a [signal], but only while
     * [stillWaiting] holds at entry. Returns false only when
     * interrupted (callers treat that like the old sleep interrupt:
     * abandon the wait). A timeout or a spurious wakeup returns
     * true; callers loop and re-check their condition/deadline.
     */
    fun awaitChange(timeoutMs: Long, stillWaiting: () -> Boolean): Boolean {
        synchronized(monitor) {
            if (!stillWaiting()) return true
            return try {
                monitor.wait(timeoutMs.coerceAtLeast(1L))
                true
            } catch (e: InterruptedException) {
                // Restore the flag wait() cleared (record
                // 83 low) so callers / executors up the
                // stack still see the interrupt.
                Thread.currentThread().interrupt()
                false
            }
        }
    }
}
