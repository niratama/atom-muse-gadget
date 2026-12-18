package jp.poi.atomgadget

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Camera photo sizing / orientation decisions (0.15.0), pure
 * JVM so test-camera.sh covers them. The Camera2 plumbing and
 * bitmap work live in CameraCapture.kt / MainActivity; every
 * choice that can be wrong in an interesting way is here.
 *
 * Send limits follow the SDK Linux reference
 * (link_client.py send_image / check_image): image/jpeg (or
 * png/gif/webp), at most 2 MiB. We target well under the cap
 * (base64 inflates by 4/3 and the Noise session chunks at
 * 16 KiB, so a smaller photo is a faster turn) by downscaling
 * the long edge to [MAX_DIMENSION] and stepping JPEG quality
 * down until [TARGET_BYTES] is met.
 */
object CameraPhoto {
    /** link_client.py MAX_IMAGE_BYTES. */
    const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

    /** Working target: comfortably inside the cap. */
    const val TARGET_BYTES = 1_500_000

    /** Long-edge cap after downscale; plenty for Muse to read. */
    const val MAX_DIMENSION = 1600

    /** JPEG quality ladder, tried in order until size fits. */
    val QUALITY_LADDER = listOf(85, 75, 65, 55, 45)

    /** Extra shrink factor when even the lowest quality is big. */
    const val SHRINK_FACTOR = 0.75f

    /** Floor for the shrink loop so it always terminates. */
    const val MIN_DIMENSION = 320

    // ---- video (0.15.2) ----
    // No SDK reference sends video to chat (protocols/VIDEO.md
    // is phone -> gadget streaming), so the cap mirrors the
    // photo/voice-note 2 MiB attachment budget and the clip
    // is sized to fit it: ~10 s at ~1 Mbps is ~1.25 MB.
    /** Same attachment budget as the photo cap. */
    const val MAX_VIDEO_BYTES = 2 * 1024 * 1024

    /** Working target for a full-length clip. */
    const val TARGET_VIDEO_BYTES = 1_400_000

    /** Recording cap; auto-stop + send at this length. */
    const val MAX_VIDEO_MS = 10_000

    /** Encoder frame rate; 24 keeps the bitrate budget. */
    const val VIDEO_FRAME_RATE = 24

    /** Long-edge cap for the recorded frame (sensor space). */
    const val MAX_VIDEO_DIMENSION = 640

    /**
     * Video bitrate fitting [TARGET_VIDEO_BYTES] over
     * [durationMs], clamped so a short cap still looks decent
     * and a long one cannot blow the attachment budget.
     * Container overhead is covered by the target's headroom
     * under [MAX_VIDEO_BYTES]; MediaRecorder also gets a
     * max-file-size guard.
     */
    fun videoBitrate(durationMs: Int = MAX_VIDEO_MS): Int {
        if (durationMs <= 0) return 1_000_000
        val bits = TARGET_VIDEO_BYTES.toLong() * 8 * 1000 / durationMs
        return bits.coerceIn(400_000L, 1_200_000L).toInt()
    }

    /**
     * Pick a recording size (sensor-orientation pairs): the
     * largest at or under [MAX_VIDEO_DIMENSION] on the long
     * edge with a sane aspect (4:3..16:9), else the smallest
     * available. 640x480 is the expected pick; the
     * orientation hint rotates it to portrait on playback.
     */
    fun chooseVideoSize(sizes: List<IntArray>): IntArray? {
        if (sizes.isEmpty()) return null
        fun aspect(s: IntArray) =
            max(s[0], s[1]).toFloat() / min(s[0], s[1])
        val within = sizes.filter {
            max(it[0], it[1]) <= MAX_VIDEO_DIMENSION &&
                aspect(it) in 1.2f..1.8f
        }
        if (within.isNotEmpty()) {
            return within.maxByOrNull { it[0].toLong() * it[1] }
        }
        val capped = sizes.filter {
            max(it[0], it[1]) <= MAX_VIDEO_DIMENSION
        }
        if (capped.isNotEmpty()) {
            return capped.maxByOrNull { it[0].toLong() * it[1] }
        }
        return sizes.minByOrNull { it[0].toLong() * it[1] }
    }

