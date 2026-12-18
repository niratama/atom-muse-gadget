package jp.poi.atomgadget

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock

/**
 * Android side of reon.tag.read (0.18.15, record 75).
 * Background BLE scan for the REON POCKET TAG, but
 * only while the owner has monitoring enabled in
 * settings (ui prefs "reon_tag_monitoring", default
 * off — battery is unobserved, record 74), and even
 * then duty-cycled: a short low-power scan window,
 * then a pause, repeating. The tag advertises often
 * while moving (the spike screen saw a stream), so a
 * window catches it quickly; while still it may only
 * speak about once a minute (record 73), hence a
 * window longer than that cadence is not needed if
 * the pause is shorter than the cache staleness the
 * invoke caller tolerates via age_s.
 *
 * The latest usable reading is cached in memory only
 * (temperature/humidity/battery/RSSI/time; the tag
 * address never leaves [ReonTag.Parsed] and is not
 * persisted). reon.tag.read answers from the cache at
 * once and kicks an immediate scan window when the
 * cache is stale, mirroring device.location.
 *
 * Runs in the foreground service (GadgetRuntime), so
 * it keeps working screen-off. Logs carry the reading
 * and masked address only (ReonTag.logLine), and only
 * when the payload actually changes, so a chatty tag
 * does not flood the log.
 */
