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
    private val isEnabled: () -> Boolean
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
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var cycling = false
    private var count = 0
    private var lastParsed: ReonTag.Parsed? = null

    @Volatile
    var latest: ReonTag.Reading? = null
        private set

    private val windowEnd = Runnable {
        stopScan("window end")
        if (cycling) {
            handler.postDelayed(cycleStart, PAUSE_MS)
        }
    }

    private val cycleStart = Runnable {
        if (cycling) startWindow("duty cycle")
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
            log("reon: background scan failed code=$errorCode")
            synchronized(this@ReonTagMonitor) {
                scanning = false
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
        startWindow("monitoring enabled")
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
        stopScan(reason)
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
            // refresh), reconcile first.
            refresh()
            return true
        }
        if (scanning) return true
        handler.removeCallbacks(cycleStart)
        startWindow("invoke kick")
        return true
    }

    /** Feed a reading heard elsewhere (diagnostic scan
     *  screen) into the same cache. */
    fun noteExternal(parsed: ReonTag.Parsed, rssi: Int) {
        onParsed(parsed, rssi, external = true)
    }

    @Synchronized
    private fun startWindow(reason: String) {
        if (scanning) return
        if (!permissionGranted()) {
            log("reon: no location permission; not scanning")
            scheduleNext()
            return
        }
        val manager = appContext.getSystemService(
            Context.BLUETOOTH_SERVICE
        ) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            log("reon: bluetooth off/unavailable; not scanning")
            scheduleNext()
            return
        }
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            log("reon: no LE scanner; not scanning")
            scheduleNext()
            return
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
            log("reon: scan window started ($reason)")
        } catch (e: Exception) {
            log("reon: startScan failed: ${e.message}")
            scheduleNext()
            return
        }
        handler.removeCallbacks(windowEnd)
        handler.postDelayed(windowEnd, WINDOW_MS)
    }

    private fun scheduleNext() {
        if (!cycling) return
        handler.removeCallbacks(cycleStart)
        handler.postDelayed(cycleStart, PAUSE_MS)
    }

    @Synchronized
    private fun stopScan(reason: String) {
        if (!scanning) return
        try {
            scanner?.stopScan(callback)
        } catch (e: Exception) {
            log("reon: stopScan failed: ${e.message}")
        }
        scanning = false
        log("reon: scan window stopped ($reason)")
    }

    /** Scan callback: binder thread, not the UI thread. */
    private fun onResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        val payload = record.getManufacturerSpecificData(
            ReonTag.COMPANY_ID
        ) ?: return
        onParsed(ReonTag.parse(payload), result.rssi)
    }

    private fun onParsed(
        parsed: ReonTag.Parsed,
        rssi: Int,
        external: Boolean = false
    ) {
        // Only usable readings enter the cache: a foreign
        // Sony payload must not evict a real reading.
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
