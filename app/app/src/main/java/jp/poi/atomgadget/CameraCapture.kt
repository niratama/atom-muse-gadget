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
import java.io.ByteArrayOutputStream
import java.io.File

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
 * Orientation (0.15.3): the UI is portrait-locked, so the
 * window rotation never reflects the user turning the
 * device sideways. An OrientationEventListener tracks the
 * physical orientation while the camera screen is open;
 * the value at shutter / recording start decides the still
 * pixel rotation and the video orientation hint, so
 * portrait and both landscape directions come out upright.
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
    private var captureInFlight = false
    @Volatile private var closed = true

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
        closed = false
        this.frontFacing = frontFacing
        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }
        val ht = HandlerThread("camera").also { it.start() }
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        h.post {
            try {
                openOnThread(texture)
            } catch (e: Exception) {
                Log.i(TAG, "camera: open failed ${e.javaClass.simpleName}: ${e.message}")
                listener?.onError("カメラを開けませんでした")
            }
        }
    }

    private fun openOnThread(texture: SurfaceTexture) {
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
            listener?.onError("カメラが見つかりません")
            return
        }
        val chars = characteristics!!
        frontFacing =
            chars.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        sensorOrientation =
            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = chars.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: run {
            listener?.onError("カメラ構成を取得できません")
            return
        }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
        val metrics = context.resources.displayMetrics
        val previewChoice = CameraPhoto.choosePreviewSize(
            previewSizes, metrics.widthPixels, metrics.heightPixels
        ) ?: intArrayOf(1280, 720)
        val previewSize = Size(previewChoice[0], previewChoice[1])
        this.previewSize = previewSize
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)

        val captureSizes = map.getOutputSizes(ImageFormat.JPEG)
            ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
        val captureChoice = CameraPhoto.chooseCaptureSize(captureSizes)
            ?: intArrayOf(1920, 1080)
        val captureSize = Size(captureChoice[0], captureChoice[1])
        val videoSizes = map.getOutputSizes(MediaRecorder::class.java)
            ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
        val videoChoice = CameraPhoto.chooseVideoSize(videoSizes)
            ?: intArrayOf(640, 480)
        videoSize = Size(videoChoice[0], videoChoice[1])
        val imageReader = ImageReader.newInstance(
            captureSize.width, captureSize.height,
            ImageFormat.JPEG, 2
        )
        reader = imageReader
        imageReader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                null
            }
            if (image == null) {
                captureInFlight = false
                listener?.onError("撮影に失敗しました")
                return@setOnImageAvailableListener
            }
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                processJpeg(bytes, captureDisplayDegrees)
            } catch (e: Exception) {
                Log.i(TAG, "camera: process failed ${e.javaClass.simpleName}: ${e.message}")
                listener?.onError("写真の処理に失敗しました")
            } finally {
                image.close()
                captureInFlight = false
            }
        }, handler)

        Log.i(
            TAG,
            "camera: opening id=$id front=$frontFacing " +
                "sensor=$sensorOrientation preview=" +
                "${previewSize.width}x${previewSize.height} capture=" +
                "${captureSize.width}x${captureSize.height} video=" +
                "${videoSize?.width}x${videoSize?.height}"
        )
        val surface = Surface(texture)
        previewSurface = surface
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) {
                    camera.close()
                    return
                }
                device = camera
                createPreviewSession(camera)
            }

            override fun onDisconnected(camera: CameraDevice) {
                Log.i(TAG, "camera: disconnected")
                camera.close()
                if (device === camera) device = null
            }

            override fun onError(camera: CameraDevice, error: Int) {
                Log.i(TAG, "camera: device error $error")
                camera.close()
                if (device === camera) device = null
                listener?.onError("カメラエラー（$error）")
            }
        }, handler)
    }

    /** Preview + still-reader session (photo mode / idle). */
    private fun createPreviewSession(camera: CameraDevice) {
        val surface = previewSurface ?: return
        val imageReader = reader ?: return
        createSession(camera, listOf(surface, imageReader.surface)) { s ->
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
        onReady: (CameraCaptureSession) -> Unit
    ) {
        try {
            camera.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (closed) {
                            s.close()
                            return
                        }
                        session = s
                        onReady(s)
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.i(TAG, "camera: session configure failed")
                        listener?.onError("カメラセッションを開始できません")
                    }
                },
                handler
            )
        } catch (e: Exception) {
            Log.i(TAG, "camera: createSession failed ${e.message}")
            listener?.onError("カメラセッションを開始できません")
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
        val camera = device
        val s = session
        val imageReader = reader
        if (closed || camera == null || s == null || imageReader == null) {
            listener?.onError("カメラが準備できていません")
            return
        }
        if (captureInFlight || recording) return
        captureInFlight = true
        // Orientation at the shutter, not at processing time.
        captureDisplayDegrees = deviceDisplayDegrees
        handler?.post {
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
                captureInFlight = false
                Log.i(TAG, "camera: capture failed ${e.message}")
                listener?.onError("撮影に失敗しました")
            }
        }
    }

    /**
     * Start recording (0.15.2): preview + recorder session,
     * H.264 MP4 without audio, capped by duration and file
     * size (both auto-stop and send). Result via
     * [Listener.onRecordingStarted] / [Listener.onVideo].
     */
    fun startRecording() {
        val camera = device
        val surface = previewSurface
        val size = videoSize
        if (closed || camera == null || surface == null || size == null) {
            listener?.onError("カメラが準備できていません")
            return
        }
        if (recording || captureInFlight) return
        // Orientation at recording start fixes the hint for
        // the whole clip (0.15.3).
        val displayDegrees = deviceDisplayDegrees
        handler?.post {
            try {
                startRecordingOnThread(
                    camera, surface, size, displayDegrees
                )
            } catch (e: Exception) {
                Log.i(TAG, "camera: record start failed ${e.message}")
                synchronized(recordLock) { releaseRecorderLocked() }
                listener?.onError("録画を開始できませんでした")
                if (!closed) device?.let { createPreviewSession(it) }
            }
        }
    }

    private fun startRecordingOnThread(
        camera: CameraDevice,
        surface: Surface,
        size: Size,
        displayDegrees: Int
    ) {
        val file = File(context.cacheDir, "camera-video.mp4")
        val rec = MediaRecorder()
        synchronized(recordLock) {
            recorder = rec
            recordFile = file
        }
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setOutputFile(file.absolutePath)
        rec.setVideoEncodingBitRate(CameraPhoto.videoBitrate())
        rec.setVideoFrameRate(CameraPhoto.VIDEO_FRAME_RATE)
        rec.setVideoSize(size.width, size.height)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        val orientationHint = CameraPhoto.videoOrientationHint(
            sensorOrientation, displayDegrees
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
        // can configure with the preview surface.
        try { session?.close() } catch (e: Exception) { /* ignore */ }
        session = null
        createSession(camera, listOf(surface, recordSurface)) { s ->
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
                    rec.start()
                    recording = true
                    recordStartedAtMs = System.currentTimeMillis()
                }
                Log.i(
                    TAG,
                    "camera: recording ${size.width}x${size.height} " +
                        "bitrate=${CameraPhoto.videoBitrate()} " +
                        "hint=$orientationHint display=$displayDegrees " +
                        "orientation=$lastOrientation " +
                        "front=$frontFacing"
                )
                listener?.onRecordingStarted()
            } catch (e: Exception) {
                Log.i(TAG, "camera: record session failed ${e.message}")
                synchronized(recordLock) { releaseRecorderLocked() }
                listener?.onError("録画を開始できませんでした")
                if (!closed) createPreviewSession(camera)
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
        if (!recording && recorder == null) return
        handler?.post { stopRecordingOnThread(send) }
            ?: stopRecordingOnThread(send)
    }

    private fun stopRecordingOnThread(send: Boolean) {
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
        if (!closed) device?.let { createPreviewSession(it) }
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
    private fun processJpeg(raw: ByteArray, displayDegrees: Int) {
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
        listener?.onPhoto(jpeg, outWidth, outHeight)
    }

    fun close() {
        closed = true
        captureInFlight = false
        orientationListener.disable()
        // Discard any in-flight recording; the file is not
        // sent when the screen is left / paused mid-record.
        synchronized(recordLock) {
            if (recording) {
                try { recorder?.stop() } catch (e: Exception) { /* ignore */ }
            }
            releaseRecorderLocked()
        }
        try { session?.close() } catch (e: Exception) { /* ignore */ }
        session = null
        try { device?.close() } catch (e: Exception) { /* ignore */ }
        device = null
        try { reader?.close() } catch (e: Exception) { /* ignore */ }
        reader = null
        try { previewSurface?.release() } catch (e: Exception) { /* ignore */ }
        previewSurface = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    companion object {
        private const val TAG = "AtomGadget"
    }
}
