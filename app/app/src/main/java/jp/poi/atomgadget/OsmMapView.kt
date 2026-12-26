package jp.poi.atomgadget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Self-drawn OpenStreetMap tile view (0.20.36,
 * record 142; stage 4 of record 123). No map library:
 * the manual kotlinc build cannot take osmdroid-class
 * dependencies, and the needed surface is small --
 * tiles for the viewport, drag pan, zoom steps, a
 * radius circle and pins. All maths is OsmMap (pure,
 * unit-tested); this view owns drawing, touch and
 * tile fetching/caching.
 *
 * Tile manners (OSM tile usage policy): tiles are
 * fetched only while the map screen is open
 * ([setActive] from MainActivity showScreen), a few
 * to a dozen per view, with a descriptive
 * User-Agent; the screen shows the attribution.
 * Fetched tiles go to the app-private cache
 * (16 MiB LRU by mtime) so re-opening the same area
 * works offline; a missing tile paints a placeholder
 * and the centre/confirm controls keep working.
 * Tile coordinates are never logged (they would
 * reveal the viewed area); counts only.
 */
class OsmMapView(context: Context) : View(context) {

    /** Map centre; in edit mode this IS the centre. */
    var centreLatitude: Double = 0.0
        private set
    var centreLongitude: Double = 0.0
        private set
    var zoom: Int = OsmMap.DEFAULT_ZOOM
        private set

    /** Edit mode: pin + circle stay at the screen centre. */
    var pinAtCentre: Boolean = false
    /** Display mode target (pin + optional circle). */
    var targetLatitude: Double? = null
    var targetLongitude: Double? = null
    var radiusM: Int? = null
    /** Owner-dropped pin (tap, 0.20.38, record 144). */
    var userPinLatitude: Double? = null
        private set
    var userPinLongitude: Double? = null
        private set
    /** Last-known owner position, drawn as a blue dot. */
    var currentLatitude: Double? = null
    var currentLongitude: Double? = null

    /** Centre moved (drag / zoom / setCentre). */
    var onCentreChanged: (() -> Unit)? = null
    /** User pin dropped / cleared. */
    var onPinChanged: (() -> Unit)? = null
    /** (missing tiles, failed fetches) for the footer. */
    var onTilesState: ((Int, Int) -> Unit)? = null