class ReonTagMonitor(
    private val appContext: Context,
    private val log: (String) -> Unit,
    private val isEnabled: () -> Boolean,
    /**
     * Steady-state duty-cycle lines (record 83 low):
     * window start/stop and the per-cycle refusal
     * reasons repeat every minute while monitoring and
     * filled the 40-line in-app log ring in ~20 min, so
     * they go to logcat (Log.d) only, not the ring.
     */
    private val debugLog: (String) -> Unit = {}
) {
    companion object {
        /** Scan window length per duty cycle. */
        const val WINDOW_MS = 20_000L

        /** Pause between windows while monitoring. */
        const val PAUSE_MS = 40_000L

        /** Cache older than this kicks a fresh window
         *  on invoke (and is what age_s warns about). */
        const val STALE_MS = 90_000L
    }

    private val handler = Handler(Looper.getMainLooper())

    // Every field below is guarded by this object's
    // monitor (record 83 #18): refresh/stop/kick arrive
    // on service/UI/invoke threads, scan results and
    // failures on binder threads, windowEnd/cycleStart
    // on the main looper. Unsynchronized, a windowEnd
    // racing stop() could re-post cycleStart after the
    // callbacks were removed (scan leak after monitoring
    // off), kickFreshScan could double-schedule against
    // windowEnd, and onParsed from the monitor and the
    // diagnostic screen could interleave count/cache.
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var cycling = false
    private var count = 0
    private var lastParsed: ReonTag.Parsed? = null
    private var consecutiveFailures = 0
    private val startLimiter = ReonTag.ScanStartLimiter()

    @Volatile
    var latest: ReonTag.Reading? = null
        private set

    private val windowEnd = Runnable {
        synchronized(this@ReonTagMonitor) {
            // Stop/disable may have landed while this
            // was queued: end the window but never
            // schedule another cycle (#18).
            stopScanLocked("window end")
            if (cycling) scheduleNextLocked(PAUSE_MS)
        }
    }

    private val cycleStart = Runnable {
        synchronized(this@ReonTagMonitor) {
            if (cycling) startWindowLocked("duty cycle")
        }
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(
            callbackType: Int, result: ScanResult?
        ) {
            if (result != null) onResult(result)
        }

        override fun onBatchScanResults(
            results: MutableList<ScanResult>?
        ) {
            results?.forEach { onResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            synchronized(this@ReonTagMonitor) {
                scanning = false
                // Cancel the window timer too (#18): left
                // armed, it fired later and scheduled a
                // second cycleStart alongside the backoff
                // retry below.
                handler.removeCallbacks(windowEnd)
                consecutiveFailures++
                val backoff = ReonTag.scanFailureBackoffMs(
                    consecutiveFailures
                )
                log(
                    "reon: background scan failed " +
                        "code=$errorCode " +
                        "failures=$consecutiveFailures " +
                        "retryIn=${backoff / 1000}s"
                )
                if (cycling) scheduleNextLocked(backoff)
            }
        }
    }

    private fun permissionGranted(): Boolean =
        appContext.checkSelfPermission(
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Reconcile with the setting: call on service start
     * and after the settings toggle. Idempotent.
     */
    @Synchronized
    fun refresh() {
        if (!isEnabled()) {
            stopLocked("monitoring disabled")
            return
        }
        if (cycling) return
        cycling = true
        log("reon: monitoring enabled (duty cycle " +
            "${WINDOW_MS / 1000}s scan / " +
            "${PAUSE_MS / 1000}s pause)")
        startWindowLocked("monitoring enabled")
    }

    /** Service stop: end the cycle and any window. */
    @Synchronized
    fun stop() {
        stopLocked("service stop")
    }

    private fun stopLocked(reason: String) {
        if (!cycling && !scanning) return
        cycling = false
        handler.removeCallbacks(windowEnd)
        handler.removeCallbacks(cycleStart)
        stopScanLocked(reason)
        log("reon: monitoring stopped ($reason)")
    }

    /**
     * Invoke path: if monitoring is on and the cache is
     * missing or stale, open a scan window now (without
     * waiting for the duty cycle) so a follow-up call
     * shortly after can return a fresher reading.
     * Returns whether a fresh window was requested.
     * Never blocks; safe on the control read loop.
     */
    @Synchronized
    fun kickFreshScan(nowMs: Long): Boolean {
        if (!isEnabled()) return false
        val age = latest?.let { nowMs - it.timeMs }
        if (age != null && age < STALE_MS) return false
        if (!cycling) {
            // Enabled after service start without a
            // refresh (should not happen; settings calls
            // refresh), reconcile first. Report whether
            // a window actually started (the rate
            // limiter may have deferred it, #18).
            refresh()
            return scanning
        }
        if (scanning) return true
        handler.removeCallbacks(cycleStart)
        // False when the start-rate limiter deferred
        // the window (#18): freshScan must not claim a
        // scan that is not running.
        return startWindowLocked("invoke kick")
    }

    /** Feed a reading heard elsewhere (diagnostic scan
     *  screen) into the same cache. Same service-UUID
     *  requirement as the resident scan (record 83 #9):
     *  the screen's filters are Sony-company-wide too,
     *  so a foreign Sony packet seen there must not
     *  enter the cache either. */
    fun noteExternal(
        parsed: ReonTag.Parsed, rssi: Int,
        serviceUuidSeen: Boolean
    ) {
        if (!serviceUuidSeen) return
        onParsed(parsed, rssi, external = true)
    }

    /**
     * Bluetooth went off (record 83 #18): end the
     * window now instead of leaving scanning=true for
     * up to WINDOW_MS, during which kickFreshScan
     * claimed a fresh scan that could never hear
     * anything. The cycle stays armed; [onBluetoothOn]
     * (or the pause retry) resumes it.
     */
    @Synchronized
    fun onBluetoothOff() {
        if (!scanning) return
        handler.removeCallbacks(windowEnd)
        stopScanLocked("bluetooth off")
        if (cycling) scheduleNextLocked(PAUSE_MS)
    }

    /** Bluetooth back on: resume promptly (#18). */
    @Synchronized
    fun onBluetoothOn() {
        if (!cycling || scanning) return
        handler.removeCallbacks(cycleStart)
        startWindowLocked("bluetooth on")
    }

    /**
     * Open one scan window. Caller holds the monitor
     * lock. Returns whether a scan actually started;
     * every refusal path keeps the duty cycle alive
     * via scheduleNextLocked (except when not cycling
     * at all, which must never scan — #18: a queued
     * cycleStart landing after stop/disable used to
     * start a 20 s window on a dead monitor).
     */
    private fun startWindowLocked(reason: String): Boolean {
        if (!cycling) return false
        if (scanning) return true
        if (!permissionGranted()) {
            debugLog("reon: no location permission; not scanning")
            scheduleNextLocked(PAUSE_MS)
            return false
        }
        val manager = appContext.getSystemService(
            Context.BLUETOOTH_SERVICE
        ) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            debugLog("reon: bluetooth off/unavailable; not scanning")
            scheduleNextLocked(PAUSE_MS)
            return false
        }
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            debugLog("reon: no LE scanner; not scanning")
            scheduleNextLocked(PAUSE_MS)
            return false
        }
        // Stay under Android's 5-starts/30 s scan
        // throttle (#18): kicks + toggles defer to when
        // a slot frees instead of tripping it.
        val nowMs = SystemClock.uptimeMillis()
        if (!startLimiter.tryAcquire(nowMs)) {
            val retryMs = startLimiter.retryAfterMs(nowMs)
            debugLog(
                "reon: scan start rate-limited; " +
                    "retry in ${retryMs}ms ($reason)"
            )
            scheduleNextLocked(retryMs)
            return false
        }
        val filters = listOf(
            ScanFilter.Builder()
                .setManufacturerData(ReonTag.COMPANY_ID, null)
                .build(),
            ScanFilter.Builder()
                .setServiceUuid(
                    ParcelUuid.fromString(ReonTag.SERVICE_UUID)
                )
                .build()
        )
        val settings = ScanSettings.Builder()
            // Low power + duty cycle above: this is a
            // resident monitor, not the spike screen.
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(
                ScanSettings.CALLBACK_TYPE_ALL_MATCHES
            )
            .setReportDelay(0)
            .build()
        try {
            leScanner.startScan(filters, settings, callback)
            scanner = leScanner
            scanning = true
            consecutiveFailures = 0
            debugLog("reon: scan window started ($reason)")
        } catch (e: Exception) {
            consecutiveFailures++
            val backoff = ReonTag.scanFailureBackoffMs(
                consecutiveFailures
            )
            log(
                "reon: startScan failed: ${e.message}; " +
                    "retry in ${backoff / 1000}s"
            )
            scheduleNextLocked(backoff)
            return false
        }
        handler.removeCallbacks(windowEnd)
        handler.postDelayed(windowEnd, WINDOW_MS)
        return true
    }

    /** Caller holds the monitor lock. */
    private fun scheduleNextLocked(delayMs: Long) {
        if (!cycling) return
        handler.removeCallbacks(cycleStart)
        handler.postDelayed(cycleStart, delayMs)
    }

    /** Caller holds the monitor lock. */
    private fun stopScanLocked(reason: String) {
        if (!scanning) return
        try {
            scanner?.stopScan(callback)
        } catch (e: Exception) {
            log("reon: stopScan failed: ${e.message}")
        }
        scanning = false
        debugLog("reon: scan window stopped ($reason)")
    }

    /** Scan callback: binder thread, not the UI thread. */
    private fun onResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        // The two scan filters are ORed, so the Sony
        // company-id filter alone admits any Sony BLE
        // device (headphones, Xperia, TVs). Require
        // the tag service UUID in the merged record
        // (advertisement + scan response) before the
        // payload can reach the cache (record 83 #9).
        val uuidSeen = record.serviceUuids?.any {
            it.toString().equals(ReonTag.SERVICE_UUID, true)
        } == true
        if (!uuidSeen) return
        val payload = record.getManufacturerSpecificData(
            ReonTag.COMPANY_ID
        ) ?: return
        onParsed(ReonTag.parse(payload), result.rssi)
    }

    // Synchronized (#18): monitor binder threads and
    // the diagnostic screen (noteExternal) feed the
    // same count/lastParsed/latest cache.
    @Synchronized
    private fun onParsed(
        parsed: ReonTag.Parsed,
        rssi: Int,
        external: Boolean = false
    ) {
        // Only usable readings enter the cache (known
        // format at full length, ReonTag.hasReading):
        // a foreign Sony payload must not evict a real
        // reading.
        if (!ReonTag.hasReading(parsed)) return
        val prev = lastParsed
        val changed = prev?.let {
            !it.decoded.contentEquals(parsed.decoded)
        } ?: true
        val sameTag = if (prev?.address != null &&
            parsed.address != null
        ) {
            prev.address.contentEquals(parsed.address)
        } else null
        lastParsed = parsed
        count++
        latest = ReonTag.Reading(
            parsed, rssi, System.currentTimeMillis()
        )
        // Log on change only; identical repeats are the
        // common case while the tag sits still.
        if (changed) {
            log(
                ReonTag.logLine(
                    parsed, count, rssi, sameTag, changed
                ) + if (external) " src=scan-screen" else ""
            )
        }
    }
}
