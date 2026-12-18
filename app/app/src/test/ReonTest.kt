package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

/** XOR-encode a decoded fixture the way the tag does. */
private fun encode(decoded: ByteArray): ByteArray =
    ByteArray(decoded.size) { i ->
        (decoded[i].toInt() xor
            ReonTag.XOR_KEY[i % ReonTag.XOR_KEY.size].toInt()).toByte()
    }

fun main() {
    // Format 5 fixture (27B): fw=3, format=5, battery at
    // 12, address reversed at 21..26. Corrected layout
    // (record 76): temperature 25.34 (0x09E6 LE) at
    // offset 3, humidity 45.67 (0x11D7 LE) at offset 5,
    // light raw 0xF0 at 7, accel raw at 8..10, plus a
    // leftover candidate 12.34 (0x04D2 LE) at offset 13.
    val d5 = ByteArray(27)
    d5[0] = 3; d5[1] = 5
    d5[3] = 0xE6.toByte(); d5[4] = 0x09
    d5[5] = 0xD7.toByte(); d5[6] = 0x11
    d5[7] = 0xF0.toByte()
    d5[8] = 0x00; d5[9] = 0x6C; d5[10] = 0x90.toByte()
    d5[12] = 87
    d5[13] = 0xD2.toByte(); d5[14] = 0x04
    val addr = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
    for (i in 0 until 6) d5[21 + i] = addr[5 - i]
    val p5 = ReonTag.parse(encode(d5))
    check("f5 decoded round-trip", p5.decoded.contentEquals(d5))
    check("f5 firmware", p5.firmware == 3)
    check("f5 format", p5.format == 5)
    check("f5 battery", p5.battery == 87)
    check("f5 address unreversed",
        p5.address?.contentEquals(addr) == true)
    check("f5 masked address",
        ReonTag.maskedAddress(p5.address) ==
            "11:**:**:**:**:** (6B)")
    val hex5 = ReonTag.maskedHex(p5, multiline = false)
    check("f5 hex masks address",
        hex5.endsWith("XX XX XX XX XX XX") &&
            !hex5.contains("66 55 44 33 22 11"))
    check("f5 hex shows planted bytes",
        hex5.startsWith("03 05 00 e6 09 d7 11 f0"))
    check("f5 temperature", p5.temperatureC == 25.34)
    check("f5 humidity", p5.humidityPercent == 45.67)
    check("f5 has reading", ReonTag.hasReading(p5))
    check("f5 light raw", p5.lightRaw == 0xF0)
    check("f5 accel raw", p5.accelRaw == listOf(0x00, 0x6C, 0x90))
    val c5 = ReonTag.candidates(p5)
    check("f5 candidate leftover",
        c5.any { it == "@13 LE/100=12.34" })
    check("f5 candidates skip known bytes",
        c5.none {
            it.startsWith("@3 ") || it.startsWith("@5 ") ||
                it.startsWith("@7 ") || it.startsWith("@8 ") ||
                it.startsWith("@12 ")
        })

    // Format 7 fixture (22B): battery at 11, address
    // reversed at 16..21.
    val d7 = ByteArray(22)
    d7[0] = 1; d7[1] = 7; d7[11] = 42
    for (i in 0 until 6) d7[16 + i] = addr[5 - i]
    val p7 = ReonTag.parse(encode(d7))
    check("f7 battery", p7.battery == 42)
    check("f7 address", p7.address?.contentEquals(addr) == true)
    check("f7 hex masks address",
        ReonTag.maskedHex(p7, multiline = false)
            .endsWith("XX XX XX XX XX XX"))
    check("f7 has reading", ReonTag.hasReading(p7))

    // Unknown format / short / empty payloads degrade.
    // Unknown-format hex masks everything past
    // fw/format (record 83 #9): the identifier
    // position is unknown there.
    val pu = ReonTag.parse(encode(byteArrayOf(9, 99, 1, 2, 3)))
    check("unknown format battery null", pu.battery == null)
    check("unknown format address null", pu.address == null)
    check("unknown format hex masked",
        ReonTag.maskedHex(pu, multiline = false) ==
            "09 63 XX XX XX")
    val puLog = ReonTag.logLine(pu, 1, -60, null, null)
    check("unknown format log masked",
        puLog.contains("hex=09 63 XX XX XX") &&
            !puLog.contains("01 02 03"))
    val pe = ReonTag.parse(ByteArray(0))
    check("empty payload", pe.firmware == null &&
        pe.format == null && pe.battery == null &&
        pe.address == null)
    val pShort = ReonTag.parse(encode(byteArrayOf(3, 5, 0)))
    check("short f5 battery null", pShort.battery == null)
    check("short f5 address null", pShort.address == null)
    check("short light/accel null",
        pShort.lightRaw == null && pShort.accelRaw == null)

    // All-zero address is invalid (record 73).
    val dz = ByteArray(27); dz[0] = 3; dz[1] = 5; dz[12] = 50
    check("zero address null",
        ReonTag.parse(encode(dz)).address == null)

    // Log line carries no full address.
    val log = ReonTag.logLine(p5, 2, -61, true, false)
    check("log masked", log.contains("addr=11:**:**:**:**:**") &&
        !log.contains("22:33") && !log.contains("66 55"))
    check("log fields", log.contains("count=2") &&
        log.contains("rssi=-61") && log.contains("len=27") &&
        log.contains("format=5") && log.contains("battery=87") &&
        log.contains("sameTag=true") &&
        log.contains("changed=false"))

    // Screen text: masked address + raw hex + candidates.
    val screen = ReonTag.screenText(p5, 1, -70, "13:20:01", true)
    check("screen masked", screen.contains("11:**:**:**:**:**") &&
        !screen.contains("11:22:33"))
    check("screen hex", screen.contains("e6 09"))
    check("screen reading", screen.contains("25.34℃") &&
        screen.contains("45.67%"))
    check("screen candidates", screen.contains("@13 LE/100=12.34"))
    check("screen light", screen.contains("照度raw 240"))
    check("screen accel", screen.contains("加速度raw"))

    // Format 8 fixture (12B): a real packet from the
    // owner's tag, 2026-12-16 (record 76). LE decode:
    // temp 0x0A66=26.62 C at 3, humidity 0x0C9F=32.31 %
    // at 5 (official app showed ~26.3 C / 32.5 % then),
    // light raw 0x00 at 7 (thick paper over the sensor),
    // accel raw 00 fe 60 at 8..10, battery 100 at 11.
    // The old BE reading of the same bytes (27.19 /
    // 30.72) was the shifted coincidence.
    val d8 = byteArrayOf(
        4, 8, 0xE7.toByte(), 0x66,
        0x0A, 0x9F.toByte(), 0x0C, 0x00,
        0x00, 0xFE.toByte(), 0x60, 0x64
    )
    val p8 = ReonTag.parse(encode(d8))
    check("f8 format", p8.format == 8)
    check("f8 temperature LE", p8.temperatureC == 26.62)
    check("f8 humidity LE", p8.humidityPercent == 32.31)
    check("f8 light raw", p8.lightRaw == 0)
    check("f8 accel raw", p8.accelRaw == listOf(0x00, 0xFE, 0x60))
    check("f8 battery last byte", p8.battery == 100)
    check("f8 no address", p8.address == null)
    check("f8 no candidates", ReonTag.candidates(p8).isEmpty())

    // Implausible values are not readings (foreign Sony
    // payload / invalid sentinel), battery >100 rejected.
    val dBad = d8.copyOf()
    dBad[3] = 0xFF.toByte(); dBad[4] = 0x7F // 327.67 C LE
    dBad[11] = 0xC8.toByte() // 200
    val pBad = ReonTag.parse(encode(dBad))
    check("implausible temp null", pBad.temperatureC == null)
    check("battery over 100 null", pBad.battery == null)
    check("bad has no reading", !ReonTag.hasReading(pBad))

    // Known format + minimum length gate (record 83
    // #9): plausible temp/humidity alone is not a
    // reading — a foreign Sony payload decoding into
    // range, or a truncated known-format packet,
    // must not enter the cache.
    val dUnknown = d8.copyOf(); dUnknown[1] = 99
    val pUnknown = ReonTag.parse(encode(dUnknown))
    check("unknown format plausible values parsed",
        pUnknown.temperatureC == 26.62 &&
            pUnknown.humidityPercent == 32.31)
    check("unknown format has no reading",
        !ReonTag.hasReading(pUnknown))
    check("unknown format log hex masked",
        ReonTag.logLine(pUnknown, 1, -60, null, null)
            .contains("hex=04 63 XX XX XX XX XX XX " +
                "XX XX XX XX"))
    check("f8 hex shown (known, no address)",
        ReonTag.maskedHex(p8, multiline = false)
            .startsWith("04 08 e7 66"))
    check("short f8 has no reading",
        !ReonTag.hasReading(
            ReonTag.parse(encode(d8.copyOf(11)))))
    check("short f5 has no reading",
        !ReonTag.hasReading(
            ReonTag.parse(encode(d5.copyOf(26)))))
    check("short f7 has no reading",
        !ReonTag.hasReading(
            ReonTag.parse(encode(d7.copyOf(21)))))
    check("min lengths", ReonTag.minLength(5) == 27 &&
        ReonTag.minLength(7) == 22 &&
        ReonTag.minLength(8) == 12 &&
        ReonTag.minLength(99) == -1 &&
        ReonTag.minLength(null) == -1)

    // Invoke payload: cached reading + age, and the two
    // ok:false shapes. Address never in the payload.
    val reading = ReonTag.Reading(p8, -42, 1_000_000L)
    val pay = ReonTag.payload(reading, 1_030_000L, true, true)
    check("payload ok", pay["ok"] == true)
    check("payload temp", pay["temperature_c"] == 26.62)
    check("payload humidity", pay["humidity_percent"] == 32.31)
    check("payload light raw", pay["light_raw"] == 0)
    check("payload accel raw", pay["accel_raw"] == listOf(0x00, 0xFE, 0x60))
    check("payload battery", pay["battery_percent"] == 100)
    check("payload age", pay["age_s"] == 30L)
    check("payload rssi", pay["rssi_dbm"] == -42)
    check("payload no address key",
        pay.keys.none { it.contains("addr") })
    val payOff = ReonTag.payload(null, 0L, false, false)
    check("payload disabled", payOff["ok"] == false &&
        payOff["error"] == "monitoring_disabled")
    // Monitoring off wins over a cached reading
    // (record 83 #9): no ok:true stale value, and no
    // reading fields leak into the disabled payload.
    val payOffCached = ReonTag.payload(
        reading, 1_030_000L, false, false)
    check("payload disabled despite cache",
        payOffCached["ok"] == false &&
            payOffCached["error"] == "monitoring_disabled" &&
            payOffCached["monitoring_enabled"] == false &&
            !payOffCached.containsKey("temperature_c") &&
            !payOffCached.containsKey("age_s"))
    val payNone = ReonTag.payload(null, 0L, true, true)
    check("payload no reading", payNone["ok"] == false &&
        payNone["error"] == "no_reading_yet" &&
        payNone["fresh_scan_requested"] == true)
    check("command name", ReonTag.COMMAND == "reon.tag.read")
    val spec = ReonTag.spec()
    check("spec timeout", spec["timeout_ms"] == 5000)
    check("summary reading",
        ReonTag.summaryText(reading, 1_030_000L, true)
            .contains("26.6℃"))
    check("summary off",
        ReonTag.summaryText(null, 0L, false)
            .contains("監視OFF"))

    // Scan-start limiter (record 83 #18): under
    // Android's 5-per-30 s throttle, sliding window.
    val limiter = ReonTag.ScanStartLimiter()
    check("limiter allows burst to cap",
        (0 until ReonTag.MAX_SCAN_STARTS).all {
            limiter.tryAcquire(it * 1_000L)
        })
    check("limiter refuses past cap",
        !limiter.tryAcquire(4_000L))
    check("limiter retry after oldest leaves",
        limiter.retryAfterMs(4_000L) == 26_000L)
    check("limiter still full at 29.9s",
        !limiter.tryAcquire(29_999L))
    check("limiter frees at window edge",
        limiter.tryAcquire(30_000L))
    check("limiter retry 0 when slot free",
        ReonTag.ScanStartLimiter().retryAfterMs(0L) == 0L)
    // Duty cycle alone never trips it: 1 start/min.
    val duty = ReonTag.ScanStartLimiter()
    check("limiter duty cycle passes",
        (0..10).all { duty.tryAcquire(it * 60_000L) })

    // Failure backoff: 40 s doubling, 5 min cap.
    check("backoff first", ReonTag.scanFailureBackoffMs(1) == 40_000L)
    check("backoff second", ReonTag.scanFailureBackoffMs(2) == 80_000L)
    check("backoff third", ReonTag.scanFailureBackoffMs(3) == 160_000L)
    check("backoff capped",
        ReonTag.scanFailureBackoffMs(4) == 300_000L &&
            ReonTag.scanFailureBackoffMs(20) == 300_000L)
    check("backoff zero is first",
        ReonTag.scanFailureBackoffMs(0) == 40_000L)

    // Parsed.equals symmetry (record 83 low): null
    // address vs empty address is unequal both ways.
    fun parsedWith(address: ByteArray?) = ReonTag.Parsed(
        decoded = byteArrayOf(1, 2, 3), firmware = 1,
        format = 1, battery = 50, temperatureC = 20.0,
        humidityPercent = 40.0, lightRaw = 10,
        accelRaw = listOf(1, 2, 3), address = address
    )
    val pNull = parsedWith(null)
    val pEmpty = parsedWith(ByteArray(0))
    val pAddr = parsedWith(byteArrayOf(1, 2))
    check("parsed null vs empty unequal",
        pNull != pEmpty && pEmpty != pNull)
    check("parsed null equals null",
        pNull == parsedWith(null))
    check("parsed address content equals",
        pAddr == parsedWith(byteArrayOf(1, 2)) &&
            pAddr.hashCode() ==
                parsedWith(byteArrayOf(1, 2)).hashCode())
    check("parsed address differs",
        pAddr != parsedWith(byteArrayOf(1, 3)))

    println("reon checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