    private var active = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fetchPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "osm-tile").apply { isDaemon = true }
    }
    // Memory tile cache, access-ordered, ~48 tiles
    // (256x256 ARGB each is 256 KiB, so ~12 MiB worst).
    private val memoryCache =
        object : LinkedHashMap<String, Bitmap>(
            64, 0.75f, true
        ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Bitmap>
            ): Boolean = size > 48
        }
    private val inFlight = HashSet<String>()
    private val failed = HashSet<String>()

    private val tilePaint = Paint().apply {
        isFilterBitmap = true
    }
    private val placeholderPaint = Paint().apply {
        color = Color.rgb(0x2A, 0x33, 0x3B)
        style = Paint.Style.FILL
    }
    private val circleFillPaint = Paint().apply {
        color = Color.argb(0x33, 0x4D, 0xD0, 0xC4)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val circleStrokePaint = Paint().apply {
        color = Color.rgb(0x4D, 0xD0, 0xC4)
        style = Paint.Style.STROKE
        strokeWidth = 3f
        isAntiAlias = true
    }
    private val pinPaint = Paint().apply {
        color = Color.rgb(0xFF, 0x52, 0x52)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val pinStrokePaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
        isAntiAlias = true
    }
    private val userPinPaint = Paint().apply {
        color = Color.rgb(0xFF, 0x98, 0x00)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val currentPaint = Paint().apply {
        color = Color.rgb(0x1D, 0x9B, 0xF0)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val crossPaint = Paint().apply {
        color = Color.argb(0xAA, 0xFF, 0xFF, 0xFF)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    fun setCentre(latitude: Double, longitude: Double, zoom: Int) {
        centreLatitude = latitude
        centreLongitude = longitude
        this.zoom = OsmMap.clampZoom(zoom)
        failed.clear()
        invalidate()
        onCentreChanged?.invoke()
    }

    fun clearUserPin() {
        if (userPinLatitude == null) return
        userPinLatitude = null
        userPinLongitude = null
        invalidate()
        onPinChanged?.invoke()
    }

    fun setZoom(zoom: Int) {
        val clamped = if (pinAtCentre) {
            OsmMap.clampEditZoom(zoom)
        } else {
            OsmMap.clampZoom(zoom)
        }
        if (clamped == this.zoom) return
        this.zoom = clamped
        failed.clear()
        invalidate()
        onCentreChanged?.invoke()
    }

    /**
     * Fetch gate: MainActivity turns this on only while
     * the map screen is shown. Turning it off stops new
     * fetches; in-flight ones finish into the cache.
     */
    fun setActive(active: Boolean) {
        this.active = active
        if (active) {
            failed.clear()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(0x1A, 0x21, 0x27))
        if (width <= 0 || height <= 0) return
        val tiles = OsmMap.tilesForViewport(
            centreLatitude, centreLongitude, zoom,
            width, height
        )
        var missing = 0
        synchronized(memoryCache) {
            for (tile in tiles) {
                val bitmap = memoryCache[tile.key]
                if (bitmap != null) {
                    canvas.drawBitmap(
                        bitmap,
                        tile.leftPx.toFloat(),
                        tile.topPx.toFloat(),
                        tilePaint
                    )
                } else {
                    missing++
                    canvas.drawRect(
                        tile.leftPx.toFloat(),
                        tile.topPx.toFloat(),
                        tile.leftPx.toFloat() +
                            OsmMap.TILE_SIZE,
                        tile.topPx.toFloat() +
                            OsmMap.TILE_SIZE,
                        placeholderPaint
                    )
                    requestTile(tile)
                }
            }
        }
        onTilesState?.invoke(missing, failed.size)

        // Radius circle + pin: centre-fixed in edit
        // mode, at the target in display mode.
        val pinLat = if (pinAtCentre) {
            centreLatitude
        } else {
            targetLatitude
        }
        val pinLon = if (pinAtCentre) {
            centreLongitude
        } else {
            targetLongitude
        }
        if (pinLat != null && pinLon != null) {
            val (px, py) = OsmMap.screenPx(
                pinLat, pinLon,
                centreLatitude, centreLongitude,
                zoom, width, height
            )
            radiusM?.let { radius ->
                val r = OsmMap.radiusPx(
                    radius, pinLat, zoom
                ).toFloat()
                canvas.drawCircle(
                    px.toFloat(), py.toFloat(), r,
                    circleFillPaint
                )
                canvas.drawCircle(
                    px.toFloat(), py.toFloat(), r,
                    circleStrokePaint
                )
            }
            drawPin(canvas, px.toFloat(), py.toFloat())
        }
        if (pinAtCentre) {
            // Crosshair through the fixed centre pin.
            val cx = width / 2f
            val cy = height / 2f
            canvas.drawLine(cx - 28f, cy, cx - 10f, cy, crossPaint)
            canvas.drawLine(cx + 10f, cy, cx + 28f, cy, crossPaint)
            canvas.drawLine(cx, cy - 28f, cx, cy - 10f, crossPaint)
            canvas.drawLine(cx, cy + 10f, cx, cy + 28f, crossPaint)
        }
        val pinUserLat = userPinLatitude
        val pinUserLon = userPinLongitude
        if (pinUserLat != null && pinUserLon != null) {
            val (px, py) = OsmMap.screenPx(
                pinUserLat, pinUserLon,
                centreLatitude, centreLongitude,
                zoom, width, height
            )
            if (px in -40.0..width + 40.0 &&
                py in -40.0..height + 40.0
            ) {
                canvas.drawCircle(
                    px.toFloat(), py.toFloat(), 16f,
                    pinStrokePaint
                )
                drawPin(
                    canvas, px.toFloat(), py.toFloat(),
                    userPinPaint
                )
            }
        }
        val curLat = currentLatitude
        val curLon = currentLongitude
        if (curLat != null && curLon != null) {
            val (px, py) = OsmMap.screenPx(
                curLat, curLon,
                centreLatitude, centreLongitude,
                zoom, width, height
            )
            if (px in -20.0..width + 20.0 &&
                py in -20.0..height + 20.0
            ) {
                canvas.drawCircle(
                    px.toFloat(), py.toFloat(), 9f,
                    currentPaint
                )
                canvas.drawCircle(
                    px.toFloat(), py.toFloat(), 9f,
                    pinStrokePaint
                )
            }
        }
    }

    private fun drawPin(
        canvas: Canvas, x: Float, y: Float,
        paint: Paint = pinPaint
    ) {
        // Simple teardrop: circle head + triangle tail,
        // tip at (x, y).
        canvas.drawCircle(x, y - 22f, 13f, paint)
        canvas.drawCircle(x, y - 22f, 13f, pinStrokePaint)
        val path = android.graphics.Path().apply {
            moveTo(x - 9f, y - 14f)
            lineTo(x + 9f, y - 14f)
            lineTo(x, y)
            close()
        }
        canvas.drawPath(path, paint)
        canvas.drawCircle(x, y - 22f, 5f, pinStrokePaint)
    }

    // -------------------------------------------------- touch

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var downTimeMs = 0L
    private var dragging = false
    private var panStarted = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                downTouchX = event.x
                downTouchY = event.y
                downTimeMs = event.eventTime
                dragging = true
                panStarted = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                if (!panStarted) {
                    // Hold the pan until the finger moves
                    // past the tap threshold, so dropping
                    // a pin does not shift the map.
                    val moved = OsmMap.isTap(
                        (event.x - downTouchX).toDouble(),
                        (event.y - downTouchY).toDouble(),
                        0L
                    )
                    if (moved) return true
                    panStarted = true
                }
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y
                if (dx != 0f || dy != 0f) {
                    val (lat, lon) = OsmMap.panCentre(
                        centreLatitude, centreLongitude, zoom,
                        dx.toDouble(), dy.toDouble()
                    )
                    centreLatitude = lat
                    centreLongitude = lon
                    invalidate()
                    onCentreChanged?.invoke()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val wasTap = dragging && !panStarted &&
                    OsmMap.isTap(
                        (event.x - downTouchX).toDouble(),
                        (event.y - downTouchY).toDouble(),
                        event.eventTime - downTimeMs
                    )
                dragging = false
                panStarted = false
                parent?.requestDisallowInterceptTouchEvent(false)
                if (wasTap && width > 0 && height > 0) {
                    val (lat, lon) = OsmMap.latLonAtScreen(
                        event.x.toDouble(), event.y.toDouble(),
                        centreLatitude, centreLongitude,
                        zoom, width, height
                    )
                    userPinLatitude = lat
                    userPinLongitude = lon
                    invalidate()
                    onPinChanged?.invoke()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                panStarted = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    // -------------------------------------------------- tiles

    private fun cacheDir(): File =
        File(context.cacheDir, "osm-tiles").apply { mkdirs() }

    private fun requestTile(tile: OsmMap.Tile) {
        if (!active) return
        synchronized(inFlight) {
            if (tile.key in inFlight || tile.key in failed) {
                return
            }
            inFlight.add(tile.key)
        }
        fetchPool.execute {
            var bitmap: Bitmap? = null
            try {
                bitmap = loadTile(tile)
            } catch (e: Exception) {
                // Counts only in the log; no tile coords.
                Log.w(
                    "AtomGadget",
                    "map: tile load failed " +
                        "(${e.javaClass.simpleName})"
                )
            }
            synchronized(inFlight) { inFlight.remove(tile.key) }
            if (bitmap != null) {
                synchronized(memoryCache) {
                    memoryCache[tile.key] = bitmap
                }
            } else {
                synchronized(failed) { failed.add(tile.key) }
            }
            mainHandler.post { if (active) invalidate() }
        }
    }

    /** Disk cache first, then one HTTP fetch. Worker thread. */
    private fun loadTile(tile: OsmMap.Tile): Bitmap? {
        val dir = cacheDir()
        val file = File(dir, tile.key)
        if (file.isFile && file.length() > 0) {
            val cached = BitmapFactory.decodeFile(file.path)
            if (cached != null) {
                // LRU touch for the eviction choice.
                file.setLastModified(System.currentTimeMillis())
                return cached
            }
            file.delete()
        }
        val connection = URL(
            OsmMap.tileUrl(tile.zoom, tile.x, tile.y)
        ).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty(
                "User-Agent", USER_AGENT
            )
            connection.setRequestProperty(
                "Accept", "image/png"
            )
            if (connection.responseCode !=
                HttpURLConnection.HTTP_OK
            ) {
                return null
            }
            val bytes = connection.inputStream.use {
                it.readBytes()
            }
            if (bytes.isEmpty() ||
                bytes.size > MAX_TILE_BYTES
            ) {
                return null
            }
            val bitmap = BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size
            ) ?: return null
            // Cache via tmp + rename so a killed fetch
            // never leaves a torn tile behind.
            val tmp = File(dir, tile.key + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                tmp.delete()
            } else {
                evictCache(dir)
            }
            return bitmap
        } finally {
            connection.disconnect()
        }
    }

    private fun evictCache(dir: File) {
        val files = dir.listFiles()?.filter {
            OsmMap.parseCacheFileName(it.name) != null
        } ?: return
        val entries = files.map {
            OsmMap.CacheEntry(
                it.name, it.length(), it.lastModified()
            )
        }
        for (name in OsmMap.evictions(entries)) {
            File(dir, name).delete()
        }
    }

    companion object {
        private const val MAX_TILE_BYTES = 512 * 1024
        // Descriptive UA per the OSM tile usage policy.
        private const val USER_AGENT =
            "atomgadget/0.20.39 (Unihertz Atom; Android 9; " +
                "+https://github.com/niratama/atom-muse-gadget)"
    }
}
