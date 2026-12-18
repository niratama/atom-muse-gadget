package jp.poi.atomgadget

/**
 * Pure-JVM REON POCKET TAG advertisement parsing
 * (scan spike 0.18.14 record 74; reon.tag.read invoke
 * 0.18.15 record 75; corrected field layout 0.18.16
 * record 76; research record 73). No Android types here so it can be
 * unit-tested on the JVM (app/test-reon.sh);
 * ReonTagMonitor owns the background BLE scan and
 * MainActivity the diagnostic scan screen.
 *
 * Known format (obviyus/rpp-web protocol.js, MIT): the
 * Sony (company id 0x012D) manufacturer payload is XORed
 * with a fixed 16-byte key, repeating. Decoded byte 0 is
 * firmware, byte 1 is format (5 / 7 from rpp-web; the
 * owner's tag sends format 8, 12 bytes). Battery and
 * the tag Bluetooth address sit at format-dependent
 * offsets (address stored reversed; format 8 carries no
 * address in its 12 bytes, battery is the last byte).
 * Corrected layout (record 76, owner's real-tag
 * experiments 2026-12-16): temperature is int16 LE/100
 * at offset 3-4 and humidity int16 LE/100 at offset
 * 5-6. The earlier BE reading at 4-5 / 6-7 (record 75)
 * was a shifted coincidence that landed near the
 * official app values; the LE reading matches them
 * (e.g. 04 08 e7 66 0a 9f 0c ... -> 26.62 C / 32.31 %).
 * Offset 7 is illuminance, raw 0-255 uncalibrated
 * (ceiling-facing near 0xf0, thin paper ~0x40, thick
 * paper 0x00). Offsets 8-10 are raw bytes, probably
 * accelerometer-related, meaning unknown (not plain
 * per-axis values; the low nibble of offset 10 seemed
 * to become 4 while moving — unconfirmed). Offset 11
 * is battery % on the owner's format-8 tag. The
 * diagnostic screen still shows decoded hex (address
 * masked) plus candidate fields outside known bytes.
 *
 * Privacy split (same as NFC tags): the tag address is
 * an identifier, so it never appears in logs, on
 * screen, or in invoke results in full — only a masked
 * form (first byte + length). The decoded hex masks
 * the address bytes as "XX".
 */
object ReonTag {

    /** link.invoke command (0.18.15, record 75). */
    const val COMMAND = "reon.tag.read"

    const val COMPANY_ID = 0x012D
    const val SERVICE_UUID =
        "16671501-e783-4330-b308-b9e1481ecfcc"

    /** Fixed XOR key from rpp-web (record 73). */
    val XOR_KEY = byteArrayOf(
        0xd2.toByte(), 0x23, 0xec.toByte(), 0x09,
        0x13, 0x84.toByte(), 0xf9.toByte(), 0x96.toByte(),
        0x31, 0x45, 0xfc.toByte(), 0xf2.toByte(),
        0xcf.toByte(), 0xfa.toByte(), 0x34, 0x41
    )

    fun decode(payload: ByteArray): ByteArray =
        ByteArray(payload.size) { i ->
            (payload[i].toInt() xor
                XOR_KEY[i % XOR_KEY.size].toInt()).toByte()
        }

    /**
     * Battery offset by format, or -1 when unknown.
     * Format 8 is the owner's tag (12-byte payload,
     * battery last; 0x64 = 100 % fresh after a battery
     * swap, record 74). Values over 100 are rejected
     * in [parse] so a wrong offset cannot pose as %.
     */
    fun batteryOffset(format: Int): Int = when (format) {
        5 -> 12
        7, 8 -> 11
        else -> -1
    }

    /** Address offset (6 bytes, reversed) or -1. */
    fun addressOffset(format: Int): Int = when (format) {
        5 -> 21
        7 -> 16
        else -> -1
    }

    /** Formats whose layout is known (record 83 #9):
     *  5 / 7 from rpp-web, 8 the owner's tag. Anything
     *  else may be a foreign Sony payload that merely
     *  matched the company-id scan filter, or a future
     *  format whose identifier position is unknown. */
    fun isKnownFormat(format: Int?): Boolean =
        format == 5 || format == 7 || format == 8

