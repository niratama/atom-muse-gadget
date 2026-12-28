package jp.poi.atomgadget

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Pure-JVM OpenStreetMap maths + display.map invoke
 * parsing (0.20.36, record 142; UI reorg stage 4,
 * record 123): Web Mercator tile/pixel conversions,
 * viewport tile enumeration, radius-to-pixel scale,
 * tile cache naming/eviction choice, and the
 * display.map params/spec/payloads. No Android types
 * here so it can be unit-tested on the JVM
 * (app/test-map.sh); OsmMapView owns drawing, drag and
 * tile fetching, MainActivity owns the map screen and
 * the geofence edit flow, GadgetRuntime owns invoke
 * delivery.
 *
 * Privacy split (record 123): tiles are fetched only
 * while the owner has the map screen open (an explicit
 * action), so the tile server learns the rough area
 * being viewed at tile granularity, with the device
 * IP. Coordinates themselves are never sent anywhere
 * else: geofence centres stay on-device as before,
 * display.map coordinates are not logged, and log
 * lines carry name length / radius / zoom only.
 */
object OsmMap {

    const val COMMAND = "display.map"

    const val TILE_SIZE = 256
    const val MIN_ZOOM = 3
    const val MAX_ZOOM = 19
    /** Edit-mode zoom range: street level fine tuning. */
    const val EDIT_MIN_ZOOM = 13
    const val EDIT_MAX_ZOOM = 19
    const val DEFAULT_ZOOM = 16

    const val MAX_NAME_CHARS = 64
    const val MAX_NOTE_CHARS = 120
    const val MIN_RADIUS_M = 10
    const val MAX_RADIUS_M = 10_000

    /** Disk tile cache cap (record 123 plan: 16 MiB). */
    const val CACHE_CAP_BYTES = 16L * 1024 * 1024

    const val ATTRIBUTION = "© OpenStreetMap contributors"

    /** Web Mercator latitude limit. */
    const val MAX_MERCATOR_LAT = 85.05112878

