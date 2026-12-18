package jp.poi.atomgadget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Camera2 still capture for the camera screen (0.15.0).
 * No external deps (CameraX would need Gradle artifacts the
 * manual build cannot fetch); minSdk 28 has all of this.
 *
 * Lifecycle: [open] with a preview TextureView whose surface
 * is already available, [capture] for one JPEG, [close] on
 * pause / leaving the screen. All camera callbacks run on a
 * dedicated HandlerThread; listener callbacks are invoked on
 * that thread — the Activity hops to the UI thread itself.
 *
 * The captured JPEG is processed here (sampled decode,
 * rotate upright, mirror front-camera shots to match the
 * preview, downscale + quality ladder per [CameraPhoto])
 * so the caller receives send-ready bytes under the target
 * size. Logs sizes/dimensions only.
 *
 * Video (0.15.2): [startRecording] swaps the session to
 * preview + MediaRecorder surface (H.264 MP4, no audio —
 * keeps the mic free for voice memos and the size budget
 * for picture; audio can come later), [stopRecording]
 * finalizes and hands back send-ready bytes. Max duration
 * and max file size auto-stop and send. Front video is not
 * mirrored (standard camera-file behavior, unlike the
 * still which mirrors to match the preview).
 *
 * Orientation (0.15.3): the UI is portrait / reverse
 * portrait (0.18.21 upside-down演出), so the window
 * rotation never reflects the user turning the device
 * sideways. An OrientationEventListener tracks the
 * physical orientation while the camera screen is open;
 * the value at shutter / recording start decides the still
 * pixel rotation and the video orientation hint, so
 * portrait and both landscape directions come out upright.
 * At open the tracking is seeded from the current display
 * rotation (record 83 #11), so opening in reverse portrait
 * starts at 180 degrees instead of 0 until the first
 * sensor reading (which never arrives while flat).
 *
 * Close races (record 83 #11): every camera resource is
 * published to its field under [stateLock] only if its
 * generation is still current; a resource that loses the
 * race against close() is released by its creator instead
 * of leaking past close()'s snapshot. The recorder is
 * published under stateLock -> recordLock nesting (the
 * only nested order) so close()'s recorder snapshot either
 * includes it or it is never published.
 */
class CameraCapture(private val context: Context) {

    interface Listener {
        /** Preview running; [previewSize] is sensor-orientation. */
        fun onPreviewStarted(previewSize: Size, frontFacing: Boolean)
        /** Send-ready JPEG (downscaled, upright). */
        fun onPhoto(jpeg: ByteArray, width: Int, height: Int)
        /** Recording actually started (encoder running). */
        fun onRecordingStarted()
        /** Send-ready MP4 after a stop that asked to send. */
        fun onVideo(mp4: ByteArray, durationMs: Long)
        fun onError(message: String)
    }

    var listener: Listener? = null

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewSize: Size? = null
    private var sensorOrientation = 90
    private var frontFacing = false
    @Volatile private var captureInFlight = false
    /** Recording session configuring, encoder not yet running. */
    @Volatile private var recordStarting = false
    @Volatile private var closed = true
    // Guards the claim flags and the open/close generation
    // (0.16.1 review #2). Camera objects themselves are
    // touched on the camera thread; close() snapshots them
    // under this lock and tears the snapshot down on that
    // thread, so a reopen can never have its objects closed
    // by the previous generation's teardown.
    private val stateLock = Any()
    @Volatile private var generation = 0

    private fun isCurrent(gen: Int): Boolean =
        !closed && gen == generation

    // Physical device orientation as display-rotation degrees
    // (0 portrait, 90 top pointing left, 180 upside down,
    // 270 top pointing right). Updated by the listener while
    // open; unknown readings (flat) keep the last value.
    @Volatile private var deviceDisplayDegrees = 0
    @Volatile private var lastOrientation = -1
    private var captureDisplayDegrees = 0
    private val orientationListener =
        object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                lastOrientation = orientation
                CameraPhoto.displayDegreesFromOrientation(orientation)
                    ?.let { deviceDisplayDegrees = it }
            }
        }

    // Video state; recorder touched only on the camera
    // thread except close()'s teardown, guarded by recordLock.
    private val recordLock = Any()
    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var recordStartedAtMs = 0L
    private var videoSize: Size? = null
    @Volatile private var recording = false

    val isOpen: Boolean get() = !closed && device != null
    val isFrontFacing: Boolean get() = frontFacing
    val isRecording: Boolean get() = recording

    /**
     * Open the [frontFacing] camera (back by default, or the
     * only camera present) and start preview into [texture].
     * Caller must hold CAMERA permission and pass an available
     * SurfaceTexture sized by the layout.
     */
    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, frontFacing: Boolean) {
        close()
        val gen = synchronized(stateLock) {
            closed = false
            ++generation
        }
        this.frontFacing = frontFacing
        // Seed from the display rotation (record 83 #11):
        // reverse portrait must not shoot as portrait 0
        // before the first sensor reading / while flat.
        @Suppress("DEPRECATION")
        val rotation = (context.getSystemService(
            Context.WINDOW_SERVICE
        ) as WindowManager).defaultDisplay.rotation
        deviceDisplayDegrees =
            CameraPhoto.displayDegreesFromSurfaceRotation(rotation)
        lastOrientation = -1
        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }
        val ht = HandlerThread("camera").also { it.start() }
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        h.post {
            if (!isCurrent(gen)) return@post
            try {
                openOnThread(texture, gen)
            } catch (e: Exception) {
                Log.i(TAG, "camera: open failed ${e.javaClass.simpleName}: ${e.message}")
                if (isCurrent(gen)) {
                    listener?.onError("カメラを開けませんでした")
                }
            }
        }
    }

    private fun openOnThread(texture: SurfaceTexture, gen: Int) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE)
            as CameraManager
        val wanted = if (frontFacing) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        var cameraId: String? = null
        var characteristics: CameraCharacteristics? = null
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            if (cameraId == null) {
                cameraId = id
                characteristics = c
            }
            if (c.get(CameraCharacteristics.LENS_FACING) == wanted) {
                cameraId = id
                characteristics = c
                break
            }
        }
        val id = cameraId ?: run {
            if (isCurrent(gen)) listener?.onError("カメラが見つかりません")
            return
        }
        val chars = characteristics!!
        val front =
            chars.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        val sensor =
            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = chars.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: run {
            if (isCurrent(gen)) {
                listener?.onError("カメラ構成を取得できません")
            }
            return
        }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
        val metrics = context.resources.displayMetrics
        val previewChoice = CameraPhoto.choosePreviewSize(
            previewSizes, metrics.widthPixels, metrics.heightPixels
        ) ?: intArrayOf(1280, 720)
        val previewSize = Size(previewChoice[0], previewChoice[1])

        val captureSizes = map.getOutputSizes(ImageFormat.JPEG)
            ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
        val captureChoice = CameraPhoto.chooseCaptureSize(captureSizes)
            ?: intArrayOf(1920, 1080)
        val captureSize = Size(captureChoice[0], captureChoice[1])
        val videoSizes = map.getOutputSizes(MediaRecorder::class.java)
            ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
        val videoChoice = CameraPhoto.chooseVideoSize(videoSizes)
            ?: intArrayOf(640, 480)
        // Publish scalars only if still current (#11): a
        // close() that already ran must not have its (or a
        // reopened generation's) state overwritten.
        synchronized(stateLock) {
            if (!isCurrent(gen)) return
            frontFacing = front
            sensorOrientation = sensor
            this.previewSize = previewSize
            videoSize = Size(videoChoice[0], videoChoice[1])
        }
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val imageReader = ImageReader.newInstance(
            captureSize.width, captureSize.height,
            ImageFormat.JPEG, 2
        )
        // Publish-or-release (#11): if close() snapshotted
        // reader == null before this assignment, the reader
        // would leak; releasing it here closes that window.
        val readerStale = synchronized(stateLock) {
            if (isCurrent(gen)) {
                reader = imageReader
                false
            } else {
                true
            }
        }
        if (readerStale) {
            try { imageReader.close() } catch (e: Exception) { /* ignore */ }
            return
        }
        imageReader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                null
            }
            if (image == null) {
                if (isCurrent(gen)) {
                    captureInFlight = false
                    listener?.onError("撮影に失敗しました")
                }
                return@setOnImageAvailableListener
            }
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                // Cancel/close during capture drops the
                // photo instead of sending it (review low).
                if (isCurrent(gen)) {
                    processJpeg(bytes, captureDisplayDegrees, gen)
                }
            } catch (e: Exception) {
                Log.i(TAG, "camera: process failed ${e.javaClass.simpleName}: ${e.message}")
                if (isCurrent(gen)) {
                    listener?.onError("写真の処理に失敗しました")
                }
            } finally {
                image.close()
                if (isCurrent(gen)) captureInFlight = false
            }
        }, handler)

        Log.i(
            TAG,
            "camera: opening id=$id front=$front " +
                "sensor=$sensor preview=" +
                "${previewSize.width}x${previewSize.height} capture=" +
                "${captureSize.width}x${captureSize.height} video=" +
                "${videoSize?.width}x${videoSize?.height}"
        )
        val surface = Surface(texture)
        val surfaceStale = synchronized(stateLock) {
            if (isCurrent(gen)) {
                previewSurface = surface
                false
            } else {
                true
            }
        }
        if (surfaceStale) {
            // Reader was published before close(), so
            // close()'s snapshot owns it; only the
            // unpublished surface is ours to release.
            try { surface.release() } catch (e: Exception) { /* ignore */ }
            return
        }
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                // Publish-or-close under the lock (#11): a
                // close() between the check and the assign
                // used to snapshot device == null and leak
                // the opened camera.
                val stale = synchronized(stateLock) {
                    if (isCurrent(gen)) {
                        device = camera
                        false
                    } else {
                        true
                    }
                }
                if (stale) {
                    camera.close()
                    return
                }
                createPreviewSession(camera, gen)
            }

            override fun onDisconnected(camera: CameraDevice) {
                Log.i(TAG, "camera: disconnected")
                camera.close()
                synchronized(stateLock) {
                    if (device === camera) device = null
                }
            }

            override fun onError(camera: CameraDevice, error: Int) {
                Log.i(TAG, "camera: device error $error")
                camera.close()
                synchronized(stateLock) {
                    if (device === camera) device = null
                }
                if (isCurrent(gen)) {
                    listener?.onError("カメラエラー（$error）")
                }
            }
        }, handler)
    }

    /** Preview + still-reader session (photo mode / idle). */
    private fun createPreviewSession(camera: CameraDevice, gen: Int) {
        // Snapshot this generation's surfaces under the lock
        // (#11); a stale generation must not build a session
        // from a reopened generation's fields.
        val surface: Surface
        val imageReader: ImageReader
        synchronized(stateLock) {
            if (!isCurrent(gen)) return
            surface = previewSurface ?: return
            imageReader = reader ?: return
        }
        createSession(
            camera, listOf(surface, imageReader.surface), gen,
            onFailed = {
                if (isCurrent(gen)) {
                    listener?.onError("カメラセッションを開始できません")
                }
            }
        ) { s ->
            startPreview(camera, s, surface)
            previewSize?.let {
                listener?.onPreviewStarted(it, frontFacing)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        camera: CameraDevice,
        surfaces: List<Surface>,
        gen: Int,
        onFailed: () -> Unit,
        // Stale-generation cleanup (record 83 #11): the
        // record path releases its prepared recorder + temp
        // file here. Identity-guarded by the caller; must
        // not touch listener / claim flags, which may
        // already belong to a reopened generation.
        onStale: () -> Unit = {},
        onReady: (CameraCaptureSession) -> Unit
    ) {
        if (!isCurrent(gen)) {
            onStale()
            return
        }
        try {
            camera.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        // Publish-or-close under the lock
                        // (#11), then stale cleanup so a
                        // prepared recorder is not leaked
                        // when close() raced the configure.
                        val stale = synchronized(stateLock) {
                            if (isCurrent(gen)) {
                                session = s
                                false
                            } else {
                                true
                            }
                        }
                        if (stale) {
                            try { s.close() } catch (e: Exception) { /* ignore */ }
                            onStale()
                            return
                        }
                        onReady(s)
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.i(TAG, "camera: session configure failed")
                        try { s.close() } catch (e: Exception) { /* ignore */ }
                        // Caller recovers (review #2): the
                        // record path releases the recorder
                        // and restores preview instead of
                        // leaking both. Stale: same release,
                        // no listener / preview restore (#11).
                        if (isCurrent(gen)) onFailed() else onStale()
                    }
                },
                handler
            )
        } catch (e: Exception) {
            Log.i(TAG, "camera: createSession failed ${e.message}")
            if (isCurrent(gen)) onFailed() else onStale()
        }
    }

    private fun startPreview(
        camera: CameraDevice,
        s: CameraCaptureSession,
        surface: Surface
    ) {
        try {
            val builder = camera.createCaptureRequest(
                CameraDevice.TEMPLATE_PREVIEW
            )
            builder.addTarget(surface)
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            builder.set(
                CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON
            )
            s.setRepeatingRequest(builder.build(), null, handler)
        } catch (e: Exception) {
            Log.i(TAG, "camera: preview failed ${e.message}")
            listener?.onError("プレビューを開始できません")
        }
    }

    /** One still capture; result via [Listener.onPhoto]. */
    fun capture() {
        val gen: Int
        synchronized(stateLock) {
            if (closed || device == null || session == null ||
                reader == null
            ) {
                listener?.onError("カメラが準備できていません")
                return
            }
            if (captureInFlight || recording || recordStarting) return
            captureInFlight = true
            gen = generation
        }
        // Orientation at the shutter, not at processing time.
        captureDisplayDegrees = deviceDisplayDegrees
        handler?.post {
            if (!isCurrent(gen)) return@post
            val camera = device
            val s = session
            val imageReader = reader
            if (camera == null || s == null || imageReader == null) {
                captureInFlight = false
                listener?.onError("カメラが準備できていません")
                return@post
            }
            try {
                val builder = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE
                )
                builder.addTarget(imageReader.surface)
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                builder.set(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON
                )
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    CaptureRequest.FLASH_MODE_OFF
                )
                // Pixels are rotated in processJpeg; keep the
                // HAL from also tagging a rotation we would
                // then apply twice.
                builder.set(CaptureRequest.JPEG_ORIENTATION, 0)
                s.capture(builder.build(), null, handler)
            } catch (e: Exception) {
                if (isCurrent(gen)) captureInFlight = false
                Log.i(TAG, "camera: capture failed ${e.message}")
                if (isCurrent(gen)) {
                    listener?.onError("撮影に失敗しました")
                }
            }
        } ?: run { captureInFlight = false }
    }

    /**
     * Start recording (0.15.2): preview + recorder session,
     * H.264 MP4 without audio, capped by duration and file
     * size (both auto-stop and send). Result via
     * [Listener.onRecordingStarted] / [Listener.onVideo].
     */
    fun startRecording() {
        val gen: Int
        synchronized(stateLock) {
            if (closed || device == null ||
                previewSurface == null || videoSize == null
            ) {
                listener?.onError("カメラが準備できていません")
                return
            }
            // recordStarting closes the double-start window
            // before onConfigured sets recording (review #2).
            if (recording || recordStarting || captureInFlight) return
            recordStarting = true
            gen = generation
        }
        // Orientation at recording start fixes the hint for
        // the whole clip (0.15.3).
        val displayDegrees = deviceDisplayDegrees
        val posted = handler?.post {
            // Snapshot this generation's objects under the
            // lock (#11); stale tasks touch nothing.
            val camera: CameraDevice?
            val surface: Surface?
            val size: Size?
            synchronized(stateLock) {
                if (!isCurrent(gen)) return@post
                camera = device
                surface = previewSurface
                size = videoSize
            }
            if (camera == null || surface == null || size == null) {
                if (isCurrent(gen)) {
                    recordStarting = false
                    listener?.onError("カメラが準備できていません")
                }
                return@post
            }
            try {
                startRecordingOnThread(
                    camera, surface, size, displayDegrees, gen
                )
            } catch (e: Exception) {
                // startRecordingOnThread already released its
                // recorder identity-guarded (#11); only the
                // claim flag / listener / preview restore are
                // generation-scoped here.
                Log.i(TAG, "camera: record start failed ${e.message}")
                if (isCurrent(gen)) {
                    recordStarting = false
                    listener?.onError("録画を開始できませんでした")
                    createPreviewSession(camera, gen)
                }
            }
        }
        if (posted == null) recordStarting = false
    }

    private fun startRecordingOnThread(
        camera: CameraDevice,
        surface: Surface,
        size: Size,
        displayDegrees: Int,
        gen: Int
    ) {
        val file = File(context.cacheDir, "camera-video.mp4")
        val rec = MediaRecorder()
        // Publish-or-release (#11), stateLock -> recordLock:
        // close() bumps the generation under stateLock and
        // only then snapshots the recorder, so either this
        // publish lands first (snapshot owns the recorder)
        // or the generation is already stale and the local
        // recorder is released here, never published.
        val stale = synchronized(stateLock) {
            if (isCurrent(gen)) {
                synchronized(recordLock) {
                    recorder = rec
                    recordFile = file
                }
                false
            } else {
                true
            }
        }
        if (stale) {
            try { rec.release() } catch (e: Exception) { /* ignore */ }
            try { file.delete() } catch (e: Exception) { /* ignore */ }
            return
        }
        try {
            startRecordingPrepared(
                camera, surface, size, displayDegrees, gen, rec, file
            )
        } catch (e: Exception) {
            // Identity-guarded: a close() teardown may have
            // already released this recorder (or a reopened
            // generation may own the field by now).
            synchronized(recordLock) { releaseRecorderIfLocked(rec) }
            throw e
        }
    }

    private fun startRecordingPrepared(
        camera: CameraDevice,
        surface: Surface,
        size: Size,
        displayDegrees: Int,
        gen: Int,
        rec: MediaRecorder,
        file: File
    ) {
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setOutputFile(file.absolutePath)
        rec.setVideoEncodingBitRate(CameraPhoto.videoBitrate())
        rec.setVideoFrameRate(CameraPhoto.VIDEO_FRAME_RATE)
        rec.setVideoSize(size.width, size.height)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        // Front sign flips like stills (record 83 #22).
        val orientationHint = CameraPhoto.videoOrientationHint(
            sensorOrientation, displayDegrees, frontFacing
        )
        rec.setOrientationHint(orientationHint)
        rec.setMaxDuration(CameraPhoto.MAX_VIDEO_MS)
        rec.setMaxFileSize(
            (CameraPhoto.MAX_VIDEO_BYTES - 100_000).toLong()
        )
        rec.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder
                    .MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                what == MediaRecorder
                    .MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
            ) {
                Log.i(TAG, "camera: record auto-stop info=$what")
                stopRecording(send = true)
            }
        }
        rec.setOnErrorListener { _, what, extra ->
            Log.i(TAG, "camera: recorder error what=$what extra=$extra")
            stopRecording(send = false)
            listener?.onError("録画エラーが発生しました")
        }
        rec.prepare()
        val recordSurface = rec.surface
        // The still session must go before the record session
        // can configure with the preview surface. Claim it
        // under the lock (#11): if close() already raced us,
        // the session field is close()'s snapshot (or a
        // reopened generation's) and must not be closed
        // here; abort and let the caller release the
        // recorder identity-guarded.
        val oldSession: CameraCaptureSession?
        synchronized(stateLock) {
            if (!isCurrent(gen)) {
                throw IllegalStateException(
                    "camera closed during record start"
                )
            }
            oldSession = session
            session = null
        }
        try { oldSession?.close() } catch (e: Exception) { /* ignore */ }
        createSession(
            camera, listOf(surface, recordSurface), gen,
            onFailed = {
                // Release the prepared recorder and restore
                // preview (review #2); previously both leaked
                // and the preview stayed frozen.
                synchronized(recordLock) { releaseRecorderIfLocked(rec) }
                recordStarting = false
                listener?.onError("録画を開始できませんでした")
                if (isCurrent(gen)) createPreviewSession(camera, gen)
            },
            onStale = {
                // close() raced the configure (#11): release
                // the prepared recorder + temp file, touch
                // nothing generation-scoped.
                synchronized(recordLock) { releaseRecorderIfLocked(rec) }
            }
        ) { s ->
            try {
                val builder = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_RECORD
                )
                builder.addTarget(surface)
                builder.addTarget(recordSurface)
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
                builder.set(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON
                )
                s.setRepeatingRequest(builder.build(), null, handler)
                synchronized(recordLock) {
                    // A stop/close during configure may have
                    // already released this recorder.
                    if (recorder !== rec) {
                        throw IllegalStateException(
                            "recorder released during configure"
                        )
                    }
                    rec.start()
                    recording = true
                    recordStartedAtMs = System.currentTimeMillis()
                }
                if (isCurrent(gen)) recordStarting = false
                Log.i(
                    TAG,
                    "camera: recording ${size.width}x${size.height} " +
                        "bitrate=${CameraPhoto.videoBitrate()} " +
                        "hint=$orientationHint display=$displayDegrees " +
                        "orientation=$lastOrientation " +
                        "front=$frontFacing"
                )
                if (isCurrent(gen)) listener?.onRecordingStarted()
            } catch (e: Exception) {
                Log.i(TAG, "camera: record session failed ${e.message}")
                synchronized(recordLock) { releaseRecorderIfLocked(rec) }
                if (isCurrent(gen)) recordStarting = false
                if (isCurrent(gen)) {
                    listener?.onError("録画を開始できませんでした")
                    createPreviewSession(camera, gen)
                }
            }
        }
    }

    /**
     * Stop recording; [send] hands the MP4 to
     * [Listener.onVideo], otherwise it is discarded. Either
     * way the preview session is restored (the caller may
     * already be leaving the screen; close() then wins).
     */
    fun stopRecording(send: Boolean) {
        if (!recording && !recordStarting && recorder == null) return
        val gen = generation
        handler?.post { stopRecordingOnThread(send, gen) }
            ?: stopRecordingOnThread(send, gen)
    }

    private fun stopRecordingOnThread(send: Boolean, gen: Int) {
        if (!isCurrent(gen)) return
        val bytes: ByteArray?
        val durationMs: Long
        synchronized(recordLock) {
            if (!recording && recorder == null) return
            durationMs = if (recordStartedAtMs > 0) {
                System.currentTimeMillis() - recordStartedAtMs
            } else {
                0L
            }
            var stopped = false
            try {
                if (recording) {
                    recorder?.stop()
                    stopped = true
                }
            } catch (e: Exception) {
                // Too-short recordings throw here; the file
                // has no moov atom and is unusable.
                Log.i(TAG, "camera: record stop failed ${e.message}")
            }
            recording = false
            recordStartedAtMs = 0L
            bytes = if (send && stopped) {
                try {
                    recordFile?.takeIf { it.exists() }?.readBytes()
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            releaseRecorderLocked()
        }
        recordStarting = false
        // Cancel/close after the stop was queued drops the
        // clip instead of sending it (review low).
        if (send && !isCurrent(gen)) {
            Log.i(TAG, "camera: recording dropped, screen left")
            return
        }
        if (send) {
            when {
                bytes == null || bytes.isEmpty() ->
                    listener?.onError("録画に失敗しました")
                bytes.size > CameraPhoto.MAX_VIDEO_BYTES ->
                    listener?.onError("動画が大きすぎて送信できません")
                else -> {
                    Log.i(
                        TAG,
                        "camera: recorded mp4=${bytes.size}B " +
                            "duration=${durationMs}ms front=$frontFacing"
                    )
                    listener?.onVideo(bytes, durationMs)
                }
            }
        } else {
            Log.i(TAG, "camera: recording discarded duration=${durationMs}ms")
        }
        if (isCurrent(gen)) {
            device?.let { createPreviewSession(it, gen) }
        }
    }

    /**
     * Release only if [rec] is still the live recorder: a
     * stale generation's failure/teardown must never kill
     * a reopened generation's recording. Caller holds
     * [recordLock].
     */
    private fun releaseRecorderIfLocked(rec: MediaRecorder?) {
        if (rec != null && recorder === rec) releaseRecorderLocked()
    }

    /** Caller holds [recordLock]. */
    private fun releaseRecorderLocked() {
        try { recorder?.reset() } catch (e: Exception) { /* ignore */ }
        try { recorder?.release() } catch (e: Exception) { /* ignore */ }
        recorder = null
        try { recordFile?.delete() } catch (e: Exception) { /* ignore */ }
        recordFile = null
        recording = false
        recordStartedAtMs = 0L
    }

    /**
     * Decode (sampled), rotate upright, mirror front shots,
     * downscale and compress to the target size. Runs on the
     * camera thread.
     */
    private fun processJpeg(raw: ByteArray, displayDegrees: Int, gen: Int) {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            listener?.onError("写真を読み取れませんでした")
            return
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = CameraPhoto.sampleSize(
                bounds.outWidth, bounds.outHeight,
                CameraPhoto.MAX_DIMENSION
            )
        }
        var bitmap = BitmapFactory.decodeByteArray(
            raw, 0, raw.size, options
        ) ?: run {
            listener?.onError("写真を読み取れませんでした")
            return
        }
        // Display is portrait-locked (manifest); the physical
        // orientation at the shutter decides the rotation, so
        // sideways shots are upright too (0.15.3).
        val degrees = CameraPhoto.rotationDegrees(
            sensorOrientation, displayDegrees, frontFacing
        )
        if (degrees != 0 || frontFacing) {
            val matrix = Matrix()
            // Rotate upright first, then mirror front shots
            // (post* applies later ops outside earlier ones, so
            // this order is rotate-then-mirror). Mirror-then-
            // rotate composes to the same reflection rotated
            // 180 degrees: the 0.15.0 front photo came out
            // upside down while the back photo was correct.
            if (degrees != 0) matrix.postRotate(degrees.toFloat())
            if (frontFacing) matrix.postScale(-1f, 1f)
            val rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height,
                matrix, true
            )
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        var result: ByteArray? = null
        var outWidth = bitmap.width
        var outHeight = bitmap.height
        for ((cap, quality) in CameraPhoto.compressAttempts()) {
            val dims = CameraPhoto.fitWithin(
                bitmap.width, bitmap.height, cap
            )
            val scaled = if (dims[0] == bitmap.width &&
                dims[1] == bitmap.height
            ) {
                bitmap
            } else {
                Bitmap.createScaledBitmap(bitmap, dims[0], dims[1], true)
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (scaled !== bitmap) scaled.recycle()
            result = out.toByteArray()
            outWidth = dims[0]
            outHeight = dims[1]
            if (result.size <= CameraPhoto.TARGET_BYTES) break
        }
        bitmap.recycle()
        val jpeg = result ?: run {
            listener?.onError("写真の圧縮に失敗しました")
            return
        }
        Log.i(
            TAG,
            "camera: captured raw=${raw.size}B " +
                "${bounds.outWidth}x${bounds.outHeight} -> " +
                "jpeg=${jpeg.size}B ${outWidth}x$outHeight " +
                "rot=$degrees display=$displayDegrees " +
                "orientation=$lastOrientation front=$frontFacing"
        )
        if (isCurrent(gen)) {
            listener?.onPhoto(jpeg, outWidth, outHeight)
        } else {
            Log.i(TAG, "camera: photo dropped, screen left")
        }
    }

    fun close() {
        // Snapshot + invalidate the generation first
        // (0.16.1 review #2): callbacks from this
        // generation then drop their results, and the
        // teardown below only ever closes this snapshot,
        // never a reopened generation's objects.
        val oldSession: CameraCaptureSession?
        val oldDevice: CameraDevice?
        val oldReader: ImageReader?
        val oldSurface: Surface?
        val oldHandler: Handler?
        val oldThread: HandlerThread?
        synchronized(stateLock) {
            closed = true
            generation++
            captureInFlight = false
            recordStarting = false
            oldSession = session; session = null
            oldDevice = device; device = null
            oldReader = reader; reader = null
            oldSurface = previewSurface; previewSurface = null
            oldHandler = handler; handler = null
            oldThread = thread; thread = null
        }
        orientationListener.disable()
        val oldRecorder = synchronized(recordLock) { recorder }
        fun teardown() {
            // Discard any in-flight recording; the file is
            // not sent when the screen is left / paused
            // mid-record. Identity-guarded so a timed-out
            // teardown cannot kill a reopened recording.
            synchronized(recordLock) {
                if (oldRecorder != null && recorder === oldRecorder) {
                    if (recording) {
                        try { recorder?.stop() } catch (e: Exception) { /* ignore */ }
                    }
                    releaseRecorderLocked()
                }
            }
            try { oldSession?.close() } catch (e: Exception) { /* ignore */ }
            try { oldDevice?.close() } catch (e: Exception) { /* ignore */ }
            try { oldReader?.close() } catch (e: Exception) { /* ignore */ }
            try { oldSurface?.release() } catch (e: Exception) { /* ignore */ }
        }
        if (oldHandler == null || oldThread == null ||
            Thread.currentThread() === oldThread
        ) {
            teardown()
        } else {
            // Run teardown on the camera thread (where the
            // objects live) and wait boundedly, so a camera
            // flip's reopen does not race the old device
            // still being open at the HAL.
            val done = CountDownLatch(1)
            oldHandler.post {
                try { teardown() } finally { done.countDown() }
            }
            try {
                if (!done.await(1500, TimeUnit.MILLISECONDS)) {
                    Log.i(TAG, "camera: close teardown timed out")
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        oldThread?.quitSafely()
    }

    companion object {
        private const val TAG = "AtomGadget"
    }
}