    /**
     * Dimensions fitting [width]x[height] inside a square of
     * [maxDimension] on the long edge, aspect preserved, never
     * upscaled, never below 1 px.
     */
    fun fitWithin(width: Int, height: Int, maxDimension: Int): IntArray {
        if (width <= 0 || height <= 0) return intArrayOf(1, 1)
        val longest = max(width, height)
        if (longest <= maxDimension) return intArrayOf(width, height)
        val scale = maxDimension.toFloat() / longest
        return intArrayOf(
            max(1, (width * scale).roundToInt()),
            max(1, (height * scale).roundToInt())
        )
    }

    /**
     * BitmapFactory inSampleSize (power of two) bringing the
     * long edge to at most about twice [maxDimension], so the
     * full-resolution frame is never decoded into memory.
     */
    fun sampleSize(width: Int, height: Int, maxDimension: Int): Int {
        var sample = 1
        var longest = max(width, height)
        while (longest / 2 >= maxDimension) {
            longest /= 2
            sample *= 2
        }
        return sample
    }

    /**
     * Pick a preview size from [sizes] (sensor-orientation
     * [width, height] pairs, usually landscape). The Atom
     * screen is portrait 240x432; the preview view is sized
     * to the rotated buffer aspect, so what matters is the
     * aspect ratio and a resolution around the screen's.
     * Prefers sizes whose rotated aspect is close to the
     * screen's and whose short edge covers the screen width,
     * smallest such first (cheapest to run); falls back to
     * the largest available.
     */
    fun choosePreviewSize(
        sizes: List<IntArray>,
        screenWidth: Int,
        screenHeight: Int
    ): IntArray? {
        if (sizes.isEmpty()) return null
        val screenAspect = screenWidth.toFloat() / screenHeight
        fun rotatedAspect(s: IntArray) =
            min(s[0], s[1]).toFloat() / max(s[0], s[1])
        val covering = sizes.filter {
            min(it[0], it[1]) >= screenWidth &&
                abs(rotatedAspect(it) - screenAspect) < 0.15f
        }
        if (covering.isNotEmpty()) {
            return covering.minByOrNull { it[0].toLong() * it[1] }
        }
        val closeAspect = sizes.filter {
            abs(rotatedAspect(it) - screenAspect) < 0.15f
        }
        if (closeAspect.isNotEmpty()) {
            return closeAspect.maxByOrNull { it[0].toLong() * it[1] }
        }
        return sizes.maxByOrNull { it[0].toLong() * it[1] }
    }

    /**
     * Pick a still-capture size: the largest up to ~16 MP
     * (decode is sampled, but the JPEG itself and the HAL
     * buffers still cost memory/time), else the smallest
     * available above that.
     */
    fun chooseCaptureSize(sizes: List<IntArray>): IntArray? {
        if (sizes.isEmpty()) return null
        val cap = 16_000_000L
        val within = sizes.filter { it[0].toLong() * it[1] <= cap }
        return if (within.isNotEmpty()) {
            within.maxByOrNull { it[0].toLong() * it[1] }
        } else {
            sizes.minByOrNull { it[0].toLong() * it[1] }
        }
    }

    /**
     * Degrees to rotate captured pixels clockwise so the photo
     * is upright, from the sensor orientation and the display
     * rotation (both clockwise degrees: display 0 = portrait
     * natural). Standard Camera2 JPEG_ORIENTATION formula;
     * front cameras mirror the preview, handled separately.
     */
    fun rotationDegrees(
        sensorOrientation: Int,
        displayDegrees: Int,
        frontFacing: Boolean
    ): Int {
        val raw = if (frontFacing) {
            sensorOrientation + displayDegrees
        } else {
            sensorOrientation - displayDegrees
        }
        return ((raw % 360) + 360) % 360
    }