    fun clampZoom(zoom: Int): Int =
        zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)

    fun clampEditZoom(zoom: Int): Int =
        zoom.coerceIn(EDIT_MIN_ZOOM, EDIT_MAX_ZOOM)

    fun validLatitude(v: Double): Boolean =
        v.isFinite() && v in -90.0..90.0

    fun validLongitude(v: Double): Boolean =
        v.isFinite() && v in -180.0..180.0

    // -------------------------------------------------- Mercator

    /** World edge length in pixels at [zoom]. */
    fun worldPx(zoom: Int): Double =
        TILE_SIZE * 2.0.pow(clampZoom(zoom))

    /** Longitude -> world pixel x (0 at -180). */
    fun worldX(longitude: Double, zoom: Int): Double =
        (longitude + 180.0) / 360.0 * worldPx(zoom)

    /** Latitude -> world pixel y (0 at the top). */
    fun worldY(latitude: Double, zoom: Int): Double {
        val lat = latitude.coerceIn(
            -MAX_MERCATOR_LAT, MAX_MERCATOR_LAT
        )
        val rad = Math.toRadians(lat)
        val merc = ln(tan(PI / 4 + rad / 2))
        return ((1.0 - merc / PI) / 2.0 * worldPx(zoom))
            .coerceIn(0.0, worldPx(zoom))
    }

    /** World pixel x -> longitude, wrapped to [-180, 180). */
    fun longitudeAt(worldX: Double, zoom: Int): Double {
        val lon = worldX / worldPx(zoom) * 360.0 - 180.0
        var wrapped = (lon + 180.0) % 360.0
        if (wrapped < 0) wrapped += 360.0
        return wrapped - 180.0
    }

    /** World pixel y -> latitude, clamped to the Mercator range. */
    fun latitudeAt(worldY: Double, zoom: Int): Double {
        val merc = PI * (1.0 - 2.0 * worldY / worldPx(zoom))
        val lat = Math.toDegrees(atan(sinh(merc)))
        return lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
    }

    /**
     * Centre after dragging the map by (dxPx, dyPx):
     * dragging right/down pulls the map with the finger,
     * so the centre moves west/north.
     */
    fun panCentre(
        latitude: Double, longitude: Double, zoom: Int,
        dxPx: Double, dyPx: Double
    ): Pair<Double, Double> = latitudeAt(
        worldY(latitude, zoom) - dyPx, zoom
    ) to longitudeAt(worldX(longitude, zoom) - dxPx, zoom)

    /** Ground metres per screen pixel at [latitude]/[zoom]. */
    fun metresPerPixel(latitude: Double, zoom: Int): Double {
        val lat = latitude.coerceIn(
            -MAX_MERCATOR_LAT, MAX_MERCATOR_LAT
        )
        return 156543.03392 * cos(Math.toRadians(lat)) /
            2.0.pow(clampZoom(zoom))
    }

    /** Radius circle size in pixels. */
    fun radiusPx(
        radiusM: Int, latitude: Double, zoom: Int
    ): Double = radiusM / metresPerPixel(latitude, zoom)

    /**
     * Largest edit zoom whose radius circle still fits
     * the small screen (radius <= 45% of the viewport
     * width), so the whole area reads at a glance.
     */
    fun zoomForRadius(
        radiusM: Int, latitude: Double,
        viewportWidthPx: Int = 240
    ): Int {
        val limit = viewportWidthPx * 0.45
        for (zoom in EDIT_MAX_ZOOM downTo EDIT_MIN_ZOOM) {
            if (radiusPx(radiusM, latitude, zoom) <= limit) {
                return zoom
            }
        }
        return EDIT_MIN_ZOOM
    }

    // -------------------------------------------------- tiles

    data class Tile(
        val zoom: Int,
        /** Wrapped tile column, 0 until 2^zoom. */
        val x: Int,
        val y: Int,
        /** Tile top-left relative to the viewport. */
        val leftPx: Double,
        val topPx: Double
    ) {
        val key: String get() = cacheFileName(zoom, x, y)
    }

    /**
     * Tiles covering a viewport centred on
     * (latitude, longitude). Columns wrap around the
     * antimeridian; rows outside the world are omitted
     * (the view paints background there).
     */
    fun tilesForViewport(
        latitude: Double, longitude: Double, zoom: Int,
        widthPx: Int, heightPx: Int
    ): List<Tile> {
        if (widthPx <= 0 || heightPx <= 0) return emptyList()
        val z = clampZoom(zoom)
        val n = 1 shl z
        val centreX = worldX(longitude, z)
        val centreY = worldY(latitude, z)
        val left = centreX - widthPx / 2.0
        val top = centreY - heightPx / 2.0
        val firstCol = floor(left / TILE_SIZE).toInt()
        val lastCol = floor(
            (left + widthPx - 1) / TILE_SIZE
        ).toInt()
        val firstRow = floor(top / TILE_SIZE).toInt()
        val lastRow = floor(
            (top + heightPx - 1) / TILE_SIZE
        ).toInt()
        val out = ArrayList<Tile>()
        for (row in firstRow..lastRow) {
            if (row < 0 || row >= n) continue
            for (col in firstCol..lastCol) {
                val wrapped = ((col % n) + n) % n
                out.add(
                    Tile(
                        z, wrapped, row,
                        col * TILE_SIZE - left,
                        row * TILE_SIZE - top
                    )
                )
            }
        }
        return out
    }

    /** Screen position of a point in the same viewport. */
    fun screenPx(
        latitude: Double, longitude: Double,
        centreLatitude: Double, centreLongitude: Double,
        zoom: Int, widthPx: Int, heightPx: Int
    ): Pair<Double, Double> {
        val z = clampZoom(zoom)
        // Shortest way around the antimeridian.
        var dx = worldX(longitude, z) -
            worldX(centreLongitude, z)
        val world = worldPx(z)
        if (dx > world / 2) dx -= world
        if (dx < -world / 2) dx += world
        val dy = worldY(latitude, z) -
            worldY(centreLatitude, z)
        return (widthPx / 2.0 + dx) to (heightPx / 2.0 + dy)
    }

    /**
     * Standard OSM tile URL. Fetching is the view's job
     * and happens only while the map screen is open;
     * the request carries a descriptive User-Agent and
     * the screen shows [ATTRIBUTION] (tile usage policy).
     */
    fun tileUrl(zoom: Int, x: Int, y: Int): String =
        "https://tile.openstreetmap.org/$zoom/$x/$y.png"

    fun cacheFileName(zoom: Int, x: Int, y: Int): String =
        "${zoom}_${x}_$y.png"

    /** (zoom, x, y) from a cache file name, or null. */
    fun parseCacheFileName(name: String): Triple<Int, Int, Int>? {
        val m = Regex("""^(\d+)_(\d+)_(\d+)\.png$""")
            .matchEntire(name) ?: return null
        val z = m.groupValues[1].toIntOrNull() ?: return null
        val x = m.groupValues[2].toIntOrNull() ?: return null
        val y = m.groupValues[3].toIntOrNull() ?: return null
        if (z !in MIN_ZOOM..MAX_ZOOM) return null
        val n = 1 shl z
        if (x !in 0 until n || y !in 0 until n) return null
        return Triple(z, x, y)
    }

    data class CacheEntry(
        val name: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    /**
     * Oldest-first eviction choice: names to delete so
     * the cache fits [capBytes]. Pure; the view lists
     * the directory and deletes what this returns.
     */
    fun evictions(
        entries: List<CacheEntry>,
        capBytes: Long = CACHE_CAP_BYTES
    ): List<String> {
        var total = entries.sumOf { it.sizeBytes }
        if (total <= capBytes) return emptyList()
        val out = ArrayList<String>()
        for (entry in entries.sortedBy { it.lastModifiedMs }) {
            if (total <= capBytes) break
            out.add(entry.name)
            total -= entry.sizeBytes
        }
        return out
    }

    // -------------------------------------------------- display.map

    data class DisplayRequest(
        val latitude: Double,
        val longitude: Double,
        val name: String?,
        val note: String?,
        val radiusM: Int?,
        val zoom: Int
    )

    sealed class ParseResult {
        data class Ok(val request: DisplayRequest) : ParseResult()
        data class Err(val error: String) : ParseResult()
    }

    /**
     * Parse display.map params (0.20.36). Required:
     * latitude, longitude. Optional: name (<=64 chars),
     * note (<=120), radius_m (10..10000, drawn as a
     * circle), zoom (3..19; default fits the radius
     * when given, else street level). Coordinates are
     * accepted because Muse looked the place up; they
     * are shown on the device only and never logged
     * or echoed back.
     */
    fun parseDisplayParams(
        params: Map<String, Any?>
    ): ParseResult {
        val latitude = (params["latitude"] as? Number)
            ?.toDouble()
            ?: return ParseResult.Err(
                "latitude is required and must be a number"
            )
        if (!validLatitude(latitude)) {
            return ParseResult.Err("latitude out of range")
        }
        val longitude = (params["longitude"] as? Number)
            ?.toDouble()
            ?: return ParseResult.Err(
                "longitude is required and must be a number"
            )
        if (!validLongitude(longitude)) {
            return ParseResult.Err("longitude out of range")
        }
        val name = when (val raw = params["name"]) {
            null -> null
            is String -> raw.trim().takeIf {
                it.isNotEmpty() &&
                    it.length <= MAX_NAME_CHARS &&
                    it.none { c -> c.isISOControl() }
            } ?: return ParseResult.Err(
                "name must be 1-$MAX_NAME_CHARS characters"
            )
            else -> return ParseResult.Err(
                "name must be a string"
            )
        }
        val note = when (val raw = params["note"]) {
            null -> null
            is String -> raw.trim().takeIf {
                it.isNotEmpty() &&
                    it.length <= MAX_NOTE_CHARS &&
                    it.none { c -> c.isISOControl() }
            } ?: return ParseResult.Err(
                "note must be 1-$MAX_NOTE_CHARS characters"
            )
            else -> return ParseResult.Err(
                "note must be a string"
            )
        }
        val radiusM = when (val raw = params["radius_m"]) {
            null -> null
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d != floor(d) ||
                    d.toInt() !in MIN_RADIUS_M..MAX_RADIUS_M
                ) {
                    return ParseResult.Err(
                        "radius_m must be " +
                            "$MIN_RADIUS_M-$MAX_RADIUS_M"
                    )
                }
                d.toInt()
            }
            else -> return ParseResult.Err(
                "radius_m must be a number"
            )
        }
        val zoom = when (val raw = params["zoom"]) {
            null -> radiusM?.let {
                zoomForRadius(it, latitude)
            } ?: DEFAULT_ZOOM
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d != floor(d) ||
                    d.toInt() !in MIN_ZOOM..MAX_ZOOM
                ) {
                    return ParseResult.Err(
                        "zoom must be $MIN_ZOOM-$MAX_ZOOM"
                    )
                }
                d.toInt()
            }
            else -> return ParseResult.Err(
                "zoom must be a number"
            )
        }
        return ParseResult.Ok(
            DisplayRequest(
                latitude, longitude, name, note, radiusM, zoom
            )
        )
    }

    /** commands_v2 declaration for display.map. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Show a map on this device centred on a place " +
            "you looked up (OpenStreetMap tiles, fetched " +
            "only while the map is open). Use it when the " +
            "owner asks where something is or to show a " +
            "destination; the owner can drag and zoom. " +
            "Coordinates are shown on the device only.",
        "required" to linkedMapOf(
            "latitude" to linkedMapOf(
                "type" to "number",
                "description" to "Place latitude"
            ),
            "longitude" to linkedMapOf(
                "type" to "number",
                "description" to "Place longitude"
            )
        ),
        "optional" to linkedMapOf(
            "name" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Place name shown as the map title, " +
                    "up to $MAX_NAME_CHARS characters"
            ),
            "note" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Short line under the map, up to " +
                    "$MAX_NOTE_CHARS characters"
            ),
            "radius_m" to linkedMapOf(
                "type" to "integer",
                "description" to
                    "Circle radius in metres " +
                    "($MIN_RADIUS_M-$MAX_RADIUS_M)"
            ),
            "zoom" to linkedMapOf(
                "type" to "integer",
                "description" to
                    "Map zoom $MIN_ZOOM-$MAX_ZOOM " +
                    "(default fits radius_m, else " +
                    "$DEFAULT_ZOOM)"
            )
        ),
        "timeout_ms" to 5000
    )

    /** Payload; coordinates never leave the device. */
    fun payload(shown: Boolean, queued: Boolean): Map<String, Any?> =
        linkedMapOf(
            "ok" to true,
            "shown" to shown,
            "queued" to queued
        )

    fun errorPayload(error: String): Map<String, Any?> =
        linkedMapOf("ok" to false, "error" to error)

    /** Masked log: name length / radius / zoom, no coords. */
    fun logLine(request: DisplayRequest, result: String): String =
        "map: display.map nameLen=${request.name?.length} " +
            "noteLen=${request.note?.length} " +
            "radius=${request.radiusM} zoom=${request.zoom} " +
            "result=$result"

    // -------------------------------------------------- user pin

    /** Tap (vs drag) limits for dropping a pin (0.20.38). */
    const val TAP_MAX_MOVE_PX = 24.0
    const val TAP_MAX_MS = 500L

    /** True when a touch was a tap, not a drag pan. */
    fun isTap(
        dxPx: Double, dyPx: Double, durationMs: Long
    ): Boolean =
        durationMs in 0..TAP_MAX_MS &&
            dxPx * dxPx + dyPx * dyPx <=
            TAP_MAX_MOVE_PX * TAP_MAX_MOVE_PX

    /** Coordinate under a screen point (inverse of screenPx). */
    fun latLonAtScreen(
        xPx: Double, yPx: Double,
        centreLatitude: Double, centreLongitude: Double,
        zoom: Int, widthPx: Int, heightPx: Int
    ): Pair<Double, Double> = latitudeAt(
        worldY(centreLatitude, zoom) + (yPx - heightPx / 2.0),
        zoom
    ) to longitudeAt(
        worldX(centreLongitude, zoom) + (xPx - widthPx / 2.0),
        zoom
    )

    /** Footer label for the dropped pin (owner's eyes only). */
    fun pinLabel(latitude: Double, longitude: Double): String =
        String.format(
            java.util.Locale.US,
            "ピン %.6f, %.6f", latitude, longitude
        )

    /**
     * Canned text for "ここについて調べて" (0.20.38,
     * record 144): sent only on the owner's explicit
     * pin action, so the pin coordinates ride in the
     * message; they are never logged on-device.
     */
    fun pinAskText(
        latitude: Double, longitude: Double,
        contextName: String?
    ): String {
        val where = String.format(
            java.util.Locale.US,
            "緯度%.6f、経度%.6f", latitude, longitude
        )
        val context = contextName?.trim()
            ?.takeIf { it.isNotEmpty() && it != "地図" }
            ?.let { "（「$it」の地図で）" } ?: ""
        return "地図にピンを立てた場所$context" +
            "（$where）について調べて。" +
            "近くに何があるか、どんな場所か教えて。"
    }

    /** Masked log for pin actions: action only, no coords. */
    fun pinLogLine(action: String): String =
        "map: pin action=$action"

    // ------------------------------------- pin -> next voice memo

    /**
     * How long "次の音声に位置をつける" stays armed
     * (0.20.40, record 146): long enough to close the
     * map and talk, short enough that a forgotten arm
     * does not attach a stale place to a later memo.
     */
    const val PIN_ATTACH_TTL_MS = 10 * 60 * 1000L

    /**
     * A pin armed for the next voice memo. Held in
     * memory only, consumed by the first memo that is
     * actually submitted, cancelled from the pin
     * dialog, and dropped after [PIN_ATTACH_TTL_MS].
     */
    data class PendingPin(
        val latitude: Double,
        val longitude: Double,
        val contextName: String?,
        val expiresAtMs: Long
    ) {
        fun isExpired(nowMs: Long): Boolean =
            nowMs >= expiresAtMs

        /** Canned location line for the memo payload. */
        fun voiceText(): String =
            pinVoiceText(latitude, longitude, contextName)
    }

    fun pendingPin(
        latitude: Double, longitude: Double,
        contextName: String?, nowMs: Long
    ): PendingPin = PendingPin(
        latitude, longitude, contextName,
        nowMs + PIN_ATTACH_TTL_MS
    )

    /**
     * Location line riding in the voice memo's message
     * field + text item (record 146): the transcript
     * alone would not say which place the owner means,
     * so the pin coordinates travel in the same turn.
     * Sent only after the owner's explicit pin action;
     * never logged on-device.
     */
    fun pinVoiceText(
        latitude: Double, longitude: Double,
        contextName: String?
    ): String {
        val where = String.format(
            java.util.Locale.US,
            "緯度%.6f、経度%.6f", latitude, longitude
        )
        val context = contextName?.trim()
            ?.takeIf { it.isNotEmpty() && it != "地図" }
            ?.let { "（「$it」の地図で）" } ?: ""
        return "（この音声は、地図にピンを立てた場所" +
            "$context（$where）についての話です。）"
    }

    /** Approximate distance label for the map footer. */
    fun distanceLabel(distanceM: Double): String = when {
        !distanceM.isFinite() || distanceM < 0 -> ""
        distanceM < 1000 ->
            "現在地から約${(distanceM / 10).toInt() * 10}m"
        distanceM < 10_000 ->
            "現在地から約" +
                String.format(
                    java.util.Locale.US, "%.1fkm",
                    distanceM / 1000
                )
        else ->
            "現在地から約${(distanceM / 1000).toInt()}km"
    }
}
