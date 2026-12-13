package jp.poi.atomgadget

/**
 * W4 practicality (0.10.0-w4): the decision logic behind boot
 * auto-start, Bluetooth adapter recovery, capture abort on
 * disconnect, Wi-Fi network-follow reconnect, and the PTT-setting
 * rollback indicator. Pure JVM (no Android types; adapter states
 * are the BluetoothAdapter.STATE_* ints) so every rule is unit
 * tested in W4Test.kt. GadgetRuntime / BootReceiver own the
 * Android side effects. See 31-PHASE2-W4.md.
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
     * rule's sense (11-M2-FREEZE.md): the freeze protects a live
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
     * disconnect's business, 14-M2-SESSION.md). A null capture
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
        sessionUp: Boolean
    ): NetworkAction = when {
        !available -> NetworkAction.MARK_DOWN
        !setUp || sessionUp -> NetworkAction.NONE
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

    /** Warn only when set up: before setup, no PTT is expected yet. */
    fun pttWarning(setUp: Boolean, lastPttElapsedMs: Long, nowElapsedMs: Long): Boolean =
        setUp && !pttSeenThisBoot(lastPttElapsedMs, nowElapsedMs)

    /**
     * Prefs keys holding the Wi-Fi path's rotated token pair
     * (wifi_* are authoritative for the Wi-Fi session; the BLE
     * pair + frozen proof key K are untouched by Wi-Fi refresh —
     * see 31-PHASE2-W4.md §6). A fresh provision commit and a
     * forget must both clear these: left behind, they outrank the
     * newly provisioned pair in the Wi-Fi config lookup (stale
     * account) or keep a forgotten gadget's session credentialed.
     */
    val WIFI_TOKEN_KEYS = listOf("wifi_access_token", "wifi_refresh_token")
}