    /**
     * Display-rotation degrees (Surface.ROTATION_* x 90) for a
     * physical device orientation from OrientationEventListener,
     * or null when unknown (flat / no sensor). The UI is
     * portrait-locked, so the window rotation is always 0 and
     * the physical orientation is the only signal when the
     * user turns the device sideways to shoot.
     *
     * Listener semantics: 0 = natural portrait, 90 = left
     * side at the top (device top pointing right), 180 =
     * upside down, 270 = right side at the top (device top
     * pointing left). Display rotation runs the other way:
     * top pointing left is ROTATION_90, top pointing right is
     * ROTATION_270, hence the negation after rounding to the
     * nearest quarter turn.
     */
    fun displayDegreesFromOrientation(orientation: Int): Int? {
        if (orientation !in 0..359) return null
        val rounded = ((orientation + 45) % 360) / 90 * 90
        return (360 - rounded) % 360
    }

    /**
     * MediaRecorder orientation hint for a clip recorded at
     * [displayDegrees]: same sign rule as the still path
     * ([rotationDegrees]) — front sensor + display, back
     * sensor - display (record 83 #22). The Camera2Video
     * sample's INVERSE_ORIENTATIONS table this used to cite
     * is for a 270-degree back camera, not the front one;
     * with sensor - display for both, portrait and upside
     * down coincidentally matched but sideways front clips
     * came out 180 degrees upside down.
     *
     * Device evidence (0.15.2, back camera, sensor 90): the
     * chat player honors the hint — portrait with hint 90
     * showed upright, landscape with the device top pointing
     * left (display 90) and the same hint 90 showed rotated
     * 90 degrees clockwise, so that case needs hint 0.
     */
    fun videoOrientationHint(
        sensorOrientation: Int,
        displayDegrees: Int,
        frontFacing: Boolean
    ): Int = rotationDegrees(
        sensorOrientation, displayDegrees, frontFacing
    )

    /**
     * Display-rotation degrees for a Surface.ROTATION_*
     * value (0..3 quarter turns clockwise from natural).
     * Seeds the camera's physical-orientation tracking at
     * open time (record 83 #11): opening the camera while
     * the screen is in reverse portrait (ROTATION_180)
     * must start from 180, not 0, or a shutter before the
     * first sensor reading (or while flat) is upside down.
     */
    fun displayDegreesFromSurfaceRotation(rotation: Int): Int =
        ((rotation % 4) + 4) % 4 * 90

    /**
     * TextureView transform rotation for the camera preview
     * at [displayDegrees] (record 83 #11). Camera2 +
     * TextureView's implicit transform assumes ROTATION_0,
     * so in reverse portrait the live preview is 180
     * degrees upside down unless the view itself is rotated
     * 180 around its center. The UI only ever sits at 0 or
     * 180 (portrait / reverse portrait), so anything else
     * needs no transform.
     */
    fun previewRotationDegrees(displayDegrees: Int): Int =
        if (((displayDegrees % 360) + 360) % 360 == 180) 180 else 0

    /**
     * Next (dimension cap, quality) attempts for the compress
     * loop: quality ladder at [MAX_DIMENSION], then shrink
     * the cap by [SHRINK_FACTOR] and repeat, down to
     * [MIN_DIMENSION]. The caller stops at the first attempt
     * whose output fits [TARGET_BYTES]; the last attempt is
     * accepted regardless (it is far below the 2 MiB cap in
     * practice, and PhotoMessage re-checks the hard cap).
     */
    fun compressAttempts(): List<Pair<Int, Int>> {
        val attempts = mutableListOf<Pair<Int, Int>>()
        var cap = MAX_DIMENSION
        while (true) {
            for (q in QUALITY_LADDER) attempts.add(cap to q)
            if (cap <= MIN_DIMENSION) break
            cap = max(MIN_DIMENSION, (cap * SHRINK_FACTOR).roundToInt())
        }
        return attempts
    }
}
