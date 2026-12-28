package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

private fun close(a: Double, b: Double, eps: Double) =
    kotlin.math.abs(a - b) <= eps

fun main() {
    // Mercator round-trip (Kawaguchi-ish point).
    val lat = 35.8086
    val lon = 139.7245
    for (zoom in listOf(3, 10, 15, 16, 19)) {
        check(
            "lon round-trip z$zoom",
            close(
                OsmMap.longitudeAt(
                    OsmMap.worldX(lon, zoom), zoom
                ), lon, 1e-9
            )
        )
        check(
            "lat round-trip z$zoom",
            close(
                OsmMap.latitudeAt(
                    OsmMap.worldY(lat, zoom), zoom
                ), lat, 1e-9
            )
        )
    }
    check(
        "equator y is half world",
        close(
            OsmMap.worldY(0.0, 10),
            OsmMap.worldPx(10) / 2, 1e-6
        )
    )
    check(
        "lon -180 is x 0",
        close(OsmMap.worldX(-180.0, 10), 0.0, 1e-9)
    )
    check(
        "lat clamped to mercator",
        OsmMap.worldY(89.0, 10) >= 0.0 &&
            OsmMap.latitudeAt(-1000.0, 10) <=
            OsmMap.MAX_MERCATOR_LAT
    )
    check(
        "longitude wraps",
        close(
            OsmMap.longitudeAt(
                OsmMap.worldPx(10) + 10.0, 10
            ),
            OsmMap.longitudeAt(10.0, 10), 1e-9
        )
    )

    // Pan: dragging right moves the centre west,
    // dragging down moves it north.
    val (panLat, panLon) = OsmMap.panCentre(
        lat, lon, 16, dxPx = 100.0, dyPx = 0.0
    )
    check("pan right goes west", panLon < lon)
    check("pan right keeps lat", close(panLat, lat, 1e-9))
    val (panLat2, _) = OsmMap.panCentre(
        lat, lon, 16, dxPx = 0.0, dyPx = 100.0
    )
    check("pan down goes north", panLat2 > lat)

    // Scale: 300 m at z15/lat35.8 is about 77 px.
    val rPx = OsmMap.radiusPx(300, lat, 15)
    check("radius px z15", rPx in 70.0..85.0)
    check(
        "radius px doubles per zoom",
        close(
            OsmMap.radiusPx(300, lat, 16), rPx * 2, 0.01
        )
    )
    check(
        "zoom for 200m",
        OsmMap.zoomForRadius(200, lat) == 16
    )
    check(
        "zoom for 300m",
        OsmMap.zoomForRadius(300, lat) == 15
    )
    check(
        "zoom for 500m",
        OsmMap.zoomForRadius(500, lat) == 14
    )

    // Viewport tiles cover the screen, wrapped columns.
    val tiles = OsmMap.tilesForViewport(
        lat, lon, 16, 240, 432
    )
    check("tiles non-empty", tiles.isNotEmpty())
    check(
        "tiles cover width",
        tiles.minOf { it.leftPx } <= 0.0 &&
            tiles.maxOf { it.leftPx } +
            OsmMap.TILE_SIZE >= 240.0
    )
    check(
        "tiles cover height",
        tiles.minOf { it.topPx } <= 0.0 &&
            tiles.maxOf { it.topPx } +
            OsmMap.TILE_SIZE >= 432.0
    )
    check(
        "tile coords in range",
        tiles.all {
            it.x in 0 until (1 shl 16) &&
                it.y in 0 until (1 shl 16)
        }
    )
    val edge = OsmMap.tilesForViewport(
        0.0, 179.999, 10, 512, 512
    )
    check(
        "antimeridian wraps columns",
        edge.any { it.x == 0 } &&
            edge.all { it.x in 0 until (1 shl 10) }
    )
    check(
        "empty viewport no tiles",
        OsmMap.tilesForViewport(lat, lon, 16, 0, 100)
            .isEmpty()
    )

    // Screen position: centre maps to viewport centre.
    val (cx, cy) = OsmMap.screenPx(
        lat, lon, lat, lon, 16, 240, 432
    )
    check(
        "centre at viewport centre",
        close(cx, 120.0, 1e-9) && close(cy, 216.0, 1e-9)
    )

    // Cache naming + eviction choice.
    check(
        "cache name",
        OsmMap.cacheFileName(16, 1, 2) == "16_1_2.png"
    )
    check(
        "cache name parse",
        OsmMap.parseCacheFileName("16_1_2.png") ==
            Triple(16, 1, 2)
    )
    check(
        "cache name rejects junk",
        OsmMap.parseCacheFileName("../etc.png") == null &&
            OsmMap.parseCacheFileName("16_99999_2.png") ==
            null &&
            OsmMap.parseCacheFileName("2_0_0.png") == null
    )
    val entries = listOf(
        OsmMap.CacheEntry("a", 100, 3000),
        OsmMap.CacheEntry("b", 100, 1000),
        OsmMap.CacheEntry("c", 100, 2000)
    )
    check(
        "evict oldest first",
        OsmMap.evictions(entries, capBytes = 150) ==
            listOf("b", "c")
    )
    check(
        "no evict under cap",
        OsmMap.evictions(entries, capBytes = 300).isEmpty()
    )
    check(
        "tile url",
        OsmMap.tileUrl(16, 1, 2) ==
            "https://tile.openstreetmap.org/16/1/2.png"
    )

    // display.map params.
    val ok = OsmMap.parseDisplayParams(
        mapOf(
            "latitude" to lat, "longitude" to lon,
            "name" to "川口駅", "radius_m" to 300.0
        )
    )
    check("display ok", ok is OsmMap.ParseResult.Ok)
    if (ok is OsmMap.ParseResult.Ok) {
        check("display name", ok.request.name == "川口駅")
        check("display radius", ok.request.radiusM == 300)
        check(
            "display zoom fits radius",
            ok.request.zoom == 15
        )
    }
    val bare = OsmMap.parseDisplayParams(
        mapOf("latitude" to lat, "longitude" to lon)
    )
    check(
        "display bare zoom default",
        bare is OsmMap.ParseResult.Ok &&
            bare.request.zoom == OsmMap.DEFAULT_ZOOM &&
            bare.request.name == null &&
            bare.request.radiusM == null
    )
    fun err(params: Map<String, Any?>) =
        OsmMap.parseDisplayParams(params) is
            OsmMap.ParseResult.Err
    check("display missing lat", err(mapOf("longitude" to lon)))
    check(
        "display lat range",
        err(mapOf("latitude" to 91.0, "longitude" to lon))
    )
    check(
        "display lon type",
        err(mapOf("latitude" to lat, "longitude" to "x"))
    )
    check(
        "display name too long",
        err(
            mapOf(
                "latitude" to lat, "longitude" to lon,
                "name" to "あ".repeat(65)
            )
        )
    )
    check(
        "display radius range",
        err(
            mapOf(
                "latitude" to lat, "longitude" to lon,
                "radius_m" to 5.0
            )
        )
    )
    check(
        "display radius fractional",
        err(
            mapOf(
                "latitude" to lat, "longitude" to lon,
                "radius_m" to 300.5
            )
        )
    )
    check(
        "display zoom range",
        err(
            mapOf(
                "latitude" to lat, "longitude" to lon,
                "zoom" to 20.0
            )
        )
    )

    // Spec / payload / log carry no coordinates.
    check("command name", OsmMap.COMMAND == "display.map")
    val spec = OsmMap.spec()
    check(
        "spec required",
        (spec["required"] as? Map<*, *>)?.keys ==
            setOf("latitude", "longitude")
    )
    val payload = OsmMap.payload(shown = true, queued = false)
    check(
        "payload shape",
        payload["ok"] == true && payload["shown"] == true &&
            payload["queued"] == false &&
            payload.keys == setOf("ok", "shown", "queued")
    )
    if (ok is OsmMap.ParseResult.Ok) {
        val line = OsmMap.logLine(ok.request, "shown")
        check(
            "log has no coords",
            !line.contains("35.") && !line.contains("139.")
        )
        check("log has zoom", line.contains("zoom=15"))
    }

    // Distance label.
    check(
        "distance m",
        OsmMap.distanceLabel(123.0) == "現在地から約120m"
    )
    check(
        "distance km",
        OsmMap.distanceLabel(1500.0) == "現在地から約1.5km"
    )
    check(
        "distance far",
        OsmMap.distanceLabel(12345.0) == "現在地から約12km"
    )
    check("distance invalid", OsmMap.distanceLabel(-1.0) == "")

    // User pin (0.20.38, record 144): tap vs drag,
    // screen -> coordinate inverse, ask text, labels.
    check("tap small", OsmMap.isTap(3.0, 4.0, 200L))
    check("tap too far", !OsmMap.isTap(30.0, 0.0, 200L))
    check("tap too long", !OsmMap.isTap(0.0, 0.0, 900L))
    check("tap negative time", !OsmMap.isTap(0.0, 0.0, -1L))
    val (pinLat, pinLon) = OsmMap.latLonAtScreen(
        120.0, 216.0, lat, lon, 16, 240, 432
    )
    check(
        "pin centre inverse",
        kotlin.math.abs(pinLat - lat) < 1e-9 &&
            kotlin.math.abs(pinLon - lon) < 1e-9
    )
    val (eastLat, eastLon) = OsmMap.latLonAtScreen(
        220.0, 216.0, lat, lon, 16, 240, 432
    )
    check("pin east", eastLon > lon && eastLat == pinLat)
    val (sx, sy) = OsmMap.screenPx(
        eastLat, eastLon, lat, lon, 16, 240, 432
    )
    check(
        "pin round trip",
        kotlin.math.abs(sx - 220.0) < 0.01 &&
            kotlin.math.abs(sy - 216.0) < 0.01
    )
    val ask = OsmMap.pinAskText(lat, lon, "川口駅")
    check("pin ask coords", ask.contains("緯度35."))
    check("pin ask context", ask.contains("川口駅"))
    check(
        "pin ask no context",
        !OsmMap.pinAskText(lat, lon, "地図")
            .contains("「地図」")
    )
    check(
        "pin label",
        OsmMap.pinLabel(lat, lon).startsWith("ピン 35.")
    )
    check(
        "pin log no coords",
        !OsmMap.pinLogLine("ask").contains("35.")
    )

    // Pin -> next voice memo (0.20.40, record 146):
    // armed pin, expiry, location line.
    val pending = OsmMap.pendingPin(lat, lon, "川口駅", 1_000L)
    check(
        "pin attach expiry set",
        pending.expiresAtMs ==
            1_000L + OsmMap.PIN_ATTACH_TTL_MS
    )
    check(
        "pin attach not expired",
        !pending.isExpired(1_000L) &&
            !pending.isExpired(pending.expiresAtMs - 1)
    )
    check(
        "pin attach expired at ttl",
        pending.isExpired(pending.expiresAtMs)
    )
    val voiceText = pending.voiceText()
    check("pin voice coords", voiceText.contains("緯度35."))
    check("pin voice context", voiceText.contains("川口駅"))
    check(
        "pin voice no context",
        !OsmMap.pinVoiceText(lat, lon, "地図")
            .contains("「地図」")
    )
    check(
        "pin attach log no coords",
        !OsmMap.pinLogLine("attach-arm").contains("35.")
    )

    println("map checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
