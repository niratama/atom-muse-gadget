package jp.poi.atomgadget

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * UI only: the gadget runtime lives in GadgetService/
 * GadgetRuntime so it survives this Activity.
 *
 * 0.13.0 redesign (38-UI-REDESIGN.md): dark main screen with a
 * large avatar, state label (hidden while idle), reply in a
 * rounded chat bubble (tap -> history), and round bottom
 * buttons (settings / chat / camera / TTS toggle). History
 * (last 16 turns) and an Android-style settings list are
 * in-app views in this single Activity — no extra Activity to
 * keep bound to the runtime; system back returns to main.
 * Version / Wi-Fi / battery lines moved off main to settings.
 * Idle screensaver (clock + dim avatar after ~2 min) and
 * window auto-brightness (bright recording, dim idle) live
 * here; both only act while resumed.
 *
 * 0.14.0: the avatar is a muted looping video per state
 * (assets/avatar/ mp4 files) on a black panel, double-buffered
 * TextureView + MediaPlayer so a state switch only becomes
 * visible once the new clip renders its first frame. The
 * per-state PNG stays underneath as poster/fallback. The
 * old bob/sway/nod/zoom transforms are gone (the clips
 * already move; recording is a face close-up). Playback
 * pauses off-main / under the screensaver / on pause.
 *
 * 0.15.0: camera screen (Camera2 preview + shutter, see
 * CameraCapture.kt). A shot is downscaled/compressed and
 * sent as an image chat turn; the reply lands on the main
 * screen with the usual display + TTS.
 */
class MainActivity : Activity() {

    private enum class Screen { MENU, MAIN, HISTORY, SETTINGS, LOG, CAMERA }

    private var screen = Screen.MAIN
    private lateinit var menuView: View
    private lateinit var mainView: View
    private lateinit var pageMarkerView: LinearLayout
    private lateinit var pageMarkerSegments: Array<View>
    private lateinit var pageMarkerBadge: View
    private var unreadReplyBadge = false
    private var voiceRecording = false
    private lateinit var historyView: View
    private lateinit var settingsView: View
    private lateinit var logScreenView: View
    private lateinit var cameraView: View
    private lateinit var cameraPreview: TextureView
    private lateinit var cameraStatusView: TextView
    private lateinit var shutterButton: FrameLayout
    private lateinit var shutterIconView: ImageView
    private val cameraCapture by lazy { CameraCapture(this) }
    private var cameraFrontFacing = false
    /** Camera screen mode (0.15.2): false photo, true video. */
    private var cameraVideoMode = false
    private var cameraRecording = false
    private var cameraRecordStartedAtMs = 0L
    private lateinit var cameraModePhotoButton: TextView
    private lateinit var cameraModeVideoButton: TextView
    private lateinit var cameraFlipButton: FrameLayout
    private lateinit var cameraCancelButton: FrameLayout
    private lateinit var logScroll: ScrollView
    private lateinit var historyList: LinearLayout
    private lateinit var historyScroll: ScrollView

    // Main screen
    private lateinit var avatarView: ImageView
    /** Double-buffered video surfaces over the poster PNG. */
    private lateinit var avatarVideoViews: Array<TextureView>
    private lateinit var avatarBorderView: View
    private lateinit var headsetIconView: ImageView
    private lateinit var stateLabelView: TextView
    private lateinit var replyBubble: LinearLayout
    private lateinit var replyView: TextView
    private lateinit var meterRow: LinearLayout
    private lateinit var recordingView: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var confirmButton: Button
    private lateinit var confirmPromptView: TextView
    private lateinit var a11yPromptView: TextView
    private lateinit var a11yPromptButton: Button
    private lateinit var ttsButtonIcon: FrameLayout
    private lateinit var ttsIconView: ImageView
    private lateinit var screensaverView: FrameLayout
    private lateinit var screensaverClock: TextView
    private lateinit var screensaverDate: TextView
    private lateinit var screensaverAvatar: ImageView

    // Settings screen (summaries written by the runtime)
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var tokenStateView: TextView
    private lateinit var micStateView: TextView
    private lateinit var cameraStateView: TextView
    private lateinit var locationStateView: TextView
    private lateinit var batteryOptView: TextView
    private lateinit var wifiStateView: TextView
    private lateinit var pttStateView: TextView
    private lateinit var headsetStateView: TextView
    private lateinit var headsetConnView: TextView
    private lateinit var accessibilityStateView: TextView
    private lateinit var replyFontSizeView: TextView
    private lateinit var sideChatView: TextView
    private lateinit var ttsStateView: TextView
    private lateinit var speakAllStateView: TextView
    private lateinit var ttsEngineView: TextView
    private lateinit var ttsVoiceView: TextView
    private lateinit var ttsPitchView: TextView
    private lateinit var ttsRateView: TextView
    private lateinit var tokenInput: EditText

    private val avatarBitmaps = mutableMapOf<String, Bitmap?>()
    /** Last state from the runtime; [avatarState] is what is
     *  actually shown (waking override applied). */
    private var runtimeAvatarState: AvatarState = AvatarState.DARK
    private var avatarState: AvatarState = AvatarState.DARK
    private var avatarShown = false
    private var wakingUntilMs = 0L
    private var touchUntilMs = 0L
    private var headsetPlugged = false
    private var pairingConfirm = false

    // Ticker (0.12.3 avatar motion; since 0.14.0 only waking
    // expiry + idle screensaver/clock): runs only while resumed.
    private val motionHandler = Handler(Looper.getMainLooper())
    private var motionRunning = false
    private var resumed = false

    // Avatar video (0.14.0), main-thread only. Two slots
    // alternate: the pending slot prepares invisibly and
    // swaps in on first rendered frame; the old slot is then
    // released. Generation guards stale async callbacks.
    private val videoPlayers = arrayOfNulls<MediaPlayer>(2)
    private val videoSurfaces = arrayOfNulls<Surface>(2)
    private val videoPrepared = BooleanArray(2)
    private val videoSizes = arrayOfNulls<IntArray>(2)
    private var activeVideoSlot = -1
    private var pendingVideoSlot = -1
    private var currentVideoAsset: String? = null
    private var pendingVideoAsset: String? = null
    private var desiredVideoAsset: String? = null
    private var videoGeneration = 0
    private val failedVideoAssets = mutableSetOf<String>()

    // Screensaver / interaction (0.13.0)
    private var lastInteractionMs = SystemClock.uptimeMillis()
    private var screensaverShowing = false
    private var swallowUntilUp = false
    private var screensaverClockText = ""
    // Cached (0.13.10, review #7): the motion tick used to
    // allocate a SimpleDateFormat every 50 ms while the
    // screensaver showed. Main-thread only, like the tick.
    private val screensaverClockFmt =
        SimpleDateFormat("HH:mm", Locale.JAPAN)
    private val screensaverDateFmt =
        SimpleDateFormat("M月d日（E）", Locale.JAPAN)
    /** True while motionTick.run is on the stack. */
    private var inMotionTick = false