    /**
     * Minimum decoded length of a complete packet of
     * [format], or -1 when unknown. Format 5 / 7 run
     * through the 6-byte address (rpp-web reads it at
     * offset 21 / 16, so a real packet is at least
     * that long; longer is fine); format 8 is the
     * owner's 12-byte packet ending in battery.
     */
    fun minLength(format: Int?): Int = when (format) {
        5 -> 27
        7 -> 22
        8 -> 12
        else -> -1
    }

    /** Temperature int16 LE/100 at offset 3 (record 76). */
    const val TEMPERATURE_OFFSET = 3

    /** Humidity int16 LE/100 at offset 5 (record 76). */
    const val HUMIDITY_OFFSET = 5

    /** Illuminance raw byte 0-255 at offset 7. */
    const val LIGHT_OFFSET = 7

    /** Three raw bytes at offset 8-10, meaning unknown
     *  (probably accelerometer-related, record 76). */
    const val ACCEL_OFFSET = 8
    const val ACCEL_LENGTH = 3

    data class Parsed(
        /** XOR-decoded payload (address bytes included;
         *  mask before display/log via [maskedHex]). */
        val decoded: ByteArray,
        val firmware: Int?,
        val format: Int?,
        val battery: Int?,
        /** Celsius, offset 3-4 int16 LE/100, or null
         *  when absent / implausible. */
        val temperatureC: Double?,
        /** Percent RH, offset 5-6 int16 LE/100. */
        val humidityPercent: Double?,
        /** Illuminance raw 0-255 at offset 7, uncalibrated
         *  (not lux), or null when absent. */
        val lightRaw: Int?,
        /** Raw bytes offset 8-10 (unsigned), meaning
         *  unknown, or null when absent. */
        val accelRaw: List<Int>?,
        /** Address in normal order, or null when the
         *  format is unknown / payload too short / all
         *  zero. Device-local only; never log/display. */
        val address: ByteArray?
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Parsed) return false
            return decoded.contentEquals(other.decoded) &&
                firmware == other.firmware &&
                format == other.format &&
                battery == other.battery &&
                temperatureC == other.temperatureC &&
                humidityPercent == other.humidityPercent &&
                lightRaw == other.lightRaw &&
                accelRaw == other.accelRaw &&
                // Nullable contentEquals (record 83 low):
                // null vs empty is unequal in BOTH
                // directions; the old Elvis form made
                // empty-vs-null true one way only.
                address.contentEquals(other.address)
        }

        override fun hashCode(): Int {
            var h = decoded.contentHashCode()
            h = 31 * h + (firmware ?: 0)
            h = 31 * h + (format ?: 0)
            h = 31 * h + (battery ?: 0)
            h = 31 * h + (temperatureC?.hashCode() ?: 0)
            h = 31 * h + (humidityPercent?.hashCode() ?: 0)
            h = 31 * h + (lightRaw ?: 0)
            h = 31 * h + (accelRaw?.hashCode() ?: 0)
            h = 31 * h + (address?.contentHashCode() ?: 0)
            return h
        }
    }

    fun parse(payload: ByteArray): Parsed {
        val d = decode(payload)
        val firmware = if (d.isNotEmpty()) d[0].toInt() and 0xFF else null
        val format = if (d.size > 1) d[1].toInt() and 0xFF else null
        val bOff = format?.let { batteryOffset(it) } ?: -1
        val batteryRaw = if (bOff >= 0 && bOff < d.size) {
            d[bOff].toInt() and 0xFF
        } else null
        val battery = batteryRaw?.takeIf { it in 0..100 }
        // Corrected decode (record 76): LE at 3-4 / 5-6.
        // Plausibility ranges keep a foreign Sony payload
        // (the scan filter is company-id wide) from posing
        // as a reading.
        val temperatureC = int16Le100(d, TEMPERATURE_OFFSET)
            ?.takeIf { it in -40.0..60.0 }
        val humidityPercent = int16Le100(d, HUMIDITY_OFFSET)
            ?.takeIf { it in 0.0..100.0 }
        val lightRaw = if (LIGHT_OFFSET < d.size) {
            d[LIGHT_OFFSET].toInt() and 0xFF
        } else null
        val accelRaw =
            if (ACCEL_OFFSET + ACCEL_LENGTH <= d.size) {
                (ACCEL_OFFSET until ACCEL_OFFSET + ACCEL_LENGTH)
                    .map { d[it].toInt() and 0xFF }
            } else null
        val aOff = format?.let { addressOffset(it) } ?: -1
        val address = if (aOff >= 0 && aOff + 6 <= d.size) {
            val raw = d.copyOfRange(aOff, aOff + 6)
            if (raw.all { it.toInt() == 0 }) null
            else raw.reversedArray()
        } else null
        return Parsed(
            d, firmware, format, battery,
            temperatureC, humidityPercent, lightRaw,
            accelRaw, address
        )
    }

    /** int16 LE / 100 at [offset], or null if too short. */
    fun int16Le100(d: ByteArray, offset: Int): Double? {
        if (offset < 0 || offset + 1 >= d.size) return null
        val le = (d[offset].toInt() and 0xFF) or
            ((d[offset + 1].toInt() and 0xFF) shl 8)
        val signed = if (le >= 0x8000) le - 0x10000 else le
        return signed / 100.0
    }

    /**
     * True when this packet carries a usable reading:
     * plausible temperature/humidity in a known format
     * at its full minimum length (record 83 #9). The
     * scan filter is Sony-company-wide, so range checks
     * alone let a foreign Sony payload that happens to
     * decode into range pose as a reading and evict
     * the real cache entry.
     */
    fun hasReading(p: Parsed): Boolean =
        isKnownFormat(p.format) &&
            p.decoded.size >= minLength(p.format) &&
            p.temperatureC != null && p.humidityPercent != null

    /** One cached observation for reon.tag.read. */
    data class Reading(
        val parsed: Parsed,
        val rssi: Int,
        val timeMs: Long
    ) {
        fun ageSeconds(nowMs: Long): Long =
            maxOf(0L, (nowMs - timeMs) / 1000L)
    }

    /** commands_v2 declaration. No parameters. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Latest temperature (C), humidity (%), raw " +
            "illuminance (light_raw 0-255, uncalibrated, " +
            "not lux) and raw accelerometer bytes " +
            "(accel_raw, meaning unknown) from the owner's " +
            "REON POCKET TAG, heard over BLE " +
            "advertisements, with battery, RSSI and age in " +
            "seconds. Returns the cached reading at once " +
            "and kicks a fresh scan window in the " +
            "background, so calling again after a short " +
            "wait may return a newer reading. Monitoring " +
            "must be enabled in the device settings; " +
            "ok:false says why (monitoring_disabled / " +
            "no_reading_yet).",
        "required" to emptyMap<String, Any?>(),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    /**
     * link.result payload for a reon.tag.read invoke.
     * Like device.location: answer immediately from the
     * cache with explicit freshness, never block the
     * control loop waiting for an advertisement. The
     * tag address / serial never leave the device.
     */
    fun payload(
        reading: Reading?,
        nowMs: Long,
        monitoringEnabled: Boolean,
        freshScanRequested: Boolean
    ): Map<String, Any?> {
        // Monitoring off wins over any cached reading
        // (record 83 #9): the cache is not cleared on
        // toggle-off and the diagnostic scan screen
        // feeds it too, so checking the cache first
        // returned ok:true with a stale value while
        // monitoring was disabled, against spec().
        if (!monitoringEnabled) {
            return linkedMapOf(
                "ok" to false,
                "error" to "monitoring_disabled",
                "monitoring_enabled" to false,
                "fresh_scan_requested" to freshScanRequested
            )
        }
        if (reading == null || !hasReading(reading.parsed)) {
            return linkedMapOf(
                "ok" to false,
                "error" to "no_reading_yet",
                "monitoring_enabled" to true,
                "fresh_scan_requested" to freshScanRequested
            )
        }
        val p = reading.parsed
        val out = linkedMapOf<String, Any?>(
            "ok" to true,
            "temperature_c" to p.temperatureC,
            "humidity_percent" to p.humidityPercent,
            "observed_at_ms" to reading.timeMs,
            "age_s" to reading.ageSeconds(nowMs),
            "rssi_dbm" to reading.rssi,
            "monitoring_enabled" to monitoringEnabled,
            "fresh_scan_requested" to freshScanRequested
        )
        p.lightRaw?.let { out["light_raw"] = it }
        p.accelRaw?.let { out["accel_raw"] = it }
        p.battery?.let { out["battery_percent"] = it }
        p.firmware?.let { out["firmware"] = it }
        p.format?.let { out["format"] = it }
        return out
    }

    /**
     * Settings-row summary: monitoring state plus the
     * cached reading and its age when there is one.
     */
    fun summaryText(
        reading: Reading?,
        nowMs: Long,
        monitoringEnabled: Boolean
    ): String {
        val state = if (monitoringEnabled) "監視中" else "監視OFF"
        val p = reading?.parsed
        if (reading == null || p == null || !hasReading(p)) {
            return "$state・未受信"
        }
        val age = reading.ageSeconds(nowMs)
        val ageText = when {
            age < 60 -> "${age}秒前"
            age < 3600 -> "${age / 60}分前"
            else -> "${age / 3600}時間前"
        }
        val light = p.lightRaw?.let { " 照度raw$it" } ?: ""
        return "$state・%.1f℃ %.1f%%%s（%s）".format(
            p.temperatureC, p.humidityPercent, light, ageText
        )
    }

    /** "AA:**:**:**:**:** (6B)" — first byte only. */
    fun maskedAddress(address: ByteArray?): String {
        if (address == null || address.isEmpty()) return "不明"
        val first = "%02X".format(address[0].toInt() and 0xFF)
        val rest = (1 until address.size).joinToString(":") { "**" }
        return if (rest.isEmpty()) "$first (${address.size}B)"
        else "$first:$rest (${address.size}B)"
    }

    /**
     * Decoded hex with the address bytes replaced by XX.
     * Grouped 8 bytes per line with offset labels when
     * [multiline], else space-separated on one line.
     * Unknown format: everything past firmware/format
     * is XX (record 83 #9) — the address/serial
     * position is unknown there, so showing the raw
     * bytes in a log or on screen could print an
     * identifier in full. Known format 8 carries no
     * address, so its hex shows as-is.
     */
    fun maskedHex(p: Parsed, multiline: Boolean = true): String {
        val aOff = p.format?.let { addressOffset(it) } ?: -1
        val known = isKnownFormat(p.format)
        fun tok(i: Int): String =
            if (aOff >= 0 && i in aOff until aOff + 6) "XX"
            else if (!known && i >= 2) "XX"
            else "%02x".format(p.decoded[i].toInt() and 0xFF)
        if (!multiline) {
            return p.decoded.indices.joinToString(" ") { tok(it) }
        }
        val sb = StringBuilder()
        var i = 0
        while (i < p.decoded.size) {
            if (i > 0) sb.append('\n')
            sb.append("%2d: ".format(i))
            val end = minOf(i + 8, p.decoded.size)
            sb.append((i until end).joinToString(" ") { tok(it) })
            i = end
        }
        return sb.toString()
    }

    /**
     * Remaining-field candidates: every offset outside
     * the known firmware/format/temperature/humidity/
     * light/accel/battery/address bytes whose int16
     * LE /100 lands in a room-plausible range.
     * Screen only; far too many false positives to log
     * as fact.
     */
    fun candidates(p: Parsed): List<String> {
        val d = p.decoded
        val known = mutableSetOf(
            0, 1,
            TEMPERATURE_OFFSET, TEMPERATURE_OFFSET + 1,
            HUMIDITY_OFFSET, HUMIDITY_OFFSET + 1,
            LIGHT_OFFSET,
            ACCEL_OFFSET, ACCEL_OFFSET + 1, ACCEL_OFFSET + 2
        )
        p.format?.let { f ->
            val b = batteryOffset(f)
            if (b >= 0) known.add(b)
            val a = addressOffset(f)
            if (a >= 0) for (i in a until a + 6) known.add(i)
        }
        val out = mutableListOf<String>()
        for (i in 0 until d.size - 1) {
            if (i in known || i + 1 in known) continue
            val v = int16Le100(d, i) ?: continue
            if (v in -10.0..50.0 && v != 0.0) {
                out.add("@$i LE/100=%.2f".format(v))
            }
        }
        return out
    }

    /**
     * Log line: no address, no serial-like bytes beyond
     * the masked hex (address XX). sameAsPrev / changed
     * let the log prove identity and payload movement
     * without printing identifiers. Temperature and
     * humidity are the reading itself, so they log.
     */
    fun logLine(
        p: Parsed,
        count: Int,
        rssi: Int,
        sameTagAsPrev: Boolean?,
        payloadChanged: Boolean?
    ): String {
        val sb = StringBuilder("reon: adv")
        sb.append(" count=").append(count)
        sb.append(" rssi=").append(rssi)
        sb.append(" len=").append(p.decoded.size)
        sb.append(" fw=").append(p.firmware)
        sb.append(" format=").append(p.format)
        sb.append(" battery=").append(p.battery)
        sb.append(" tempC=").append(p.temperatureC)
        sb.append(" humidity=").append(p.humidityPercent)
        sb.append(" lightRaw=").append(p.lightRaw)
        sb.append(" accelRaw=").append(
            p.accelRaw?.joinToString(",") ?: "null"
        )
        sb.append(" addr=").append(maskedAddress(p.address))
        sb.append(" sameTag=")
            .append(sameTagAsPrev?.toString() ?: "n/a")
        sb.append(" changed=")
            .append(payloadChanged?.toString() ?: "n/a")
        sb.append(" hex=").append(maskedHex(p, multiline = false))
        return sb.toString()
    }

    /** Screen text for one captured packet. */
    fun screenText(
        p: Parsed,
        count: Int,
        rssi: Int,
        timeLabel: String,
        serviceUuidSeen: Boolean
    ): String {
        val sb = StringBuilder()
        sb.append(timeLabel)
            .append("  #").append(count)
            .append("  RSSI ").append(rssi).append(" dBm\n")
        if (hasReading(p)) {
            sb.append("%.2f℃  %.2f%%".format(
                p.temperatureC, p.humidityPercent
            ))
            p.lightRaw?.let { sb.append("  照度raw ").append(it) }
            sb.append("\n")
        }
        p.accelRaw?.let {
            sb.append("加速度raw（意味不明）: ")
                .append(it.joinToString(" ") { b -> "%02x".format(b) })
                .append("\n")
        }
        sb.append("fw=").append(p.firmware ?: "?")
            .append(" format=").append(p.format ?: "?")
            .append(" 電池=").append(p.battery?.let { "$it%" } ?: "?")
            .append(" 長さ=").append(p.decoded.size).append("B\n")
        sb.append("アドレス: ").append(maskedAddress(p.address))
            .append("（伏せ字）\n")
        sb.append("サービスUUID: ")
            .append(if (serviceUuidSeen) "あり" else "なし")
            .append("\n")
        sb.append("復号hex（アドレス部XX）:\n")
            .append(maskedHex(p)).append("\n")
        val c = candidates(p)
        sb.append("int16 LE/100 候補: ")
            .append(if (c.isEmpty()) "なし" else c.joinToString(", "))
        return sb.toString()
    }

    // -------------------------------------------------- scan pacing (record 83 #18)
    //
    // Android throttles BLE scan starts (5 per 30 s per
    // app since Android 7, enforced harder on 9): beyond
    // it startScan fails with SCAN_FAILED_SCANNING_TOO_
    // FREQUENTLY and scans silently return nothing for a
    // while. The duty cycle alone (20 s on / 40 s off)
    // never approaches that, but invoke kicks and
    // settings toggles could. Cap ourselves below the
    // platform limit and back off after failures.

    /** Platform limit is 5 starts / 30 s; stay under it. */
    const val MAX_SCAN_STARTS = 4
    const val SCAN_START_WINDOW_MS = 30_000L

    /**
     * Sliding-window scan-start limiter. [tryAcquire]
     * records the start and returns true when allowed;
     * [retryAfterMs] says when the oldest start leaves
     * the window. Caller supplies a monotonic clock and
     * serializes calls (the monitor's lock).
     */
    class ScanStartLimiter(
        private val maxStarts: Int = MAX_SCAN_STARTS,
        private val windowMs: Long = SCAN_START_WINDOW_MS
    ) {
        private val starts = ArrayDeque<Long>()

        private fun prune(nowMs: Long) {
            while (starts.isNotEmpty() &&
                nowMs - starts.first() >= windowMs
            ) {
                starts.removeFirst()
            }
        }

        fun tryAcquire(nowMs: Long): Boolean {
            prune(nowMs)
            if (starts.size >= maxStarts) return false
            starts.addLast(nowMs)
            return true
        }

        /** Ms until a start slot frees; 0 when one is free. */
        fun retryAfterMs(nowMs: Long): Long {
            prune(nowMs)
            if (starts.size < maxStarts) return 0L
            return (starts.first() + windowMs - nowMs)
                .coerceAtLeast(1L)
        }
    }

    /**
     * Pause after the [consecutiveFailures]-th scan
     * failure (1-based): 40 s doubling to a 5 min cap,
     * so a throttled/failed scanner is not retried into
     * the platform limit. A successful start resets the
     * count in the monitor.
     */
    fun scanFailureBackoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 1) return 40_000L
        val shift = minOf(consecutiveFailures - 1, 3)
        return minOf(40_000L shl shift, 300_000L)
    }
}