    private var flickDownX = 0f
    private var flickDownY = 0f
    private var flickConsumed = false
    private var sendQueueCount = 0
    private var runtime: GadgetRuntime? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val rt = (service as GadgetService.LocalBinder).runtime
            runtime = rt
            bound = true
            rt.uiListener = uiListener
            // Paint the current state (the runtime kept it while no
            // Activity existed).
            statusView.text = rt.statusText
            logView.text = rt.logText()
            tokenStateView.text = rt.tokenStateText
            micStateView.text = rt.micStateText
            wifiStateView.text = rt.wifiStateText
            pttStateView.text = rt.pttStateText
            headsetStateView.text = rt.headsetStateText
            if (rt.headsetDetailText.isNotEmpty()) {
                accessibilityStateView.text = rt.headsetDetailText
            }
            setA11yPrompt(rt.headsetA11yPrompt)
            setHeadsetPlugged(rt.headsetPlugged)
            replyView.text = ReplyBubble.displayText(rt.lastReplyText)
            sendQueueCount = rt.sendQueueCount()
            setAvatar(rt.avatarState)
            setConfirmEnabled(rt.confirmEnabled)
            refreshTtsUi()
            if (screen == Screen.HISTORY) rebuildHistory()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            runtime?.uiListener = null
            runtime = null
            bound = false
        }
    }

    private val uiListener = object : GadgetRuntime.UiListener {
        override fun onLog(text: String) = runOnUiThread { logView.text = text }
        override fun onStatus(text: String) = runOnUiThread { statusView.text = text }
        override fun onTokenState(text: String) = runOnUiThread { tokenStateView.text = text }
        override fun onMicState(text: String) = runOnUiThread { micStateView.text = text }
        override fun onConfirmEnabled(enabled: Boolean) =
            runOnUiThread { setConfirmEnabled(enabled) }
        override fun onBluetoothOff() = runOnUiThread {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
        }
        override fun onWifiState(text: String) = runOnUiThread { wifiStateView.text = text }
        override fun onReply(text: String) = runOnUiThread {
            replyView.text = text
            // 0.18.0: reply while on menu/settings stays put
            // and badges the main dot (owner choice).
            if (PagerPolicy.badgeOnReply(pageOf(screen))) {
                unreadReplyBadge = true
                refreshPageDots()
            }
            noteInteraction()
            hideScreensaver()
            if (screen == Screen.HISTORY) rebuildHistory()
        }
        override fun onReplyCleared() = runOnUiThread {
            // Voice start / side-chat switch (0.16.2): clear
            // to empty instead of the stale reply (0.18.1).
            // No interaction/screensaver side effects: voice
            // start wakes via the recording meter, and a
            // chat switch is already a UI interaction.
            replyView.text = ReplyBubble.PLACEHOLDER
        }
        override fun onPttState(text: String) = runOnUiThread { pttStateView.text = text }
        override fun onHeadsetState(text: String) =
            runOnUiThread { headsetStateView.text = text }
        override fun onHeadsetDetail(text: String) =
            runOnUiThread { accessibilityStateView.text = text }
        override fun onHeadsetA11yPrompt(show: Boolean) =
            runOnUiThread { setA11yPrompt(show) }
        override fun onAvatarState(state: AvatarState) =
            runOnUiThread { setAvatar(state) }
        override fun onHeadsetPlugged(plugged: Boolean) =
            runOnUiThread { setHeadsetPlugged(plugged) }
        override fun onHistoryUpdated() = runOnUiThread {
            if (screen == Screen.HISTORY) rebuildHistory()
        }
        override fun onSideChatListUpdated() = runOnUiThread {
            refreshSideChatSummary()
        }
        override fun onSendQueueChanged(count: Int) = runOnUiThread {
            sendQueueCount = count
            updateStateLabel(avatarState)
        }
        override fun onRecordingLevel(
            active: Boolean, fraction: Float, elapsedMs: Long
        ) = runOnUiThread {
            meterRow.visibility = if (active) View.VISIBLE else View.GONE
            // State label overlays the avatar bottom (0.18.4);
            // lift it above the recording meter row.
            if (::stateLabelView.isInitialized) {
                (stateLabelView.layoutParams as?
                    FrameLayout.LayoutParams)?.let { lp ->
                    lp.bottomMargin = dp(if (active) 36 else 6)
                    stateLabelView.layoutParams = lp
                }
            }
            if (active && !voiceRecording &&
                (screen == Screen.MENU || screen == Screen.SETTINGS)
            ) {
                // Recording start returns to main (0.18.0).
                showScreen(Screen.MAIN)
            }
            voiceRecording = active
            if (active) {
                // PTT / headset toggle wakes the screensaver.
                noteInteraction()
                hideScreensaver()
                recordingView.text =
                    "● ${elapsedMs / 1000}.${(elapsedMs % 1000) / 100}s"
                levelBar.progress = (fraction * 100).toInt()
                // Border glow follows the level (0.12.3). The
                // recording clip is a face close-up, so the
                // old zoom pulse / nod are gone (0.14.0).
                if (::avatarBorderView.isInitialized) {
                    avatarBorderView.alpha =
                        0.55f + 0.45f * fraction.coerceIn(0f, 1f)
                }
            }
        }
    }

    /** Screen off/on for the waking face (0.13.0). */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> screenWasOff = true
                Intent.ACTION_SCREEN_ON -> {
                    if (resumed && screenWasOff) {
                        screenWasOff = false
                        triggerWaking()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep-screen-on is only a convenience while this screen
        // is up; the gadget does not depend on it. The idle
        // screensaver dims instead of letting it sleep.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        })

        // Location (BLE scan results on Android 9) and microphone
        // (PTT voice) are both runtime permissions at targetSdk
        // 28; ask for whichever are missing in one dialog, then
        // start the service either way.
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (missing.isEmpty()) {
            startGadgetService()
        } else {
            requestPermissions(missing.toTypedArray(), REQ_LOCATION)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        noteInteraction()
        if (screenWasOff) {
            screenWasOff = false
            triggerWaking()
        }
        startAvatarMotion()
        resumeAvatarVideo()
        applyBrightness()
        runtime?.refreshMicState()
        runtime?.refreshPttState()
        // Re-check plug + accessibility (user may have just
        // toggled either in Settings) and the wake lock.
        runtime?.refreshHeadsetState()
        refreshAccessibilityState()
        refreshBatteryOptSummary()
        refreshCameraState()
        refreshLocationState()
        refreshTtsUi()
        if (screen == Screen.CAMERA) startCameraIfReady()
    }

    override fun onPause() {
        resumed = false
        // Pause avatar animation: screen off / covered costs
        // no ticker wakeups. Restore system brightness.
        stopAvatarMotion()
        pauseAvatarVideo()
        cameraRecording = false
        motionHandler.removeCallbacks(cameraRecordTicker)
        cameraCapture.close()
        hideScreensaver()
        setWindowBrightness(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        )
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) screenWasOff = true
        super.onPause()
    }

    override fun onDestroy() {
        cameraCapture.close()
        releaseAvatarVideo()
        try { unregisterReceiver(screenReceiver) } catch (e: Exception) { /* ignore */ }
        runtime?.uiListener = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    override fun onBackPressed() {
        when {
            screensaverShowing -> {
                hideScreensaver()
                noteInteraction()
            }
            screen == Screen.LOG -> showScreen(Screen.SETTINGS)
            screen != Screen.MAIN -> showScreen(Screen.MAIN)
            else -> super.onBackPressed()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (screensaverShowing) {
            // First tap only wakes; swallow the whole gesture so
            // it cannot also press a button underneath.
            hideScreensaver()
            noteInteraction()
            if (ev.action != MotionEvent.ACTION_UP &&
                ev.action != MotionEvent.ACTION_CANCEL
            ) {
                swallowUntilUp = true
            }
            return true
        }
        if (swallowUntilUp) {
            if (ev.action == MotionEvent.ACTION_UP ||
                ev.action == MotionEvent.ACTION_CANCEL
            ) {
                swallowUntilUp = false
            }
            return true
        }
        if (ev.action == MotionEvent.ACTION_DOWN) {
            noteInteraction()
            flickDownX = ev.rawX; flickDownY = ev.rawY
            flickConsumed = false
        }
        // Horizontal flick paging (0.18.0). Only on pager
        // pages, never while recording or in camera/history/
        // log overlays. Decision on UP with PagerPolicy
        // (horizontal >=48dp and >=2x vertical), so taps,
        // long-press and vertical scrolls pass through; a
        // consumed flick swallows UP so no click fires under it.
        if (ev.action == MotionEvent.ACTION_UP && !flickConsumed &&
            (screen == Screen.MENU || screen == Screen.MAIN ||
                screen == Screen.SETTINGS) &&
            !voiceRecording && avatarState != AvatarState.RECORDING
        ) {
            val target = PagerPolicy.target(
                pageOf(screen),
                ev.rawX - flickDownX, ev.rawY - flickDownY,
                dp(48).toFloat()
            )
            if (target != null) {
                flickConsumed = true
                showScreen(screenOf(target))
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) startGadgetService()
        if (requestCode == REQ_CAMERA) {
            refreshCameraState()
            if (grantResults.firstOrNull() ==
                PackageManager.PERMISSION_GRANTED
            ) {
                showScreen(Screen.CAMERA)
            } else {
                Toast.makeText(
                    this, "カメラ権限が必要です", Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT && resultCode == RESULT_OK) {
            runtime?.retryBle()
        }
    }

    private fun startGadgetService() {
        val intent = Intent(this, GadgetService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun stopGadgetService() {
        runtime?.uiListener = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        runtime = null
        stopService(Intent(this, GadgetService::class.java))
        statusView.text = "service stopped"
    }

    // ---------------------------------------------------------- prefs
    private fun uiPrefs() = getSharedPreferences("ui", Context.MODE_PRIVATE)

    private fun replyFontSize(): ReplyFontSize =
        // 0.18.2: font size only (frame fixed at large).
        // Fall back to the former reply_frame_size pref so
        // an existing small/medium/large choice carries
        // over as the same-named font size; default small.
        ReplyFontSize.fromPref(
            uiPrefs().getString("reply_font_size", null)
                ?: uiPrefs().getString("reply_frame_size", null)
        )

    private fun ttsEnabled(): Boolean =
        runtime?.isTtsEnabled() ?: uiPrefs().getBoolean("tts_enabled", true)

    private fun setTtsEnabled(enabled: Boolean) {
        val rt = runtime
        if (rt != null) {
            rt.setTtsEnabled(enabled)
        } else {
            uiPrefs().edit().putBoolean("tts_enabled", enabled).apply()
        }
        refreshTtsUi()
    }

    private fun refreshTtsUi() {
        if (!::ttsButtonIcon.isInitialized) return
        val on = ttsEnabled()
        setIcon(ttsIconView, if (on) "ic_volume_up" else "ic_volume_off")
        ttsButtonIcon.background = circleBg(
            if (on) COLOR_ACCENT else COLOR_MUTED, filled = false
        )
        ttsButtonIcon.contentDescription =
            if (on) "読み上げ ON（タップでOFF）" else "読み上げ OFF（タップでON）"
        if (::ttsStateView.isInitialized) {
            ttsStateView.text = if (on) "ON" else "OFF"
        }
        if (::speakAllStateView.isInitialized) {
            speakAllStateView.text =
                if (speakAllEnabled()) "ON" else "OFF"
        }
        if (::ttsEngineView.isInitialized) {
            ttsEngineView.text = SanottsPrefs.labelFor(ttsEngine())
        }
        if (::ttsVoiceView.isInitialized) {
            ttsVoiceView.text = runtime?.ttsVoiceLabel()
                ?: SystemTtsPrefs.voiceLabel(
                    uiPrefs().getString("tts_voice_name", null)
                )
        }
        if (::ttsPitchView.isInitialized) {
            ttsPitchView.text = SystemTtsPrefs.labelFor(
                runtime?.ttsPitch() ?: SystemTtsPrefs.normalizePitch(
                    uiPrefs().getFloat(
                        "tts_pitch", SystemTtsPrefs.DEFAULT_PITCH
                    )
                )
            )
        }
        if (::ttsRateView.isInitialized) {
            ttsRateView.text = SystemTtsPrefs.labelFor(
                runtime?.ttsRate() ?: SystemTtsPrefs.normalizeRate(
                    uiPrefs().getFloat(
                        "tts_rate", SystemTtsPrefs.DEFAULT_RATE
                    )
                )
            )
        }
    }

    private fun ttsEngine(): String =
        runtime?.ttsEngine() ?: SanottsPrefs.normalizeEngine(
            uiPrefs().getString("tts_engine", SanottsPrefs.ENGINE_SYSTEM)
        )

    /** Speak-all-replies (0.13.6), default off. */
    private fun speakAllEnabled(): Boolean =
        runtime?.isSpeakAllRepliesEnabled()
            ?: uiPrefs().getBoolean("speak_all_replies", false)

    private fun setSpeakAllEnabled(enabled: Boolean) {
        val rt = runtime
        if (rt != null) {
            rt.setSpeakAllRepliesEnabled(enabled)
        } else {
            uiPrefs().edit()
                .putBoolean("speak_all_replies", enabled).apply()
        }
        refreshTtsUi()
    }

    // ---------------------------------------------------------- avatar
    /** Accessibility-off prompt (0.11.4): main-screen notice. */
    private fun setA11yPrompt(show: Boolean) {
        if (!::a11yPromptView.isInitialized) return
        val vis = if (show) View.VISIBLE else View.GONE
        a11yPromptView.visibility = vis
        a11yPromptButton.visibility = vis
    }

    private fun setHeadsetPlugged(plugged: Boolean) {
        headsetPlugged = plugged
        if (::headsetIconView.isInitialized) {
            headsetIconView.visibility =
                if (plugged) View.VISIBLE else View.INVISIBLE
        }
        if (::headsetConnView.isInitialized) {
            headsetConnView.text = if (plugged) "接続中" else "未接続"
        }
    }

    /** Avatar display (0.12.0): bitmaps from assets, cached. */
    private fun setAvatarAsset(asset: String) {
        val bmp = avatarBitmaps.getOrPut(asset) {
            try {
                assets.open(asset).use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) { null }
        }
        if (bmp != null) avatarView.setImageBitmap(bmp)
    }


    // --- Avatar video (0.14.0) ---
    // Muted looping clip per state over the poster PNG.
    // Double-buffered: the next clip prepares on the idle
    // slot and only becomes visible at its first rendered
    // frame, so state switches do not flash black/transparent
    // (the previous clip, or the poster, shows meanwhile).
    // Any failure marks the asset failed for the process and
    // leaves the poster PNG up. All main-thread.

    private fun shouldPlayVideo(): Boolean =
        resumed && screen == Screen.MAIN && !screensaverShowing

    private fun showAvatarVideo(state: AvatarState) {
        if (!::avatarVideoViews.isInitialized) return
        val asset = state.videoAsset
        desiredVideoAsset = asset
        if (asset == null) {
            stopAvatarVideo()
            return
        }
        if (asset in failedVideoAssets) {
            stopAvatarVideo()
            return
        }
        // Hidden (screen off / screensaver / other screen):
        // record the desire only, do not spin up a decoder
        // (0.16.1 review #4). resumeAvatarVideo re-prepares
        // on return when desired != current.
        if (!shouldPlayVideo()) return
        if (asset == currentVideoAsset && activeVideoSlot >= 0) {
            updateVideoPlayback()
            return
        }
        if (asset == pendingVideoAsset) return
        val slot = when {
            pendingVideoSlot >= 0 -> pendingVideoSlot
            activeVideoSlot == 0 -> 1
            else -> 0
        }
        val textureView = avatarVideoViews[slot]
        if (!textureView.isAvailable) {
            // Surface not up yet (first layout / returning to
            // main): onSurfaceTextureAvailable retries via
            // desiredVideoAsset. Belt and braces (0.14.1):
            // also retry on a timer while on main, so a
            // missed surface callback can never again leave
            // the poster up forever with no log trace.
            Log.i(
                "AtomGadget",
                "avatar video: surface not ready for $asset, deferring"
            )
            if (resumed && screen == Screen.MAIN) {
                motionHandler.postDelayed({
                    if (desiredVideoAsset == asset &&
                        pendingVideoAsset == null &&
                        currentVideoAsset != asset
                    ) {
                        showAvatarVideo(avatarState)
                    }
                }, 500L)
            }
            return
        }
        Log.i("AtomGadget", "avatar video: preparing $asset")
        releaseVideoSlot(slot)
        val generation = ++videoGeneration
        pendingVideoSlot = slot
        pendingVideoAsset = asset
        val player = MediaPlayer()
        videoPlayers[slot] = player
        try {
            val surface = Surface(textureView.surfaceTexture)
            videoSurfaces[slot] = surface
            player.setSurface(surface)
            setVideoDataSource(player, asset)
            player.isLooping = true
            player.setVolume(0f, 0f)
            player.setOnPreparedListener {
                if (generation != videoGeneration ||
                    videoPlayers[slot] !== player
                ) return@setOnPreparedListener
                videoPrepared[slot] = true
                if (player.videoWidth > 0 && player.videoHeight > 0) {
                    videoSizes[slot] =
                        intArrayOf(player.videoWidth, player.videoHeight)
                    applyVideoTransform(slot)
                }
                Log.i("AtomGadget", "avatar video: prepared $asset")
                if (shouldPlayVideo()) {
                    try { player.start() } catch (e: Exception) {
                        failAvatarVideo(slot, asset, generation, e)
                        return@setOnPreparedListener
                    }
                }
                // Swap fallback if VIDEO_RENDERING_START never
                // arrives (e.g. prepared while paused).
                motionHandler.postDelayed({
                    swapVideoSlot(slot, generation)
                }, 400L)
            }
            player.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    swapVideoSlot(slot, generation)
                }
                false
            }
            player.setOnErrorListener { _, what, extra ->
                Log.w(
                    "AtomGadget",
                    "avatar video: error $asset what=$what extra=$extra"
                )
                failAvatarVideo(slot, asset, generation, null)
                true
            }
            player.prepareAsync()
        } catch (e: Exception) {
            failAvatarVideo(slot, asset, generation, e)
        }
    }

    /** Assets are stored uncompressed when possible; if the
     *  packager compressed this one, extract to cache once
     *  (version-scoped so updates never serve a stale clip). */
    private fun setVideoDataSource(player: MediaPlayer, asset: String) {
        try {
            assets.openFd(asset).use { fd ->
                player.setDataSource(
                    fd.fileDescriptor, fd.startOffset, fd.length
                )
            }
            return
        } catch (e: Exception) {
            Log.i(
                "AtomGadget",
                "avatar video: $asset not stored, extracting (${e.message})"
            )
        }
        val dir = File(cacheDir, "avatar-video-${GadgetRuntime.VERSION}")
        dir.mkdirs()
        val file = File(dir, asset.substringAfterLast('/'))
        if (!file.exists() || file.length() == 0L) {
            val tmp = File(dir, file.name + ".tmp")
            assets.open(asset).use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            tmp.renameTo(file)
        }
        player.setDataSource(file.absolutePath)
    }

    /** Make the pending slot visible, release the old one. */
    private fun swapVideoSlot(slot: Int, generation: Int) {
        if (generation != videoGeneration ||
            pendingVideoSlot != slot || !videoPrepared[slot]
        ) return
        val old = activeVideoSlot
        activeVideoSlot = slot
        currentVideoAsset = pendingVideoAsset
        pendingVideoSlot = -1
        pendingVideoAsset = null
        avatarVideoViews[slot].alpha = 1f
        Log.i("AtomGadget", "avatar video: showing $currentVideoAsset")
        if (old >= 0 && old != slot) {
            avatarVideoViews[old].alpha = 0f
            releaseVideoSlot(old)
        }
        updateVideoPlayback()
    }

    private fun updateVideoPlayback() {
        for (slot in 0..1) {
            val player = videoPlayers[slot] ?: continue
            if (!videoPrepared[slot]) continue
            try {
                if (shouldPlayVideo()) {
                    if (!player.isPlaying) player.start()
                } else if (player.isPlaying) {
                    player.pause()
                }
            } catch (e: Exception) {
                Log.w("AtomGadget", "avatar video: playback toggle $e")
            }
        }
    }

    private fun pauseAvatarVideo() {
        if (!::avatarVideoViews.isInitialized) return
        for (slot in 0..1) {
            val player = videoPlayers[slot] ?: continue
            try {
                if (player.isPlaying) player.pause()
            } catch (e: Exception) { /* already released */ }
        }
    }

    private fun resumeAvatarVideo() {
        if (!::avatarVideoViews.isInitialized) return
        // Called from hideScreensaver() during onPause too:
        // never (re)prepare or start while not playable.
        if (!shouldPlayVideo()) {
            pauseAvatarVideo()
            return
        }
        val desired = desiredVideoAsset ?: return
        if (desired != currentVideoAsset &&
            desired != pendingVideoAsset
        ) {
            showAvatarVideo(avatarState)
        } else {
            updateVideoPlayback()
        }
    }

    private fun failAvatarVideo(
        slot: Int, asset: String, generation: Int, cause: Exception?
    ) {
        if (generation != videoGeneration) return
        Log.w("AtomGadget", "avatar video: failed $asset, poster fallback", cause)
        failedVideoAssets.add(asset)
        // Drop both slots: a stale previous-state clip must
        // not stay up; the poster PNG is the fallback face.
        stopAvatarVideo()
    }

    private fun stopAvatarVideo() {
        videoGeneration++
        for (slot in 0..1) {
            releaseVideoSlot(slot)
            if (::avatarVideoViews.isInitialized) {
                // alpha, not visibility: see buildMainView.
                avatarVideoViews[slot].alpha = 0f
            }
        }
        activeVideoSlot = -1
        pendingVideoSlot = -1
        currentVideoAsset = null
        pendingVideoAsset = null
    }

    private fun releaseAvatarVideo() = stopAvatarVideo()

    private fun releaseVideoSlot(slot: Int) {
        videoPlayers[slot]?.let { player ->
            try { player.release() } catch (e: Exception) { /* ignore */ }
        }
        videoPlayers[slot] = null
        videoSurfaces[slot]?.release()
        videoSurfaces[slot] = null
        videoPrepared[slot] = false
    }

    /** Center-crop the square clip into the avatar frame,
     *  matching the poster ImageView's CENTER_CROP. */
    private fun applyVideoTransform(slot: Int) {
        val view = avatarVideoViews[slot]
        val size = videoSizes[slot] ?: return
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || size[0] <= 0 || size[1] <= 0) return
        val scale = maxOf(vw / size[0], vh / size[1])
        val matrix = Matrix()
        matrix.setScale(
            scale * size[0] / vw, scale * size[1] / vh,
            vw / 2f, vh / 2f
        )
        view.setTransform(matrix)
    }

    private fun videoTextureListener(slot: Int) =
        object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surface: SurfaceTexture, width: Int, height: Int
            ) {
                Log.i(
                    "AtomGadget",
                    "avatar video: surface available slot=$slot ${width}x$height"
                )
                applyVideoTransform(slot)
                // Deferred prepare (surface was not up when the
                // state arrived) or re-prepare after the
                // surface was destroyed off-main.
                val desired = desiredVideoAsset
                if (desired != null &&
                    desired != currentVideoAsset &&
                    desired != pendingVideoAsset
                ) {
                    showAvatarVideo(avatarState)
                }
            }

            override fun onSurfaceTextureSizeChanged(
                surface: SurfaceTexture, width: Int, height: Int
            ) = applyVideoTransform(slot)

            override fun onSurfaceTextureDestroyed(
                surface: SurfaceTexture
            ): Boolean {
                // Player bound to this surface is unusable;
                // desiredVideoAsset re-prepares on return.
                if (slot == activeVideoSlot) {
                    activeVideoSlot = -1
                    currentVideoAsset = null
                }
                if (slot == pendingVideoSlot) {
                    pendingVideoSlot = -1
                    pendingVideoAsset = null
                    videoGeneration++
                }
                releaseVideoSlot(slot)
                return true
            }

            override fun onSurfaceTextureUpdated(
                surface: SurfaceTexture
            ) = Unit
        }

    private fun setAvatar(state: AvatarState) {
        runtimeAvatarState = state
        if (state == AvatarState.RECORDING ||
            state == AvatarState.WAITING ||
            state == AvatarState.SPEAKING
        ) {
            noteInteraction()
            hideScreensaver()
        }
        applyEffectiveAvatar()
    }

    /** Wake-from-sleep: waking face for ~3 s (0.13.0). */
    private fun triggerWaking() {
        wakingUntilMs =
            SystemClock.uptimeMillis() + WakingPolicy.WAKING_DURATION_MS
        Log.i("AtomGadget", "avatar: waking (screen on)")
        applyEffectiveAvatar()
    }

    private fun applyEffectiveAvatar() {
        if (!::avatarView.isInitialized) return
        val nowMs = SystemClock.uptimeMillis()
        val effective = if (pairingConfirm) {
            AvatarState.PAIRING
        } else if (TouchPolicy.effectiveState(
                runtimeAvatarState, nowMs, touchUntilMs
            ) == AvatarState.TOUCH
        ) {
            AvatarState.TOUCH
        } else {
            WakingPolicy.effectiveState(
                runtimeAvatarState, nowMs, wakingUntilMs
            )
        }
        if (avatarShown && effective == avatarState) {
            // Still refresh label/brightness/video: cheap and
            // keeps them correct after view rebuilds.
            updateStateLabel(effective)
            showAvatarVideo(effective)
            applyBrightness()
            return
        }
        avatarState = effective
        avatarShown = true
        // Poster/fallback PNG under the video (0.14.0): visible
        // until the clip's first frame, and if playback fails.
        setAvatarAsset(effective.asset)
        avatarView.contentDescription = "ごま（${effective.label}）"
        updateStateLabel(effective)
        if (::avatarBorderView.isInitialized) {
            avatarBorderView.visibility =
                if (effective == AvatarState.RECORDING) View.VISIBLE
                else View.GONE
        }
        showAvatarVideo(effective)
        applyBrightness()
    }

    private fun updateStateLabel(state: AvatarState) {
        if (!::stateLabelView.isInitialized) return
        val base = state.labelJa
        // Queued sends (0.15.4) ride the state label:
        // 「考え中…・送信待ち2件」.
        val label = when {
            sendQueueCount <= 0 -> base
            base == null -> "送信待ち${sendQueueCount}件"
            else -> "$base・送信待ち${sendQueueCount}件"
        }
        // Hidden while idle. Overlaid on the avatar bottom
        // since 0.18.4, so showing it never moves the
        // reply bubble or the square avatar.
        stateLabelView.visibility =
            if (label == null) View.GONE else View.VISIBLE
        if (label != null) stateLabelView.text = label
        stateLabelView.setTextColor(
            if (state == AvatarState.RECORDING) COLOR_RECORDING
            else COLOR_ACCENT
        )
    }

    // --- Ticker (0.12.3, extended 0.13.0; slimmed 0.14.0) ---
    // Waking expiry and the idle screensaver/clock. Runs only
    // while resumed.
    private val motionTick = object : Runnable {
        override fun run() {
            if (!motionRunning) return
            inMotionTick = true
            try {
                runTick()
            } finally {
                inMotionTick = false
            }
        }

        private fun runTick() {
            val now = SystemClock.uptimeMillis()
            // Waking face expires back to the runtime state.
            if (avatarState == AvatarState.WAKING && now >= wakingUntilMs) {
                applyEffectiveAvatar()
            }
            if (avatarState == AvatarState.TOUCH && now >= touchUntilMs) {
                applyEffectiveAvatar()
            }
            updateScreensaver(now)
            // No per-frame avatar transforms since 0.14.0 (the
            // video clips move on their own), so the ticker
            // only watches waking expiry + the screensaver:
            // 250 ms is plenty, 1 s under the screensaver
            // (0.13.10, review #7). hideScreensaver() reposts
            // immediately so expiry checks resume without lag.
            motionHandler.postDelayed(
                this,
                if (screensaverShowing) 1000L else 250L
            )
        }
    }

    private fun startAvatarMotion() {
        if (motionRunning) return
        motionRunning = true
        motionHandler.post(motionTick)
    }

    private fun stopAvatarMotion() {
        motionRunning = false
        motionHandler.removeCallbacks(motionTick)
    }

    // ---------------------------------------------------------- screensaver / brightness
    private fun noteInteraction() {
        lastInteractionMs = SystemClock.uptimeMillis()
    }

    private fun updateScreensaver(nowMs: Long) {
        if (!::screensaverView.isInitialized) return
        val should = resumed && screen == Screen.MAIN &&
            ScreensaverPolicy.shouldShow(avatarState, nowMs, lastInteractionMs)
        if (should && !screensaverShowing) {
            screensaverShowing = true
            screensaverView.visibility = View.VISIBLE
            pauseAvatarVideo()
            Log.i("AtomGadget", "ui: screensaver on")
            applyBrightness()
        } else if (!should && screensaverShowing &&
            avatarState != AvatarState.IDLE &&
            avatarState != AvatarState.DARK &&
            avatarState != AvatarState.WORKING
        ) {
            hideScreensaver()
        }
        if (screensaverShowing) {
            val clock = screensaverClockFmt.format(Date())
            if (clock != screensaverClockText) {
                screensaverClockText = clock
                screensaverClock.text = clock
                screensaverDate.text = screensaverDateFmt.format(Date())
            }
        }
    }

    private fun hideScreensaver() {
        if (!screensaverShowing) return
        screensaverShowing = false
        if (::screensaverView.isInitialized) {
            screensaverView.visibility = View.GONE
        }
        resumeAvatarVideo()
        Log.i("AtomGadget", "ui: screensaver off")
        applyBrightness()
        // The tick slowed to 1 s under the screensaver
        // (0.13.10, review #7): wake it now so avatar motion
        // resumes at once. Skipped from within the tick itself,
        // whose own repost already uses the fast interval —
        // posting here too would fork a second ticker chain.
        if (motionRunning && !inMotionTick) {
            motionHandler.removeCallbacks(motionTick)
            motionHandler.post(motionTick)
        }
    }

    private fun applyBrightness() {
        if (!resumed) return
        // Settings/history stay readable; the dim-idle rule is
        // for the main screen (recording still wins).
        val value = if (screen != Screen.MAIN &&
            avatarState != AvatarState.RECORDING
        ) {
            UiBrightness.ACTIVE
        } else {
            UiBrightness.forState(avatarState, screensaverShowing)
        }
        setWindowBrightness(value)
    }

    private fun setWindowBrightness(value: Float) {
        val attrs = window.attributes
        if (attrs.screenBrightness != value) {
            attrs.screenBrightness = value
            window.attributes = attrs
        }
    }

    /**
     * Confirm prompt + button only occupy the main view while
     * armed (0.13.8). Arming also surfaces the main screen and
     * wakes the screensaver so the PTT request is seen.
     */
    private fun setConfirmEnabled(enabled: Boolean) {
        pairingConfirm = enabled
        confirmButton.isEnabled = enabled
        confirmButton.visibility = if (enabled) View.VISIBLE else View.GONE
        if (::confirmPromptView.isInitialized) {
            confirmPromptView.visibility =
                if (PairingPrompt.shouldShow(enabled)) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        }
        if (enabled) {
            noteInteraction()
            hideScreensaver()
            if (screen != Screen.MAIN) showScreen(Screen.MAIN)
        }
        applyEffectiveAvatar()
    }

    /** Long-press copy (0.13.4): clipboard + toast, log length only. */
    private fun copyText(text: String) {
        if (text.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Atom Gadget", text))
        Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
        Log.i("AtomGadget", "ui: copied text (len=${text.length})")
    }

    private fun sideChatId(): String =
        runtime?.sideChatId()
            ?: uiPrefs().getString("side_chat_session_id", "") ?: ""

    private fun sideChatEntries(): List<SideChatEntry> =
        runtime?.sideChatList()
            ?: SideChatList.decodeStored(
                uiPrefs().getString("side_chat_list_json", null)
            )

    private fun refreshSideChatSummary() {
        if (::sideChatView.isInitialized) {
            sideChatView.text =
                SideChatList.labelFor(sideChatEntries(), sideChatId())
        }
    }

    /**
     * Side-chat picker (0.14.4): main-screen button opens
     * the imported list; switching reuses setSideChatId.
     * 一覧を更新 asks Muse for a fresh JSON list (reply is
     * imported by the runtime); UUID手入力 keeps the old
     * paste dialog as fallback.
     */
    private fun showSideChatPicker() {
        val entries = sideChatEntries()
        val current = sideChatId()
        val labels = ArrayList<String>()
        labels.add(if (current.isEmpty()) "✓ メイン" else "メイン")
        for (e in entries) {
            labels.add(if (e.id == current) "✓ ${e.name}" else e.name)
        }
        labels.add("一覧を更新（Museに依頼）")
        labels.add("UUIDを手入力…")
        AlertDialog.Builder(this)
            .setTitle("チャット切り替え")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which == 0 -> applySideChatId("")
                    which <= entries.size ->
                        applySideChatId(entries[which - 1].id)
                    which == entries.size + 1 -> {
                        val ok = runtime?.requestSideChatList() ?: false
                        Toast.makeText(
                            this,
                            if (ok) "一覧を依頼しました。返信で更新されます"
                            else "今は依頼できません（接続・処理中を確認）",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    else -> showSideChatDialog()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun applySideChatId(id: String) {
        val rt = runtime
        if (rt != null) {
            rt.setSideChatId(id)
        } else {
            uiPrefs().edit()
                .putString("side_chat_session_id", id)
                .remove("chat_history")
                .apply()
        }
        refreshSideChatSummary()
        Toast.makeText(
            this,
            if (id.isEmpty()) "メインの会話に切り替えました"
            else "「${SideChatList.labelFor(sideChatEntries(), id)}」に切り替えました",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Side-chat session_id entry (0.13.4): paste-friendly
     * EditText (long-press paste works; a UUID embedded in
     * pasted text is extracted by SideChatId.normalize).
     * Empty / メインに戻す = main chat.
     */
    private fun showSideChatDialog() {
        val input = EditText(this).apply {
            hint = "session_id（空欄でメイン）"
            setText(sideChatId())
            setSelectAllOnFocus(true)
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        fun apply(id: String) {
            val rt = runtime
            if (rt != null) {
                rt.setSideChatId(id)
            } else {
                uiPrefs().edit()
                    .putString("side_chat_session_id", id)
                    .remove("chat_history")
                    .apply()
            }
            refreshSideChatSummary()
            Toast.makeText(
                this,
                if (id.isEmpty()) "メインの会話に切り替えました"
                else "サイドチャットに切り替えました",
                Toast.LENGTH_SHORT
            ).show()
        }
        AlertDialog.Builder(this)
            .setTitle("サイドチャット")
            .setMessage(
                "対象チャットのID（session_id）を貼り付けてください。" +
                    "空欄でメインの会話に戻ります。"
            )
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val id = SideChatId.normalize(input.text.toString())
                if (id == null) {
                    Toast.makeText(
                        this, "UUIDの形式が違います",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    apply(id)
                }
            }
            .setNeutralButton("メインに戻す") { _, _ -> apply("") }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // ---------------------------------------------------------- camera (0.15.0)
    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun refreshCameraState() {
        if (!::cameraStateView.isInitialized) return
        cameraStateView.text =
            if (hasCameraPermission()) "許可済み" else "未許可（タップで設定）"
    }

    // device.location (0.16.0) reuses the fine-location
    // permission already requested for wifi_scan.
    private fun refreshLocationState() {
        if (!::locationStateView.isInitialized) return
        val granted = checkSelfPermission(
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        locationStateView.text =
            if (granted) "許可済み" else "未許可（タップで設定）"
    }

    /** Camera button: permission first, then the preview. */
    private fun openCameraScreen() {
        if (hasCameraPermission()) {
            showScreen(Screen.CAMERA)
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA), REQ_CAMERA
            )
        }
    }

    private fun startCameraIfReady() {
        if (!resumed || screen != Screen.CAMERA) return
        if (!::cameraPreview.isInitialized) return
        val texture = cameraPreview.surfaceTexture ?: return
        if (!cameraPreview.isAvailable) return
        cameraStatusView.text = "カメラ起動中…"
        cameraRecording = false
        refreshCameraControls()
        cameraCapture.listener = cameraListener
        cameraCapture.open(texture, cameraFrontFacing)
    }

    private val cameraListener = object : CameraCapture.Listener {
        override fun onPreviewStarted(
            previewSize: android.util.Size,
            frontFacing: Boolean
        ) = runOnUiThread {
            cameraFrontFacing = frontFacing
            // Size the preview view to the rotated buffer
            // aspect so the image is not stretched; the
            // parent frame centers and clips the overflow.
            val widthPx = resources.displayMetrics.widthPixels
            val heightPx = widthPx * previewSize.width /
                previewSize.height
            cameraPreview.layoutParams =
                FrameLayout.LayoutParams(widthPx, heightPx).apply {
                    gravity = Gravity.CENTER
                }
            cameraStatusView.text =
                if (frontFacing) "インカメラ" else "アウトカメラ"
        }

        override fun onPhoto(jpeg: ByteArray, width: Int, height: Int) {
            runOnUiThread {
                Log.i(
                    "AtomGadget",
                    "camera: photo ready jpeg=${jpeg.size}B ${width}x$height"
                )
                showScreen(Screen.MAIN)
                val result = runtime?.sendPhoto(jpeg)
                    ?: SubmitResult.REFUSED
                Toast.makeText(
                    this@MainActivity,
                    when (result) {
                        SubmitResult.SENT -> "写真を送信しました"
                        SubmitResult.QUEUED -> "写真を送信待ちに追加しました"
                        SubmitResult.REFUSED -> "写真を送信できませんでした"
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        override fun onRecordingStarted() = runOnUiThread {
            cameraRecording = true
            cameraRecordStartedAtMs = SystemClock.elapsedRealtime()
            refreshCameraControls()
            motionHandler.post(cameraRecordTicker)
        }

        override fun onVideo(mp4: ByteArray, durationMs: Long) {
            runOnUiThread {
                Log.i(
                    "AtomGadget",
                    "camera: video ready mp4=${mp4.size}B " +
                        "duration=${durationMs}ms"
                )
                cameraRecording = false
                motionHandler.removeCallbacks(cameraRecordTicker)
                showScreen(Screen.MAIN)
                val result = runtime?.sendVideo(mp4)
                    ?: SubmitResult.REFUSED
                Toast.makeText(
                    this@MainActivity,
                    when (result) {
                        SubmitResult.SENT -> "動画を送信しました"
                        SubmitResult.QUEUED -> "動画を送信待ちに追加しました"
                        SubmitResult.REFUSED -> "動画を送信できませんでした"
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        override fun onError(message: String) = runOnUiThread {
            cameraRecording = false
            motionHandler.removeCallbacks(cameraRecordTicker)
            if (screen == Screen.CAMERA) {
                cameraStatusView.text = message
                refreshCameraControls()
            }
            Toast.makeText(
                this@MainActivity, message, Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** Elapsed-time status while recording; the recorder's
     *  own max-duration auto-stops and sends at the cap. */
    private val cameraRecordTicker = object : Runnable {
        override fun run() {
            if (!cameraRecording || screen != Screen.CAMERA) return
            val elapsedSec = (SystemClock.elapsedRealtime() -
                cameraRecordStartedAtMs) / 1000
            cameraStatusView.text =
                "● 録画中 ${elapsedSec}秒 / " +
                    "${CameraPhoto.MAX_VIDEO_MS / 1000}秒"
            motionHandler.postDelayed(this, 250)
        }
    }

    /** Shutter icon/color, mode pill, flip/cancel enablement. */
    private fun refreshCameraControls() {
        if (!::shutterButton.isInitialized) return
        shutterButton.isEnabled = true
        shutterButton.alpha = 1f
        setIcon(shutterIconView, when {
            cameraRecording -> "ic_stop"
            cameraVideoMode -> "ic_videocam"
            else -> "ic_photo_camera"
        })
        shutterButton.contentDescription = when {
            cameraRecording -> "録画停止して送信"
            cameraVideoMode -> "録画開始"
            else -> "シャッター"
        }
        (shutterButton.background as? GradientDrawable)?.setColor(
            if (cameraRecording) COLOR_RECORDING else COLOR_ACCENT
        )
        if (::cameraModePhotoButton.isInitialized) {
            fun pillBg(selected: Boolean) = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(if (selected) COLOR_ACCENT else COLOR_SURFACE)
                setStroke(
                    dp(2),
                    if (selected) COLOR_ACCENT else COLOR_MUTED
                )
            }
            cameraModePhotoButton.background = pillBg(!cameraVideoMode)
            cameraModeVideoButton.background = pillBg(cameraVideoMode)
            cameraModePhotoButton.setTextColor(
                if (!cameraVideoMode) Color.BLACK else COLOR_TEXT
            )
            cameraModeVideoButton.setTextColor(
                if (cameraVideoMode) Color.BLACK else COLOR_TEXT
            )
            val modeAlpha = if (cameraRecording) 0.4f else 1f
            cameraModePhotoButton.alpha = modeAlpha
            cameraModeVideoButton.alpha = modeAlpha
            cameraFlipButton.alpha = modeAlpha
            cameraFlipButton.isEnabled = !cameraRecording
        }
    }

    private fun onShutterTapped() {
        when {
            cameraRecording -> {
                val elapsed = SystemClock.elapsedRealtime() -
                    cameraRecordStartedAtMs
                if (elapsed < 1000) {
                    cameraStatusView.text = "もう少し録画してください"
                    return
                }
                motionHandler.removeCallbacks(cameraRecordTicker)
                cameraStatusView.text = "動画を送信中…"
                shutterButton.isEnabled = false
                shutterButton.alpha = 0.4f
                cameraCapture.stopRecording(send = true)
            }
            cameraVideoMode -> {
                cameraStatusView.text = "録画開始中…"
                shutterButton.isEnabled = false
                shutterButton.alpha = 0.4f
                cameraCapture.startRecording()
            }
            else -> {
                shutterButton.isEnabled = false
                shutterButton.alpha = 0.4f
                cameraStatusView.text = "撮影中…"
                cameraCapture.capture()
            }
        }
    }

    // ---------------------------------------------------------- screens
    private fun pageOf(s: Screen): UiPage = when (s) {
        Screen.MENU -> UiPage.MENU
        Screen.SETTINGS, Screen.LOG -> UiPage.SETTINGS
        else -> UiPage.MAIN
    }

    private fun screenOf(page: UiPage): Screen = when (page) {
        UiPage.MENU -> Screen.MENU
        UiPage.MAIN -> Screen.MAIN
        UiPage.SETTINGS -> Screen.SETTINGS
    }

    /**
     * Page marker (0.18.4): a thin segmented bar instead of
     * dots, to save vertical height. Current page segment
     * is accent, others muted; unread-reply badge is a
     * small red dot after the bar.
     */
    private fun refreshPageDots() {
        if (!::pageMarkerView.isInitialized) return
        val page = pageOf(screen)
        UiPage.values().forEachIndexed { i, p ->
            pageMarkerSegments[i].background = roundedBg(
                if (p == page) COLOR_ACCENT else COLOR_MUTED, 2f
            )
        }
        pageMarkerBadge.visibility =
            if (unreadReplyBadge && page != UiPage.MAIN)
                View.VISIBLE else View.GONE
        pageMarkerView.visibility =
            if (screen == Screen.MENU || screen == Screen.MAIN ||
                screen == Screen.SETTINGS
            ) View.VISIBLE else View.GONE
    }

    private fun showScreen(next: Screen) {
        val previous = screen
        screen = next
        noteInteraction()
        hideScreensaver()
        if (previous == Screen.CAMERA && next != Screen.CAMERA) {
            // Leaving mid-record discards the clip (close()
            // stops without sending); onVideo clears this
            // first when the stop was a send.
            cameraRecording = false
            motionHandler.removeCallbacks(cameraRecordTicker)
            cameraCapture.close()
        }
        if (next == Screen.MAIN) unreadReplyBadge = false
        menuView.visibility =
            if (next == Screen.MENU) View.VISIBLE else View.GONE
        mainView.visibility =
            if (next == Screen.MAIN) View.VISIBLE else View.GONE
        historyView.visibility =
            if (next == Screen.HISTORY) View.VISIBLE else View.GONE
        settingsView.visibility =
            if (next == Screen.SETTINGS) View.VISIBLE else View.GONE
        logScreenView.visibility =
            if (next == Screen.LOG) View.VISIBLE else View.GONE
        cameraView.visibility =
            if (next == Screen.CAMERA) View.VISIBLE else View.GONE
        when (next) {
            Screen.HISTORY -> {
                rebuildHistory()
                // Refresh from GET /chat/history (0.13.2);
                // local history shows meanwhile / on failure.
                runtime?.refreshChatHistory("history open")
            }
            Screen.SETTINGS -> {
                runtime?.refreshMicState()
                runtime?.refreshPttState()
                runtime?.refreshHeadsetState()
                refreshAccessibilityState()
                refreshBatteryOptSummary()
                refreshCameraState()
                refreshLocationState()
                refreshTtsUi()
                replyFontSizeView.text = replyFontSize().labelJa
                refreshSideChatSummary()
            }
            Screen.LOG -> {
                logView.text = runtime?.logText() ?: logView.text
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
            Screen.CAMERA -> startCameraIfReady()
            Screen.MAIN, Screen.MENU -> Unit
        }
        refreshPageDots()
        // Video only plays on the main screen (0.14.0).
        if (next == Screen.MAIN) resumeAvatarVideo()
        else pauseAvatarVideo()
        applyBrightness()
    }

    private fun rebuildHistory() {
        if (!::historyList.isInitialized) return
        historyList.removeAllViews()
        val turns = runtime?.chatHistory() ?: ChatHistory.decode(
            uiPrefs().getString("chat_history", null)
        )
        if (turns.isEmpty()) {
            historyList.addView(TextView(this).apply {
                text = "まだ履歴がありません"
                textSize = 14f
                setTextColor(COLOR_MUTED)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(24), dp(16), dp(24))
            })
            return
        }
        val fmt = SimpleDateFormat("M/d HH:mm", Locale.JAPAN)
        for (turn in turns) {
            // Fetched turns may carry no timestamp (0.13.2).
            val time = if (turn.timestampMs > 0) {
                fmt.format(Date(turn.timestampMs))
            } else {
                ""
            }
            if (!turn.userText.isNullOrEmpty()) {
                historyList.addView(chatBubble(
                    turn.userText, time, mine = true
                ))
            }
            if (turn.reply.isNotEmpty()) {
                historyList.addView(chatBubble(
                    turn.reply, time, mine = false
                ))
            }
        }
        // Newest at the bottom, like a chat.
        historyScroll.post {
            historyScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun chatBubble(text: String, time: String, mine: Boolean): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (mine) Gravity.END else Gravity.START
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        col.addView(TextView(this).apply {
            this.text = text
            // Long-press copies the bubble text (0.13.4).
            isLongClickable = true
            setOnLongClickListener {
                copyText(text)
                true
            }
            textSize = 14f
            setTextColor(COLOR_TEXT)
            background = roundedBg(
                if (mine) COLOR_BUBBLE_MINE else COLOR_BUBBLE, 16f
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
        })
        if (time.isNotEmpty()) {
            col.addView(TextView(this).apply {
                this.text = time
                textSize = 10f
                setTextColor(COLOR_MUTED)
                setPadding(dp(4), dp(2), dp(4), 0)
            })
        }
        return col
    }

    // ---------------------------------------------------------- view helpers
    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * resources.displayMetrics.density
        }

    private fun circleBg(strokeColor: Int, filled: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (filled) COLOR_SURFACE else COLOR_SURFACE)
            setStroke(dp(2), strokeColor)
        }

    private fun darkButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(COLOR_TEXT)
            background = roundedBg(COLOR_SURFACE, 12f)
            setOnClickListener { onClick() }
        }

    private fun sectionHeader(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(COLOR_ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(16), dp(18), dp(16), dp(4))
        }

    /**
     * Android-settings-style row: title + summary, optional
     * chevron. Returns the summary view so callers/runtime can
     * update it. [onClick] null = display-only row.
     */
    private fun settingRow(
        parent: LinearLayout,
        title: String,
        summary: String,
        onClick: (() -> Unit)? = null
    ): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(COLOR_TEXT)
        })
        val summaryView = TextView(this).apply {
            text = summary
            textSize = 12f
            setTextColor(COLOR_MUTED)
        }
        col.addView(summaryView)
        row.addView(
            col,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        )
        if (onClick != null) {
            row.addView(TextView(this).apply {
                text = "›"
                textSize = 20f
                setTextColor(COLOR_MUTED)
            })
        }
        parent.addView(row)
        parent.addView(View(this).apply {
            setBackgroundColor(COLOR_DIVIDER)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
        ).apply { leftMargin = dp(16) })
        return summaryView
    }

    private fun headerBar(
        title: String,
        backTo: Screen = Screen.MAIN,
        onRefresh: (() -> Unit)? = null
    ): View {
        // Fixed-height bar. The back chevron is drawn, not text:
        // the "‹" glyph's ink sits low in its em box, so line-box
        // centering left it below the title ink (0.13.3; the
        // 0.13.1 includeFontPadding fix was not enough). Canvas
        // geometry centers the ink on the bar center by
        // construction — see ChevronGeometry in UiState.kt.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(16), 0)
            minimumHeight = dp(56)
        }
        bar.addView(ChevronBackView(this).apply {
            contentDescription = "戻る"
            isClickable = true
            isFocusable = true
            setOnClickListener { showScreen(backTo) }
        }, LinearLayout.LayoutParams(dp(48), dp(56)))
        bar.addView(TextView(this).apply {
            text = title
            textSize = 18f
            includeFontPadding = false
            setTextColor(COLOR_TEXT)
            gravity = Gravity.CENTER_VERTICAL
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(56)
        ))
        if (onRefresh != null) {
            // Manual refresh (0.13.5): history re-fetch without
            // leaving the screen (side-chat switch, slow page).
            bar.addView(View(this), LinearLayout.LayoutParams(
                0, dp(56), 1f
            ))
            bar.addView(TextView(this).apply {
                text = "↻"
                textSize = 22f
                includeFontPadding = false
                setTextColor(COLOR_TEXT)
                gravity = Gravity.CENTER
                contentDescription = "更新"
                isClickable = true
                isFocusable = true
                setOnClickListener { onRefresh() }
            }, LinearLayout.LayoutParams(dp(48), dp(56)))
        }
        return bar
    }

    /**
     * Material Symbols vector drawable by resource name
     * (0.18.5, res/drawable/ic_*.xml, Apache-2.0; see
     * 64-MATERIAL-ICONS.md). No R class is generated by the
     * manual build, so resolve by name and cache the ids.
     */
    private val iconResIds = mutableMapOf<String, Int>()

    private fun iconResId(name: String): Int =
        iconResIds.getOrPut(name) {
            resources.getIdentifier(name, "drawable", packageName)
        }

    private fun setIcon(view: ImageView, name: String) {
        view.setImageResource(iconResId(name))
    }

    private fun iconView(name: String, sizeDp: Int): ImageView =
        ImageView(this).apply {
            setIcon(this, name)
            imageTintList = ColorStateList.valueOf(COLOR_TEXT)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                dp(sizeDp), dp(sizeDp), Gravity.CENTER
            )
        }

    private fun roundButton(
        icon: String,
        caption: String,
        enabled: Boolean,
        sizeDp: Int = 52,
        showLabel: Boolean = false,
        onClick: () -> Unit
    ): Pair<LinearLayout, FrameLayout> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            alpha = if (enabled) 1f else 0.35f
        }
        val circle = FrameLayout(this).apply {
            background = circleBg(COLOR_MUTED, filled = true)
            contentDescription = caption
            isEnabled = enabled
            if (enabled) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        // Icon about half the circle, like the old emoji.
        circle.addView(iconView(icon, sizeDp * 55 / 100))
        col.addView(circle, LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)))
        // No visible caption since 0.18.1 on the main page
        // (owner: labels unnecessary); the left menu shows
        // one under each icon since 0.18.6 (owner: menu
        // icons read better with labels). [caption] also
        // remains the circle's contentDescription.
        if (showLabel) {
            col.addView(
                TextView(this).apply {
                    text = caption
                    textSize = 12f
                    setTextColor(COLOR_TEXT)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    includeFontPadding = false
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            )
        }
        return col to circle
    }

    // ---------------------------------------------------------- build
    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
        }
        menuView = buildMenuView()
        mainView = buildMainView()
        historyView = buildHistoryView()
        settingsView = buildSettingsView()
        logScreenView = buildLogView()
        cameraView = buildCameraView()
        root.addView(menuView, matchParent())
        root.addView(mainView, matchParent())
        root.addView(historyView, matchParent())
        root.addView(settingsView, matchParent())
        root.addView(logScreenView, matchParent())
        root.addView(cameraView, matchParent())
        pageMarkerView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = "ページ"
        }
        pageMarkerSegments = Array(UiPage.values().size) {
            View(this).also { seg ->
                pageMarkerView.addView(
                    seg,
                    LinearLayout.LayoutParams(
                        dp(20), dp(MainLayout.PAGE_MARKER_HEIGHT_DP)
                    ).apply {
                        leftMargin = dp(2); rightMargin = dp(2)
                    }
                )
            }
        }
        pageMarkerBadge = View(this).apply {
            background = roundedBg(COLOR_RECORDING, 4f)
            visibility = View.GONE
        }
        pageMarkerView.addView(
            pageMarkerBadge,
            LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                leftMargin = dp(4)
            }
        )
        root.addView(
            pageMarkerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(2) }
        )
        screensaverView = buildScreensaverView()
        root.addView(screensaverView, matchParent())
        menuView.visibility = View.GONE
        historyView.visibility = View.GONE
        settingsView.visibility = View.GONE
        logScreenView.visibility = View.GONE
        cameraView.visibility = View.GONE
        setContentView(root)
        statusView.text = "starting"
        setAvatar(AvatarState.DARK)
        refreshBatteryOptSummary()
        refreshTtsUi()
        refreshPageDots()
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
    )

    /** Left page (0.18.0): low-frequency icon menu. */
    private fun buildMenuView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(48), dp(16), dp(16))
        }
        col.addView(TextView(this).apply {
            text = "メニュー"
            textSize = 18f
            setTextColor(COLOR_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(32), 0, 0)
        }
        val (chatBtn, _) = roundButton(
            "ic_chat", "チャット切替", true, 64, showLabel = true
        ) {
            showSideChatPicker()
        }
        // Note placeholder until the Note feature lands (TODO).
        val (noteBtn, _) = roundButton(
            "ic_speech_to_text", "Note（準備中）", false, 64, showLabel = true
        ) {}
        for (btn in listOf(chatBtn, noteBtn)) {
            row.addView(
                btn,
                LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { gravity = Gravity.TOP }
            )
        }
        col.addView(row)
        return col
    }

    private fun buildMainView(): View {
        val frame = FrameLayout(this)
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Avatar: original square, full width (0.18.3).
        avatarView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            adjustViewBounds = false
        }
        // Recording border glow (0.12.3); alpha follows level.
        avatarBorderView = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(4), COLOR_RECORDING)
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
            isClickable = false
        }
        // Recording meter (0.11.1) at the avatar's bottom edge.
        recordingView = TextView(this).apply {
            textSize = 13f
            setTextColor(COLOR_TEXT)
        }
        levelBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply { max = 100 }
        meterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xAA000000.toInt())
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
        }
        meterRow.addView(recordingView)
        meterRow.addView(
            levelBar,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(8) }
        )
        // Black panel (0.14.0): clips are pure-black
        // background. UI background is pure black too
        // since 0.14.2, so no rectangle edge shows.
        val avatarFrame = SquareFrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            // Touch reaction (0.14.3): tap while idle plays
            // the petted clip once, then back to idle.
            setOnClickListener {
                if (!screensaverShowing &&
                    TouchPolicy.canTouch(avatarState)
                ) {
                    noteInteraction()
                    touchUntilMs = SystemClock.uptimeMillis() +
                        TouchPolicy.TOUCH_DURATION_MS
                    Log.i("AtomGadget", "avatar: touch reaction")
                    applyEffectiveAvatar()
                }
            }
        }
        avatarFrame.addView(avatarView, matchParent())
        avatarVideoViews = Array(2) { slot ->
            TextureView(this).apply {
                isOpaque = true
                // 0.14.1: NEVER INVISIBLE/GONE here. An
                // invisible TextureView never gets a
                // SurfaceTexture on this device, so
                // isAvailable stayed false, showAvatarVideo
                // returned early every time and no clip was
                // ever prepared (0.14.0 showed the poster
                // PNG only). Hidden slots stay VISIBLE with
                // alpha 0 instead; the poster shows through.
                visibility = View.VISIBLE
                alpha = 0f
                surfaceTextureListener = videoTextureListener(slot)
            }
        }
        for (videoView in avatarVideoViews) {
            avatarFrame.addView(videoView, matchParent())
        }
        avatarFrame.addView(avatarBorderView, matchParent())
        avatarFrame.addView(
            meterRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        // State label (0.18.4): overlaid at the avatar's
        // bottom edge instead of a reserved row under it,
        // so there is no gap before the reply bubble and
        // the layout never shifts. Pill background keeps it
        // readable over the clip; lifted above the meter
        // row while recording (onRecordingLevel).
        stateLabelView = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(10), dp(2), dp(10), dp(2))
            background = roundedBg(0xAA000000.toInt(), 12f)
            isClickable = false
        }
        avatarFrame.addView(
            stateLabelView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(6) }
        )
        // Height == width via SquareFrameLayout.onMeasure;
        // the reply bubble (weight 1 below) adapts to the
        // remaining space instead of squeezing the avatar.
        main.addView(
            avatarFrame,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // Accessibility-off prompt stays on main (0.11.4).
        a11yPromptView = TextView(this).apply {
            text = "イヤホンボタンを使うにはユーザー補助をONに"
            textSize = 14f
            setTextColor(COLOR_WARN)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(12), dp(4), dp(12), 0)
        }
        a11yPromptButton = darkButton("ユーザー補助設定を開く") {
            openAccessibilitySettings()
        }.apply { visibility = View.GONE }
        main.addView(a11yPromptView)
        main.addView(a11yPromptButton)

        // Pairing PTT prompt (0.13.8): prominent while a
        // pairing confirmation waits for the physical press.
        confirmPromptView = TextView(this).apply {
            text = PairingPrompt.TEXT
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(COLOR_WARN)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        main.addView(confirmPromptView)

        confirmButton = darkButton("ペアリングを承認（PTTの代替）") {
            runtime?.confirmFromUi()
        }.apply {
            isEnabled = false
            visibility = View.GONE
        }
        main.addView(confirmButton)

        // Reply bubble; long-press copies (0.18.1: history
        // moved to its own bottom-left button).
        replyView = TextView(this).apply {
            text = ReplyBubble.PLACEHOLDER
            setTextColor(COLOR_TEXT)
        }
        val replyScroll = ScrollView(this)
        replyScroll.addView(replyView)
        // 0.13.1: the ScrollView (and its TextView) consumed
        // every tap inside the bubble. Detect a long press
        // (small move, held) on the scroll surface itself;
        // real scroll drags still scroll. Short taps do
        // nothing since 0.18.1 (history has its own button).
        var downX = 0f; var downY = 0f; var downAt = 0L
        // Registered on the ScrollView only, in raw (screen)
        // coordinates (0.13.10): the old dual registration on
        // scroll + child mixed two coordinate systems once
        // scrolled, and could see one gesture twice. The
        // TextView is not clickable, so touches fall through
        // to the ScrollView's listener; returning false keeps
        // real scroll drags scrolling.
        val longPressCopy = View.OnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    downAt = SystemClock.uptimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    if (downAt != 0L) {
                        val moved = kotlin.math.hypot(
                            ev.rawX - downX, ev.rawY - downY
                        )
                        val heldMs =
                            SystemClock.uptimeMillis() - downAt
                        if (moved < dp(12) && heldMs >= 500) {
                            // Long-press copies the reply
                            // (0.13.4). Empty bubble: copyText
                            // no-ops.
                            copyText(replyView.text.toString())
                        }
                    }
                    downAt = 0L
                }
                MotionEvent.ACTION_CANCEL -> downAt = 0L
            }
            false
        }
        replyScroll.setOnTouchListener(longPressCopy)
        replyBubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_BUBBLE, 18f)
            // Bottom padding keeps text above the overlaid
            // bottom buttons while the bubble background
            // extends behind them to the screen bottom.
            setPadding(
                dp(12), dp(10), dp(12),
                dp(MainLayout.REPLY_BOTTOM_PADDING_DP)
            )
            contentDescription = "返信（長押しでコピー）"
        }
        replyBubble.addView(
            replyScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        )
        main.addView(
            replyBubble,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply {
                // Minimal margins on all sides (0.18.4).
                leftMargin = dp(MainLayout.REPLY_SIDE_MARGIN_DP)
                rightMargin = dp(MainLayout.REPLY_SIDE_MARGIN_DP)
                topMargin = dp(MainLayout.AVATAR_REPLY_GAP_DP)
                bottomMargin = 0
            }
        )
        applyReplyFontSize()

        // Bottom (0.18.0): large camera centered, TTS right.
        // Settings/chat moved to the flick pages. History
        // button bottom-left since 0.18.1 (was bubble tap).
        // Overlaid on the reply bubble (0.18.4): the bubble
        // background runs behind the buttons to the screen
        // bottom; its bottom padding keeps text clear.
        val bottom = FrameLayout(this).apply {
            setPadding(dp(10), dp(4), dp(10), dp(8))
        }
        val (historyBtn, _) = roundButton("ic_history", "履歴", true) {
            Log.i("AtomGadget", "ui: history open")
            showScreen(Screen.HISTORY)
        }
        val (cameraBtn, _) = roundButton("ic_photo_camera", "カメラ", true, 72) {
            openCameraScreen()
        }
        val (ttsBtn, ttsCircle) = roundButton("ic_volume_up", "読み上げ", true) {
            setTtsEnabled(!ttsEnabled())
        }
        ttsButtonIcon = ttsCircle
        ttsIconView = ttsCircle.getChildAt(0) as ImageView
        bottom.addView(
            historyBtn,
            FrameLayout.LayoutParams(
                dp(64), FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.BOTTOM
            )
        )
        bottom.addView(
            cameraBtn,
            FrameLayout.LayoutParams(
                dp(96), FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            )
        )
        bottom.addView(
            ttsBtn,
            FrameLayout.LayoutParams(
                dp(64), FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.BOTTOM
            )
        )
        frame.addView(main, matchParent())
        frame.addView(
            bottom,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        // Headset-connected icon, top-left.
        headsetIconView = ImageView(this).apply {
            setIcon(this, "ic_headphones")
            imageTintList = ColorStateList.valueOf(COLOR_TEXT)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = circleBg(COLOR_ACCENT, filled = true)
            contentDescription = "イヤホン接続中"
            visibility = View.INVISIBLE
        }
        frame.addView(
            headsetIconView,
            FrameLayout.LayoutParams(dp(32), dp(32)).apply {
                leftMargin = dp(8); topMargin = dp(8)
            }
        )
        return frame
    }

    private fun applyReplyFontSize() {
        if (!::replyBubble.isInitialized) return
        val size = replyFontSize()
        replyView.textSize = size.textSp
        // Frame height adapts to the space under the square
        // avatar (0.18.3, weight 1 in buildMainView); only
        // the font size is selectable.
        if (::replyFontSizeView.isInitialized) {
            replyFontSizeView.text = size.labelJa
        }
    }

    /**
     * Camera screen (0.15.0): full-bleed preview, status line
     * on top, cancel / shutter / flip along the bottom. The
     * preview TextureView is resized to the rotated buffer
     * aspect when preview starts (see cameraListener).
     */
    private fun buildCameraView(): View {
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        cameraPreview = TextureView(this)
        cameraPreview.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surface: SurfaceTexture, width: Int, height: Int
                ) {
                    startCameraIfReady()
                }

                override fun onSurfaceTextureSizeChanged(
                    surface: SurfaceTexture, width: Int, height: Int
                ) = Unit

                override fun onSurfaceTextureDestroyed(
                    surface: SurfaceTexture
                ): Boolean {
                    cameraCapture.close()
                    return true
                }

                override fun onSurfaceTextureUpdated(
                    surface: SurfaceTexture
                ) = Unit
            }
        frame.addView(cameraPreview, matchParent())

        cameraStatusView = TextView(this).apply {
            text = "カメラ起動中…"
            textSize = 13f
            setTextColor(COLOR_TEXT)
            gravity = Gravity.CENTER
            setBackgroundColor(0x66000000)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        frame.addView(
            cameraStatusView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.TOP }
        )

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(0x66000000)
            setPadding(dp(8), dp(10), dp(8), dp(14))
        }
        fun cameraAction(icon: String, caption: String, onClick: () -> Unit) =
            FrameLayout(this).apply {
                background = circleBg(COLOR_MUTED, filled = true)
                contentDescription = caption
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
                addView(iconView(icon, 28))
            }
        cameraCancelButton = cameraAction("ic_close", "キャンセル") {
            // Mid-record cancel discards (showScreen closes
            // the camera without sending).
            showScreen(Screen.MAIN)
        }
        shutterButton = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_ACCENT)
                setStroke(dp(3), COLOR_TEXT)
            }
            contentDescription = "シャッター"
            isClickable = true
            isFocusable = true
            setOnClickListener { onShutterTapped() }
            shutterIconView = iconView("ic_photo_camera", 40)
            // Dark glyph on the accent-filled shutter circle.
            shutterIconView.imageTintList =
                ColorStateList.valueOf(Color.BLACK)
            addView(shutterIconView)
        }
        cameraFlipButton = cameraAction("ic_cameraswitch", "カメラ切替") {
            if (cameraRecording) return@cameraAction
            cameraFrontFacing = !cameraFrontFacing
            cameraCapture.close()
            startCameraIfReady()
        }
        bottom.addView(
            cameraCancelButton,
            LinearLayout.LayoutParams(dp(52), dp(52))
        )
        bottom.addView(
            shutterButton,
            LinearLayout.LayoutParams(dp(72), dp(72)).apply {
                leftMargin = dp(24); rightMargin = dp(24)
            }
        )
        bottom.addView(
            cameraFlipButton,
            LinearLayout.LayoutParams(dp(52), dp(52))
        )
        frame.addView(
            bottom,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM }
        )

        // Photo / video mode pill above the shutter row
        // (0.15.2). Disabled while recording.
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun modeButton(label: String, video: Boolean) =
            TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(COLOR_TEXT)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(6), dp(16), dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (cameraRecording) return@setOnClickListener
                    cameraVideoMode = video
                    refreshCameraControls()
                    cameraStatusView.text =
                        if (video) "動画モード（最大${CameraPhoto.MAX_VIDEO_MS / 1000}秒）"
                        else "写真モード"
                }
            }
        cameraModePhotoButton = modeButton("写真", video = false)
        cameraModeVideoButton = modeButton("動画", video = true)
        modeRow.addView(
            cameraModePhotoButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8) }
        )
        modeRow.addView(
            cameraModeVideoButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        frame.addView(
            modeRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                bottomMargin = dp(108)
            }
        )
        refreshCameraControls()
        return frame
    }

    private fun buildHistoryView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        col.addView(headerBar("履歴", onRefresh = {
            Log.i("AtomGadget", "ui: history refresh")
            runtime?.refreshChatHistory("history refresh")
            Toast.makeText(
                this, "履歴を更新しています", Toast.LENGTH_SHORT
            ).show()
        }))
        historyList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(12))
        }
        historyScroll = ScrollView(this)
        historyScroll.addView(historyList)
        col.addView(
            historyScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        return col
    }

    private fun buildSettingsView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        col.addView(headerBar("設定"))
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val scroll = ScrollView(this)
        scroll.addView(list)
        col.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        list.addView(sectionHeader("接続"))
        // SDK token entry (was in the old detail view).
        tokenStateView = settingRow(list, "SDKトークン", "")
        tokenInput = EditText(this).apply {
            hint = "SDK token (mgst_...)"
            textSize = 13f
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_SURFACE, 10f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        list.addView(
            tokenInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(16); rightMargin = dp(16)
            }
        )
        list.addView(
            darkButton("SDKトークンを保存") {
                val value = tokenInput.text.toString().trim()
                if (value.isNotEmpty()) {
                    runtime?.storeSdkToken(value, "manual entry")
                    tokenInput.text.clear()
                }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(16); rightMargin = dp(16)
                topMargin = dp(6)
            }
        )
        // Service start/stop.
        val serviceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }
        serviceRow.addView(
            darkButton("サービス開始") { startGadgetService() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        serviceRow.addView(
            darkButton("サービス停止") { stopGadgetService() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(8) }
        )
        list.addView(serviceRow)
        wifiStateView = settingRow(list, "Wi-Fiセッション", "未開始") {
            runtime?.startWifiSession("manual button")
        }
        sideChatView = settingRow(
            list, "サイドチャット",
            SideChatList.labelFor(sideChatEntries(), sideChatId())
        ) {
            showSideChatPicker()
        }

        list.addView(sectionHeader("権限"))
        micStateView = settingRow(list, "マイク権限", "") {
            openAppSettings()
        }
        cameraStateView = settingRow(list, "カメラ権限", "") {
            openAppSettings()
        }
        locationStateView = settingRow(list, "位置情報権限", "") {
            openAppSettings()
        }
        batteryOptView = settingRow(list, "電池最適化の除外", "") {
            requestBatteryOptExclusion()
        }
        accessibilityStateView = settingRow(
            list, "ユーザー補助（イヤホンボタン）", ""
        ) {
            openAccessibilitySettings()
        }

        list.addView(sectionHeader("表示・音声"))
        replyFontSizeView = settingRow(
            list, "返信文字サイズ", replyFontSize().labelJa
        ) {
            val next = replyFontSize().next()
            uiPrefs().edit()
                .putString("reply_font_size", next.prefValue).apply()
            applyReplyFontSize()
        }
        ttsStateView = settingRow(list, "読み上げ（TTS）", "ON") {
            setTtsEnabled(!ttsEnabled())
        }
        speakAllStateView = settingRow(list, "全返信を読み上げ", "OFF") {
            setSpeakAllEnabled(!speakAllEnabled())
        }
        ttsEngineView = settingRow(
            list, "読み上げエンジン", SanottsPrefs.labelFor(ttsEngine())
        ) {
            val next = SanottsPrefs.nextEngine(ttsEngine())
            val rt = runtime
            if (rt != null) rt.setTtsEngine(next)
            else uiPrefs().edit().putString("tts_engine", next).apply()
            refreshTtsUi()
        }
        // System TTS tuning (0.17.1): tap to cycle presets;
        // each change speaks a short sample (system engine).
        ttsVoiceView = settingRow(list, "システム声", "既定") {
            val rt = runtime
            if (rt != null && !rt.cycleTtsVoice()) {
                // Engine initializing; its init log lists voices.
                ttsVoiceView.text = "取得中…もう一度"
            } else {
                refreshTtsUi()
            }
        }
        ttsPitchView = settingRow(list, "声の高さ", "1.00×") {
            val rt = runtime
            if (rt != null) rt.cycleTtsPitch()
            else uiPrefs().edit().putFloat(
                "tts_pitch",
                SystemTtsPrefs.nextPitch(
                    uiPrefs().getFloat(
                        "tts_pitch", SystemTtsPrefs.DEFAULT_PITCH
                    )
                )
            ).apply()
            refreshTtsUi()
        }
        ttsRateView = settingRow(list, "読み上げ速度", "1.00×") {
            val rt = runtime
            if (rt != null) rt.cycleTtsRate()
            else uiPrefs().edit().putFloat(
                "tts_rate",
                SystemTtsPrefs.nextRate(
                    uiPrefs().getFloat(
                        "tts_rate", SystemTtsPrefs.DEFAULT_RATE
                    )
                )
            ).apply()
            refreshTtsUi()
        }
        settingRow(list, "音声クレジット", "sanoTTS-jp（つくよみちゃん）")

        list.addView(sectionHeader("デバッグ"))
        statusView = settingRow(list, "状態", "starting")
        pttStateView = settingRow(list, "PTT最終受信", "")
        headsetConnView = settingRow(list, "イヤホン接続", "未接続")
        headsetStateView = settingRow(
            list, "イヤホンボタン最終イベント", "イヤホンボタン: 未受信"
        )

        list.addView(sectionHeader("ログ"))
        settingRow(list, "ログ表示", "タップで表示") {
            showScreen(Screen.LOG)
        }

        list.addView(sectionHeader("情報"))
        settingRow(
            list, "バージョン",
            "Atom Gadget ${GadgetRuntime.VERSION}"
        )
        return col
    }

    private fun buildLogView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        col.addView(headerBar("ログ", Screen.SETTINGS))
        logView = TextView(this).apply {
            textSize = 11f
            setTextColor(COLOR_MUTED)
            setPadding(dp(12), dp(6), dp(12), dp(12))
        }
        logScroll = ScrollView(this).apply {
            background = roundedBg(COLOR_SURFACE, 10f)
        }
        logScroll.addView(logView)
        col.addView(
            logScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply {
                leftMargin = dp(10); rightMargin = dp(10)
                bottomMargin = dp(10)
            }
        )
        return col
    }

    private fun buildScreensaverView(): FrameLayout {
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
        }
        screensaverAvatar = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.35f
        }
        // Screensaver face is fixed (0.13.9), not a mirror of
        // the main avatar state.
        try {
            assets.open(AvatarState.SCREENSAVER.asset).use {
                screensaverAvatar.setImageBitmap(
                    BitmapFactory.decodeStream(it)
                )
            }
        } catch (e: Exception) { }
        frame.addView(screensaverAvatar, matchParent())
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        screensaverClock = TextView(this).apply {
            textSize = 56f
            setTextColor(COLOR_TEXT)
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
        }
        screensaverDate = TextView(this).apply {
            textSize = 16f
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
        }
        col.addView(screensaverClock)
        col.addView(screensaverDate)
        frame.addView(
            col,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        return frame
    }

    // ---------------------------------------------------------- settings actions
    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) { /* no settings app: ignore */ }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) { /* ignore */ }
    }

    private fun requestBatteryOptExclusion() {
        // Doze/app-standby exemption: without it the system may
        // still defer our threads screen-off even as a
        // foreground service on some builds.
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                )
            } catch (e2: Exception) { /* ignore */ }
        }
    }

    private fun refreshAccessibilityState() {
        if (!::accessibilityStateView.isInitialized) return
        // Runtime detail (plug / accessibility / wake lock)
        // wins when available; local check covers pre-bind.
        val detail = runtime?.headsetDetailText
        if (!detail.isNullOrEmpty()) {
            accessibilityStateView.text = detail
            return
        }
        val enabled = AccessibilityState.isEnabled(
            Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ),
            packageName,
            ".HeadsetKeyService"
        )
        accessibilityStateView.text =
            "イヤホンボタン（ユーザー補助）: " +
                if (enabled) "有効" else "無効（設定でONにしてください）"
    }

    private fun refreshBatteryOptSummary() {
        if (!::batteryOptView.isInitialized) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        batteryOptView.text =
            if (exempt) "除外済み" else "未除外（タップでリクエスト）"
    }

    companion object {
        private const val REQ_LOCATION = 1
        private const val REQ_ENABLE_BT = 2
        private const val REQ_CAMERA = 3

        // Dark palette (0.13.0).
        private val COLOR_BG = Color.BLACK // pure black: matches avatar video background (0.14.2)
        private val COLOR_SURFACE = Color.rgb(0x1E, 0x2A, 0x33)
        private val COLOR_BUBBLE = Color.rgb(0x1E, 0x2A, 0x33)
        private val COLOR_BUBBLE_MINE = Color.rgb(0x14, 0x4A, 0x44)
        private val COLOR_TEXT = Color.rgb(0xEC, 0xEF, 0xF1)
        private val COLOR_MUTED = Color.rgb(0x9A, 0xA5, 0xB1)
        private val COLOR_ACCENT = Color.rgb(0x4D, 0xD0, 0xC4)
        private val COLOR_RECORDING = Color.rgb(0xFF, 0x40, 0x40)
        private val COLOR_WARN = Color.rgb(0xFF, 0xC1, 0x07)
        private val COLOR_DIVIDER = Color.rgb(0x26, 0x30, 0x3A)

        /** Survives Activity recreation within the process, so
         *  a wake that recreates us still shows the waking
         *  face. Set on screen-off, consumed on resume. */
        @Volatile
        private var screenWasOff = false
    }

    /**
     * Avatar frame (0.18.3): always square — measured height
     * equals measured width, restoring the original avatar
     * size. The reply bubble below takes the rest.
     */
    private class SquareFrameLayout(context: Context) :
        FrameLayout(context) {
        override fun onMeasure(
            widthMeasureSpec: Int, heightMeasureSpec: Int
        ) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val square = MeasureSpec.makeMeasureSpec(
                MainLayout.avatarHeightPx(width),
                MeasureSpec.EXACTLY
            )
            super.onMeasure(widthMeasureSpec, square)
        }
    }

    /**
     * Header back button (0.13.3): chevron drawn on Canvas so
     * its ink is centered on the view's vertical center exactly,
     * matching the title's CENTER_VERTICAL center. A text "‹"
     * cannot do this — its ink is offset within the em box.
     * Sized 48x56dp by the header layout (touch target >= 48dp).
     */
    private class ChevronBackView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_TEXT
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val density = resources.displayMetrics.density
            paint.strokeWidth = ChevronGeometry.STROKE_DP * density
            val p = ChevronGeometry.points(
                width.toFloat(), height.toFloat(), density
            )
            canvas.drawLine(p[0], p[1], p[2], p[3], paint)
            canvas.drawLine(p[2], p[3], p[4], p[5], paint)
        }
    }
}
