package jp.poi.atomgadget

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaMetadataRetriever
import android.media.ExifInterface
import android.media.MediaPlayer
import android.location.LocationManager
import android.net.Uri
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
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
 * 0.13.0 redesign (038-UI-REDESIGN.md): dark main screen with a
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
 *
 * 0.18.7: NFC read spike (record 66); 0.18.8 full NFC
 * tags (record 67). While resumed, reader mode reads a
 * tag UID; unregistered tags open a naming dialog
 * (UID -> name + action in ui prefs, device-local only),
 * registered tags either speak locally or send a canned
 * text (name + time, never the UID) via the send queue.
 * Same tag re-fires at most every 10 s; taps during
 * recording / camera are discarded.
 *
 * 0.18.9: side-chat picker and NFC tag list are
 * full-screen overlay lists (large rows, scroll) instead
 * of AlertDialog item lists, which were cramped on this
 * screen. Back returns to the opening page (menu or
 * settings for the picker, settings for NFC).
 *
 * 0.18.10: settings rows that cycled on tap (font size,
 * TTS on/off, speak-all, engine, voice, pitch, rate) open
 * the same full-screen list with a check on the current
 * value. Voice/pitch/rate stay open to audition several.
 *
 * 0.18.11: the connection section aligns with the rest —
 * SDK token is a normal row opening a full-screen entry
 * form (was an inline field + button in the list),
 * service start/stop and Wi-Fi session start open the
 * same selection list (was two bare buttons / an
 * immediate-action row). Summaries are short Japanese
 * like the other rows; the token value is never shown.
 *
 * 0.18.12: area (geofence) reminders — settings list +
 * registration dialog (name, centre typed or current
 * location, radius 200/300/500 m, reminder text, once).
 * Monitoring itself lives in the runtime
 * (GeofenceMonitor), so it fires screen-off; coordinates
 * are shown only in the edit dialog, never logged.
 *
 * 0.18.13: alarms — settings list (view/cancel; set by
 * voice via alarm.set) and a ringing overlay with
 * stop / snooze (5 min). Ringing lives in the runtime;
 * PTT / headset button also stop it.
 *
 * 0.18.14: REON POCKET TAG BLE scan spike (record 74).
 * Settings > REON Tag opens a scan screen; while it is
 * shown (and resumed) we scan for Sony company id
 * 0x012D / the tag service UUID, XOR-decode the payload
 * and show masked-address decoded hex for identifying
 * the temperature/humidity fields (record 73).
 *
 * 0.18.15: formal decode + reon.tag.read invoke
 * (record 75). Background monitoring lives in the
 * runtime (ReonTagMonitor, duty-cycled) and only while
 * enabled in settings (default off); the scan screen
 * stays as diagnostics and feeds the same cache.
 * 0.18.16: corrected layout (record 76) — temperature
 * int16 LE/100 at +3, humidity LE/100 at +5, light raw
 * at +7, accel raw +8..10, battery +11; the earlier
 * BE-at-+4 reading was a shifted coincidence.
 *
 * 0.18.17: geofence.set/cancel/list invoke (record 77);
 * Muse can register area reminders into the same list
 * this screen edits (onGeofencesChanged refreshes it).
 *
 * 0.18.18: app icon (record 78) — candidate B (closer
 * crop) as adaptive icon + legacy mipmaps.
 *
 * 0.18.19: upside-down spike (record 81, plan 80 step 1).
 * 0.18.21: full upside-down演出 (record 82) — sensor
 * detection, auto-rotation ON enables / OFF maintains,
 * IDLE only, startup/resume aligns without animation.
 */
class MainActivity : Activity() {

    // Pages since 0.20.20 (record 124): CHATS | MAIN |
    // MENU; SETTINGS and the lists are overlays.
    private enum class Screen {
        CHATS, MAIN, MENU, HISTORY, SETTINGS, LOG, CAMERA,
        NFC_LIST, SETTING_CHOICE, TOKEN_INPUT,
        GEOFENCE_LIST, ALARM_LIST, REON_SCAN, VM_IMAGE,
        MEDIA_VIEWER, MAP
    }

    /** Map screen mode (0.20.36, record 142). */
    private enum class MapMode { EDIT_CENTRE, DISPLAY }

    /**
     * Geofence edit-dialog contents carried across the
     * map screen (0.20.36): opening the map dismisses
     * the dialog, so the draft is what reopens it with
     * the adjusted centre. Coordinates stay on-device.
     */
    private data class GeofenceDraft(
        val existingId: String?,
        val name: String,
        val message: String,
        val radiusM: Int,
        val once: Boolean,
        val enabled: Boolean,
        val transition: Geofence.Transition,
        val latitude: Double?,
        val longitude: Double?,
        /** Pinned destination chat (record 148). */
        val targetChatId: String? = null
    )

    // @Volatile: read on the NFC binder thread for the
    // tap gate (record 83 #19).
    @Volatile private var screen = Screen.MAIN
    /** Page a full-screen list overlay returns to (0.18.9):
     *  NFC / choice / token / REON / VM image from settings,
     *  geofence / alarm from the menu page (0.20.20).
     *  Header back and system back both use it. */
    private var listReturnScreen = Screen.MAIN
    private lateinit var chatsView: View
    private lateinit var chatsList: LinearLayout
    private lateinit var chatsScroll: ScrollView
    private lateinit var mainView: View
    private lateinit var menuView: View
    private lateinit var menuList: LinearLayout
    private lateinit var nfcListView: View
    private lateinit var nfcList: LinearLayout
    private lateinit var nfcListScroll: ScrollView
    private lateinit var geofenceListView: View
    private lateinit var geofenceList: LinearLayout
    private lateinit var geofenceListScroll: ScrollView
    /** OSM map screen (0.20.36, record 142). */
    private lateinit var mapView: View
    private lateinit var osmMapView: OsmMapView
    private lateinit var mapTitleView: TextView
    private lateinit var mapFooterView: TextView
    private lateinit var mapRadiusButton: Button
    private lateinit var mapCentreButton: Button
    private lateinit var mapConfirmButton: Button
    private lateinit var mapPinButton: Button
    private var mapMode = MapMode.DISPLAY
    private var mapReturnScreen = Screen.MAIN
    private var geofenceDraft: GeofenceDraft? = null
    private var mapDisplayNote: String? = null
    private var mapTileMissing = 0
    private var mapTileFailed = 0
    private lateinit var alarmListView: View
    private lateinit var alarmList: LinearLayout
    private lateinit var alarmListScroll: ScrollView
    private lateinit var reonScanView: View
    private lateinit var reonScanList: LinearLayout
    private lateinit var reonScanScroll: ScrollView
    private lateinit var reonStateView: TextView
    /** VM image fetch spike screen (record 97). */
    private lateinit var vmImageView: View
    private lateinit var vmImagePicture: ImageView
    private lateinit var vmImageStatus: TextView
    private var vmImageFetching = false
    /** Media viewer (record 98): one screen, kind-switched
     *  content. [mediaGeneration] cancels in-flight fetches
     *  and stale player callbacks on back / new tap. */
    private lateinit var mediaViewerView: View
    private lateinit var mediaTitleView: TextView
    private lateinit var mediaStatusView: TextView
    private lateinit var mediaImageView: ImageView
    private lateinit var mediaVideoView: TextureView
    private lateinit var mediaAudioIcon: ImageView
    private lateinit var mediaTextScroll: ScrollView
    private lateinit var mediaTextColumn: LinearLayout
    private lateinit var mediaControlsRow: LinearLayout
    private lateinit var mediaPlayButton: FrameLayout
    private lateinit var mediaPlayIcon: ImageView
    private lateinit var mediaSeekBar: SeekBar
    private lateinit var mediaTimeView: TextView
    private lateinit var mediaErrorRow: LinearLayout
    private var mediaRef: MediaRef? = null
    // Diagnostic signatures already logged this process
    // (record 102): chips are rebuilt on every render, so
    // each distinct tag/kind/MIME shape logs once.
    private val mediaDiagLogged = mutableSetOf<String>()
    private var mediaReturnScreen = Screen.MAIN
    @Volatile private var mediaGeneration = 0
    private var mediaPlayer: MediaPlayer? = null
    private var mediaPlayerReady = false
    private var mediaVideoSurface: Surface? = null
    private var mediaVideoWidth = 0
    private var mediaVideoHeight = 0
    private var mediaScrubbing = false
    private var historyRestoreScrollY: Int? = null
    private val mediaTicker = object : Runnable {
        override fun run() {
            updateMediaControls()
            if (screen == Screen.MEDIA_VIEWER &&
                mediaPlayer != null
            ) {
                motionHandler.postDelayed(this, 250L)
            }
        }
    }
    /** Ringing overlay (0.18.13), above every screen. */
    private lateinit var alarmRingingView: View
    private lateinit var alarmRingingLabel: TextView
    private lateinit var alarmRingingTime: TextView
    private lateinit var settingChoiceView: View
    private lateinit var settingChoiceTitle: TextView
    private lateinit var settingChoiceList: LinearLayout
    private lateinit var settingChoiceScroll: ScrollView
    private lateinit var tokenInputView: View
    private lateinit var tokenInputList: LinearLayout
    private lateinit var tokenNoteView: TextView
    /** Which setting the selection list edits (0.18.10). */
    private var settingChoiceKind =
        SettingChoiceKind.REPLY_FONT_SIZE
    private lateinit var pageMarkerView: LinearLayout
    private lateinit var pageMarkerSegments: Array<View>
    private lateinit var pageMarkerBadge: View
    private var unreadReplyBadge = false
    @Volatile private var voiceRecording = false
    private lateinit var historyView: View
    private lateinit var settingsView: View
    private lateinit var logScreenView: View
    private lateinit var cameraView: View
    private lateinit var cameraPreview: TextureView
    private lateinit var cameraStatusView: TextView
    private lateinit var shutterButton: FrameLayout
    private lateinit var shutterIconView: ImageView
    private val cameraCapture by lazy { CameraCapture(this) }
    // Headless one-shot photo for the BT earphone button
    // (0.20.16, record 119): separate instance + dummy
    // SurfaceTexture so the camera screen never opens.
    private val btPhotoCapture by lazy { CameraCapture(this) }
    @Volatile private var btPhotoInFlight = false
    private var btPhotoTexture: SurfaceTexture? = null
    private var btPhotoDone: ((Boolean) -> Unit)? = null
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
    /** Pin-attach indicator, top-right (0.20.40). */
    private lateinit var pinAttachIconView: ImageView
    private lateinit var stateLabelView: TextView
    private lateinit var replyBubble: LinearLayout
    private lateinit var replyView: TextView
    // Main-screen redesign (0.19.0, record 88/89)
    private lateinit var mainColumn: LinearLayout
    private lateinit var topSpacer: View
    private lateinit var bottomSpacer: View
    private lateinit var bubbleScroll: ScrollView
    private lateinit var userBubble: LinearLayout
    private lateinit var userView: TextView
    private lateinit var cameraButtonCol: LinearLayout
    private lateinit var cameraButtonCircle: FrameLayout
    private lateinit var bubbleTimeoutView: TextView
    private lateinit var screensaverDelayView: TextView
    private lateinit var chatNameHeaderView: TextView
    private lateinit var chatNameHeaderSettingView: TextView
    private lateinit var badgeAlertView: TextView
    private lateinit var silentModeView: TextView
    private lateinit var btEarphoneMicView: TextView
    /** Chip columns under the main bubble texts (98). */
    private lateinit var userChips: LinearLayout
    private lateinit var replyChips: LinearLayout
    /** Original bubble texts (tags included): the views
     *  show the parsed text, copy/updates use these. */
    private var mainUserOriginal = ""
    private var mainReplyOriginal = ""
    private var bubblesShowing = false
    private var bubbleLastActivityMs = 0L
    private var mainCentered: Boolean? = null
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
    private lateinit var ttsStateView: TextView
    private lateinit var speakAllStateView: TextView
    private lateinit var ttsEngineView: TextView
    private lateinit var ttsVoiceView: TextView
    private lateinit var ttsPitchView: TextView
    private lateinit var ttsRateView: TextView
    private lateinit var ttsMaintenanceView: TextView
    private lateinit var nfcStateView: TextView
    private lateinit var serviceStateView: TextView
    private lateinit var btShutterStateView: TextView
    private lateinit var btEarphoneSwapView: TextView
    private lateinit var tokenInput: EditText

    private val avatarBitmaps = mutableMapOf<String, Bitmap?>()
    /** Last state from the runtime; [avatarState] is what is
     *  actually shown (waking override applied). */
    private var runtimeAvatarState: AvatarState = AvatarState.DARK
    private var avatarState: AvatarState = AvatarState.DARK
    private var avatarShown = false
    private var wakingUntilMs = 0L
    // Upside-down演出 (0.18.19 spike, 0.18.21 full,
    // record 82): OrientationEventListener + pure policy.
    private var upsideActive = false
    private var upsideManual = false
    private var upsideSummary: TextView? = null
    private var upsideSettingSummary: TextView? = null
    private val upsidePolicy = UpsideDownPolicy()
    private var lastOrientationDeg = -1
    private var upsideAlignPending = true
    private var upsideAlignDeadlineMs = 0L
    private var upsideListenerOn = false
    private var upsideGateLog: String? = null
    private var upsideBlockedLogMs = 0L
    private val upsideWatchdog = Runnable {
        finishUpside("watchdog")
    }
    private val upsideListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                lastOrientationDeg = degrees
                evaluateUpside()
            }
        }
    }
    private val autoRotationObserver =
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                Log.i("AtomGadget",
                    "upside: autoRotation=${autoRotationOn()}")
                if (!autoRotationOn() && upsideActive &&
                    !upsideManual) {
                    cancelUpside("auto-rotation off")
                }
                updateUpsideListener()
                refreshUpsideSummaries()
                evaluateUpside()
            }
        }
    private var touchUntilMs = 0L
    private var headsetPlugged = false
    private var pairingConfirm = false

    // Ticker (0.12.3 avatar motion; since 0.14.0 only waking
    // expiry + idle screensaver/clock): runs only while resumed.
    private val motionHandler = Handler(Looper.getMainLooper())
    private var motionRunning = false
    @Volatile private var resumed = false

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

    // NFC tags (0.18.7 spike, 0.18.8 registry): adapter
    // may be null without NFC (uses-feature required=false).
    private var nfcAdapter: NfcAdapter? = null
    private var nfcAdapterChecked = false
    private var nfcOffToastShown = false
    private val nfcDebounce = NfcTag.Debounce()
    private var nfcDialog: AlertDialog? = null

    /**
     * Every AlertDialog currently up (record 83
     * #15/#23): dismissAllDialogs closes them on alarm
     * ringing (no dialog window may cover stop/snooze),
     * screen change, recording start and onDestroy,
     * and the NFC tap gate (#19) reads
     * [anyDialogShowing] on the binder thread so a tap
     * never overwrites dialog input. Main-thread set;
     * the flag is the volatile mirror.
     */
    private val openDialogs = mutableSetOf<AlertDialog>()
    @Volatile private var anyDialogShowing = false

    /** Register [dialog] in [openDialogs]; returns it. */
    private fun trackDialog(dialog: AlertDialog): AlertDialog {
        openDialogs.add(dialog)
        anyDialogShowing = true
        dialog.setOnDismissListener {
            openDialogs.remove(dialog)
            if (nfcDialog === dialog) nfcDialog = null
            anyDialogShowing = openDialogs.isNotEmpty()
        }
        return dialog
    }

    /** Show a builder dialog tracked for alarm/NFC gates. */
    private fun showTrackedDialog(
        builder: AlertDialog.Builder
    ): AlertDialog = showTrackedDialog(builder.create())

    /**
     * Show an already-created dialog tracked for the
     * alarm/NFC gates (record 83 #23: every AlertDialog
     * goes through here so dismissAllDialogs can reach
     * it on screen change, recording start, alarm
     * ringing and onDestroy — an untracked dialog leaks
     * its window or floats over the next screen).
     */
    private fun showTrackedDialog(
        dialog: AlertDialog
    ): AlertDialog {
        trackDialog(dialog)
        try {
            dialog.show()
        } catch (e: Exception) {
            // Window gone (finishing): do not leave the
            // NFC gate flag stuck on.
            openDialogs.remove(dialog)
            if (nfcDialog === dialog) nfcDialog = null
            anyDialogShowing = openDialogs.isNotEmpty()
            throw e
        }
        return dialog
    }

    private fun dismissAllDialogs() {
        // Copy: dismiss() mutates openDialogs via the
        // dismiss listener.
        for (dialog in openDialogs.toList()) {
            try { dialog.dismiss() } catch (e: Exception) {
                // Already gone with the window.
            }
        }
        openDialogs.clear()
        anyDialogShowing = false
        nfcDialog = null
    }

    /** Ringing overlay up (main thread). */
    private fun alarmRingingShowing(): Boolean =
        ::alarmRingingView.isInitialized &&
            alarmRingingView.visibility == View.VISIBLE

    // REON Tag scan spike (0.18.14): scan only while the
    // scan screen is shown and resumed. Last payload kept
    // in memory only for same-tag / changed comparison;
    // the address inside is never logged or displayed.
    private var reonScanner: BluetoothLeScanner? = null
    private var reonScanning = false
    private var reonCount = 0
    private var reonLast: ReonTag.Parsed? = null
    private var reonStatusText = "未スキャン"

    private var flickDownX = 0f
    private var flickDownY = 0f
    private var flickConsumed = false
    private var sendQueueCount = 0
    /** Pin armed for next voice memo (0.20.40). */
    private var pinAttachArmed = false
    @Volatile private var runtime: GadgetRuntime? = null
    /**
     * bindService() has been issued and not yet unbound
     * (record 83 #5/#23). This is the ONLY bind flag: it
     * is set from bindService()'s return value, stays
     * true across onServiceDisconnected (a pending bind
     * and a crashed-service binding, which the system
     * reconnects when the service restarts, both count),
     * and is cleared only by an actual unbindService()
     * in stop/destroy. The old separate `bound` flag,
     * set on connect and cleared on disconnect, let
     * onDestroy skip the unbind in exactly those states
     * (ServiceConnectionLeaked) and was read nowhere.
     */
    private var bindRequested = false
    /**
     * Location/mic permission request deferred because
     * this create was an alarm launch (#5): the ringing
     * overlay comes first, the dialog after ringing
     * ends (or on a later resume with nothing ringing).
     */
    private var permissionRequestPending = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val rt = (service as GadgetService.LocalBinder).runtime
            runtime = rt
            rt.uiListener = uiListener
            // Paint the current state (the runtime kept it while no
            // Activity existed).
            statusView.text = rt.statusText
            logView.text = rt.logText()
            tokenStateView.text = rt.tokenStateText
            refreshServiceSummary()
            refreshTokenNote()
            micStateView.text = rt.micStateText
            wifiStateView.text = rt.wifiStateText
            pttStateView.text = rt.pttStateText
            headsetStateView.text = rt.headsetStateText
            if (rt.headsetDetailText.isNotEmpty()) {
                accessibilityStateView.text = rt.headsetDetailText
            }
            setA11yPrompt(rt.headsetA11yPrompt)
            setHeadsetPlugged(rt.headsetPlugged)
            showBubbles(rt.lastTranscriptText,
                ReplyBubble.displayText(rt.lastReplyText),
                scrollToBottom = false)
            sendQueueCount = rt.sendQueueCount()
            pinAttachArmed = rt.pinAttachArmed()
            setAvatar(rt.avatarState)
            setConfirmEnabled(rt.confirmEnabled)
            refreshTtsUi()
            // Alarm launch handled: drop the extra so a
            // later resume (or a manual service stop)
            // does not restart the service for a stale
            // alarm (#5). Before the overlay paint, so a
            // not-ringing paint can release a deferred
            // permission request.
            intent?.removeExtra(AlarmScheduler.EXTRA_ID)
            showAlarmRinging(rt.ringingAlarm)
            if (screen == Screen.HISTORY) rebuildHistory()
            // display.map held while unbound (0.20.36).
            rt.consumePendingMap()?.let { openDisplayMap(it) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            runtime?.uiListener = null
            runtime = null
            // bindRequested stays true: the binding
            // survives and reconnects if the service
            // restarts (startGadgetService re-starts it).
            // The ringing overlay must not outlive the
            // runtime that owns stop/snooze (#5): its
            // buttons would be dead and back is blocked
            // while it shows.
            showAlarmRinging(null)
            refreshServiceSummary()
        }
    }

    private val uiListener = object : GadgetRuntime.UiListener {
        override fun onLog(text: String) = runOnUiThread { logView.text = text }
        override fun onStatus(text: String) = runOnUiThread { statusView.text = text }
        override fun onTokenState(text: String) = runOnUiThread {
            tokenStateView.text = text
            refreshTokenNote()
        }
        override fun onMicState(text: String) = runOnUiThread { micStateView.text = text }
        override fun onConfirmEnabled(enabled: Boolean) =
            runOnUiThread { setConfirmEnabled(enabled) }
        override fun onBluetoothOff() = runOnUiThread {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
        }
        override fun onWifiState(text: String) = runOnUiThread {
            wifiStateView.text = text
            // Main-screen label carries the same reason
            // (record 83 #6), e.g. 未接続（DNS失敗・再試行待ち）.
            updateStateLabel(avatarState)
            // Keep an open Wi-Fi choice list honest (row
            // flips 接続する -> 再接続する on connect).
            if (screen == Screen.SETTING_CHOICE &&
                settingChoiceKind == SettingChoiceKind.WIFI_SESSION
            ) {
                rebuildSettingChoice(scrollToSelected = false)
            }
        }
        override fun onTranscript(text: String) = runOnUiThread {
            showBubbles(text, mainReplyOriginal)
            noteInteraction()
            hideScreensaver()
        }
        override fun onReply(text: String) = runOnUiThread {
            if (upsideActive) cancelUpside("reply")
            showBubbles(mainUserOriginal, text)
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
            showBubbles("", ReplyBubble.PLACEHOLDER,
                scrollToBottom = false)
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
        override fun onActivityLabel(label: String?) =
            runOnUiThread { updateStateLabel(avatarState) }
        override fun onHeadsetPlugged(plugged: Boolean) =
            runOnUiThread { setHeadsetPlugged(plugged) }
        override fun onHistoryUpdated() = runOnUiThread {
            if (screen == Screen.HISTORY) rebuildHistory()
        }
        override fun onSideChatListUpdated() = runOnUiThread {
            // A refresh requested from the chats page lands
            // while it may still be open; rebuild in place.
            if (screen == Screen.CHATS) rebuildChatList()
        }
        override fun onSendQueueChanged(count: Int) = runOnUiThread {
            sendQueueCount = count
            updateStateLabel(avatarState)
        }
        override fun onAlarmsChanged() = runOnUiThread {
            if (screen == Screen.MENU) rebuildMenu()
            if (screen == Screen.ALARM_LIST) rebuildAlarmList()
        }
        override fun onGeofencesChanged() = runOnUiThread {
            if (screen == Screen.MENU) rebuildMenu()
            if (screen == Screen.GEOFENCE_LIST) {
                rebuildGeofenceList()
            }
        }
        override fun onBadgesChanged() = runOnUiThread {
            // Badge set changed (0.20.21): refresh the
            // list dots/order and the page-marker dot.
            if (screen == Screen.CHATS) rebuildChatList()
            refreshPageDots()
        }
        override fun onAlarmRinging(entry: Alarm.Entry?) =
            runOnUiThread { showAlarmRinging(entry) }
        override fun onDisplayMap(
            request: OsmMap.DisplayRequest
        ) = runOnUiThread { openDisplayMap(request) }
        override fun onPinAttachChanged(armed: Boolean) =
            runOnUiThread {
                pinAttachArmed = armed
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
            if (active && !voiceRecording) {
                // Recording start closes any dialog
                // (record 83 #23), including on screens
                // that do not bounce back to MAIN below.
                dismissAllDialogs()
            }
            if (active && !voiceRecording &&
                (screen == Screen.CHATS || screen == Screen.MENU ||
                    screen == Screen.SETTINGS ||
                    screen == Screen.NFC_LIST ||
                    screen == Screen.GEOFENCE_LIST ||
                    screen == Screen.ALARM_LIST ||
                    screen == Screen.SETTING_CHOICE ||
                    screen == Screen.REON_SCAN ||
                    screen == Screen.VM_IMAGE ||
                    screen == Screen.MEDIA_VIEWER ||
                    screen == Screen.MAP ||
                    screen == Screen.TOKEN_INPUT)
            ) {
                // Recording start returns to main (0.18.0);
                // media playback/fetch stops with it (98).
                // The map closes too (0.20.36); an edit
                // draft is dropped, the saved entry is
                // untouched.
                if (screen == Screen.MEDIA_VIEWER) {
                    closeMediaViewer(toMain = true)
                } else {
                    if (screen == Screen.MAP &&
                        mapMode == MapMode.EDIT_CENTRE
                    ) {
                        geofenceDraft = null
                        Toast.makeText(
                            this@MainActivity,
                            "録音のため地図を閉じました",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    showScreen(Screen.MAIN)
                }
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
        // Alarm cold start (record 83 #15): turn the
        // screen on and show over the lock screen for
        // the ringing UI only. These used to be pinned
        // in the manifest, bypassing the lock screen
        // for the whole app at all times;
        // showAlarmRinging(null) clears them when
        // ringing ends (or the bind finds none).
        if (intent?.hasExtra(AlarmScheduler.EXTRA_ID) == true) {
            setTurnScreenOn(true)
            setShowWhenLocked(true)
        }
        // Keep-screen-on is only a convenience while this screen
        // is up; the gadget does not depend on it. The idle
        // screensaver dims instead of letting it sleep.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Restore persisted screen orientation (0.18.21)
        // before the UI is built; resume then aligns to the
        // physical orientation without animation.
        requestedOrientation =
            if (uiPrefs().getBoolean("upside_reverse", false)) {
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        buildUi()
        // BT shutter iOS-button camera action (0.20.13,
        // record 116): the runtime asks whether the camera
        // screen is open and fires the same shutter path as
        // a tap. Handler runs on the runtime worker thread.
        HeadsetSpikeState.cameraScreenOpen = {
            resumed && screen == Screen.CAMERA
        }
        HeadsetSpikeState.cameraShutterHandler = {
            if (resumed && screen == Screen.CAMERA) {
                runOnUiThread { onShutterTapped() }
                true
            } else {
                false
            }
        }
        // BT earphone left-double-tap photo (0.20.16,
        // record 119). Runs on the runtime worker thread.
        HeadsetSpikeState.btEarphonePhotoHandler = { onDone ->
            when {
                !resumed || !hasCameraPermission() ||
                    btPhotoInFlight -> false
                screen == Screen.CAMERA -> {
                    runOnUiThread { onShutterTapped() }
                    onDone(true)
                    true
                }
                else -> {
                    btPhotoInFlight = true
                    btPhotoDone = onDone
                    runOnUiThread { startBtPhoto() }
                    true
                }
            }
        }
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        })

        // Location (BLE scan results on Android 9) and microphone
        // (PTT voice) are both runtime permissions at targetSdk
        // 28; ask for whichever are missing in one dialog, then
        // start the service either way. Exception (#5): an
        // alarm launch binds first and defers the dialog —
        // gating the bind on the dialog left a ringing
        // alarm with no stop/snooze screen.
        if (intent?.hasExtra(AlarmScheduler.EXTRA_ID) == true) {
            permissionRequestPending =
                missingPermissions().isNotEmpty()
            startGadgetService()
        } else if (missingPermissions().isEmpty()) {
            startGadgetService()
        } else {
            requestMissingPermissions()
        }
    }

    private fun missingPermissions(): List<String> {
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
        return missing
    }

    private fun requestMissingPermissions() {
        permissionRequestPending = false
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_LOCATION)
        }
    }

    /**
     * Ask for deferred permissions once nothing is
     * ringing (#5); no-op while the overlay is up or
     * the Activity is not resumed (onResume retries).
     */
    private fun maybeRequestDeferredPermissions() {
        if (!permissionRequestPending || !resumed) return
        if (::alarmRingingView.isInitialized &&
            alarmRingingView.visibility == View.VISIBLE
        ) {
            return
        }
        if (runtime?.ringingAlarm != null) return
        // Alarm launch not yet bound: ringing state is
        // unknown, do not pop the dialog over it.
        if (runtime == null &&
            intent?.hasExtra(AlarmScheduler.EXTRA_ID) == true
        ) {
            return
        }
        requestMissingPermissions()
    }

    /**
     * Alarm launch into the surviving Activity (#5):
     * AlarmReceiver uses CLEAR_TOP | SINGLE_TOP, so a
     * task-resident MainActivity gets the alarm extra
     * here, not in onCreate. If the owner had stopped
     * the service, runtime is null and nothing would
     * bind — the alarm rang with no stop/snooze UI.
     * Bind (onServiceConnected paints the overlay), or
     * refresh the overlay when already bound.
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.hasExtra(AlarmScheduler.EXTRA_ID) != true) {
            return
        }
        // Ringing-only lock-screen bypass (#15), as in
        // onCreate; cleared by showAlarmRinging(null).
        setTurnScreenOn(true)
        setShowWhenLocked(true)
        val rt = runtime
        if (rt != null) {
            showAlarmRinging(rt.ringingAlarm)
            intent.removeExtra(AlarmScheduler.EXTRA_ID)
        } else {
            // Extra stays until onServiceConnected (or a
            // manual stop) so onResume can retry the
            // bind if this attempt does not land.
            startGadgetService()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Spike: configChanges keeps the Activity alive across
        // portrait <-> reverse portrait; log + reapply video
        // transform so recreation (or its absence) is visible.
        Log.i(
            "AtomGadget",
            "upside: onConfigurationChanged " +
                "orientation=${newConfig.orientation} " +
                "requested=$requestedOrientation " +
                "displayRotation=${windowManager.defaultDisplay.rotation}"
        )
        if (::avatarVideoViews.isInitialized) {
            for (slot in 0..1) applyVideoTransform(slot)
        }
        applyCameraPreviewTransform()
        refreshUpsideSummaries()
    }

    /**
     * Camera preview orientation (record 83 #11): Camera2 +
     * TextureView's implicit transform assumes ROTATION_0,
     * so in reverse portrait the preview would be 180
     * degrees upside down. Rotate the view 180 around its
     * center there; identity in portrait. Reapplied on
     * surface size changes and after the preview view is
     * resized to the buffer aspect (center moves).
     */
    private fun applyCameraPreviewTransform() {
        if (!::cameraPreview.isInitialized) return
        if (cameraPreview.width == 0 || cameraPreview.height == 0) {
            return
        }
        @Suppress("DEPRECATION")
        val displayDegrees = CameraPhoto
            .displayDegreesFromSurfaceRotation(
                windowManager.defaultDisplay.rotation
            )
        val rotate = CameraPhoto.previewRotationDegrees(displayDegrees)
        val matrix = Matrix()
        if (rotate != 0) {
            matrix.setRotate(
                rotate.toFloat(),
                cameraPreview.width / 2f,
                cameraPreview.height / 2f
            )
        }
        cameraPreview.setTransform(matrix)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        noteInteraction()
        // Alarm rebind safety net (#5): an unhandled
        // alarm extra with no runtime means the bind
        // from onCreate/onNewIntent has not landed (or
        // the service died); (re)start + bind so the
        // ringing overlay can show. The extra is
        // consumed on connect / manual stop, so a plain
        // resume never resurrects a stopped service.
        // Already bound: keep the overlay honest.
        val rt = runtime
        if (rt != null) {
            showAlarmRinging(rt.ringingAlarm)
            // display.map held while unbound (0.20.36).
            rt.consumePendingMap()?.let { openDisplayMap(it) }
        } else if (intent?.hasExtra(
                AlarmScheduler.EXTRA_ID
            ) == true
        ) {
            startGadgetService()
        }
        maybeRequestDeferredPermissions()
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
        refreshNfcSummary()
        refreshReonSummary()
        refreshBtShutterSummary()
        if (screen == Screen.CAMERA) startCameraIfReady()
        if (screen == Screen.REON_SCAN) startReonScan()
        enableNfcReader()
        // Upside-down (0.18.21): align without animation on
        // startup/resume (first clear reading within 2 s),
        // then sensor-driven演出 while resumed. Reset the
        // last reading first (record 83 #16): a stale angle
        // from before sleep would consume the align window
        // instantly and the fresh reading would then fire
        // the演出 instead of aligning silently.
        lastOrientationDeg = -1
        upsideAlignPending = true
        upsideAlignDeadlineMs = SystemClock.uptimeMillis() + 2_000L
        upsidePolicy.resetCandidate()
        try {
            contentResolver.registerContentObserver(
                Settings.System.getUriFor(
                    Settings.System.ACCELEROMETER_ROTATION),
                false, autoRotationObserver)
        } catch (e: Exception) {
            Log.w("AtomGadget", "upside: observer failed", e)
        }
        updateUpsideListener()
        refreshUpsideSummaries()
        // No immediate evaluateUpside() here (#16): wait for
        // the first fresh sensor reading (the motion ticker
        // still expires the align window if none arrives).
    }

    override fun onPause() {
        resumed = false
        upsideListener.disable()
        upsideListenerOn = false
        upsideGateLog = null
        lastOrientationDeg = -1
        try {
            contentResolver.unregisterContentObserver(
                autoRotationObserver)
        } catch (e: Exception) { /* ignore */ }
        upsideAlignPending = false
        if (upsideActive) cancelUpside("pause")
        upsidePolicy.resetCandidate()
        stopReonScan()
        disableNfcReader()
        // Pause avatar animation: screen off / covered costs
        // no ticker wakeups. Restore system brightness.
        stopAvatarMotion()
        pauseAvatarVideo()
        // Media playback pauses with the Activity (98);
        // it does not auto-resume.
        try {
            if (mediaPlayer?.isPlaying == true) {
                mediaPlayer?.pause()
                updateMediaControls()
            }
        } catch (e: Exception) { /* ignore */ }
        cameraRecording = false
        motionHandler.removeCallbacks(cameraRecordTicker)
        finishBtPhoto(false)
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
        // Record 83 #23: close every tracked dialog
        // (WindowLeaked otherwise) and drop all pending
        // motionHandler work — delayed video-switch /
        // watchdog Runnables would otherwise retain this
        // destroyed Activity until they fire.
        dismissAllDialogs()
        mediaGeneration++
        stopMediaPlayer()
        motionRunning = false
        motionHandler.removeCallbacksAndMessages(null)
        cameraCapture.close()
        releaseAvatarVideo()
        try { unregisterReceiver(screenReceiver) } catch (e: Exception) { /* ignore */ }
        HeadsetSpikeState.cameraScreenOpen = null
        HeadsetSpikeState.cameraShutterHandler = null
        HeadsetSpikeState.btEarphonePhotoHandler = null
        finishBtPhoto(false)
        runtime?.uiListener = null
        // Unbind whenever bindService was issued and not
        // yet unbound — including before
        // onServiceConnected and after an abnormal
        // disconnect (#5/#23: ServiceConnectionLeaked).
        if (bindRequested) {
            unbindService(connection)
            bindRequested = false
        }
        super.onDestroy()
    }

    // ---- NFC tags (0.18.7 spike, 0.18.8 registry, record 67) ----
    // Reader mode only while resumed (foreground), so a tag
    // left against the phone cannot fire in a pocket / with
    // the screen off. Platform sound suppressed; we beep
    // ourselves (BeepTone START, same as headset toggle).
    // Registry (UID -> name/action) lives in ui prefs on
    // this device only; logs never carry UID or tag name.

    private fun enableNfcReader() {
        if (!nfcAdapterChecked) {
            nfcAdapterChecked = true
            nfcAdapter = try {
                NfcAdapter.getDefaultAdapter(this)
            } catch (e: Exception) {
                Log.w("AtomGadget", "nfc: adapter lookup failed: ${e.message}")
                null
            }
            Log.i(
                "AtomGadget",
                "nfc: adapter present=${nfcAdapter != null} " +
                    "enabled=${nfcAdapter?.isEnabled}"
            )
        }
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) {
            if (!nfcOffToastShown) {
                nfcOffToastShown = true
                Toast.makeText(
                    this, "NFCがOFFです（設定でONに）", Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        try {
            adapter.enableReaderMode(
                this,
                { tag -> onNfcTag(tag) },
                NfcAdapter.FLAG_READER_NFC_A or
                    NfcAdapter.FLAG_READER_NFC_B or
                    NfcAdapter.FLAG_READER_NFC_F or
                    NfcAdapter.FLAG_READER_NFC_V or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                null
            )
        } catch (e: Exception) {
            Log.w("AtomGadget", "nfc: enableReaderMode failed: ${e.message}")
        }
    }

    private fun disableNfcReader() {
        try {
            nfcAdapter?.disableReaderMode(this)
        } catch (e: Exception) {
            Log.w("AtomGadget", "nfc: disableReaderMode failed: ${e.message}")
        }
        nfcDialog?.dismiss()
        nfcDialog = null
    }


    // ---- REON Tag BLE scan spike (0.18.14, record 74) ----
    // Scan only while the scan screen is shown + resumed:
    // this is a field-identification spike, not a resident
    // monitor yet. Filters: Sony manufacturer id and the
    // tag service UUID (either may be in the scan
    // response; Android merges both into ScanRecord).
    // Decoded hex is shown with address bytes masked;
    // logs carry the same masked form only.

    private val reonScanCallback = object : ScanCallback() {
        override fun onScanResult(
            callbackType: Int, result: ScanResult?
        ) {
            if (result != null) onReonScanResult(result)
        }

        override fun onBatchScanResults(
            results: MutableList<ScanResult>?
        ) {
            results?.forEach { onReonScanResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w("AtomGadget", "reon: scan failed code=$errorCode")
            runOnUiThread {
                reonScanning = false
                reonStatusText = "スキャン失敗（code=$errorCode）"
                if (screen == Screen.REON_SCAN) rebuildReonScan()
            }
        }
    }

    private fun startReonScan() {
        if (reonScanning) return
        if (checkSelfPermission(
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            // Android 9: BLE scan results need location.
            reonStatusText = "位置情報権限がありません"
            Log.w("AtomGadget", "reon: no location permission")
            if (screen == Screen.REON_SCAN) rebuildReonScan()
            return
        }
        val manager = getSystemService(Context.BLUETOOTH_SERVICE)
            as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            reonStatusText = "BluetoothがOFFです"
            Log.w("AtomGadget", "reon: bluetooth off/unavailable")
            if (screen == Screen.REON_SCAN) rebuildReonScan()
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            reonStatusText = "BLEスキャナが使えません"
            Log.w("AtomGadget", "reon: no LE scanner")
            if (screen == Screen.REON_SCAN) rebuildReonScan()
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
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(0)
            .build()
        try {
            scanner.startScan(filters, settings, reonScanCallback)
            reonScanner = scanner
            reonScanning = true
            reonStatusText = "スキャン中…（TAGを近づけてください）"
            Log.i("AtomGadget", "reon: scan started")
        } catch (e: Exception) {
            reonStatusText = "スキャン開始失敗: ${e.message}"
            Log.w("AtomGadget", "reon: startScan failed: ${e.message}")
        }
        if (screen == Screen.REON_SCAN) rebuildReonScan()
    }

    private fun stopReonScan() {
        if (!reonScanning) return
        try {
            reonScanner?.stopScan(reonScanCallback)
        } catch (e: Exception) {
            Log.w("AtomGadget", "reon: stopScan failed: ${e.message}")
        }
        reonScanning = false
        reonStatusText = "停止中（${reonCount}件受信）"
        Log.i("AtomGadget", "reon: scan stopped count=$reonCount")
    }

    /** Scan callback: binder thread, not the UI thread. */
    private fun onReonScanResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        val payload = record.getManufacturerSpecificData(
            ReonTag.COMPANY_ID
        )
        val uuidSeen = record.serviceUuids?.any {
            it.toString().equals(ReonTag.SERVICE_UUID, true)
        } == true
        if (payload == null) {
            // Matched the service UUID only: still useful
            // (proves the tag is legacy-visible), but no
            // manufacturer payload to decode.
            Log.i(
                "AtomGadget",
                "reon: uuid-only adv rssi=${result.rssi} " +
                    "uuidSeen=$uuidSeen"
            )
            runOnUiThread {
                // Re-check (record 83 low): a result queued
                // before onPause/stop must not resurrect
                // the scanning status.
                if (!resumed || !reonScanning ||
                    screen != Screen.REON_SCAN
                ) return@runOnUiThread
                reonStatusText =
                    "サービスUUIDのみ受信（RSSI ${result.rssi}、" +
                        "Manufacturerデータなし）"
                rebuildReonScan()
            }
            return
        }
        val parsed = ReonTag.parse(payload)
        runtime?.noteReonExternal(parsed, result.rssi, uuidSeen)
        val prev = reonLast
        val sameTag = if (prev?.address != null &&
            parsed.address != null
        ) {
            prev.address.contentEquals(parsed.address)
        } else null
        val changed = prev?.let {
            !it.decoded.contentEquals(parsed.decoded)
        }
        reonLast = parsed
        reonCount++
        val count = reonCount
        Log.i(
            "AtomGadget",
            ReonTag.logLine(parsed, count, result.rssi, sameTag, changed)
        )
        val time = SimpleDateFormat("HH:mm:ss", Locale.JAPAN)
            .format(Date())
        runOnUiThread {
            if (!resumed || !reonScanning ||
                screen != Screen.REON_SCAN
            ) return@runOnUiThread
            noteInteraction()
            hideScreensaver()
            reonStatusText = "スキャン中…（${count}件受信）"
            // Newest on top, keep the last 12 packets so
            // byte movement (warm it / breathe on it) can
            // be compared on screen.
            val entry = TextView(this).apply {
                text = ReonTag.screenText(
                    parsed, count, result.rssi, time, uuidSeen
                )
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(COLOR_TEXT)
                background = roundedBg(COLOR_SURFACE, 10f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isLongClickable = true
                setOnLongClickListener {
                    copyText(text.toString())
                    true
                }
            }
            // Index 0 is the status note; insert below it.
            val insertAt = if (reonScanList.childCount > 0) 1 else 0
            reonScanList.addView(
                entry, insertAt,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = dp(10); rightMargin = dp(10)
                    topMargin = dp(6)
                }
            )
            while (reonScanList.childCount > 13) {
                reonScanList.removeViewAt(reonScanList.childCount - 1)
            }
            refreshReonStatusNote()
            reonScanScroll.post {
                reonScanScroll.fullScroll(View.FOCUS_UP)
            }
        }
    }

    private fun refreshReonStatusNote() {
        if (!::reonScanList.isInitialized) return
        val first = reonScanList.getChildAt(0) as? TextView
        first?.text = reonStatusText +
            "\n長押しでコピーできます。アドレス部は伏せ字（XX）です。"
    }

    private fun rebuildReonScan() {
        if (!::reonScanList.isInitialized) return
        // Keep captured entries; only (re)create the status
        // note at the top when the list is empty.
        if (reonScanList.childCount == 0) {
            reonScanList.addView(listNoteText(reonStatusText))
        }
        refreshReonStatusNote()
    }

    /** Settings summary: monitoring state + last reading.
     *  Without a runtime, fall back to the stored setting. */
    private fun refreshReonSummary() {
        if (!::reonStateView.isInitialized) return
        reonStateView.text = runtime?.reonSummary()
            ?: ReonTag.summaryText(
                null, System.currentTimeMillis(),
                uiPrefs().getBoolean(
                    "reon_tag_monitoring", false
                )
            )
    }

    private fun reonMonitoringEnabled(): Boolean =
        runtime?.isReonMonitoringEnabled()
            ?: uiPrefs().getBoolean(
                "reon_tag_monitoring", false
            )

    /** Apply the choice-list value (default off;
     *  duty-cycled scan in the runtime, record 75).
     *  Was a tap-toggle on the settings row until
     *  0.18.25 (record 87). */
    private fun setReonMonitoring(enabled: Boolean) {
        if (runtime != null) {
            runtime?.setReonMonitoringEnabled(enabled)
        } else {
            uiPrefs().edit()
                .putBoolean("reon_tag_monitoring", enabled)
                .apply()
        }
        refreshReonSummary()
    }

    // ---- BT remote shutter standby (0.20.13, record 116) ----

    private fun btShutterWakeMode(): BtShutter.WakeMode =
        runtime?.btShutterWakeMode()
            ?: BtShutter.WakeMode.normalize(
                uiPrefs().getString("bt_shutter_wake_mode", null)
            )

    private fun setBtShutterWakeMode(mode: BtShutter.WakeMode) {
        if (runtime != null) {
            runtime?.setBtShutterWakeMode(mode)
        } else {
            uiPrefs().edit()
                .putString("bt_shutter_wake_mode", mode.prefValue)
                .apply()
        }
        refreshBtShutterSummary()
    }

    private fun refreshBtShutterSummary() {
        if (!::btShutterStateView.isInitialized) return
        btShutterStateView.text = runtime?.btShutterSummary()
            ?: "${btShutterWakeMode().labelJa}・待機なし（サービス停止中）"
    }

    // ---- BT earphone left/right swap (0.20.16, record 119) ----

    private fun btEarphoneSwapped(): Boolean =
        runtime?.btEarphoneSwapped()
            ?: uiPrefs().getBoolean("bt_earphone_swapped", false)

    private fun setBtEarphoneSwapped(swapped: Boolean) {
        if (runtime != null) {
            runtime?.setBtEarphoneSwapped(swapped)
        } else {
            uiPrefs().edit()
                .putBoolean("bt_earphone_swapped", swapped)
                .apply()
        }
        refreshBtEarphoneSwapSummary()
    }

    private fun refreshBtEarphoneSwapSummary() {
        if (!::btEarphoneSwapView.isInitialized) return
        btEarphoneSwapView.text = runtime?.btEarphoneSwapSummary()
            ?: if (btEarphoneSwapped()) {
                "左右入れ替え（右2回=写真、左2回=停止/キャンセル）"
            } else {
                "通常（右2回=停止/キャンセル、左2回=写真）"
            }
    }

    // ---- NFC registry (ui prefs, device-local only) ----

    private fun nfcEntries(): List<NfcTag.Entry> =
        NfcTag.parse(uiPrefs().getString("nfc_tags", null))

    private fun saveNfcEntries(entries: List<NfcTag.Entry>) {
        uiPrefs().edit()
            .putString("nfc_tags", NfcTag.serialize(entries))
            .apply()
        refreshNfcSummary()
        // Edit/delete from the full-screen list (or a fresh
        // registration while it is open) reflects at once.
        if (::nfcList.isInitialized && screen == Screen.NFC_LIST) {
            rebuildNfcList()
        }
    }

    private fun refreshNfcSummary() {
        if (!::nfcStateView.isInitialized) return
        val n = nfcEntries().size
        nfcStateView.text = if (n == 0) {
            "未登録（タグをかざすと登録できます）"
        } else {
            "${n}件登録（タップで一覧・編集）"
        }
    }

    /** Reader callback: binder thread, not the UI thread. */
    private fun onNfcTag(tag: Tag) {
        val uid = tag.id ?: ByteArray(0)
        if (uid.isEmpty()) {
            Log.i("AtomGadget", "nfc: read with empty uid; discarded")
            return
        }
        // Ignore gates BEFORE the debounce (record 83
        // #19), reading volatile mirrors on this binder
        // thread: an ignored tap must not consume the
        // anti-repeat window (a recording-edge tap used
        // to mute a registered tag for 10 s), a re-read
        // while the registration dialog is open must not
        // replace it and eat the typed name, and a tap
        // during alarm ringing must not put a dialog or
        // TTS over stop/snooze.
        val gate = NfcTag.tapGate(
            resumed = resumed,
            dialogShowing = anyDialogShowing,
            alarmRinging = runtime?.ringingAlarm != null,
            recordingOrCamera = screen == Screen.CAMERA ||
                voiceRecording ||
                runtime?.isRecordingActive() == true
        )
        if (gate != NfcTag.TapGate.PROCEED) {
            Log.i("AtomGadget", "nfc: discarded ($gate)")
            if (gate == NfcTag.TapGate.RECORDING_OR_CAMERA) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "録音・カメラ中はNFCタグを無視しました",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            return
        }
        val entry = NfcTag.find(nfcEntries(), uid)
        val window = if (entry != null) {
            NfcTag.REGISTERED_DEBOUNCE_MS
        } else {
            NfcTag.UNREGISTERED_DEBOUNCE_MS
        }
        val accepted = nfcDebounce.accept(
            uid, SystemClock.uptimeMillis(), window
        ) ?: return // held tag / anti-repeat window
        val info = readNfcTag(tag, uid)
        Log.i(
            "AtomGadget",
            NfcTag.logLine(
                info, accepted.count, accepted.sameAsPrev
            )
        )
        runOnUiThread {
            if (!resumed) return@runOnUiThread
            // Re-check on the UI thread: a dialog or the
            // alarm overlay may have come up between the
            // binder-thread gate and here; never replace
            // a showing dialog or interrupt ringing.
            if (anyDialogShowing || alarmRingingShowing()) {
                Log.i(
                    "AtomGadget",
                    "nfc: discarded (dialog/alarm on UI)"
                )
                return@runOnUiThread
            }
            noteInteraction()
            hideScreensaver()
            beepNfc()
            if (entry == null) {
                showNfcEditDialog(
                    uidKey = NfcTag.uidKey(uid), existing = null,
                    info = info, count = accepted.count,
                    sameAsPrev = accepted.sameAsPrev
                )
            } else {
                fireNfcTag(entry)
            }
        }
    }

    /** Registered tag tapped: local speech or canned send. */
    private fun fireNfcTag(entry: NfcTag.Entry) {
        when (entry.action) {
            NfcTag.Action.LOCAL -> {
                val rt = runtime
                if (rt != null) {
                    rt.speakLocalAnnouncement(
                        NfcTag.localSpeech(entry.name)
                    )
                    Log.i(
                        "AtomGadget",
                        NfcTag.actionLogLine(entry, "spoken")
                    )
                } else {
                    Log.i(
                        "AtomGadget",
                        NfcTag.actionLogLine(entry, "no-runtime")
                    )
                }
                Toast.makeText(
                    this, "NFCタグ『${entry.name}』", Toast.LENGTH_SHORT
                ).show()
            }
            NfcTag.Action.SEND -> {
                val time = SimpleDateFormat("HH:mm", Locale.JAPAN)
                    .format(Date())
                val text = NfcTag.cannedText(entry.name, time)
                val result = runtime?.sendNfcTagText(text)
                Log.i(
                    "AtomGadget",
                    NfcTag.actionLogLine(
                        entry,
                        result?.name?.lowercase(Locale.US) ?: "no-runtime"
                    )
                )
                val msg = when (result) {
                    SubmitResult.SENT ->
                        "NFCタグ『${entry.name}』を送信しました"
                    SubmitResult.QUEUED ->
                        "NFCタグ『${entry.name}』を送信待ちに追加しました"
                    SubmitResult.REFUSED ->
                        "NFCタグ『${entry.name}』を送信できませんでした" +
                            "（接続を確認）"
                    null -> "サービス未開始のため送信できませんでした"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Settings > NFCタグ (0.18.9): full-screen list, large
     * rows; tap a tag to rename / change action / delete
     * (edit dialog). Empty state explains registration
     * in place instead of a popup.
     */
    private fun showNfcTagList() {
        listReturnScreen = Screen.SETTINGS
        showScreen(Screen.NFC_LIST)
    }

    private fun rebuildNfcList() {
        if (!::nfcList.isInitialized) return
        nfcList.removeAllViews()
        val entries = nfcEntries()
        if (entries.isEmpty()) {
            nfcList.addView(listEmptyText(
                "まだ登録がありません。\n\n" +
                    "アプリ表示中にタグをかざすと、名前と動作" +
                    "（ローカル読み上げ／Museへ送信）を" +
                    "登録できます。UIDは端末内だけに保存され、" +
                    "送信文には名前と時刻だけが入ります。"
            ))
            return
        }
        for (e in entries) {
            nfcList.addView(listRow(
                title = e.name,
                subtitle = NfcTag.listSubtitle(e),
                selected = false
            ) {
                showNfcEditDialog(e.uidKey, e, null, 0, null)
            })
        }
    }

    // ---- Area reminders (0.18.12, record 71) ----
    // Registry in ui prefs (same key the runtime monitor
    // reads); edits go through the runtime's serialized
    // update (record 83 #17), which saves + reconciles
    // the subscription. Coordinates appear only
    // in the edit dialog fields, never in logs or the list.

    private fun geofenceEntries(): List<Geofence.Entry> =
        Geofence.parse(
            uiPrefs().getString("geofence_reminders", null)
        )

    /**
     * One registry edit (record 83 #17). With a runtime,
     * the transform runs under the geofence monitor
     * lock — the same lock fix evaluation and
     * geofence.set/cancel use — instead of this screen
     * doing its own read-modify-write on uiPrefs and
     * losing (or clobbering) a concurrent update.
     * Without a runtime the service is stopped, so no
     * monitor/invoke writer exists and the direct
     * prefs write is the only path. Returns the stored
     * registry.
     */
    private fun mutateGeofenceEntries(
        transform: (List<Geofence.Entry>) ->
            List<Geofence.Entry>
    ): List<Geofence.Entry> {
        val rt = runtime
        val updated = if (rt != null) {
            rt.updateGeofences(transform)
        } else {
            transform(geofenceEntries()).also { entries ->
                uiPrefs().edit()
                    .putString(
                        "geofence_reminders",
                        Geofence.serialize(entries)
                    )
                    .apply()
            }
        }
        if (screen == Screen.MENU) rebuildMenu()
        if (::geofenceList.isInitialized &&
            screen == Screen.GEOFENCE_LIST
        ) {
            rebuildGeofenceList()
        }
        return updated
    }

    /** Menu > エリアリマインダー: full-screen list. */
    private fun showGeofenceList() {
        listReturnScreen = Screen.MENU
        showScreen(Screen.GEOFENCE_LIST)
    }

    private fun rebuildGeofenceList() {
        if (!::geofenceList.isInitialized) return
        geofenceList.removeAllViews()
        val entries = geofenceEntries()
        geofenceList.addView(listRow(
            title = "＋ 新規登録",
            subtitle = "名前・中心・半径・リマインド文",
            selected = false
        ) {
            showGeofenceEditDialog(null)
        })
        if (entries.isEmpty()) {
            geofenceList.addView(listEmptyText(
                "まだ登録がありません。\n\n" +
                    "エリアに出入りすると、定型文を送信先" +
                    "チャットへ送ってリマインドを返して" +
                    "もらいます。送信先は登録ごとに固定" +
                    "でき、未指定なら発火時に開いている" +
                    "チャットへ送ります。中心座標は" +
                    "送信文とログには出しません。" +
                    "有効なエリアがある間だけ位置を見ます。"
            ))
            return
        }
        val chatEntries = sideChatEntries()
        for (e in entries) {
            geofenceList.addView(listRow(
                title = e.name,
                subtitle = Geofence.listSubtitle(e) { id ->
                    chatEntries.firstOrNull { it.id == id }?.name
                },
                selected = e.enabled
            ) {
                showGeofenceEditDialog(e)
            })
        }
    }

    // ---- OSM map (0.20.36, record 142) ----
    //
    // Stage 4 of the UI reorganization (record 123):
    // geofence centre fine-tuning on a self-drawn OSM
    // tile map (centre pin fixed, drag to adjust,
    // radius circle), plus display.map for showing a
    // destination Muse looked up. Tiles fetch only
    // while this screen is open (explicit owner
    // action; OsmMapView.setActive), with attribution
    // on screen. Coordinates are never logged.

    private fun buildMapView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        mapTitleView = TextView(this)
        col.addView(headerBar(
            "地図",
            onBack = { closeMap(confirm = false) },
            titleView = mapTitleView
        ))
        val frame = FrameLayout(this)
        osmMapView = OsmMapView(this).apply {
            onCentreChanged = { updateMapFooter() }
            onPinChanged = {
                updateMapPinButton()
                updateMapFooter()
            }
            onTilesState = { missing, failed ->
                if (missing != mapTileMissing ||
                    failed != mapTileFailed
                ) {
                    mapTileMissing = missing
                    mapTileFailed = failed
                    // Posted: this fires from onDraw.
                    mapFooterView.post { updateMapFooter() }
                }
            }
        }
        frame.addView(osmMapView, matchParent())
        // Attribution (OSM tile usage policy).
        frame.addView(TextView(this).apply {
            text = OsmMap.ATTRIBUTION
            textSize = 10f
            setTextColor(COLOR_TEXT)
            setBackgroundColor(
                Color.argb(0x99, 0x00, 0x00, 0x00)
            )
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ))
        // Zoom +/- overlay, top right.
        val zoomCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        zoomCol.addView(darkButton("＋") {
            osmMapView.setZoom(osmMapView.zoom + 1)
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        zoomCol.addView(darkButton("－") {
            osmMapView.setZoom(osmMapView.zoom - 1)
        }, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            topMargin = dp(8)
        })
        frame.addView(zoomCol, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            topMargin = dp(8); rightMargin = dp(8)
        })
        col.addView(frame, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        mapFooterView = TextView(this).apply {
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        col.addView(mapFooterView)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), dp(12))
        }
        mapRadiusButton = darkButton("半径") {
            cycleMapRadius()
        }
        buttons.addView(mapRadiusButton,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { rightMargin = dp(8) })
        mapCentreButton = darkButton("現在地へ") {
            centreMapOnCurrentOrTarget()
        }
        buttons.addView(mapCentreButton,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { rightMargin = dp(8) })
        mapConfirmButton = darkButton("閉じる") {
            closeMap(confirm = true)
        }
        buttons.addView(mapConfirmButton,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ))
        col.addView(buttons)
        // Pin actions (0.20.38, record 144): shown only
        // while a pin is dropped (tap on the map).
        mapPinButton = darkButton("ピンの操作") {
            showMapPinActions()
        }
        mapPinButton.visibility = View.GONE
        col.addView(mapPinButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = dp(8); rightMargin = dp(8)
            bottomMargin = dp(12)
        })
        return col
    }

    private fun updateMapPinButton() {
        if (!::mapPinButton.isInitialized) return
        mapPinButton.visibility =
            if (osmMapView.userPinLatitude != null) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    /**
     * Actions for the dropped pin (0.20.38, record 144):
     * ask Muse about the place (coordinates ride in the
     * message, explicit owner action), add an area
     * reminder centred there, or clear the pin. In
     * centre-edit mode the reminder action becomes
     * "make this the centre" instead, since an edit is
     * already in progress.
     */
    private fun showMapPinActions() {
        val lat = osmMapView.userPinLatitude ?: return
        val lon = osmMapView.userPinLongitude ?: return
        val editMode = mapMode == MapMode.EDIT_CENTRE
        // "次の音声に位置をつける" (0.20.40, record
        // 146) in both modes; while armed, a cancel
        // item rides along.
        val armed = runtime?.pinAttachArmed() == true
        val items = mutableListOf(
            "ここについて調べて",
            if (editMode) {
                "この位置を中心にする"
            } else {
                "ここにリマインダー追加"
            },
            "次の音声に位置をつける"
        )
        if (armed) items.add("位置の添付を取り消す")
        items.add("ピンを消す")
        showTrackedDialog(
            AlertDialog.Builder(this)
                .setTitle(OsmMap.pinLabel(lat, lon))
                .setItems(items.toTypedArray()) { _, which ->
                    when (items[which]) {
                        "ここについて調べて" ->
                            askAboutMapPin(lat, lon)
                        "次の音声に位置をつける" ->
                            armPinAttach(lat, lon)
                        "位置の添付を取り消す" -> {
                            runtime?.cancelPinAttach()
                            Toast.makeText(
                                this,
                                "位置の添付を取り消しました",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        "ピンを消す" -> {
                            Log.i(
                                "AtomGadget",
                                OsmMap.pinLogLine("clear")
                            )
                            osmMapView.clearUserPin()
                        }
                        else -> if (editMode) {
                            Log.i(
                                "AtomGadget",
                                OsmMap.pinLogLine("centre")
                            )
                            osmMapView.clearUserPin()
                            osmMapView.setCentre(
                                lat, lon, osmMapView.zoom
                            )
                        } else {
                            Log.i(
                                "AtomGadget",
                                OsmMap.pinLogLine("reminder")
                            )
                            val title = mapTitleView.text
                                .toString()
                            showGeofenceEditDialog(
                                null,
                                GeofenceDraft(
                                    existingId = null,
                                    name = if (
                                        title == "地図"
                                    ) {
                                        ""
                                    } else {
                                        title
                                    },
                                    message = "",
                                    radiusM =
                                        Geofence.DEFAULT_RADIUS_M,
                                    once = true,
                                    enabled = true,
                                    transition =
                                        Geofence.Transition.ENTER,
                                    latitude = lat,
                                    longitude = lon
                                )
                            )
                        }
                    }
                }
                .setNegativeButton("キャンセル", null)
        )
    }

    /** Send the pin ask to the current chat (record 144). */
    private fun askAboutMapPin(lat: Double, lon: Double) {
        Log.i("AtomGadget", OsmMap.pinLogLine("ask"))
        val text = OsmMap.pinAskText(
            lat, lon, mapTitleView.text.toString()
        )
        val result = runtime?.sendMapPinText(text)
            ?: SubmitResult.REFUSED
        val message = when (result) {
            SubmitResult.SENT -> "ピンの場所について聞きました"
            SubmitResult.QUEUED ->
                "ピンの場所について送信待ちに追加しました"
            SubmitResult.REFUSED ->
                "送信できませんでした（接続を確認）"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        if (result != SubmitResult.REFUSED &&
            mapMode == MapMode.DISPLAY
        ) {
            // Back to the chat so the reply is visible;
            // edit mode stays (draft preserved).
            osmMapView.clearUserPin()
            showScreen(mapReturnScreen)
        }
    }

    /**
     * Arm the pin for the next voice memo (0.20.40,
     * record 146): the location line rides in that
     * memo's turn. Display mode returns to the chat
     * so PTT can follow at once; edit mode stays
     * (draft preserved). Main-screen label shows
     * 「位置添付待ち」 while armed.
     */
    private fun armPinAttach(lat: Double, lon: Double) {
        val rt = runtime
        if (rt == null) {
            Toast.makeText(
                this, "サービス停止中です",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        rt.armPinAttach(
            lat, lon, mapTitleView.text.toString()
        )
        Toast.makeText(
            this,
            "次の音声にピンの位置をつけます" +
                "（10分以内・1回だけ）",
            Toast.LENGTH_LONG
        ).show()
        if (mapMode == MapMode.DISPLAY) {
            osmMapView.clearUserPin()
            showScreen(mapReturnScreen)
        }
    }

    /** display.map: show a destination (record 142). */
    private fun openDisplayMap(request: OsmMap.DisplayRequest) {
        if (!::osmMapView.isInitialized) return
        if (screen != Screen.MAP) mapReturnScreen = screen
        mapMode = MapMode.DISPLAY
        geofenceDraft = null
        mapDisplayNote = request.note
        mapTitleView.text = request.name ?: "地図"
        osmMapView.pinAtCentre = false
        osmMapView.targetLatitude = request.latitude
        osmMapView.targetLongitude = request.longitude
        osmMapView.radiusM = request.radiusM
        val current = lastKnownLocation()
        osmMapView.currentLatitude = current?.first
        osmMapView.currentLongitude = current?.second
        osmMapView.setCentre(
            request.latitude, request.longitude, request.zoom
        )
        osmMapView.clearUserPin()
        mapRadiusButton.visibility = View.GONE
        mapCentreButton.text = "目的地へ"
        mapConfirmButton.text = "閉じる"
        showScreen(Screen.MAP)
        updateMapFooter()
    }

    /**
     * Menu map (0.20.40, record 146): the display map
     * centred on the current location, so the owner
     * can drop a pin and use the pin actions (ask /
     * reminder / attach to next voice) without a
     * display.map invoke first. No fix: toast, stay.
     */
    private fun openCurrentLocationMap() {
        val current = lastKnownLocation()
        if (current == null) {
            Toast.makeText(
                this,
                "現在地を取得できません" +
                    "（位置情報の許可・ONを確認）",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        openDisplayMap(
            OsmMap.DisplayRequest(
                latitude = current.first,
                longitude = current.second,
                name = "現在地",
                note = null,
                radiusM = null,
                zoom = OsmMap.DEFAULT_ZOOM
            )
        )
    }

    /** Geofence centre fine-tuning (record 142). */
    private fun openGeofenceMap(draft: GeofenceDraft) {
        val lat = draft.latitude ?: return
        val lon = draft.longitude ?: return
        mapMode = MapMode.EDIT_CENTRE
        geofenceDraft = draft
        mapDisplayNote = null
        mapTitleView.text = "中心を調整"
        osmMapView.pinAtCentre = true
        osmMapView.targetLatitude = null
        osmMapView.targetLongitude = null
        osmMapView.radiusM = draft.radiusM
        val current = lastKnownLocation()
        osmMapView.currentLatitude = current?.first
        osmMapView.currentLongitude = current?.second
        osmMapView.setCentre(
            lat, lon,
            OsmMap.zoomForRadius(draft.radiusM, lat)
        )
        osmMapView.clearUserPin()
        mapRadiusButton.visibility = View.VISIBLE
        mapRadiusButton.text = "半径${draft.radiusM}m"
        mapCentreButton.text = "現在地へ"
        mapConfirmButton.text = "この中心で決定"
        showScreen(Screen.MAP)
        updateMapFooter()
    }

    /**
     * Leave the map. Edit mode reopens the geofence
     * dialog (confirm applies the adjusted centre and
     * radius to the draft; cancel/back keeps the
     * original values). Display mode returns to the
     * screen the map was opened from.
     */
    private fun closeMap(confirm: Boolean) {
        if (screen != Screen.MAP) return
        if (mapMode == MapMode.EDIT_CENTRE) {
            val draft = geofenceDraft
            geofenceDraft = null
            showScreen(Screen.GEOFENCE_LIST)
            if (draft != null) {
                val updated = if (confirm) {
                    draft.copy(
                        latitude = osmMapView.centreLatitude,
                        longitude = osmMapView.centreLongitude,
                        radiusM = osmMapView.radiusM
                            ?: draft.radiusM
                    )
                } else {
                    draft
                }
                val existing = updated.existingId?.let { id ->
                    geofenceEntries().firstOrNull { it.id == id }
                }
                showGeofenceEditDialog(existing, updated)
            }
        } else {
            showScreen(mapReturnScreen)
        }
    }

    private fun cycleMapRadius() {
        val current = osmMapView.radiusM
            ?: Geofence.DEFAULT_RADIUS_M
        val idx = Geofence.RADII_M.indexOf(current)
        val next = Geofence.RADII_M[
            (idx + 1) % Geofence.RADII_M.size
        ]
        osmMapView.radiusM = next
        mapRadiusButton.text = "半径${next}m"
        osmMapView.invalidate()
        updateMapFooter()
    }

    private fun centreMapOnCurrentOrTarget() {
        if (mapMode == MapMode.DISPLAY) {
            val lat = osmMapView.targetLatitude ?: return
            val lon = osmMapView.targetLongitude ?: return
            osmMapView.setCentre(lat, lon, osmMapView.zoom)
            return
        }
        val current = lastKnownLocation()
        if (current == null) {
            Toast.makeText(
                this,
                "現在地を取得できません" +
                    "（位置情報の許可・ONを確認）",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        osmMapView.currentLatitude = current.first
        osmMapView.currentLongitude = current.second
        osmMapView.setCentre(
            current.first, current.second, osmMapView.zoom
        )
    }

    private fun updateMapFooter() {
        if (!::mapFooterView.isInitialized ||
            screen != Screen.MAP
        ) return
        val tileNote = when {
            mapTileFailed > 0 && mapTileMissing > 0 ->
                "地図を取得できません（オフライン？）"
            mapTileMissing > 0 -> "地図取得中…"
            else -> ""
        }
        val base = if (mapMode == MapMode.EDIT_CENTRE) {
            // Owner's eyes only, like the edit dialog;
            // never logged.
            String.format(
                Locale.US,
                "中心 %.6f, %.6f（半径%dm）" +
                    "ドラッグで調整",
                osmMapView.centreLatitude,
                osmMapView.centreLongitude,
                osmMapView.radiusM
                    ?: Geofence.DEFAULT_RADIUS_M
            )
        } else {
            val parts = ArrayList<String>()
            mapDisplayNote?.let { parts.add(it) }
            val curLat = osmMapView.currentLatitude
            val curLon = osmMapView.currentLongitude
            val tgtLat = osmMapView.targetLatitude
            val tgtLon = osmMapView.targetLongitude
            if (curLat != null && curLon != null &&
                tgtLat != null && tgtLon != null
            ) {
                val label = OsmMap.distanceLabel(
                    Geofence.distanceM(
                        curLat, curLon, tgtLat, tgtLon
                    )
                )
                if (label.isNotEmpty()) parts.add(label)
            }
            parts.joinToString("・")
        }
        val pinLat = osmMapView.userPinLatitude
        val pinLon = osmMapView.userPinLongitude
        val pinNote = if (pinLat != null && pinLon != null) {
            OsmMap.pinLabel(pinLat, pinLon)
        } else {
            "タップでピンを立てられます"
        }
        mapFooterView.text = listOf(base, pinNote, tileNote)
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    // ---- Alarms (0.18.13, record 72) ----
    // Set by voice (alarm.set invoke); here the owner
    // views and cancels. Registry is ui prefs "alarms",
    // the same store the runtime schedules from; cancel
    // goes through the runtime so AlarmManager and a
    // ringing alarm stay consistent.

    private fun alarmEntries(): List<Alarm.Entry> =
        runtime?.alarms() ?: Alarm.parse(
            uiPrefs().getString("alarms", null)
        )

    private fun alarmTimeFormat(): (Long) -> String {
        val fmt = SimpleDateFormat("M/d HH:mm", Locale.JAPAN)
        return { ms -> fmt.format(Date(ms)) }
    }

    /** Menu > アラーム: full-screen list. */
    private fun showAlarmList() {
        listReturnScreen = Screen.MENU
        showScreen(Screen.ALARM_LIST)
    }

    private fun rebuildAlarmList() {
        if (!::alarmList.isInitialized) return
        alarmList.removeAllViews()
        val entries = alarmEntries()
        if (entries.isEmpty()) {
            alarmList.addView(listEmptyText(
                "まだアラームがありません。\n\n" +
                    "PTTで「7時に起こして」「10分タイマー」" +
                    "のように頼むと、端末側で鳴るアラームが" +
                    "設定されます。オフラインでも鳴ります。"
            ))
            return
        }
        val format = alarmTimeFormat()
        for (e in entries) {
            alarmList.addView(listRow(
                title = e.label,
                subtitle = Alarm.listSubtitle(e, format),
                selected = false
            ) {
                showTrackedDialog(
                    AlertDialog.Builder(this)
                    .setTitle("アラームを取消")
                    .setMessage(
                        "${format(e.atMs)}『${e.label}』を" +
                            "取消しますか？"
                    )
                    .setPositiveButton("取消する") { _, _ ->
                        // Record 83 #14-3: with the service
                        // stopped (runtime == null) this
                        // used to no-op yet still toast
                        // success. Cancel directly in prefs
                        // + AlarmManager then; no runtime
                        // means nothing is ringing and no
                        // concurrent registry writer.
                        val rt = runtime
                        if (rt != null) {
                            rt.cancelAlarm(e.id)
                        } else {
                            uiPrefs().edit()
                                .putString(
                                    "alarms",
                                    Alarm.serialize(
                                        Alarm.remove(
                                            alarmEntries(), e.id
                                        )
                                    )
                                )
                                .apply()
                            AlarmScheduler.cancel(this, e.id)
                        }
                        Toast.makeText(
                            this, "アラームを取消しました",
                            Toast.LENGTH_SHORT
                        ).show()
                        rebuildAlarmList()
                    }
                    .setNegativeButton("戻る", null)
                )
            })
        }
    }

    /**
     * Ringing overlay show/hide (runtime callback + bind
     * paint). Above every screen including the
     * screensaver; stop/snooze are big touch targets,
     * PTT/headset stop lives in the runtime.
     */
    private fun showAlarmRinging(entry: Alarm.Entry?) {
        if (!::alarmRingingView.isInitialized) return
        if (entry == null) {
            alarmRingingView.visibility = View.GONE
            // Record 83 #15: showWhenLocked/turnScreenOn
            // are ringing-only. The manifest used to pin
            // both true, so with a screen lock set the
            // whole app (history/settings/token/camera)
            // stayed reachable over the lock screen after
            // ringing ended.
            setShowWhenLocked(false)
            setTurnScreenOn(false)
            noteInteraction()
            resumeAvatarVideo()
            applyBrightness()
            // Ringing over: a permission dialog deferred
            // by an alarm cold start may go up now (#5).
            maybeRequestDeferredPermissions()
            return
        }
        if (upsideActive) cancelUpside("alarm")
        // Ringing outranks media playback (record 98).
        stopMediaPlayer()
        // No dialog window may cover stop/snooze (#15).
        dismissAllDialogs()
        val waiting = runtime?.alarmWaitingCount() ?: 0
        alarmRingingLabel.text = entry.label +
            if (waiting > 0) {
                "\n（ほかに${waiting}件待機中）"
            } else {
                ""
            }
        alarmRingingTime.text = SimpleDateFormat(
            "HH:mm", Locale.JAPAN
        ).format(Date(entry.atMs))
        alarmRingingView.visibility = View.VISIBLE
        noteInteraction()
        hideScreensaver()
        pauseAvatarVideo()
        applyBrightness()
        // Wake the display for the ringing screen.
        // Cold start sets these in onCreate/onNewIntent
        // from the alarm extra, before the bind paints.
        setTurnScreenOn(true)
        setShowWhenLocked(true)
    }

    /** Ringing overlay view, built once in buildUi. */
    private fun buildAlarmRingingView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(COLOR_BG)
            setPadding(dp(24), dp(48), dp(24), dp(24))
            isClickable = true
        }
        col.addView(TextView(this).apply {
            text = "アラーム"
            textSize = 16f
            setTextColor(COLOR_ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        alarmRingingTime = TextView(this).apply {
            textSize = 48f
            setTextColor(COLOR_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        col.addView(alarmRingingTime)
        alarmRingingLabel = TextView(this).apply {
            textSize = 20f
            setTextColor(COLOR_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(32))
        }
        col.addView(alarmRingingLabel)
        col.addView(
            darkButton("停止") {
                runtime?.stopAlarmRinging("screen button")
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(64)
            )
        )
        col.addView(
            darkButton("スヌーズ（5分）") {
                runtime?.snoozeAlarm()
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(64)
            ).apply { topMargin = dp(16) }
        )
        col.addView(TextView(this).apply {
            text = "PTTボタンでも止まります"
            textSize = 12f
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        })
        return col
    }

    /**
     * Register (existing=null) or edit an area: name,
     * centre latitude/longitude (typed, filled from the
     * current location, or adjusted on the OSM map,
     * 0.20.36), radius radio, reminder text, once /
     * enabled checks. Existing entries also get a delete
     * button. Invalid input keeps the dialog open.
     * Editing resets inside/candidate so the new area is
     * judged fresh. [draft] carries the dialog contents
     * back from the map screen and wins over [existing]
     * for the initial field values.
     */
    private fun showGeofenceEditDialog(
        existing: Geofence.Entry?,
        draft: GeofenceDraft? = null
    ) {
        var dialogRef: AlertDialog? = null
        val pad = dp(20)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        fun field(
            hint: String, value: String, numeric: Boolean
        ): EditText {
            val input = EditText(this).apply {
                this.hint = hint
                setText(value)
                setSelection(text.length)
                inputType = if (numeric) {
                    android.text.InputType.TYPE_CLASS_NUMBER or
                        android.text.InputType
                            .TYPE_NUMBER_FLAG_DECIMAL or
                        android.text.InputType
                            .TYPE_NUMBER_FLAG_SIGNED
                } else {
                    android.text.InputType.TYPE_CLASS_TEXT
                }
            }
            col.addView(input)
            return input
        }
        val nameInput = field(
            "名前（例：川口駅）",
            draft?.name ?: existing?.name ?: "", false
        )
        val latInput = field(
            "中心の緯度（例：35.000000）",
            (draft?.latitude ?: existing?.latitude)
                ?.toString() ?: "", true
        )
        val lonInput = field(
            "中心の経度（例：139.000000）",
            (draft?.longitude ?: existing?.longitude)
                ?.toString() ?: "", true
        )
        col.addView(darkButton("現在地を中心にする") {
            val loc = lastKnownLocation()
            if (loc == null) {
                Toast.makeText(
                    this,
                    "現在地を取得できません" +
                        "（位置情報の許可・ONを確認）",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                latInput.setText(loc.first.toString())
                lonInput.setText(loc.second.toString())
                Toast.makeText(
                    this, "現在地を中心に入れました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
        val messageInput = field(
            "リマインド文（例：アニメイトでリストバンド回収）",
            draft?.message ?: existing?.message ?: "", false
        )
        val radiusRadios = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        val radiusButtons = Geofence.RADII_M.map { radius ->
            RadioButton(this).apply {
                text = "${radius}m"
                id = View.generateViewId()
                tag = radius
            }.also { radiusRadios.addView(it) }
        }
        radiusRadios.check(
            radiusButtons.firstOrNull {
                it.tag == (draft?.radiusM
                    ?: existing?.radiusM
                    ?: Geofence.DEFAULT_RADIUS_M)
            }?.id ?: radiusButtons[1].id
        )
        col.addView(TextView(this).apply {
            text = "半径"
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(8), 0, 0)
        })
        col.addView(radiusRadios)
        val transitionRadios = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        val transitionButtons =
            Geofence.Transition.entries.map { transition ->
                RadioButton(this).apply {
                    text = transition.labelJa
                    id = View.generateViewId()
                    tag = transition
                }.also { transitionRadios.addView(it) }
            }
        transitionRadios.check(
            transitionButtons.firstOrNull {
                it.tag == (draft?.transition
                    ?: existing?.transition
                    ?: Geofence.Transition.ENTER)
            }?.id ?: transitionButtons[0].id
        )
        col.addView(TextView(this).apply {
            text = "きっかけ"
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(8), 0, 0)
        })
        col.addView(transitionRadios)
        // Destination chat (0.20.42, record 148): pin
        // where the canned text lands, so it does not
        // follow whichever chat is open at fire time.
        // Choices: current chat (unspecified), main,
        // then the imported side chats by name; a pin
        // missing from the list keeps its own row
        // (Geofence.targetChoices).
        var targetChatId: String? =
            draft?.targetChatId ?: existing?.targetChatId
        col.addView(TextView(this).apply {
            text = "送信先チャット"
            textSize = 13f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(8), 0, 0)
        })
        lateinit var targetButton: Button
        fun targetButtonText(): String =
            Geofence.targetLabelJa(targetChatId) { id ->
                sideChatEntries()
                    .firstOrNull { it.id == id }?.name
            }
        targetButton = darkButton(targetButtonText()) {
            val marker = runtime?.markerChatId()
                ?: SideChatList.normalizeMarkerId(
                    uiPrefs().getString(
                        SideChatList.MARKER_CHAT_PREF, null
                    )
                )
            val choices = Geofence.targetChoices(
                sideChatEntries()
                    .filter { it.id != marker }
                    .map { it.name to it.id },
                targetChatId
            )
            showTrackedDialog(
                AlertDialog.Builder(this)
                    .setTitle("送信先チャット")
                    .setItems(
                        choices.map { (label, target) ->
                            if (target == targetChatId) {
                                "✓ $label"
                            } else {
                                label
                            }
                        }.toTypedArray()
                    ) { _, which ->
                        targetChatId = choices[which].second
                        targetButton.text = targetButtonText()
                    }
                    .setNegativeButton("キャンセル", null)
            )
        }
        col.addView(targetButton)
        val onceCheck = CheckBox(this).apply {
            text = "一回だけ（発火後に自動で無効）"
            isChecked = draft?.once ?: existing?.once ?: true
        }
        col.addView(onceCheck)
        val enabledCheck = CheckBox(this).apply {
            text = "有効（位置を監視する）"
            isChecked = draft?.enabled
                ?: existing?.enabled ?: true
        }
        col.addView(enabledCheck)
        // Map fine-tuning (0.20.36, record 142): the
        // dialog contents ride along as a draft and
        // come back with the adjusted centre. Opening
        // the map is the explicit action that allows
        // tile fetching (record 123 privacy split).
        col.addView(darkButton("地図で中心を調整") {
            val typedLat = latInput.text.toString()
                .trim().toDoubleOrNull()
            val typedLon = lonInput.text.toString()
                .trim().toDoubleOrNull()
            val centre = if (
                typedLat != null && typedLon != null &&
                OsmMap.validLatitude(typedLat) &&
                OsmMap.validLongitude(typedLon)
            ) {
                typedLat to typedLon
            } else {
                lastKnownLocation()
            }
            if (centre == null) {
                Toast.makeText(
                    this,
                    "中心の緯度経度を入れるか、" +
                        "現在地を取得してください",
                    Toast.LENGTH_LONG
                ).show()
                return@darkButton
            }
            val radius = radiusButtons.firstOrNull {
                it.id == radiusRadios.checkedRadioButtonId
            }?.tag as? Int ?: Geofence.DEFAULT_RADIUS_M
            dialogRef?.dismiss()
            openGeofenceMap(
                GeofenceDraft(
                    existingId = existing?.id,
                    name = nameInput.text.toString(),
                    message = messageInput.text.toString(),
                    radiusM = radius,
                    once = onceCheck.isChecked,
                    enabled = enabledCheck.isChecked,
                    transition = transitionButtons
                        .firstOrNull {
                            it.id == transitionRadios
                                .checkedRadioButtonId
                        }?.tag as? Geofence.Transition
                        ?: Geofence.Transition.ENTER,
                    latitude = centre.first,
                    longitude = centre.second,
                    targetChatId = targetChatId
                )
            )
        })
        col.addView(TextView(this).apply {
            text = "※中心座標は端末内だけに保存されます。" +
                "地図を開くと表示範囲のタイルを" +
                "OpenStreetMapから取得します。"
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(8), 0, dp(8))
        })
        val scroll = ScrollView(this)
        scroll.addView(col)
        val builder = AlertDialog.Builder(this)
            .setTitle(
                if (existing == null) "エリアを登録"
                else "エリアを編集"
            )
            .setView(scroll)
            .setPositiveButton(
                if (existing == null) "登録" else "保存", null
            )
            .setNegativeButton("キャンセル", null)
        if (existing != null) {
            builder.setNeutralButton("削除") { _, _ ->
                val after = mutateGeofenceEntries {
                    Geofence.remove(it, existing.id)
                }
                Log.i(
                    "AtomGadget",
                    "geofence: deleted " +
                        "nameLen=${existing.name.length} " +
                        "count=${after.size}"
                )
                Toast.makeText(
                    this,
                    "エリア『${existing.name}』を削除しました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        val dialog = builder.create().also { dialogRef = it }
        dialog.setOnShowListener {
            // Override so invalid input keeps the dialog open.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val radius = radiusButtons.firstOrNull {
                        it.id == radiusRadios.checkedRadioButtonId
                    }?.tag as? Int ?: Geofence.DEFAULT_RADIUS_M
                    val entry = Geofence.validated(
                        id = existing?.id
                            ?: System.currentTimeMillis()
                                .toString(16),
                        name = nameInput.text.toString(),
                        latitude = latInput.text.toString()
                            .trim().toDoubleOrNull()
                            ?: Double.NaN,
                        longitude = lonInput.text.toString()
                            .trim().toDoubleOrNull()
                            ?: Double.NaN,
                        radiusM = radius,
                        message = messageInput.text.toString(),
                        once = onceCheck.isChecked,
                        enabled = enabledCheck.isChecked,
                        transition = transitionButtons
                            .firstOrNull {
                                it.id == transitionRadios
                                    .checkedRadioButtonId
                            }?.tag as? Geofence.Transition
                            ?: Geofence.Transition.ENTER,
                        targetChatId = targetChatId
                    )
                    if (entry == null) {
                        Toast.makeText(
                            this,
                            "名前（${Geofence.MAX_NAME_CHARS}文字以内）・" +
                                "緯度経度・リマインド文" +
                                "（${Geofence.MAX_MESSAGE_CHARS}文字以内）" +
                                "を確認してください",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                    // Upsert under the monitor lock
                    // (#17); at the cap Geofence.upsert
                    // returns the registry unchanged, so
                    // the absence check below still
                    // detects the refusal after the
                    // (no-op) save.
                    val after = mutateGeofenceEntries {
                        Geofence.upsert(it, entry)
                    }
                    if (existing == null &&
                        after.none { it.id == entry.id }
                    ) {
                        Toast.makeText(
                            this,
                            "登録上限（${Geofence.MAX_ENTRIES}件）に" +
                                "達しています",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                    Log.i(
                        "AtomGadget",
                        "geofence: " +
                            (if (existing == null) "registered"
                            else "updated") +
                            " nameLen=${entry.name.length} " +
                            "radius=${entry.radiusM} " +
                            "once=${entry.once} " +
                            "enabled=${entry.enabled} " +
                            "count=${after.size}"
                    )
                    val permissionNote = if (
                        entry.enabled && checkSelfPermission(
                            Manifest.permission
                                .ACCESS_FINE_LOCATION
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        "（位置情報の許可が必要です）"
                    } else {
                        ""
                    }
                    Toast.makeText(
                        this,
                        "エリア『${entry.name}』を" +
                            (if (existing == null) "登録"
                            else "保存") +
                            "しました$permissionNote",
                        Toast.LENGTH_LONG
                    ).show()
                    dialog.dismiss()
                }
        }
        showTrackedDialog(dialog)
    }

    /**
     * Best last-known location for "現在地を中心にする",
     * or null without permission / any fix. Coordinates go
     * into the dialog fields only (owner's eyes), no log.
     */
    private fun lastKnownLocation(): Pair<Double, Double>? {
        if (checkSelfPermission(
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) return null
        val lm = getSystemService(
            Context.LOCATION_SERVICE
        ) as? LocationManager ?: return null
        var best: android.location.Location? = null
        for (provider in listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )) {
            try {
                val loc = lm.getLastKnownLocation(provider)
                    ?: continue
                val cur = best
                if (cur == null || loc.time > cur.time) {
                    best = loc
                }
            } catch (e: Exception) {
                // Permission/provider race; try the next.
            }
        }
        return best?.let { it.latitude to it.longitude }
    }

    /**
     * Settings selection list (0.18.10): rows that used to
     * cycle on tap open this full-screen list instead, with
     * a check on the current value. Voice/pitch/rate stay
     * open after a tap (sample preview each time, so several
     * can be auditioned); the rest apply and return.
     */
    private fun showSettingChoice(kind: SettingChoiceKind) {
        settingChoiceKind = kind
        listReturnScreen = Screen.SETTINGS
        showScreen(Screen.SETTING_CHOICE)
    }

    private fun rebuildSettingChoice(scrollToSelected: Boolean) {
        if (!::settingChoiceList.isInitialized) return
        val kind = settingChoiceKind
        settingChoiceTitle.text = kind.titleJa
        settingChoiceList.removeAllViews()
        // System-voice tuning only takes effect on the
        // system engine; say so while sanoTTS is selected.
        if ((kind == SettingChoiceKind.TTS_VOICE ||
                kind == SettingChoiceKind.TTS_PITCH ||
                kind == SettingChoiceKind.TTS_RATE) &&
            ttsEngine() != SanottsPrefs.ENGINE_SYSTEM
        ) {
            settingChoiceList.addView(listNoteText(
                "現在はsanoTTSを使用中です。この設定は" +
                    "読み上げエンジンを「システム」に戻した" +
                    "ときに使われます。"
            ))
        }
        val rows = when (kind) {
            SettingChoiceKind.SERVICE ->
                SettingChoiceRows.service(runtime != null)
            SettingChoiceKind.WIFI_SESSION -> {
                val rt = runtime
                if (rt == null) {
                    settingChoiceList.addView(listEmptyText(
                        "サービスが開始されていないため、" +
                            "Wi-Fiセッションを開始できません。\n\n" +
                            "設定に戻ってサービスを開始して" +
                            "から選んでください。"
                    ))
                    return
                }
                SettingChoiceRows.wifiSession(rt.wifiLinkState())
            }
            SettingChoiceKind.REPLY_FONT_SIZE ->
                SettingChoiceRows.fontSize(replyFontSize())
            SettingChoiceKind.TTS_ENABLED ->
                SettingChoiceRows.onOff(
                    ttsEnabled(),
                    "返信を読み上げる", "読み上げない"
                )
            SettingChoiceKind.SPEAK_ALL ->
                SettingChoiceRows.onOff(
                    speakAllEnabled(),
                    "ターン外の返信も表示・読み上げ",
                    "自分のターンへの返信だけ"
                )
            SettingChoiceKind.TTS_ENGINE ->
                SettingChoiceRows.engine(ttsEngine())
            SettingChoiceKind.TTS_VOICE -> {
                val rt = runtime
                val names = rt?.ttsVoiceOptions()
                if (names == null) {
                    settingChoiceList.addView(listEmptyText(
                        if (rt == null) {
                            "サービスが開始されていないため、" +
                                "声の一覧を取得できません。\n\n" +
                                "設定に戻ってサービスを開始して" +
                                "から選んでください。保存済みの声: " +
                                SystemTtsPrefs.voiceLabel(
                                    uiPrefs().getString(
                                        "tts_voice_name", null
                                    )
                                )
                        } else {
                            "声の一覧を取得中です。少し待って" +
                                "「もう一度取得」を押してください。"
                        }
                    ))
                    if (rt != null) {
                        settingChoiceList.addView(listRow(
                            title = "もう一度取得",
                            subtitle = "取得できたら一覧を表示",
                            selected = false
                        ) {
                            rebuildSettingChoice(
                                scrollToSelected = true
                            )
                        })
                    }
                    return
                }
                SettingChoiceRows.voice(
                    rt.ttsVoiceName(), names
                )
            }
            SettingChoiceKind.TTS_PITCH ->
                SettingChoiceRows.pitch(
                    runtime?.ttsPitch()
                        ?: SystemTtsPrefs.normalizePitch(
                            uiPrefs().getFloat(
                                "tts_pitch",
                                SystemTtsPrefs.DEFAULT_PITCH
                            )
                        )
                )
            SettingChoiceKind.TTS_RATE ->
                SettingChoiceRows.rate(
                    runtime?.ttsRate()
                        ?: SystemTtsPrefs.normalizeRate(
                            uiPrefs().getFloat(
                                "tts_rate",
                                SystemTtsPrefs.DEFAULT_RATE
                            )
                        )
                )
            SettingChoiceKind.TTS_MAINTENANCE -> {
                val rt = runtime
                if (rt == null) {
                    settingChoiceList.addView(listEmptyText(
                        "サービスが開始されていないため、" +
                            "TTSエンジンを操作できません。\n\n" +
                            "設定に戻ってサービスを開始して" +
                            "から選んでください。"
                    ))
                    return
                }
                if (ttsEngine() != SanottsPrefs.ENGINE_SYSTEM) {
                    settingChoiceList.addView(listNoteText(
                        "現在はsanoTTSを使用中です。再接続と" +
                            "音声リスト再取得はシステムエンジンに" +
                            "対して実行されます。"
                    ))
                }
                SettingChoiceRows.ttsMaintenance(
                    rt.ttsMaintenanceSummary()
                )
            }
            SettingChoiceKind.UPSIDE_ENABLED ->
                SettingChoiceRows.onOff(
                    upsideEnabled(),
                    "ひっくり返すと演出して画面を回転" +
                        "（自動回転ON時）",
                    "演出しない（向きも維持）"
                )
            SettingChoiceKind.REON_MONITORING ->
                SettingChoiceRows.onOff(
                    reonMonitoringEnabled(),
                    "TAGの広告を間欠スキャンして" +
                        "温湿度を保持",
                    "監視しない"
                )
            SettingChoiceKind.BUBBLE_TIMEOUT ->
                SettingChoiceRows.bubbleTimeout(bubbleTimeoutSec())
            SettingChoiceKind.SCREENSAVER_DELAY ->
                SettingChoiceRows.screensaverDelay(
                    screensaverDelaySec())
            SettingChoiceKind.BT_SHUTTER_WAKE ->
                SettingChoiceRows.btShutterWake(btShutterWakeMode())
            SettingChoiceKind.BT_EARPHONE_SWAP ->
                SettingChoiceRows.btEarphoneSwap(
                    btEarphoneSwapped()
                )
            SettingChoiceKind.CHAT_NAME_HEADER ->
                SettingChoiceRows.chatNameHeader(
                    chatNameHeaderEnabled())
            SettingChoiceKind.BADGE_ALERT ->
                SettingChoiceRows.badgeAlert(badgeAlertMode())
            SettingChoiceKind.SILENT_MODE ->
                SettingChoiceRows.silentMode(
                    silentModeBehavior())
            SettingChoiceKind.BT_EARPHONE_MIC ->
                SettingChoiceRows.btEarphoneMic(
                    btEarphoneMicEnabled())
        }
        for (row in rows) {
            settingChoiceList.addView(listRow(
                title = row.title,
                subtitle = row.subtitle,
                selected = row.selected
            ) {
                applySettingChoice(kind, row)
            })
        }
        if (scrollToSelected) {
            val selectedIdx = rows.indexOfFirst { it.selected }
            if (selectedIdx > 0 &&
                ::settingChoiceScroll.isInitialized
            ) {
                settingChoiceScroll.post {
                    settingChoiceScroll.scrollTo(
                        0,
                        selectedIdx *
                            dp(FullScreenList.ROW_MIN_HEIGHT_DP + 1)
                    )
                }
            }
        }
    }

    private fun applySettingChoice(
        kind: SettingChoiceKind, row: SettingChoiceRow
    ) {
        val rt = runtime
        when (kind) {
            SettingChoiceKind.SERVICE -> {
                // Checked row = current state; tapping it is
                // a no-op (no double bind / double stop).
                if (row.value == "start" && rt == null) {
                    startGadgetService()
                } else if (row.value == "stop" && rt != null) {
                    stopGadgetService()
                }
            }
            SettingChoiceKind.WIFI_SESSION -> {
                val started =
                    rt?.startWifiSession("manual button") ?: false
                Toast.makeText(
                    this,
                    if (started) "Wi-Fiセッションを開始しています"
                    else "Wi-Fiに接続されていないため開始できません",
                    Toast.LENGTH_SHORT
                ).show()
            }
            SettingChoiceKind.REPLY_FONT_SIZE -> {
                uiPrefs().edit()
                    .putString("reply_font_size", row.value)
                    .apply()
                applyReplyFontSize()
            }
            SettingChoiceKind.TTS_ENABLED ->
                setTtsEnabled(row.value == "on")
            SettingChoiceKind.SPEAK_ALL ->
                setSpeakAllEnabled(row.value == "on")
            SettingChoiceKind.TTS_ENGINE -> {
                if (rt != null) rt.setTtsEngine(row.value)
                else uiPrefs().edit()
                    .putString("tts_engine", row.value).apply()
                refreshTtsUi()
            }
            SettingChoiceKind.TTS_VOICE -> {
                // Rows only exist with a runtime (see above).
                rt?.setTtsVoice(row.value.ifEmpty { null })
                refreshTtsUi()
            }
            SettingChoiceKind.TTS_PITCH -> {
                val value = row.value.toFloatOrNull()
                    ?: SystemTtsPrefs.DEFAULT_PITCH
                if (rt != null) rt.setTtsPitch(value)
                else uiPrefs().edit()
                    .putFloat("tts_pitch", value).apply()
                refreshTtsUi()
            }
            SettingChoiceKind.TTS_RATE -> {
                val value = row.value.toFloatOrNull()
                    ?: SystemTtsPrefs.DEFAULT_RATE
                if (rt != null) rt.setTtsRate(value)
                else uiPrefs().edit()
                    .putFloat("tts_rate", value).apply()
                refreshTtsUi()
            }
            SettingChoiceKind.TTS_MAINTENANCE -> {
                // Rows only exist with a runtime (see above).
                // Result arrives async (init / fallback);
                // Toast it and refresh the status subtitle
                // if this list is still showing.
                val onResult: (String) -> Unit = { msg ->
                    runOnUiThread {
                        Toast.makeText(
                            this, msg, Toast.LENGTH_LONG
                        ).show()
                        refreshTtsUi()
                        if (screen == Screen.SETTING_CHOICE &&
                            settingChoiceKind ==
                            SettingChoiceKind.TTS_MAINTENANCE
                        ) {
                            rebuildSettingChoice(
                                scrollToSelected = false
                            )
                        }
                    }
                }
                when (row.value) {
                    "reconnect" -> {
                        Toast.makeText(
                            this, "TTSエンジンを再接続しています…",
                            Toast.LENGTH_SHORT
                        ).show()
                        rt?.reconnectSystemTtsManually(onResult)
                    }
                    "refresh_voices" -> {
                        Toast.makeText(
                            this, "音声リストを再取得しています…",
                            Toast.LENGTH_SHORT
                        ).show()
                        rt?.refreshTtsVoicesManually(onResult)
                    }
                }
            }
            SettingChoiceKind.UPSIDE_ENABLED ->
                setUpsideEnabled(row.value == "on")
            SettingChoiceKind.REON_MONITORING ->
                setReonMonitoring(row.value == "on")
            SettingChoiceKind.BUBBLE_TIMEOUT -> {
                uiPrefs().edit().putInt(
                    "bubble_timeout_sec",
                    BubbleTimeout.normalize(
                        row.value.toIntOrNull()
                            ?: BubbleTimeout.DEFAULT_SEC)
                ).apply()
                refreshBubbleTimeoutSummary()
                bubbleLastActivityMs =
                    SystemClock.uptimeMillis()
            }
            SettingChoiceKind.SCREENSAVER_DELAY -> {
                uiPrefs().edit().putInt(
                    "screensaver_delay_sec",
                    ScreensaverDelay.normalize(
                        row.value.toIntOrNull()
                            ?: ScreensaverDelay.DEFAULT_SEC)
                ).apply()
                refreshScreensaverDelaySummary()
                // Immediate effect (record 122): restart the
                // idle clock from now, and drop a showing
                // saver when the new delay is "never".
                noteInteraction()
                if (screensaverDelaySec() == 0) {
                    hideScreensaver()
                }
            }
            SettingChoiceKind.BT_SHUTTER_WAKE ->
                setBtShutterWakeMode(
                    BtShutter.WakeMode.normalize(row.value)
                )
            SettingChoiceKind.BT_EARPHONE_SWAP ->
                setBtEarphoneSwapped(row.value == "swapped")
            SettingChoiceKind.CHAT_NAME_HEADER -> {
                uiPrefs().edit().putBoolean(
                    "chat_name_header", row.value == "on"
                ).apply()
                refreshChatNameHeaderSetting()
                refreshChatNameHeader()
            }
            SettingChoiceKind.BADGE_ALERT -> {
                uiPrefs().edit().putString(
                    "badge_alert_mode",
                    BadgeAlertMode.normalize(row.value)
                ).apply()
                refreshBadgeAlertSummary()
            }
            SettingChoiceKind.SILENT_MODE -> {
                uiPrefs().edit().putString(
                    "silent_mode_behavior",
                    AudioPolicy.normalizeBehavior(row.value)
                ).apply()
                refreshSilentModeSummary()
            }
            SettingChoiceKind.BT_EARPHONE_MIC -> {
                uiPrefs().edit().putBoolean(
                    "bt_earphone_mic", row.value == "on"
                ).apply()
                refreshBtEarphoneMicSummary()
            }
        }
        if (kind.stayOpen) {
            // Move the check in place; the sample preview
            // (system engine) plays over this screen.
            rebuildSettingChoice(scrollToSelected = false)
        } else {
            showScreen(Screen.SETTINGS)
        }
    }

    /**
     * SDK token entry (0.18.11): a normal settings row
     * opens this full-screen form (same scaffold as the
     * lists), instead of an inline field + button sitting
     * in the settings list. The field is password-masked,
     * cleared on open and on save; the note shows the
     * stored length only, never the value.
     */
    private fun showTokenInput() {
        listReturnScreen = Screen.SETTINGS
        showScreen(Screen.TOKEN_INPUT)
    }

    /** Stored SDK token length (value never leaves prefs). */
    private fun storedTokenLength(): Int? =
        getSharedPreferences("pairing", Context.MODE_PRIVATE)
            .getString("sdk_token", null)?.length

    private fun refreshTokenNote() {
        if (!::tokenNoteView.isInitialized) return
        tokenNoteView.text = ConnectionSettings.tokenInputNote(
            storedTokenLength(), runtime != null
        )
    }

    private fun refreshServiceSummary() {
        if (!::serviceStateView.isInitialized) return
        serviceStateView.text =
            ConnectionSettings.serviceSummary(runtime != null)
    }

    private fun saveSdkTokenFromInput() {
        val value = tokenInput.text.toString().trim()
        if (value.isEmpty()) {
            Toast.makeText(
                this, "トークンを入力してください",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val rt = runtime
        if (rt != null) {
            rt.storeSdkToken(value, "manual entry")
        } else {
            // Service stopped: write the same store the
            // runtime reads at start, like the other
            // settings' prefs fallback. (Before 0.18.11
            // this silently did nothing.)
            getSharedPreferences("pairing", Context.MODE_PRIVATE)
                .edit().putString("sdk_token", value).apply()
            tokenStateView.text =
                ConnectionSettings.tokenSummary(value.length)
        }
        tokenInput.text.clear()
        hideKeyboard()
        Toast.makeText(
            this, "SDKトークンを保存しました",
            Toast.LENGTH_SHORT
        ).show()
        showScreen(Screen.SETTINGS)
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(
                Context.INPUT_METHOD_SERVICE
            ) as InputMethodManager
            imm.hideSoftInputFromWindow(
                window.decorView.windowToken, 0
            )
        } catch (e: Exception) { /* ignore */ }
    }

    /**
     * Register (existing=null, from a tap) or edit a tag:
     * name field + action radio. Existing tags also get a
     * delete button. Full UID is shown on screen only.
     */
    private fun showNfcEditDialog(
        uidKey: String,
        existing: NfcTag.Entry?,
        info: NfcTag.Info?,
        count: Int,
        sameAsPrev: Boolean?
    ) {
        // A tap-originated registration (info != null)
        // never replaces a showing dialog (#19): the
        // held tag re-fires after the 2 s unregistered
        // debounce and used to wipe the typed name.
        // List edits (info == null) are explicit taps.
        if (info != null && anyDialogShowing) return
        // No演出 rotation under the registration dialog
        // (#16); canFire also excludes it while showing.
        if (upsideActive) cancelUpside("nfc dialog")
        val pad = dp(20)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        val detail = if (info != null) {
            NfcTag.screenText(info, count, sameAsPrev)
        } else {
            "UID: " + uidKey.chunked(2)
                .joinToString(":") { it.uppercase(Locale.US) } +
                "\n※UIDは端末内だけに保存されます。"
        }
        col.addView(TextView(this).apply {
            text = detail
            textSize = 12f
        })
        val input = EditText(this).apply {
            hint = "名前（例：薬箱、玄関）"
            setText(existing?.name ?: "")
            setSelection(text.length)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        col.addView(input)
        val sendRadio = RadioButton(this).apply {
            text = NfcTag.Action.SEND.labelJa
            id = View.generateViewId()
        }
        val localRadio = RadioButton(this).apply {
            text = NfcTag.Action.LOCAL.labelJa
            id = View.generateViewId()
        }
        val radios = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(sendRadio)
            addView(localRadio)
            check(
                if (existing?.action == NfcTag.Action.LOCAL) {
                    localRadio.id
                } else {
                    sendRadio.id
                }
            )
        }
        col.addView(radios)
        val builder = AlertDialog.Builder(this)
            .setTitle(
                if (existing == null) "NFCタグを登録" else "NFCタグを編集"
            )
            .setView(col)
            .setPositiveButton(
                if (existing == null) "登録" else "保存", null
            )
            .setNegativeButton("キャンセル", null)
        if (existing != null) {
            builder.setNeutralButton("削除") { _, _ ->
                saveNfcEntries(nfcEntries().let {
                    NfcTag.remove(it, uidKey)
                })
                Log.i(
                    "AtomGadget",
                    "nfc: deleted nameLen=${existing.name.length} " +
                        "count=${nfcEntries().size}"
                )
                Toast.makeText(
                    this, "NFCタグ『${existing.name}』を削除しました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        nfcDialog?.dismiss()
        val dialog = builder.create()
        nfcDialog = dialog
        dialog.setOnShowListener {
            // Override so an invalid name keeps the dialog open.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val name = NfcTag.normalizeName(
                        input.text.toString()
                    )
                    if (name == null) {
                        Toast.makeText(
                            this,
                            "名前を入力してください" +
                                "（${NfcTag.MAX_NAME_CHARS}文字以内）",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                    val action = if (
                        radios.checkedRadioButtonId == localRadio.id
                    ) {
                        NfcTag.Action.LOCAL
                    } else {
                        NfcTag.Action.SEND
                    }
                    val entry = NfcTag.Entry(uidKey, name, action)
                    val before = nfcEntries()
                    val after = NfcTag.upsert(before, entry)
                    if (existing == null &&
                        after.none { it.uidKey == uidKey }
                    ) {
                        Toast.makeText(
                            this,
                            "登録上限（${NfcTag.MAX_TAGS}件）に" +
                                "達しています",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }
                    saveNfcEntries(after)
                    Log.i(
                        "AtomGadget",
                        "nfc: ${if (existing == null) "registered" else "updated"} " +
                            "action=${action.prefValue} " +
                            "nameLen=${name.length} count=${after.size}"
                    )
                    Toast.makeText(
                        this,
                        if (existing == null) {
                            "NFCタグ『$name』を登録しました" +
                                "（次回かざすと動作します）"
                        } else {
                            "NFCタグ『$name』を保存しました"
                        },
                        Toast.LENGTH_LONG
                    ).show()
                    dialog.dismiss()
                }
        }
        showTrackedDialog(dialog)
    }

    private fun readNfcTag(tag: Tag, uid: ByteArray): NfcTag.Info {
        val techs = tag.techList?.toList() ?: emptyList()
        val ndef = try {
            Ndef.get(tag)
        } catch (e: Exception) {
            null
        } ?: return NfcTag.Info(uid, techs, ndefPresent = false)
        var writable: Boolean? = null
        var maxSize: Int? = null
        var records = emptyList<NfcTag.RecordInfo>()
        var error: String? = null
        try {
            ndef.connect()
            writable = ndef.isWritable
            maxSize = ndef.maxSize
            val message = ndef.ndefMessage ?: ndef.cachedNdefMessage
            records = message?.records?.map { recordInfo(it) }
                ?: emptyList()
        } catch (e: Exception) {
            // Class name only: messages can echo tag bytes.
            error = e.javaClass.simpleName
        } finally {
            try { ndef.close() } catch (e: Exception) { /* ignore */ }
        }
        return NfcTag.Info(
            uid = uid,
            techs = techs,
            ndefPresent = true,
            ndefWritable = writable,
            ndefMaxSize = maxSize,
            records = records,
            readError = error
        )
    }

    private fun recordInfo(record: NdefRecord): NfcTag.RecordInfo {
        val type = try {
            String(record.type, Charsets.US_ASCII)
        } catch (e: Exception) {
            "?"
        }
        // Screen-only preview for the two record kinds a
        // human would recognise; other payloads stay lengths.
        val preview = try {
            when {
                record.tnf == NdefRecord.TNF_WELL_KNOWN &&
                    record.type.contentEquals(NdefRecord.RTD_TEXT) -> {
                    val payload = record.payload
                    if (payload.isEmpty()) null else {
                        val langLen = payload[0].toInt() and 0x3F
                        val utf16 = payload[0].toInt() and 0x80 != 0
                        val start = 1 + langLen
                        if (start >= payload.size) null else String(
                            payload, start, payload.size - start,
                            if (utf16) Charsets.UTF_16 else Charsets.UTF_8
                        )
                    }
                }
                record.tnf == NdefRecord.TNF_WELL_KNOWN &&
                    record.type.contentEquals(NdefRecord.RTD_URI) ->
                    record.toUri()?.toString()
                else -> null
            }
        } catch (e: Exception) {
            null
        }
        return NfcTag.RecordInfo(
            tnf = record.tnf.toInt(),
            type = type,
            payloadLen = record.payload?.size ?: 0,
            preview = preview
        )
    }

    private fun beepNfc() {
        // Manner mode (0.20.23): vibrate instead.
        val am = getSystemService(
            android.content.Context.AUDIO_SERVICE
        ) as? android.media.AudioManager
        val earphone = headsetPlugged || try {
            am?.getDevices(
                android.media.AudioManager
                    .GET_DEVICES_OUTPUTS
            )?.any {
                AudioPolicy.isEarphoneOutputType(it.type)
            } ?: false
        } catch (e: Exception) { false }
        if (AudioPolicy.decide(
                AudioPolicy.SoundKind.BEEP,
                am?.ringerMode
                    ?: AudioPolicy.RINGER_NORMAL,
                silentModeBehavior(), earphone
            ) == AudioPolicy.Decision.VIBRATE
        ) {
            try {
                (getSystemService(
                    android.content.Context.VIBRATOR_SERVICE
                ) as? android.os.Vibrator)?.vibrate(
                    android.os.VibrationEffect
                        .createWaveform(
                            longArrayOf(0, 80), -1
                        )
                )
            } catch (e: Exception) { /* ignore */ }
            return
        }
        Thread {
            var track: AudioTrack? = null
            try {
                val pcm = BeepTone.render(BeepTone.Kind.START)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(
                                AudioAttributes.CONTENT_TYPE_SONIFICATION
                            )
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(BeepTone.SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(pcm.size * 1000L / BeepTone.SAMPLE_RATE + 100)
            } catch (e: Exception) {
                Log.w("AtomGadget", "nfc: beep failed: ${e.message}")
            } finally {
                try { track?.stop() } catch (e: Exception) { /* ignore */ }
                try { track?.release() } catch (e: Exception) { /* ignore */ }
            }
        }.apply { isDaemon = true; name = "nfc-beep" }.start()
    }

    override fun onBackPressed() {
        when {
            // Ringing alarm: choose stop/snooze (or PTT);
            // back must not silently dismiss it.
            ::alarmRingingView.isInitialized &&
                alarmRingingView.visibility == View.VISIBLE -> Unit
            screensaverShowing -> {
                hideScreensaver()
                noteInteraction()
            }
            screen == Screen.MEDIA_VIEWER -> closeMediaViewer()
            screen == Screen.MAP -> closeMap(confirm = false)
            screen == Screen.LOG -> showScreen(Screen.SETTINGS)
            screen == Screen.SETTINGS -> showScreen(Screen.MENU)
            screen == Screen.NFC_LIST ||
                screen == Screen.GEOFENCE_LIST ||
                screen == Screen.ALARM_LIST ||
                screen == Screen.SETTING_CHOICE ||
                screen == Screen.REON_SCAN ||
                screen == Screen.VM_IMAGE ||
                screen == Screen.TOKEN_INPUT ->
                showScreen(listReturnScreen)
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
            !alarmRingingShowing() &&
            (screen == Screen.CHATS || screen == Screen.MAIN ||
                screen == Screen.MENU) &&
            !voiceRecording && avatarState != AvatarState.RECORDING
        ) {
            val target = PagerPolicy.target(
                pageOf(screen),
                ev.rawX - flickDownX, ev.rawY - flickDownY,
                dp(48).toFloat()
            )
            if (target != null) {
                flickConsumed = true
                // Deliver ACTION_CANCEL to the child first
                // (record 83 low): swallowing the UP alone
                // left button pressed state / ScrollView
                // drag state behind.
                val cancel = MotionEvent.obtain(ev)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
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
        // Bind once (#5): re-entry (alarm onNewIntent /
        // onResume retry, permission result, settings
        // toggle) must not stack bindService calls on
        // the same connection. A crashed-service binding
        // also counts — startForegroundService above
        // restarts the service and the system reconnects
        // it. Already bound: refresh the ringing
        // overlay instead.
        if (!bindRequested) {
            bindRequested = bindService(
                intent, connection, Context.BIND_AUTO_CREATE
            )
        } else {
            runtime?.let { showAlarmRinging(it.ringingAlarm) }
        }
        // Optimistic summary until bind lands (connection
        // callback then refreshes to 開始中).
        if (::serviceStateView.isInitialized && runtime == null) {
            serviceStateView.text = "開始中…"
        }
    }

    private fun stopGadgetService() {
        runtime?.uiListener = null
        if (bindRequested) {
            unbindService(connection)
            bindRequested = false
        }
        runtime = null
        // Manual stop ends any ringing in the runtime,
        // but uiListener was just detached, so hide the
        // overlay here; also drop a pending alarm extra
        // so onResume does not resurrect the service
        // the owner just stopped (#5).
        intent?.removeExtra(AlarmScheduler.EXTRA_ID)
        showAlarmRinging(null)
        stopService(Intent(this, GadgetService::class.java))
        statusView.text = "サービス停止中"
        wifiStateView.text = "未開始"
        updateStateLabel(avatarState)
        tokenStateView.text =
            ConnectionSettings.tokenSummary(storedTokenLength())
        refreshServiceSummary()
        refreshTokenNote()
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
        ttsButtonIcon.background = filledCircleBg(
            if (on) COLOR_BUTTON else COLOR_BUTTON_OFF
        )
        ttsIconView.imageTintList = ColorStateList.valueOf(
            if (on) Color.BLACK else COLOR_TEXT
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
        if (::ttsMaintenanceView.isInitialized) {
            ttsMaintenanceView.text =
                runtime?.ttsMaintenanceSummary() ?: "未接続"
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
        resumed && screen == Screen.MAIN &&
            !screensaverShowing && !alarmRingingShowing()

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
        // State flipped back (e.g. remote-shutter short
        // press recording -> idle in ~140 ms) while the
        // previous clip is still preparing: cancel that
        // prepare now, or its late swap wins over the
        // current state (0.20.14, record 117). Runs even
        // while hidden so a stale pending can never swap
        // in on resume either.
        if (AvatarVideoPolicy.shouldCancelPending(
                asset, pendingVideoAsset
            )
        ) {
            cancelPendingVideo()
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
            player.isLooping = state.loops
            player.setVolume(0f, 0f)
            player.setOnPreparedListener {
                if (generation != videoGeneration ||
                    videoPlayers[slot] !== player ||
                    AvatarVideoPolicy.isStalePrepare(
                        asset, desiredVideoAsset
                    )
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
            if (!state.loops) {
                player.setOnCompletionListener {
                    if (generation == videoGeneration &&
                        videoPlayers[slot] === player &&
                        !AvatarVideoPolicy.isStalePrepare(
                            asset, desiredVideoAsset
                        )
                    ) {
                        Log.i(
                            "AtomGadget",
                            "upside: playback completed $asset"
                        )
                        finishUpside("completed")
                    }
                }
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

    /** Cancel a pending prepare whose clip is no longer
     *  desired: bump the generation so its callbacks are
     *  stale, release the player, keep the showing clip. */
    private fun cancelPendingVideo() {
        val slot = pendingVideoSlot
        if (slot < 0) return
        Log.i(
            "AtomGadget",
            "avatar video: cancelling pending $pendingVideoAsset" +
                " (desired $desiredVideoAsset)"
        )
        videoGeneration++
        pendingVideoSlot = -1
        pendingVideoAsset = null
        releaseVideoSlot(slot)
        if (::avatarVideoViews.isInitialized &&
            slot != activeVideoSlot
        ) {
            avatarVideoViews[slot].alpha = 0f
        }
    }

    /** Make the pending slot visible, release the old one. */
    private fun swapVideoSlot(slot: Int, generation: Int) {
        if (!AvatarVideoPolicy.canSwap(
                generation, videoGeneration, slot,
                pendingVideoSlot, videoPrepared[slot],
                pendingVideoAsset, desiredVideoAsset
            )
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
        if ((desired != currentVideoAsset &&
            desired != pendingVideoAsset) ||
            AvatarVideoPolicy.shouldCancelPending(
                desired, pendingVideoAsset
            )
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
                    ((desired != currentVideoAsset &&
                    desired != pendingVideoAsset) ||
                    AvatarVideoPolicy.shouldCancelPending(
                        desired, pendingVideoAsset
                    ))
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

    // --- Upside-down演出 (0.18.21, record 82, plan 80) ---
    // Owner decisions (2026-12-16): auto-rotation ON
    // enables the演出, OFF maintains the current screen
    // orientation; fire only from IDLE on the main screen;
    // startup/resume aligns without animation. The clip's
    // rotate=180 flag is honoured by MediaPlayer (spike
    // confirmed on device), so no transform compensation.

    private fun currentReverse(): Boolean =
        requestedOrientation ==
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT

    private fun autoRotationOn(): Boolean = try {
        Settings.System.getInt(
            contentResolver,
            Settings.System.ACCELEROMETER_ROTATION, 0
        ) != 0
    } catch (e: Exception) { false }

    private fun upsideEnabled(): Boolean =
        uiPrefs().getBoolean("upside_enabled", true)

    /** Apply the choice-list value. Was a tap-toggle on
     *  the settings row until 0.18.25; a scroll mis-tap
     *  left it OFF unnoticed (records 86/87). */
    private fun setUpsideEnabled(enabled: Boolean) {
        uiPrefs().edit()
            .putBoolean("upside_enabled", enabled)
            .apply()
        Log.i("AtomGadget",
            "upside: setting enabled=${upsideEnabled()}")
        if (!enabled && upsideActive && !upsideManual) {
            cancelUpside("setting off")
        }
        upsidePolicy.resetCandidate()
        updateUpsideListener()
        refreshUpsideSummaries()
        evaluateUpside()
    }

    /**
     * Run the orientation listener only while it can
     * matter (record 83 low): resumed, setting ON,
     * auto-rotation ON. The screensaver used to gate it
     * too (0.18.22), but flipping the device while the
     * idle clock showed then did nothing at all — no
     * reading, no演出, no log (record 85). The listener
     * now stays on under the screensaver and a flip
     * wakes it via startUpside(). Disabling drops the
     * last reading + candidate so a stale angle cannot
     * fire the演出 on re-enable before a fresh reading
     * lands.
     */
    private fun updateUpsideListener() {
        val enabled = upsideEnabled()
        val autoRotation = autoRotationOn()
        val canDetect = upsideListener.canDetectOrientation()
        val want = resumed && enabled && autoRotation
        // Log the full gate state whenever it changes
        // (record 86): the 0.18.23 diagnostic only logged
        // on->off transitions, so a device whose setting
        // was OFF from the start stayed silent — no
        // listener, no blocked line (the last reading is
        // -1 while disabled), nothing in logcat to tell
        // setting OFF from a dead sensor.
        val gate = "resumed=$resumed enabled=$enabled " +
            "autoRotation=$autoRotation canDetect=$canDetect"
        if (want && canDetect) {
            upsideListener.enable()
            upsideListenerOn = true
            if (upsideGateLog != gate) {
                upsideGateLog = gate
                Log.i("AtomGadget",
                    "upside: listener on $gate")
            }
        } else {
            upsideListener.disable()
            upsideListenerOn = false
            if (upsideGateLog != gate) {
                upsideGateLog = gate
                Log.i("AtomGadget",
                    "upside: listener off $gate")
            }
            lastOrientationDeg = -1
            upsidePolicy.resetCandidate()
        }
    }

    private fun applyScreenOrientation(
        reverse: Boolean, reason: String
    ) {
        if (reverse == currentReverse()) return
        Log.i(
            "AtomGadget",
            "upside: rotate to=" +
                (if (reverse) "reverse" else "portrait") +
                " reason=$reason"
        )
        requestedOrientation =
            if (reverse) {
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        uiPrefs().edit()
            .putBoolean("upside_reverse", reverse).apply()
        refreshUpsideSummaries()
    }

    /**
     * Screens/states the演出 and the resume align must not
     * rotate under (record 83 #16): camera, alarm ringing,
     * NFC dialog, pairing approval.
     */
    private fun upsideBlocked(): Boolean =
        screen == Screen.CAMERA || pairingConfirm ||
            nfcDialog?.isShowing == true ||
            (::alarmRingingView.isInitialized &&
                alarmRingingView.visibility == View.VISIBLE)

    /** Sensor evaluation; also driven by the motion ticker
     *  because the listener only reports changes. */
    private fun evaluateUpside() {
        if (!resumed || upsideActive) return
        val now = SystemClock.uptimeMillis()
        if (upsideAlignPending) {
            if (now > upsideAlignDeadlineMs) {
                upsideAlignPending = false
            } else {
                // Blocked: keep the align pending until the
                // deadline instead of rotating under the
                // camera / alarm / dialog (#16); returning
                // to MAIN inside the window still aligns.
                if (upsideBlocked()) return
                val target =
                    upsidePolicy.classify(lastOrientationDeg)
                if (target != null) {
                    upsideAlignPending = false
                    if (autoRotationOn() && upsideEnabled()) {
                        applyScreenOrientation(target, "align")
                    }
                    return
                }
                return
            }
        }
        // IDLE only (user decision, record 82), but the
        // waking/touch faces are display overrides on an
        // idle runtime: flipping right after screen-on
        // (waking face, ~3 s) must still fire (record 85).
        // The screensaver no longer blocks either; a flip
        // wakes it (startUpside hides it).
        val canFire = screen == Screen.MAIN &&
            !upsideBlocked() &&
            (avatarState == AvatarState.IDLE ||
                avatarState == AvatarState.WAKING ||
                avatarState == AvatarState.TOUCH) &&
            runtimeAvatarState == AvatarState.IDLE &&
            autoRotationOn() && upsideEnabled()
        if (!canFire) {
            // Diagnostic (record 85): an opposite reading
            // that cannot fire logs its gate state at most
            // every 2 s, so a no-fire flip is explainable
            // from logcat instead of silent.
            val target = upsidePolicy.classify(lastOrientationDeg)
            if (target != null && target != currentReverse() &&
                now - upsideBlockedLogMs >= 2_000L
            ) {
                upsideBlockedLogMs = now
                Log.i(
                    "AtomGadget",
                    "upside: blocked deg=$lastOrientationDeg " +
                        "screen=$screen avatar=$avatarState " +
                        "runtime=$runtimeAvatarState " +
                        "screensaver=$screensaverShowing " +
                        "blocked=${upsideBlocked()} " +
                        "autoRotation=${autoRotationOn()} " +
                        "enabled=${upsideEnabled()}"
                )
            }
        }
        // Non-idle (0.19.0, record 88): follow 180-degree
        // flips by rotating only, no演出. Camera / alarm /
        // dialog / pairing stay blocked; auto-rotation OFF
        // or the演出 setting OFF maintains orientation.
        val canAlign = !canFire && !upsideBlocked() &&
            autoRotationOn() && upsideEnabled()
        if (upsidePolicy.onOrientation(
                lastOrientationDeg, now,
                currentReverse(), canFire || canAlign
            )
        ) {
            if (canFire) {
                startUpside(manual = false)
            } else {
                val target =
                    upsidePolicy.classify(lastOrientationDeg)
                if (target != null) {
                    applyScreenOrientation(
                        target, "align-nonidle")
                    upsidePolicy.cancel(now)
                }
            }
        }
    }

    private fun startUpside(manual: Boolean) {
        if (upsideActive) return
        val asset = AvatarState.UPSIDE_DOWN.videoAsset!!
        Log.i(
            "AtomGadget",
            "upside: start manual=$manual asset=$asset " +
                "requested=$requestedOrientation " +
                "displayRotation=${windowManager.defaultDisplay.rotation}"
        )
        // Diagnostic metadata read off the UI thread
        // (record 83 low): the spike-era synchronous
        // MediaMetadataRetriever load sat in the演出
        // start path. The value only feeds this log.
        Thread({
            try {
                val retriever = MediaMetadataRetriever()
                val rotation = try {
                    assets.openFd(asset).use { fd ->
                        retriever.setDataSource(
                            fd.fileDescriptor,
                            fd.startOffset, fd.length
                        )
                    }
                    retriever.extractMetadata(
                        MediaMetadataRetriever
                            .METADATA_KEY_VIDEO_ROTATION
                    )
                } finally {
                    retriever.release()
                }
                Log.i(
                    "AtomGadget",
                    "upside: metadataRotation=$rotation asset=$asset"
                )
            } catch (e: Exception) {
                Log.w(
                    "AtomGadget",
                    "upside: metadata read failed", e
                )
            }
        }, "upside-metadata").also {
            it.isDaemon = true
            it.start()
        }
        upsideActive = true
        upsideManual = manual
        noteInteraction()
        hideScreensaver()
        showScreen(Screen.MAIN)
        // Force re-prepare even if a previous run left the
        // asset as current (one-shot player sits completed).
        if (currentVideoAsset == asset) stopAvatarVideo()
        avatarShown = false
        applyEffectiveAvatar()
        motionHandler.removeCallbacks(upsideWatchdog)
        motionHandler.postDelayed(upsideWatchdog, 6_000L)
    }

    private fun finishUpside(reason: String) {
        if (!upsideActive) return
        val manual = upsideManual
        upsideActive = false
        upsideManual = false
        motionHandler.removeCallbacks(upsideWatchdog)
        val now = SystemClock.uptimeMillis()
        // Manual (debug) toggles; sensor playback rotates
        // to the physical orientation at finish time.
        val target = if (manual) {
            upsidePolicy.cancel(now)
            !currentReverse()
        } else {
            upsidePolicy.finish(
                lastOrientationDeg, now, currentReverse()
            )
        }
        Log.i(
            "AtomGadget",
            "upside: finish reason=$reason manual=$manual " +
                "targetReverse=$target " +
                "displayRotation=${windowManager.defaultDisplay.rotation}"
        )
        applyScreenOrientation(target, reason)
        avatarShown = false
        applyEffectiveAvatar()
        refreshUpsideSummaries()
    }

    private fun cancelUpside(reason: String) {
        if (!upsideActive) return
        upsideActive = false
        upsideManual = false
        motionHandler.removeCallbacks(upsideWatchdog)
        upsidePolicy.cancel(SystemClock.uptimeMillis())
        Log.i("AtomGadget", "upside: cancelled reason=$reason")
        avatarShown = false
        applyEffectiveAvatar()
    }

    private fun refreshUpsideSummaries() {
        upsideSummary?.text =
            if (currentReverse()) {
                "現在 reverse portrait・タップで再生→回転"
            } else {
                "現在 portrait・タップで再生→回転"
            }
        upsideSettingSummary?.text = when {
            !upsideEnabled() -> "OFF"
            autoRotationOn() -> "ON・自動回転ONで有効"
            else -> "ON・自動回転OFFのため無効（向き維持）"
        }
    }

    private fun setAvatar(state: AvatarState) {
        runtimeAvatarState = state
        if (upsideActive && state != AvatarState.IDLE) {
            cancelUpside("runtime $state")
        }
        if (state == AvatarState.RECORDING ||
            state == AvatarState.WAITING ||
            state == AvatarState.SPEAKING
        ) {
            noteInteraction()
            hideScreensaver()
        }
        applyEffectiveAvatar()
        updateMainLayoutMode()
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
        val effective = if (upsideActive) {
            AvatarState.UPSIDE_DOWN
        } else if (pairingConfirm) {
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
        // Record 83 #6: while dark/working the label is
        // the Wi-Fi summary (reason included), not a bare
        // 未接続 / 接続中… that hid why. Other faces keep
        // their own label.
        val base = when (state) {
            AvatarState.DARK, AvatarState.WORKING ->
                runtime?.wifiMainLabelText ?: state.labelJa
            // Server activity (record 93): label only,
            // face unchanged. Recording/speaking/pairing
            // keep their own label below.
            AvatarState.WAITING, AvatarState.IDLE ->
                runtime?.activityLabel ?: state.labelJa
            else -> state.labelJa
        }
        // Queued sends (0.15.4) ride the state label:
        // 「考え中…・送信待ち2件」. An armed map pin
        // (0.20.40) rides it too and shows even while
        // idle, so the owner can see the next memo will
        // carry the pin location (and that it is still
        // armed): 「位置添付待ち」.
        val withQueue = when {
            sendQueueCount <= 0 -> base
            base == null -> "送信待ち${sendQueueCount}件"
            else -> "$base・送信待ち${sendQueueCount}件"
        }
        val label = when {
            !pinAttachArmed -> withQueue
            withQueue == null -> "位置添付待ち"
            else -> "$withQueue・位置添付待ち"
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
        if (::pinAttachIconView.isInitialized) {
            pinAttachIconView.visibility =
                if (pinAttachArmed) View.VISIBLE else View.GONE
        }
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
            // Pin-attach expiry (0.20.40): lazy in the
            // runtime; the ticker keeps the label honest.
            if (pinAttachArmed &&
                runtime?.pinAttachArmed() == false
            ) {
                pinAttachArmed = false
                updateStateLabel(avatarState)
            }
            updateScreensaver(now)
            // Record 114: while recording / waiting /
            // speaking (any non-idle state) keep resetting
            // the bubble auto-hide clock, so the configured
            // delay runs from when the activity ends, not
            // from when the bubbles first appeared. Without
            // this a long read-aloud ended with the bubbles
            // already expired and they vanished at once.
            if (BubbleTimeout.refreshWhileActive(
                    runtimeAvatarState, bubblesShowing
                )
            ) {
                bubbleLastActivityMs = now
            }
            // Bubble auto-hide pauses while the media
            // viewer is open (record 98); returning resets
            // the activity stamp in closeMediaViewer.
            if (screen != Screen.MEDIA_VIEWER &&
                BubbleTimeout.shouldHide(
                    bubbleTimeoutSec(),
                    runtimeAvatarState == AvatarState.IDLE,
                    bubblesShowing, now, bubbleLastActivityMs
                )
            ) {
                Log.i("AtomGadget", "ui: bubbles auto-hide")
                showBubbles("", "", scrollToBottom = false)
            }
            evaluateUpside()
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
            ScreensaverPolicy.shouldShow(
                avatarState, nowMs, lastInteractionMs,
                alarmRinging = alarmRingingShowing(),
                delaySec = screensaverDelaySec()
            )
        if (should && !screensaverShowing) {
            screensaverShowing = true
            screensaverView.visibility = View.VISIBLE
            pauseAvatarVideo()
            updateUpsideListener()
            Log.i("AtomGadget", "ui: screensaver on")
            applyBrightness()
        } else if (!should && screensaverShowing &&
            (screensaverDelaySec() == 0 ||
                alarmRingingShowing() ||
                (avatarState != AvatarState.IDLE &&
                    avatarState != AvatarState.DARK &&
                    avatarState != AvatarState.WORKING))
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
        updateUpsideListener()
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
        val value = if (alarmRingingShowing() ||
            (screen != Screen.MAIN &&
                avatarState != AvatarState.RECORDING)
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
            // Pairing approval outranks the演出 (#16):
            // cancel first so applyEffectiveAvatar shows
            // PAIRING, not UPSIDE_DOWN, and no watchdog
            // rotation lands during approval.
            if (upsideActive) cancelUpside("pairing")
            noteInteraction()
            hideScreensaver()
            if (screen != Screen.MAIN) showScreen(Screen.MAIN)
        }
        applyEffectiveAvatar()
        updateMainLayoutMode()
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

    private fun chatBadges(): Set<String> =
        runtime?.chatBadges()
            ?: ChatBadges.decodeStored(
                uiPrefs().getString("chat_badges", null)
            )

    private fun sideChatEntries(): List<SideChatEntry> =
        runtime?.sideChatList()
            ?: SideChatList.decodeStored(
                uiPrefs().getString("side_chat_list_json", null)
            )

    /**
     * Chats page (0.20.20, record 124; picker since
     * 0.14.4, full-screen rows since 0.18.9): the left
     * page itself is the imported list as large rows;
     * the current chat carries a check. Tapping a row
     * switches (setSideChatId) and returns to main.
     * 一覧を更新 asks Muse (in the marker chat, or the
     * current chat until setup)
     * to push a fresh list via display.chats, rebuilding
     * this list in place; UUID手入力 keeps
     * the old paste dialog as fallback. Row order
     * (0.20.21, stage
     * 2/3): selected > badged > imported list order
     * (roughly update order); badged rows carry a dot.
     */
    private fun rebuildChatList() {
        if (!::chatsList.isInitialized) return
        chatsList.removeAllViews()
        val rows = ChatPickerRows.build(
            sideChatEntries(), sideChatId(), chatBadges(),
            runtime?.markerChatId()
                ?: SideChatList.normalizeMarkerId(
                    uiPrefs().getString(
                        SideChatList.MARKER_CHAT_PREF, null
                    )
                )
        )
        for (row in rows) {
            chatsList.addView(listRow(
                title = row.title,
                subtitle = row.subtitle,
                selected = row.selected,
                badge = row.badge
            ) {
                when (row.kind) {
                    ChatPickerRow.Kind.MAIN,
                    ChatPickerRow.Kind.CHAT -> {
                        applySideChatId(row.chatId)
                        showScreen(Screen.MAIN)
                    }
                    ChatPickerRow.Kind.REFRESH -> {
                        val ok = runtime?.requestSideChatList()
                            ?: false
                        Toast.makeText(
                            this,
                            if (ok) "一覧を依頼しました。コマンドで更新されます"
                            else "今は依頼できません（接続・処理中を確認）",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    ChatPickerRow.Kind.MANUAL -> showSideChatDialog()
                }
            })
        }
        // Keep the current chat in view on open: rows are
        // uniform, so scroll by index * row height.
        val selectedIdx = rows.indexOfFirst { it.selected }
        if (selectedIdx > 0 && ::chatsScroll.isInitialized) {
            chatsScroll.post {
                chatsScroll.scrollTo(
                    0,
                    selectedIdx *
                        dp(FullScreenList.ROW_MIN_HEIGHT_DP + 1)
                )
            }
        }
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
        Toast.makeText(
            this,
            if (id.isEmpty()) "メインの会話に切り替えました"
            else "「${SideChatList.labelFor(sideChatEntries(), id)}」に切り替えました",
            Toast.LENGTH_SHORT
        ).show()
        refreshChatNameHeader()
        refreshPageDots()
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
            Toast.makeText(
                this,
                if (id.isEmpty()) "メインの会話に切り替えました"
                else "サイドチャットに切り替えました",
                Toast.LENGTH_SHORT
            ).show()
            // Opened from the chats page: a successful
            // switch leaves the list for main, like a row
            // tap. Invalid input keeps the dialog (and
            // never reaches here).
            if (screen == Screen.CHATS) {
                showScreen(Screen.MAIN)
            }
        }
        showTrackedDialog(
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
        )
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
        applyCameraPreviewTransform()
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
            // Center moved with the resize; reapply the
            // reverse-portrait transform after layout (#11).
            cameraPreview.post { applyCameraPreviewTransform() }
            cameraStatusView.text =
                if (frontFacing) "インカメラ" else "アウトカメラ"
        }

        override fun onPhoto(jpeg: ByteArray, width: Int, height: Int) {
            runOnUiThread {
                // Re-check on the UI thread (record 83
                // low): a callback queued before cancel /
                // pause must not send the cancelled media.
                if (!resumed || screen != Screen.CAMERA) {
                    return@runOnUiThread
                }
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
            if (!resumed || screen != Screen.CAMERA) {
                return@runOnUiThread
            }
            cameraRecording = true
            cameraRecordStartedAtMs = SystemClock.elapsedRealtime()
            refreshCameraControls()
            motionHandler.post(cameraRecordTicker)
        }

        override fun onVideo(mp4: ByteArray, durationMs: Long) {
            runOnUiThread {
                if (!resumed || screen != Screen.CAMERA) {
                    return@runOnUiThread
                }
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

    /**
     * Headless one-shot photo (0.20.16, record 119): open
     * the camera into a dummy SurfaceTexture, capture on
     * preview start, send via the usual photo path, close.
     * UI thread. A 10 s watchdog fails the shot instead of
     * leaving the in-flight flag stuck.
     */
    private fun startBtPhoto() {
        hideScreensaver()
        noteInteraction()
        val texture = SurfaceTexture(0)
        btPhotoTexture = texture
        btPhotoCapture.listener = object : CameraCapture.Listener {
            override fun onPreviewStarted(
                previewSize: android.util.Size,
                frontFacing: Boolean
            ) {
                Log.i("AtomGadget", "btphoto: preview started")
                btPhotoCapture.capture()
            }

            override fun onPhoto(
                jpeg: ByteArray, width: Int, height: Int
            ) {
                Log.i(
                    "AtomGadget",
                    "btphoto: photo ready jpeg=${jpeg.size}B " +
                        "${width}x$height"
                )
                val result = runtime?.sendPhoto(jpeg)
                    ?: SubmitResult.REFUSED
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        when (result) {
                            SubmitResult.SENT ->
                                "写真を送信しました"
                            SubmitResult.QUEUED ->
                                "写真を送信待ちに追加しました"
                            SubmitResult.REFUSED ->
                                "写真を送信できませんでした"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                    finishBtPhoto(result != SubmitResult.REFUSED)
                }
            }

            override fun onRecordingStarted() { /* photo only */ }

            override fun onVideo(mp4: ByteArray, durationMs: Long) {
                runOnUiThread { finishBtPhoto(false) }
            }

            override fun onError(message: String) {
                Log.i("AtomGadget", "btphoto: error $message")
                runOnUiThread { finishBtPhoto(false) }
            }
        }
        motionHandler.postDelayed({
            if (btPhotoInFlight) {
                Log.i("AtomGadget", "btphoto: watchdog timeout")
                finishBtPhoto(false)
            }
        }, 10_000L)
        btPhotoCapture.open(texture, cameraFrontFacing)
    }

    /** UI thread; idempotent completion of a headless shot. */
    private fun finishBtPhoto(ok: Boolean) {
        if (!btPhotoInFlight) return
        btPhotoInFlight = false
        btPhotoCapture.close()
        try { btPhotoTexture?.release() }
        catch (e: Exception) { /* ignore */ }
        btPhotoTexture = null
        val done = btPhotoDone
        btPhotoDone = null
        done?.invoke(ok)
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
        Screen.CHATS -> UiPage.CHATS
        Screen.MENU, Screen.SETTINGS, Screen.LOG,
        Screen.NFC_LIST, Screen.GEOFENCE_LIST,
        Screen.REON_SCAN, Screen.VM_IMAGE,
        Screen.ALARM_LIST, Screen.SETTING_CHOICE,
        Screen.TOKEN_INPUT -> UiPage.MENU
        else -> UiPage.MAIN
    }

    private fun screenOf(page: UiPage): Screen = when (page) {
        UiPage.CHATS -> Screen.CHATS
        UiPage.MAIN -> Screen.MAIN
        UiPage.MENU -> Screen.MENU
    }

    /**
     * Page marker (0.18.4): a thin segmented bar instead of
     * dots, to save vertical height. Current page segment
     * is accent, others muted; unread badge is a small
     * blue dot after the bar (0.20.22, matching Web).
     */
    private fun refreshPageDots() {
        if (!::pageMarkerView.isInitialized) return
        val page = pageOf(screen)
        UiPage.values().forEachIndexed { i, p ->
            pageMarkerSegments[i].background = roundedBg(
                if (p == page) COLOR_ACCENT else COLOR_MUTED, 2f
            )
        }
        // One dot for both signals (0.20.21): a reply
        // arrived off-main, or some chat carries a
        // new-activity badge. Detail lives in the list.
        pageMarkerBadge.visibility =
            if ((unreadReplyBadge || chatBadges().isNotEmpty()) &&
                page != UiPage.MAIN
            ) View.VISIBLE else View.GONE
        pageMarkerView.visibility =
            if (screen == Screen.CHATS || screen == Screen.MAIN ||
                screen == Screen.MENU
            ) View.VISIBLE else View.GONE
    }

    private fun showScreen(
        next: Screen, refreshHistory: Boolean = true
    ) {
        val previous = screen
        // No dialog floats over the next screen (record
        // 83 #23): e.g. an edit dialog left up while PTT
        // or a flick moves screens. Same-screen calls
        // (rebuilds) keep it.
        if (previous != next) dismissAllDialogs()
        // Leaving MAIN cancels the演出 (#16): otherwise the
        // paused avatar video never completes and the 6 s
        // watchdog rotates the screen mid-camera/settings.
        if (next != Screen.MAIN && upsideActive) {
            cancelUpside("screen $next")
        }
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
        if (previous == Screen.REON_SCAN && next != Screen.REON_SCAN) {
            stopReonScan()
        }
        if (next == Screen.MAIN) unreadReplyBadge = false
        chatsView.visibility =
            if (next == Screen.CHATS) View.VISIBLE else View.GONE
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
        nfcListView.visibility =
            if (next == Screen.NFC_LIST) View.VISIBLE
            else View.GONE
        geofenceListView.visibility =
            if (next == Screen.GEOFENCE_LIST) View.VISIBLE
            else View.GONE
        alarmListView.visibility =
            if (next == Screen.ALARM_LIST) View.VISIBLE
            else View.GONE
        settingChoiceView.visibility =
            if (next == Screen.SETTING_CHOICE) View.VISIBLE
            else View.GONE
        tokenInputView.visibility =
            if (next == Screen.TOKEN_INPUT) View.VISIBLE
            else View.GONE
        reonScanView.visibility =
            if (next == Screen.REON_SCAN) View.VISIBLE
            else View.GONE
        vmImageView.visibility =
            if (next == Screen.VM_IMAGE) View.VISIBLE
            else View.GONE
        mediaViewerView.visibility =
            if (next == Screen.MEDIA_VIEWER) View.VISIBLE
            else View.GONE
        mapView.visibility =
            if (next == Screen.MAP) View.VISIBLE else View.GONE
        // Tiles fetch only while the map is open
        // (0.20.36, explicit-action rule, record 123).
        osmMapView.setActive(next == Screen.MAP)
        if (next != Screen.TOKEN_INPUT &&
            previous == Screen.TOKEN_INPUT
        ) {
            // Never leave a typed token sitting in the
            // field (or the keyboard up) after leaving.
            tokenInput.text.clear()
            hideKeyboard()
        }
        when (next) {
            Screen.HISTORY -> {
                rebuildHistory()
                // Refresh from GET /chat/history (0.13.2);
                // local history shows meanwhile / on failure.
                // Returning from the media viewer skips it so
                // the restored scroll position holds (98).
                if (refreshHistory) {
                    runtime?.refreshChatHistory("history open")
                }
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
                refreshNfcSummary()
                refreshReonSummary()
                refreshServiceSummary()
                if (runtime == null) {
                    tokenStateView.text =
                        ConnectionSettings.tokenSummary(
                            storedTokenLength()
                        )
                    wifiStateView.text = "未開始"
                }
            }
            Screen.LOG -> {
                logView.text = runtime?.logText() ?: logView.text
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
            Screen.CAMERA -> startCameraIfReady()
            Screen.CHATS -> rebuildChatList()
            Screen.MENU -> rebuildMenu()
            Screen.NFC_LIST -> rebuildNfcList()
            Screen.GEOFENCE_LIST -> rebuildGeofenceList()
            Screen.ALARM_LIST -> rebuildAlarmList()
            Screen.REON_SCAN -> {
                rebuildReonScan()
                if (resumed) startReonScan()
            }
            Screen.SETTING_CHOICE ->
                rebuildSettingChoice(scrollToSelected = true)
            Screen.TOKEN_INPUT -> {
                tokenInput.text.clear()
                refreshTokenNote()
                tokenInput.requestFocus()
            }
            // Fetch is kicked by the debug row / refresh /
            // picture tap, not by entering the screen.
            Screen.VM_IMAGE -> Unit
            // Opened by openMediaViewer, which sets up the
            // content before showing the screen (98).
            Screen.MEDIA_VIEWER -> Unit
            // Opened by openDisplayMap / openGeofenceMap,
            // which set up the content first (142).
            Screen.MAP -> Unit
            Screen.MAIN -> Unit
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
        // Newest at the bottom, like a chat — unless
        // returning from the media viewer, which restores
        // the position the chip was tapped at (98).
        val restoreY = historyRestoreScrollY
        historyRestoreScrollY = null
        historyScroll.post {
            if (restoreY != null) {
                historyScroll.scrollTo(0, restoreY)
            } else {
                historyScroll.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun chatBubble(text: String, time: String, mine: Boolean): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (mine) Gravity.END else Gravity.START
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val parsed = MediaRefs.parse(text)
        // Record 111: no chip for the user's own
        // voice-note audio; assistant audio keeps it.
        val visibleRefs =
            MediaRefs.visibleRefs(parsed.refs, mine)
        if (parsed.text.isEmpty() && visibleRefs.isEmpty()) {
            col.visibility = View.GONE
        }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                if (mine) COLOR_BUBBLE_MINE else COLOR_BUBBLE, 16f
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
            // Long-press copies the original text, tags
            // included (0.13.4; record 98 keeps the raw
            // form for copy while chips show the refs).
            isLongClickable = true
            setOnLongClickListener {
                copyText(text)
                true
            }
        }
        if (parsed.text.isNotEmpty()) {
            bubble.addView(TextView(this).apply {
                this.text = parsed.text
                textSize = 14f
                setTextColor(COLOR_TEXT)
            })
        }
        for (ref in visibleRefs) {
            bubble.addView(
                mediaChip(ref, Screen.HISTORY),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            )
        }
        col.addView(bubble)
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

    /**
     * Attachment chip (record 98): kind icon + label +
     * basename under the bubble text, shared by the main
     * bubbles and history. Tap opens the viewer (fetch on
     * tap only, never automatic); unsupported refs are
     * grey and inert.
     */
    private fun mediaChip(ref: MediaRef, from: Screen): View {
        // Record 102: log each distinct diagnostic once
        // so an unsupported chip is explainable from
        // logcat while the server's shapes settle.
        // Record 106: the line temporarily carries the
        // actual path (owner request), so this dedups
        // per path until that is removed.
        val diag = ref.diagnostic()
        if (mediaDiagLogged.add(diag)) {
            Log.i("AtomGadget", diag)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            setPadding(dp(10), dp(6), dp(12), dp(6))
            background = roundedBg(0x55000000, 12f)
            contentDescription = if (ref.tappable) {
                "${ref.kind.labelJa}を開く"
            } else {
                "未対応の添付"
            }
            if (ref.tappable) {
                isClickable = true
                isFocusable = true
                setOnClickListener { openMediaViewer(ref, from) }
            } else {
                alpha = 0.55f
            }
        }
        row.addView(iconView(mediaIconName(ref.kind), 20).apply {
            imageTintList = ColorStateList.valueOf(
                if (ref.tappable) COLOR_ACCENT else COLOR_MUTED
            )
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
        })
        row.addView(TextView(this).apply {
            text = if (ref.tappable) {
                "${ref.kind.labelJa} ${ref.basename}"
            } else if (ref.mime != null) {
                "未対応（${ref.mime}） ${ref.basename}"
            } else {
                "未対応 ${ref.basename}"
            }
            textSize = 13f
            setTextColor(COLOR_TEXT)
            maxLines = 1
            maxWidth = dp(180)
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(8) })
        return row
    }

    private fun mediaIconName(kind: MediaKind): String =
        when (kind) {
            MediaKind.IMAGE -> "ic_image"
            MediaKind.AUDIO -> "ic_music_note"
            MediaKind.VIDEO -> "ic_videocam"
            MediaKind.TEXT, MediaKind.MARKDOWN -> "ic_description"
            MediaKind.UNSUPPORTED -> "ic_description"
        }

    /** Rebuild a main-bubble chip column from parsed refs. */
    private fun fillChips(
        column: LinearLayout, refs: List<MediaRef>
    ) {
        column.removeAllViews()
        for (ref in refs) {
            column.addView(
                mediaChip(ref, Screen.MAIN),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            )
        }
        column.visibility =
            if (refs.isEmpty()) View.GONE else View.VISIBLE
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

    /** Material filled round button (0.19.0, record 88). */
    private fun filledCircleBg(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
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
        onRefresh: (() -> Unit)? = null,
        // Dynamic back target (0.18.9 list overlays return
        // to their opening page, known only at open time).
        onBack: (() -> Unit)? = null,
        // Caller-owned title view (0.18.10 selection list
        // retitles per setting); created here when null.
        titleView: TextView? = null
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
            setOnClickListener {
                if (onBack != null) onBack() else showScreen(backTo)
            }
        }, LinearLayout.LayoutParams(dp(48), dp(56)))
        bar.addView((titleView ?: TextView(this)).apply {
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
     * Pager-page title bar (0.20.20): like [headerBar] but
     * no back chevron — pages are reached by flick, and
     * system back returns to main.
     */
    private fun pageHeader(title: String): View =
        TextView(this).apply {
            text = title
            textSize = 18f
            includeFontPadding = false
            setTextColor(COLOR_TEXT)
            gravity = Gravity.CENTER_VERTICAL
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(16), 0, dp(16), 0)
            minimumHeight = dp(56)
        }

    /** Parts of a full-screen list overlay (0.18.9). */
    private class ListScreen(
        val view: View,
        val list: LinearLayout,
        val scroll: ScrollView,
        val titleView: TextView
    )

    /**
     * Full-screen list scaffold (0.18.9): header bar with
     * dynamic back + scrolling column of large rows.
     */
    private fun fullScreenListView(title: String): ListScreen {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        val titleView = TextView(this)
        col.addView(headerBar(
            title,
            onBack = { showScreen(listReturnScreen) },
            titleView = titleView
        ))
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }
        val scroll = ScrollView(this)
        scroll.addView(list)
        col.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        return ListScreen(col, list, scroll, titleView)
    }

    /** Pager page scaffold (0.20.20): title + scrolling rows. */
    private fun pageListView(title: String): ListScreen {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        val titleView = TextView(this)
        col.addView(pageHeader(title))
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }
        val scroll = ScrollView(this)
        scroll.addView(list)
        col.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        return ListScreen(col, list, scroll, titleView)
    }

    /**
     * One large list row (0.18.9): optional accent check
     * (current chat), title + muted subtitle, chevron.
     * Selected rows get a surface background so the
     * current place reads at a glance. Title wraps to two
     * lines instead of truncating early like the old
     * dialog items did.
     */
    private fun listRow(
        title: String,
        subtitle: String,
        selected: Boolean,
        // Greyed placeholder rows (menu Note / voice mode,
        // 0.20.20): muted, no chevron, not clickable.
        enabled: Boolean = true,
        // New-activity dot (0.20.21, chat list rows).
        badge: Boolean = false,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(FullScreenList.ROW_MIN_HEIGHT_DP)
            setPadding(dp(8), dp(10), dp(16), dp(10))
            if (selected) setBackgroundColor(COLOR_SURFACE)
            if (!enabled) alpha = 0.45f
            isClickable = enabled
            isFocusable = enabled
            contentDescription = when {
                selected -> "$title（現在地）"
                badge -> "$title（新着あり）"
                else -> title
            }
            if (enabled) setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply {
            text = if (selected) "✓" else ""
            textSize = 20f
            setTextColor(COLOR_ACCENT)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }, LinearLayout.LayoutParams(
            dp(FullScreenList.CHECK_WIDTH_DP),
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = FullScreenList.TITLE_SP
            setTextColor(COLOR_TEXT)
            if (selected) setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (subtitle.isNotEmpty()) {
            col.addView(TextView(this).apply {
                text = subtitle
                textSize = FullScreenList.SUBTITLE_SP
                setTextColor(
                    if (selected) COLOR_ACCENT else COLOR_MUTED
                )
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        row.addView(
            col,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        )
        if (badge) {
            // Point only, no count (0.20.21).
            row.addView(View(this).apply {
                background = filledCircleBg(COLOR_BADGE)
                contentDescription = "新着あり"
            }, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                leftMargin = dp(8)
            })
        }
        if (enabled) {
            row.addView(TextView(this).apply {
                text = "›"
                textSize = 22f
                setTextColor(COLOR_MUTED)
                includeFontPadding = false
            })
        }
        // Row + divider as one unit for the list column.
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        wrap.addView(row)
        wrap.addView(View(this).apply {
            setBackgroundColor(COLOR_DIVIDER)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
        ).apply {
            leftMargin = dp(8 + FullScreenList.CHECK_WIDTH_DP)
        })
        return wrap
    }

    /** Empty-state / guidance text inside a full-screen list. */
    private fun listEmptyText(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(COLOR_MUTED)
            setPadding(dp(20), dp(24), dp(20), dp(24))
            setLineSpacing(0f, 1.3f)
        }

    /** Short note above the rows of a full-screen list. */
    private fun listNoteText(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(COLOR_WARN)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setLineSpacing(0f, 1.3f)
        }

    /**
     * Material Symbols vector drawable by resource name
     * (0.18.5, res/drawable/ic_*.xml, Apache-2.0; see
     * 064-MATERIAL-ICONS.md). No R class is generated by the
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
            background = filledCircleBg(
                if (enabled) COLOR_BUTTON else COLOR_BUTTON_OFF
            )
            contentDescription = caption
            isEnabled = enabled
            if (enabled) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        // Icon about half the circle, like the old emoji.
        circle.addView(iconView(icon, sizeDp * 55 / 100).apply {
            imageTintList = ColorStateList.valueOf(
                if (enabled) Color.BLACK else COLOR_MUTED
            )
        })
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
        val chats = pageListView("チャット")
        chatsView = chats.view
        chatsList = chats.list
        chatsScroll = chats.scroll
        mainView = buildMainView()
        val menu = pageListView("メニュー")
        menuView = menu.view
        menuList = menu.list
        historyView = buildHistoryView()
        settingsView = buildSettingsView()
        logScreenView = buildLogView()
        cameraView = buildCameraView()
        val nfc = fullScreenListView("NFCタグ")
        nfcListView = nfc.view
        nfcList = nfc.list
        nfcListScroll = nfc.scroll
        val geofence = fullScreenListView("エリアリマインダー")
        geofenceListView = geofence.view
        geofenceList = geofence.list
        geofenceListScroll = geofence.scroll
        val alarm = fullScreenListView("アラーム")
        alarmListView = alarm.view
        alarmList = alarm.list
        alarmListScroll = alarm.scroll
        val choice = fullScreenListView(
            SettingChoiceKind.REPLY_FONT_SIZE.titleJa
        )
        settingChoiceView = choice.view
        settingChoiceTitle = choice.titleView
        settingChoiceList = choice.list
        settingChoiceScroll = choice.scroll
        val reon = fullScreenListView("REON Tag")
        reonScanView = reon.view
        reonScanList = reon.list
        reonScanScroll = reon.scroll
        val token = fullScreenListView("SDKトークン")
        tokenInputView = token.view
        tokenInputList = token.list
        buildTokenInputForm()
        vmImageView = buildVmImageView()
        mediaViewerView = buildMediaViewerView()
        mapView = buildMapView()
        root.addView(chatsView, matchParent())
        root.addView(mainView, matchParent())
        root.addView(menuView, matchParent())
        root.addView(historyView, matchParent())
        root.addView(settingsView, matchParent())
        root.addView(logScreenView, matchParent())
        root.addView(cameraView, matchParent())
        root.addView(nfcListView, matchParent())
        root.addView(geofenceListView, matchParent())
        root.addView(alarmListView, matchParent())
        root.addView(settingChoiceView, matchParent())
        root.addView(tokenInputView, matchParent())
        root.addView(reonScanView, matchParent())
        root.addView(vmImageView, matchParent())
        root.addView(mediaViewerView, matchParent())
        root.addView(mapView, matchParent())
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
            background = roundedBg(COLOR_BADGE, 4f)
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
        // Ringing overlay sits above the screensaver too.
        alarmRingingView = buildAlarmRingingView()
        alarmRingingView.visibility = View.GONE
        root.addView(alarmRingingView, matchParent())
        chatsView.visibility = View.GONE
        menuView.visibility = View.GONE
        historyView.visibility = View.GONE
        settingsView.visibility = View.GONE
        logScreenView.visibility = View.GONE
        cameraView.visibility = View.GONE
        nfcListView.visibility = View.GONE
        geofenceListView.visibility = View.GONE
        alarmListView.visibility = View.GONE
        settingChoiceView.visibility = View.GONE
        tokenInputView.visibility = View.GONE
        reonScanView.visibility = View.GONE
        vmImageView.visibility = View.GONE
        mediaViewerView.visibility = View.GONE
        mapView.visibility = View.GONE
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

    /**
     * Menu page rows (0.20.20, record 124): settings as
     * one item (overlay), Note / voice mode greyed until
     * those features land, area reminders and alarms
     * direct. Rebuilt on entry and when their summaries
     * change while showing.
     */
    private fun rebuildMenu() {
        if (!::menuList.isInitialized) return
        menuList.removeAllViews()
        val rows = MenuPageRows.build(
            Geofence.summary(geofenceEntries()),
            Alarm.summary(alarmEntries(), alarmTimeFormat())
        )
        for (row in rows) {
            menuList.addView(listRow(
                title = row.title,
                subtitle = row.subtitle,
                selected = false,
                enabled = row.enabled
            ) {
                when (row.kind) {
                    MenuPageRow.Kind.SETTINGS ->
                        showScreen(Screen.SETTINGS)
                    MenuPageRow.Kind.GEOFENCE -> showGeofenceList()
                    MenuPageRow.Kind.MAP -> openCurrentLocationMap()
                    MenuPageRow.Kind.ALARM -> showAlarmList()
                    MenuPageRow.Kind.NOTE,
                    MenuPageRow.Kind.VOICE_MODE -> Unit
                }
            })
        }
    }

    private fun buildMainView(): View {
        val frame = FrameLayout(this)
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Avatar glides center<->top (0.19.0).
            layoutTransition = android.animation.LayoutTransition()
        }
        mainColumn = main
        // Top spacer centers the avatar while idle; it
        // collapses when bubbles / active states show.
        topSpacer = View(this)
        main.addView(topSpacer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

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

        // Bubbles (0.19.0, record 88): user transcript and
        // reply as separate history-colored bubbles in one
        // flick-scrollable area; long-press copies.
        userView = TextView(this).apply { setTextColor(COLOR_TEXT) }
        replyView = TextView(this).apply {
            text = ReplyBubble.PLACEHOLDER
            setTextColor(COLOR_TEXT)
        }
        userChips = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        replyChips = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        fun bubbleOf(
            view: TextView, chips: LinearLayout,
            color: Int, desc: String
        ) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(color, 18f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            contentDescription = desc
            addView(view)
            addView(chips)
        }
        userBubble = bubbleOf(
            userView, userChips, COLOR_BUBBLE_MINE,
            "認識テキスト（長押しでコピー）")
        replyBubble = bubbleOf(
            replyView, replyChips, COLOR_BUBBLE,
            "返信（長押しでコピー）")
        val bubbleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(MainLayout.REPLY_SIDE_MARGIN_DP), dp(6),
                dp(MainLayout.REPLY_SIDE_MARGIN_DP),
                dp(MainLayout.REPLY_BOTTOM_PADDING_DP))
            addView(userBubble, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) })
            addView(replyBubble, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        bubbleScroll = ScrollView(this).apply {
            visibility = View.GONE
            addView(bubbleColumn)
        }
        var downX = 0f; var downY = 0f; var downAt = 0L
        bubbleScroll.setOnTouchListener { _, ev ->
            // Any touch/scroll counts as interaction for
            // the auto-hide timer.
            bubbleLastActivityMs = SystemClock.uptimeMillis()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    downAt = SystemClock.uptimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    if (downAt != 0L) {
                        val moved = kotlin.math.hypot(
                            ev.rawX - downX, ev.rawY - downY)
                        val heldMs =
                            SystemClock.uptimeMillis() - downAt
                        if (moved < dp(12) && heldMs >= 500) {
                            // Copy the bubble under the finger
                            // (approx: upper half = user when
                            // both show); empty no-ops.
                            val userShown =
                                userBubble.visibility == View.VISIBLE
                            val replyShown =
                                replyBubble.visibility == View.VISIBLE
                            val yInScroll = ev.y + bubbleScroll.scrollY
                            copyText(when {
                                userShown && replyShown &&
                                    yInScroll < userBubble.bottom ->
                                    mainUserOriginal
                                replyShown -> mainReplyOriginal
                                userShown -> mainUserOriginal
                                else -> ""
                            })
                        }
                    }
                    downAt = 0L
                }
                MotionEvent.ACTION_CANCEL -> downAt = 0L
            }
            false
        }
        main.addView(bubbleScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        bottomSpacer = View(this)
        main.addView(bottomSpacer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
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
        val (cameraBtn, cameraCircle) = roundButton(
            "ic_photo_camera", "カメラ", true, 72
        ) { openCameraScreen() }
        cameraButtonCol = cameraBtn
        cameraButtonCircle = cameraCircle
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

        // Pin armed for the next voice memo (0.20.40,
        // record 146): orange pin, top-right; tap to
        // cancel the arm.
        pinAttachIconView = ImageView(this).apply {
            setIcon(this, "ic_location_on")
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = circleBg(
                Color.rgb(0xF5, 0x7C, 0x00), filled = true
            )
            contentDescription =
                "次の音声に位置添付中（タップで取消）"
            visibility = View.GONE
            isClickable = true
            setOnClickListener {
                runtime?.cancelPinAttach()
                Toast.makeText(
                    this@MainActivity,
                    "位置の添付を取り消しました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        frame.addView(
            pinAttachIconView,
            FrameLayout.LayoutParams(dp(32), dp(32),
                Gravity.TOP or Gravity.END).apply {
                rightMargin = dp(8); topMargin = dp(8)
            }
        )

        // Selected-chat name at the top while idle
        // (0.20.21, stage 2; setting, default OFF).
        // Overlay so the centered avatar never shifts;
        // side margins keep it clear of the headset icon.
        chatNameHeaderView = TextView(this).apply {
            textSize = 14f
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
            isClickable = false
        }
        frame.addView(
            chatNameHeaderView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(10)
                leftMargin = dp(48)
                rightMargin = dp(48)
            }
        )
        return frame
    }

    private fun bubbleTimeoutSec(): Int = BubbleTimeout.normalize(
        uiPrefs().getInt(
            "bubble_timeout_sec", BubbleTimeout.DEFAULT_SEC))

    private fun screensaverDelaySec(): Int =
        ScreensaverDelay.normalize(
            uiPrefs().getInt(
                "screensaver_delay_sec",
                ScreensaverDelay.DEFAULT_SEC))

    private fun chatNameHeaderEnabled(): Boolean =
        uiPrefs().getBoolean("chat_name_header", false)

    private fun badgeAlertMode(): String =
        BadgeAlertMode.normalize(
            uiPrefs().getString("badge_alert_mode", null))

    private fun refreshChatNameHeaderSetting() {
        if (::chatNameHeaderSettingView.isInitialized) {
            chatNameHeaderSettingView.text =
                if (chatNameHeaderEnabled()) "ON" else "OFF"
        }
    }

    private fun silentModeBehavior(): String =
        AudioPolicy.normalizeBehavior(
            uiPrefs().getString(
                "silent_mode_behavior", null))

    private fun btEarphoneMicEnabled(): Boolean =
        uiPrefs().getBoolean("bt_earphone_mic", true)

    private fun refreshSilentModeSummary() {
        if (::silentModeView.isInitialized) {
            silentModeView.text =
                AudioPolicy.behaviorLabelJa(
                    silentModeBehavior())
        }
    }

    private fun refreshBtEarphoneMicSummary() {
        if (::btEarphoneMicView.isInitialized) {
            btEarphoneMicView.text =
                if (btEarphoneMicEnabled()) "ON" else "OFF"
        }
    }

    private fun refreshBadgeAlertSummary() {
        if (::badgeAlertView.isInitialized) {
            badgeAlertView.text =
                BadgeAlertMode.labelJa(badgeAlertMode())
        }
    }

    /** Idle-only selected-chat name header (0.20.21). */
    private fun refreshChatNameHeader() {
        if (!::chatNameHeaderView.isInitialized) return
        val show = ChatNameHeader.shouldShow(
            chatNameHeaderEnabled(), runtimeAvatarState,
            bubblesShowing, pairingConfirm
        )
        if (show) {
            val id = sideChatId()
            chatNameHeaderView.text =
                if (id.isEmpty()) "メイン"
                else SideChatList.labelFor(sideChatEntries(), id)
        }
        chatNameHeaderView.visibility =
            if (show) View.VISIBLE else View.GONE
    }

    private fun refreshScreensaverDelaySummary() {
        if (::screensaverDelayView.isInitialized) {
            screensaverDelayView.text =
                ScreensaverDelay.labelJa(screensaverDelaySec())
        }
    }

    private fun refreshBubbleTimeoutSummary() {
        if (::bubbleTimeoutView.isInitialized) {
            bubbleTimeoutView.text =
                BubbleTimeout.labelJa(bubbleTimeoutSec())
        }
    }

    /**
     * Show/hide transcript+reply bubbles (0.19.0). Since
     * record 98 the views show the parsed text and the
     * attachment chips below it; the originals (tags
     * included) are kept for copy and partial updates, so
     * a photo-only user row shows a chip-only bubble.
     */
    private fun showBubbles(
        userText: String, replyText: String,
        scrollToBottom: Boolean = true
    ) {
        if (!::bubbleScroll.isInitialized) return
        mainUserOriginal = userText
        mainReplyOriginal = replyText
        val userParsed = MediaRefs.parse(userText)
        val replyParsed = MediaRefs.parse(replyText)
        userView.text = userParsed.text
        replyView.text = replyParsed.text
        userView.visibility =
            if (userParsed.text.isEmpty()) View.GONE
            else View.VISIBLE
        replyView.visibility =
            if (replyParsed.text.isEmpty()) View.GONE
            else View.VISIBLE
        // Record 111: hide the user's own voice-note
        // audio chip; reply audio chips stay.
        val userRefs =
            MediaRefs.visibleRefs(userParsed.refs, true)
        val replyRefs =
            MediaRefs.visibleRefs(replyParsed.refs, false)
        fillChips(userChips, userRefs)
        fillChips(replyChips, replyRefs)
        val userShowing = userParsed.text.isNotEmpty() ||
            userRefs.isNotEmpty()
        val replyShowing = replyParsed.text.isNotEmpty() ||
            replyRefs.isNotEmpty()
        userBubble.visibility =
            if (userShowing) View.VISIBLE else View.GONE
        replyBubble.visibility =
            if (replyShowing) View.VISIBLE else View.GONE
        bubblesShowing = userShowing || replyShowing
        if (bubblesShowing) {
            bubbleLastActivityMs = SystemClock.uptimeMillis()
        }
        updateMainLayoutMode()
        if (bubblesShowing && scrollToBottom) {
            bubbleScroll.post {
                bubbleScroll.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    /** Centered idle vs avatar-top layout (0.19.0). */
    private fun updateMainLayoutMode() {
        refreshChatNameHeader()
        if (!::topSpacer.isInitialized) return
        val centered = MainScreenMode.centered(
            runtimeAvatarState, bubblesShowing, pairingConfirm)
        if (mainCentered == centered) return
        mainCentered = centered
        topSpacer.visibility =
            if (centered) View.VISIBLE else View.GONE
        bottomSpacer.visibility =
            if (centered) View.VISIBLE else View.GONE
        bubbleScroll.visibility =
            if (centered) View.GONE else View.VISIBLE
        // Camera large only while centered; same size as
        // the others otherwise, freeing bubble area.
        val camDp = if (MainScreenMode.cameraLarge(centered)) 72 else 52
        cameraButtonCircle.layoutParams =
            LinearLayout.LayoutParams(dp(camDp), dp(camDp))
        (cameraButtonCircle.getChildAt(0) as? ImageView)
            ?.layoutParams = FrameLayout.LayoutParams(
                dp(camDp * 55 / 100), dp(camDp * 55 / 100),
                Gravity.CENTER)
        Log.i("AtomGadget",
            "ui: main layout centered=$centered " +
                "bubbles=$bubblesShowing")
    }

    private fun applyReplyFontSize() {
        if (!::replyBubble.isInitialized) return
        val size = replyFontSize()
        replyView.textSize = size.textSp
        if (::userView.isInitialized) userView.textSize = size.textSp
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
                ) {
                    applyCameraPreviewTransform()
                }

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

    /**
     * Token entry form (0.18.11) inside the full-screen
     * list scaffold: guidance note (length only), masked
     * field, and a large save row like the list rows.
     */
    private fun buildTokenInputForm() {
        tokenNoteView = listEmptyText("")
        tokenInputList.addView(tokenNoteView)
        tokenInput = EditText(this).apply {
            hint = "SDK token (mgst_...)"
            textSize = 15f
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_SURFACE, 10f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            // Paste-friendly single line; no suggestions
            // for a credential.
            maxLines = 1
        }
        tokenInputList.addView(
            tokenInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(16); rightMargin = dp(16)
                bottomMargin = dp(8)
            }
        )
        tokenInputList.addView(listRow(
            title = "保存する",
            subtitle = "入力したトークンを保存して設定に戻る",
            selected = false
        ) {
            saveSdkTokenFromInput()
        })
        refreshTokenNote()
    }

    private fun buildSettingsView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        col.addView(headerBar("設定", Screen.MENU))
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
        // Connection rows align with the rest (0.18.11):
        // title + summary + chevron, detail on tap. Token
        // opens the full-screen entry form; service and
        // Wi-Fi open the selection list.
        tokenStateView = settingRow(
            list, "SDKトークン",
            ConnectionSettings.tokenSummary(storedTokenLength())
        ) {
            showTokenInput()
        }
        serviceStateView = settingRow(
            list, "サービス",
            ConnectionSettings.serviceSummary(runtime != null)
        ) {
            showSettingChoice(SettingChoiceKind.SERVICE)
        }
        wifiStateView = settingRow(list, "Wi-Fiセッション", "未開始") {
            showSettingChoice(SettingChoiceKind.WIFI_SESSION)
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
        // Selection rows (0.18.10): tap opens a full-screen
        // choice list with a check, instead of cycling.
        replyFontSizeView = settingRow(
            list, "返信文字サイズ", replyFontSize().labelJa
        ) {
            showSettingChoice(SettingChoiceKind.REPLY_FONT_SIZE)
        }
        bubbleTimeoutView = settingRow(
            list, "フキダシ表示時間",
            BubbleTimeout.labelJa(bubbleTimeoutSec())
        ) {
            showSettingChoice(SettingChoiceKind.BUBBLE_TIMEOUT)
        }
        screensaverDelayView = settingRow(
            list, "スクリーンセーバー開始まで",
            ScreensaverDelay.labelJa(screensaverDelaySec())
        ) {
            showSettingChoice(SettingChoiceKind.SCREENSAVER_DELAY)
        }
        // Idle chat-name header (0.20.21, default OFF)
        // and badge alert mode (vibrate/sound real
        // since 0.20.23).
        chatNameHeaderSettingView = settingRow(
            list, "待機中のチャット名表示",
            if (chatNameHeaderEnabled()) "ON" else "OFF"
        ) {
            showSettingChoice(SettingChoiceKind.CHAT_NAME_HEADER)
        }
        badgeAlertView = settingRow(
            list, "バッジ通知",
            BadgeAlertMode.labelJa(badgeAlertMode())
        ) {
            showSettingChoice(SettingChoiceKind.BADGE_ALERT)
        }
        // Silent-mode behaviour + BT earphone mic
        // (0.20.23, record 126).
        silentModeView = settingRow(
            list, "マナーモード時の音",
            AudioPolicy.behaviorLabelJa(
                silentModeBehavior())
        ) {
            showSettingChoice(SettingChoiceKind.SILENT_MODE)
        }
        btEarphoneMicView = settingRow(
            list, "BTイヤホンマイク",
            if (btEarphoneMicEnabled()) "ON" else "OFF"
        ) {
            showSettingChoice(
                SettingChoiceKind.BT_EARPHONE_MIC)
        }
        ttsStateView = settingRow(list, "読み上げ（TTS）", "ON") {
            showSettingChoice(SettingChoiceKind.TTS_ENABLED)
        }
        speakAllStateView = settingRow(list, "全返信を読み上げ", "OFF") {
            showSettingChoice(SettingChoiceKind.SPEAK_ALL)
        }
        ttsEngineView = settingRow(
            list, "読み上げエンジン", SanottsPrefs.labelFor(ttsEngine())
        ) {
            showSettingChoice(SettingChoiceKind.TTS_ENGINE)
        }
        // System TTS tuning (0.17.1): voice/pitch/rate from
        // the selection list; each tap there speaks a short
        // sample (system engine) and stays open to compare.
        ttsVoiceView = settingRow(list, "システム声", "既定") {
            showSettingChoice(SettingChoiceKind.TTS_VOICE)
        }
        ttsPitchView = settingRow(list, "声の高さ", "1.00×") {
            showSettingChoice(SettingChoiceKind.TTS_PITCH)
        }
        ttsRateView = settingRow(list, "読み上げ速度", "1.00×") {
            showSettingChoice(SettingChoiceKind.TTS_RATE)
        }
        // Manual TTS maintenance (0.20.18, record 121):
        // reconnect / voice-list refetch behind the same
        // full-screen list, so a scroll mis-tap cannot
        // fire it directly.
        ttsMaintenanceView = settingRow(
            list, "TTS再接続・音声リスト", "未接続"
        ) {
            showSettingChoice(SettingChoiceKind.TTS_MAINTENANCE)
        }
        // Choice list, not a tap-toggle (0.18.25,
        // record 87): scroll mis-taps flipped it OFF
        // unnoticed (record 86).
        upsideSettingSummary = settingRow(
            list, "逆さ演出", ""
        ) {
            showSettingChoice(SettingChoiceKind.UPSIDE_ENABLED)
        }
        refreshUpsideSummaries()
        // BT remote-shutter standby wake lock (0.20.13,
        // record 116): choice list like the rest.
        btShutterStateView = settingRow(
            list, "リモコンシャッター待機", ""
        ) {
            showSettingChoice(SettingChoiceKind.BT_SHUTTER_WAKE)
        }
        refreshBtShutterSummary()
        btEarphoneSwapView = settingRow(
            list, "イヤホンボタン左右", ""
        ) {
            showSettingChoice(SettingChoiceKind.BT_EARPHONE_SWAP)
        }
        refreshBtEarphoneSwapSummary()
        settingRow(list, "音声クレジット", "sanoTTS-jp（つくよみちゃん）")

        list.addView(sectionHeader("NFCタグ"))
        nfcStateView = settingRow(list, "登録タグ", "") {
            showNfcTagList()
        }
        refreshNfcSummary()

        // Area reminders / alarms moved to the menu page
        // (0.20.20); the settings duplicates are deleted
        // (2026-12-25 owner decision).

        list.addView(sectionHeader("REON Tag"))
        // Choice list, not a tap-toggle (0.18.25,
        // record 87), same as the upside-down setting.
        reonStateView = settingRow(
            list, "温湿度の監視", "監視OFF・未受信"
        ) {
            showSettingChoice(SettingChoiceKind.REON_MONITORING)
        }
        refreshReonSummary()
        settingRow(
            list, "BLEスキャン（診断）",
            "TAGの広告を受信して温湿度・照度rawと復号hexを表示"
        ) {
            listReturnScreen = Screen.SETTINGS
            showScreen(Screen.REON_SCAN)
        }

        list.addView(sectionHeader("デバッグ"))
        statusView = settingRow(list, "状態", "starting")
        pttStateView = settingRow(list, "PTT最終受信", "")
        headsetConnView = settingRow(list, "イヤホン接続", "未接続")
        headsetStateView = settingRow(
            list, "イヤホンボタン最終イベント", "イヤホンボタン: 未受信"
        )
        // AEC availability probe (0.20.17, record 120).
        settingRow(
            list, "エコーキャンセル可用性",
            runtime?.let {
                AecProbe.availabilitySummary(it.aecAvailability())
            } ?: "未取得"
        )
        // Audio in/out state (0.20.23, record 126):
        // ringer, wired, BT A2DP/SCO at a glance for
        // routing checks with the earphones on.
        settingRow(
            list, "音声入出力",
            runtime?.audioRouteSummary() ?: "未取得"
        )
        upsideSummary = settingRow(
            list, "逆さ演出（手動）", "現在 portrait・タップで再生→回転"
        ) {
            startUpside(manual = true)
        }
        refreshUpsideSummaries()
        settingRow(
            list, "VM画像取得（スパイク）",
            "GET /fs/raw で既知の小さいJPEGを取得して全画面表示"
        ) {
            listReturnScreen = Screen.SETTINGS
            showScreen(Screen.VM_IMAGE)
            startVmImageSpike()
        }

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

    /**
     * VM image fetch spike (record 97): full-screen image
     * plus a status line with the fetch diagnostics
     * (status / bytes / chunks / elapsed), so one tap on
     * the device settles whether /fs/raw works with this
     * gadget's credentials. Tap the picture to refetch.
     */
    private fun buildVmImageView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        col.addView(headerBar(
            "VM画像取得（スパイク）", Screen.SETTINGS,
            onRefresh = { startVmImageSpike() }
        ))
        vmImagePicture = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            isClickable = true
            contentDescription = "取得した画像（タップで再取得）"
            setOnClickListener { startVmImageSpike() }
        }
        col.addView(
            vmImagePicture,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        vmImageStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(dp(12), dp(8), dp(12), dp(12))
            text = "未取得"
        }
        col.addView(vmImageStatus)
        return col
    }

    private fun startVmImageSpike() {
        if (vmImageFetching) return
        val rt = runtime
        if (rt == null) {
            vmImageStatus.text = "サービス未開始"
            return
        }
        vmImageFetching = true
        vmImageStatus.text = "取得中… ${VmFileFetch.SPIKE_PATH}"
        rt.fetchVmFileAsync(VmFileFetch.SPIKE_PATH) { result ->
            runOnUiThread {
                vmImageFetching = false
                if (result == null) {
                    vmImageStatus.text =
                        "取得失敗（ログの vm file 行を確認）"
                    return@runOnUiThread
                }
                val bitmap = BitmapFactory.decodeByteArray(
                    result.bytes, 0, result.bytes.size
                )
                if (bitmap == null) {
                    vmImageStatus.text =
                        "デコード失敗 status=${result.status} " +
                            "bytes=${result.bytes.size} " +
                            "type=${result.contentType}"
                    return@runOnUiThread
                }
                vmImagePicture.setImageBitmap(bitmap)
                vmImageStatus.text =
                    "OK status=${result.status} " +
                        "bytes=${result.bytes.size} " +
                        "total=${result.totalBytes} " +
                        "chunks=${result.chunks} " +
                        "type=${result.contentType} " +
                        "${bitmap.width}x${bitmap.height} " +
                        "${result.elapsedMs}ms"
            }
        }
    }

    /**
     * Media viewer (record 98): one full-screen screen for
     * image / audio / video / text / markdown, opened by
     * tapping an attachment chip. Fetch happens on tap
     * only, streams into the private cache
     * (cacheDir/media, LRU ~64 MiB, kept across chat
     * switches), and audio/video start playing as soon as
     * they are ready (owner decision). Back returns to
     * the opening screen (history scroll restored);
     * recording start and alarm ringing stop playback.
     * Logs kind/status/bytes only, never paths or names.
     */
    private fun buildMediaViewerView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        mediaTitleView = TextView(this)
        col.addView(headerBar(
            "", onBack = { closeMediaViewer() },
            titleView = mediaTitleView
        ))
        mediaStatusView = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_MUTED)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(dp(16), 0, dp(16), dp(6))
        }
        col.addView(mediaStatusView)
        val content = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        mediaImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            isClickable = true
            contentDescription = "画像（タップで戻る）"
            setOnClickListener { closeMediaViewer() }
        }
        content.addView(mediaImageView, matchParent())
        mediaVideoView = TextureView(this).apply {
            visibility = View.GONE
            surfaceTextureListener =
                object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture,
                        width: Int, height: Int
                    ) {
                        mediaVideoSurface = Surface(surface)
                        if (screen == Screen.MEDIA_VIEWER &&
                            mediaRef?.kind == MediaKind.VIDEO
                        ) {
                            try {
                                mediaPlayer?.setSurface(
                                    mediaVideoSurface
                                )
                            } catch (e: Exception) { /* ignore */ }
                        }
                        applyMediaVideoTransform()
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surface: SurfaceTexture,
                        width: Int, height: Int
                    ) = applyMediaVideoTransform()

                    override fun onSurfaceTextureDestroyed(
                        surface: SurfaceTexture
                    ): Boolean {
                        mediaVideoSurface = null
                        try {
                            mediaPlayer?.setSurface(null)
                        } catch (e: Exception) { /* ignore */ }
                        return true
                    }

                    override fun onSurfaceTextureUpdated(
                        surface: SurfaceTexture
                    ) = Unit
                }
        }
        content.addView(mediaVideoView, matchParent())
        mediaAudioIcon = ImageView(this).apply {
            setIcon(this, "ic_music_note")
            imageTintList = ColorStateList.valueOf(COLOR_ACCENT)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            contentDescription = "音声"
        }
        content.addView(
            mediaAudioIcon,
            FrameLayout.LayoutParams(dp(110), dp(110), Gravity.CENTER)
        )
        mediaTextColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(16))
        }
        mediaTextScroll = ScrollView(this).apply {
            visibility = View.GONE
            addView(mediaTextColumn)
        }
        content.addView(mediaTextScroll, matchParent())
        col.addView(
            content,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        // Playback controls (audio/video share them).
        mediaControlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            visibility = View.GONE
        }
        mediaPlayButton = FrameLayout(this).apply {
            background = filledCircleBg(COLOR_BUTTON)
            isClickable = true
            isFocusable = true
            contentDescription = "再生／一時停止"
            setOnClickListener { toggleMediaPlay() }
        }
        mediaPlayIcon = iconView("ic_pause", 30).apply {
            imageTintList = ColorStateList.valueOf(Color.BLACK)
        }
        mediaPlayButton.addView(mediaPlayIcon)
        mediaControlsRow.addView(
            mediaPlayButton,
            LinearLayout.LayoutParams(dp(56), dp(56))
        )
        mediaSeekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        bar: SeekBar, progress: Int,
                        fromUser: Boolean
                    ) {
                        if (fromUser) {
                            mediaTimeView.text =
                                "${MediaFormat.timeMs(
                                    progress.toLong()
                                )} / ${MediaFormat.timeMs(
                                    bar.max.toLong()
                                )}"
                        }
                    }

                    override fun onStartTrackingTouch(bar: SeekBar) {
                        mediaScrubbing = true
                    }

                    override fun onStopTrackingTouch(bar: SeekBar) {
                        mediaScrubbing = false
                        try {
                            mediaPlayer?.seekTo(bar.progress)
                        } catch (e: Exception) { /* ignore */ }
                        updateMediaControls()
                    }
                }
            )
        }
        mediaControlsRow.addView(
            mediaSeekBar,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(10) }
        )
        mediaTimeView = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_MUTED)
            text = "0:00 / 0:00"
        }
        mediaControlsRow.addView(
            mediaTimeView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
        )
        col.addView(mediaControlsRow)
        // Error actions: retry the fetch, or go back.
        mediaErrorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(12))
            visibility = View.GONE
        }
        mediaErrorRow.addView(darkButton("再試行") {
            mediaRef?.let { startMediaFetch(it) }
        })
        mediaErrorRow.addView(
            darkButton("戻る") { closeMediaViewer() },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(12) }
        )
        col.addView(mediaErrorRow)
        return col
    }

    /** Chip tap: open the viewer and fetch (record 98). */
    private fun openMediaViewer(ref: MediaRef, from: Screen) {
        mediaRef = ref
        mediaReturnScreen = from
        if (from == Screen.HISTORY &&
            ::historyScroll.isInitialized
        ) {
            historyRestoreScrollY = historyScroll.scrollY
        }
        stopMediaPlayer()
        mediaTitleView.text = ref.kind.labelJa
        mediaStatusView.text = ref.basename
        hideMediaContent()
        mediaErrorRow.visibility = View.GONE
        mediaControlsRow.visibility = View.GONE
        Log.i("AtomGadget", "media: open " +
            ref.diagnostic().removePrefix("media: ref "))
        showScreen(Screen.MEDIA_VIEWER)
        startMediaFetch(ref)
    }

    /**
     * Leave the viewer: cancel any fetch (generation),
     * stop playback, return to the opening screen (or
     * main when recording took over). The bubble
     * auto-hide timer restarts from here.
     */
    private fun closeMediaViewer(toMain: Boolean = false) {
        mediaGeneration++
        stopMediaPlayer()
        bubbleLastActivityMs = SystemClock.uptimeMillis()
        if (toMain || mediaReturnScreen == Screen.MAIN) {
            showScreen(Screen.MAIN)
        } else {
            showScreen(
                mediaReturnScreen, refreshHistory = false
            )
        }
    }

    private fun hideMediaContent() {
        mediaImageView.visibility = View.GONE
        mediaVideoView.visibility = View.GONE
        mediaAudioIcon.visibility = View.GONE
        mediaTextScroll.visibility = View.GONE
    }

    private fun mediaCacheDir(): File =
        File(cacheDir, "media").apply { mkdirs() }

    private fun mediaCacheFile(ref: MediaRef): File =
        File(mediaCacheDir(), VmFileFetch.cacheFileName(ref.path))

    /** LRU-prune the media cache to ~64 MiB (record 98). */
    private fun pruneMediaCache(keepName: String) {
        try {
            val files = mediaCacheDir().listFiles() ?: return
            // Stale temp files from cancelled fetches go too.
            for (file in files) {
                if (file.name.endsWith(".tmp")) file.delete()
            }
            val entries = files
                .filter { it.isFile && !it.name.endsWith(".tmp") }
                .map {
                    MediaCachePolicy.Entry(
                        it.name, it.length(), it.lastModified()
                    )
                }
            val evict = MediaCachePolicy.selectEvictions(
                entries, keepName = keepName
            )
            for (name in evict) {
                File(mediaCacheDir(), name).delete()
            }
            if (evict.isNotEmpty()) {
                Log.i(
                    "AtomGadget",
                    "media: cache pruned evicted=${evict.size}"
                )
            }
        } catch (e: Exception) {
            Log.w("AtomGadget", "media: cache prune failed "
                + "(${e.javaClass.simpleName})")
        }
    }

    /**
     * Cache hit shows at once; otherwise stream to a temp
     * file and rename on success, so a partial download
     * is never mistaken for the whole file.
     */
    private fun startMediaFetch(ref: MediaRef) {
        val generation = ++mediaGeneration
        stopMediaPlayer()
        hideMediaContent()
        mediaErrorRow.visibility = View.GONE
        mediaControlsRow.visibility = View.GONE
        val cached = mediaCacheFile(ref)
        val cacheUsable = cached.isFile &&
            (cached.length() > 0 ||
                ref.kind == MediaKind.TEXT ||
                ref.kind == MediaKind.MARKDOWN)
        if (cacheUsable) {
            cached.setLastModified(System.currentTimeMillis())
            Log.i(
                "AtomGadget",
                "media: cache hit kind=${ref.kind} " +
                    "bytes=${cached.length()}"
            )
            showMediaFile(ref, cached, generation)
            return
        }
        val rt = runtime
        if (rt == null) {
            mediaError("サービスが開始していません")
            return
        }
        mediaStatusView.text = "取得中… ${ref.basename}"
        val temp = File(
            mediaCacheDir(),
            VmFileFetch.cacheFileName(ref.path) +
                "." + generation + ".tmp"
        )
        temp.delete()
        rt.fetchMediaAsync(
            ref.kind, ref.path, temp,
            isCancelled = { generation != mediaGeneration },
            onProgress = { done, total ->
                runOnUiThread {
                    if (generation == mediaGeneration &&
                        screen == Screen.MEDIA_VIEWER
                    ) {
                        mediaStatusView.text =
                            if (total != null && total > 0) {
                                "取得中… ${MediaFormat.bytes(done)}" +
                                    " / ${MediaFormat.bytes(total)}"
                            } else {
                                "取得中… ${MediaFormat.bytes(done)}"
                            }
                    }
                }
            },
            onDone = { outcome ->
                if (generation != mediaGeneration) {
                    temp.delete()
                } else if (outcome.status == VmFetchStatus.OK) {
                    cached.delete()
                    val renamed = temp.renameTo(cached)
                    if (renamed) {
                        pruneMediaCache(cached.name)
                    }
                    runOnUiThread {
                        if (generation == mediaGeneration &&
                            screen == Screen.MEDIA_VIEWER
                        ) {
                            if (renamed) {
                                showMediaFile(
                                    ref, cached, generation
                                )
                            } else {
                                mediaError(
                                    "キャッシュへの保存に失敗しました"
                                )
                            }
                        }
                    }
                } else {
                    temp.delete()
                    runOnUiThread {
                        if (generation == mediaGeneration &&
                            screen == Screen.MEDIA_VIEWER &&
                            outcome.status !=
                                VmFetchStatus.CANCELLED
                        ) {
                            mediaError(mediaErrorText(ref, outcome))
                        }
                    }
                }
            }
        )
    }

    private fun mediaErrorText(
        ref: MediaRef, outcome: VmFetchOutcome
    ): String = when (outcome.status) {
        VmFetchStatus.OFFLINE ->
            "未接続のため取得できません"
        VmFetchStatus.HTTP_ERROR ->
            if (outcome.httpStatus == 404) {
                "ファイルが見つかりません（404）"
            } else {
                "取得に失敗しました（HTTP ${outcome.httpStatus}）"
            }
        VmFetchStatus.TOO_LARGE ->
            "上限（${MediaFormat.bytes(
                VmFileFetch.maxBytes(ref.kind)
            )}）を超えています"
        VmFetchStatus.TIMEOUT -> "取得がタイムアウトしました"
        VmFetchStatus.TYPE_MISMATCH ->
            "形式が一致しないため開けません"
        VmFetchStatus.REFUSED -> "この添付は開けません"
        else -> "取得に失敗しました"
    }

    /** Error state in the viewer: message + retry/back. */
    private fun mediaError(message: String) {
        stopMediaPlayer()
        hideMediaContent()
        mediaControlsRow.visibility = View.GONE
        mediaStatusView.text = message
        mediaErrorRow.visibility = View.VISIBLE
        Log.i("AtomGadget", "media: error shown")
    }

    /** A fetched/cached file is ready: render by kind. */
    private fun showMediaFile(
        ref: MediaRef, file: File, generation: Int
    ) {
        mediaStatusView.text = ref.basename
        mediaErrorRow.visibility = View.GONE
        when (ref.kind) {
            MediaKind.IMAGE -> showMediaImage(ref, file)
            MediaKind.TEXT, MediaKind.MARKDOWN ->
                showMediaText(ref, file)
            MediaKind.AUDIO, MediaKind.VIDEO ->
                startMediaPlayer(ref, file, generation)
            MediaKind.UNSUPPORTED ->
                mediaError("この添付は開けません")
        }
    }

    /**
     * Image: bounds first, downsample to at most
     * 720x1296 (about 2-3x the panel), EXIF orientation
     * applied, FIT_CENTER. GIF shows its first frame.
     * Tap or back closes.
     */
    private fun showMediaImage(ref: MediaRef, file: File) {
        val bitmap = try {
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val options = BitmapFactory.Options().apply {
                inSampleSize = ImageSample.sampleSize(
                    bounds.outWidth, bounds.outHeight, 720, 1296
                )
            }
            val decoded = BitmapFactory.decodeFile(
                file.absolutePath, options
            )
            if (decoded == null) {
                null
            } else {
                applyExifOrientation(file, decoded)
            }
        } catch (e: Exception) {
            Log.w("AtomGadget", "media: image decode failed "
                + "(${e.javaClass.simpleName})")
            null
        }
        if (bitmap == null) {
            // Corrupt cache entry: drop it so retry refetches.
            file.delete()
            mediaError("画像を表示できませんでした")
            return
        }
        hideMediaContent()
        mediaImageView.setImageBitmap(bitmap)
        mediaImageView.visibility = View.VISIBLE
        Log.i(
            "AtomGadget",
            "media: image shown ${bitmap.width}x${bitmap.height}"
        )
    }

    private fun applyExifOrientation(
        file: File, bitmap: Bitmap
    ): Bitmap {
        val orientation = try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 ->
                matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 ->
                matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 ->
                matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL ->
                matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL ->
                matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f); matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height,
                matrix, true
            )
        } catch (e: Exception) {
            bitmap
        }
    }

    /**
     * Text/markdown: UTF-8 (BOM tolerated, bad bytes
     * replaced), scrollable, long-press copies the whole
     * document. Markdown goes through the lightweight
     * renderer (no WebView, links are labels only) at
     * the reply font size.
     */
    private fun showMediaText(ref: MediaRef, file: File) {
        val text = try {
            if (file.length() > VmFileFetch.maxBytes(ref.kind)) {
                null
            } else {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(
                        java.nio.charset.CodingErrorAction.REPLACE
                    )
                    .onUnmappableCharacter(
                        java.nio.charset.CodingErrorAction.REPLACE
                    )
                decoder.decode(
                    java.nio.ByteBuffer.wrap(file.readBytes())
                ).toString().removePrefix("\uFEFF")
            }
        } catch (e: Exception) {
            Log.w("AtomGadget", "media: text read failed "
                + "(${e.javaClass.simpleName})")
            null
        }
        if (text == null) {
            file.delete()
            mediaError("文書を表示できませんでした")
            return
        }
        hideMediaContent()
        mediaTextColumn.removeAllViews()
        val baseSp = replyFontSize().textSp
        if (ref.kind == MediaKind.MARKDOWN) {
            for (block in MarkdownLite.parse(text)) {
                mediaTextColumn.addView(
                    markdownBlockView(block, baseSp, text)
                )
            }
            if (mediaTextColumn.childCount == 0) {
                mediaTextColumn.addView(mediaTextView(
                    "（空の文書）", baseSp, text
                ))
            }
        } else {
            mediaTextColumn.addView(mediaTextView(
                text, baseSp, text, monospace = true
            ))
        }
        mediaTextScroll.scrollTo(0, 0)
        mediaTextScroll.visibility = View.VISIBLE
        Log.i(
            "AtomGadget",
            "media: text shown kind=${ref.kind} " +
                "chars=${text.length}"
        )
    }

    private fun mediaTextView(
        text: CharSequence, sizeSp: Float, copySource: String,
        monospace: Boolean = false
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(COLOR_TEXT)
        setLineSpacing(0f, 1.25f)
        if (monospace) typeface = Typeface.MONOSPACE
        isLongClickable = true
        setOnLongClickListener {
            copyText(copySource)
            true
        }
    }

    private fun markdownBlockView(
        block: MarkdownLite.Block, baseSp: Float,
        copySource: String
    ): View {
        val bottom = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
        return when (block.type) {
            MarkdownLite.BlockType.RULE -> View(this).apply {
                setBackgroundColor(COLOR_DIVIDER)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                ).apply {
                    topMargin = dp(4); bottomMargin = dp(12)
                }
            }
            MarkdownLite.BlockType.CODE,
            MarkdownLite.BlockType.TABLE -> {
                val text = mediaTextView(
                    block.raw, baseSp * 0.9f, copySource,
                    monospace = true
                ).apply {
                    background = roundedBg(COLOR_SURFACE, 8f)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                android.widget.HorizontalScrollView(this).apply {
                    addView(text)
                    layoutParams = bottom
                }
            }
            else -> {
                val size = when (block.type) {
                    MarkdownLite.BlockType.HEADING -> baseSp *
                        when (block.level) {
                            1 -> 1.5f; 2 -> 1.35f; 3 -> 1.2f
                            else -> 1.1f
                        }
                    else -> baseSp
                }
                val prefix = when (block.type) {
                    MarkdownLite.BlockType.BULLET -> "• "
                    else -> ""
                }
                mediaTextView(
                    android.text.SpannableStringBuilder(prefix)
                        .append(spanText(block.spans)),
                    size, copySource
                ).apply {
                    if (block.type ==
                        MarkdownLite.BlockType.HEADING
                    ) {
                        setTypeface(typeface, Typeface.BOLD)
                    }
                    if (block.type == MarkdownLite.BlockType.QUOTE) {
                        background = roundedBg(COLOR_SURFACE, 8f)
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                    }
                    val indent = when (block.type) {
                        MarkdownLite.BlockType.BULLET,
                        MarkdownLite.BlockType.NUMBERED ->
                            dp(6 + block.level * 14)
                        else -> 0
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(8)
                        leftMargin = indent
                    }
                }
            }
        }
    }

    /** MarkdownLite spans -> Android spans (no navigation). */
    private fun spanText(
        spans: List<MarkdownLite.Span>
    ): CharSequence {
        val builder =
            android.text.SpannableStringBuilder()
        for (span in spans) {
            val start = builder.length
            builder.append(span.text)
            val end = builder.length
            if (end == start) continue
            fun add(what: Any) = builder.setSpan(
                what, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (span.bold) add(StyleSpan(Typeface.BOLD))
            if (span.italic) add(StyleSpan(Typeface.ITALIC))
            if (span.strike) add(StrikethroughSpan())
            if (span.code) {
                add(TypefaceSpan("monospace"))
                add(BackgroundColorSpan(COLOR_SURFACE))
            }
            if (span.link) {
                add(UnderlineSpan())
                add(android.text.style.ForegroundColorSpan(
                    COLOR_ACCENT
                ))
            }
        }
        return builder
    }

    /**
     * Audio/video: MediaPlayer on the cache file, playing
     * immediately once prepared (owner decision), TTS
     * stopped first so they do not overlap. Video goes to
     * the TextureView fit-centred; rotation metadata is
     * MediaPlayer's to honour (record 81).
     */
    private fun startMediaPlayer(
        ref: MediaRef, file: File, generation: Int
    ) {
        stopMediaPlayer()
        hideMediaContent()
        if (ref.kind == MediaKind.VIDEO) {
            mediaVideoView.visibility = View.VISIBLE
        } else {
            mediaAudioIcon.visibility = View.VISIBLE
        }
        mediaControlsRow.visibility = View.VISIBLE
        mediaSeekBar.max = 1000
        mediaSeekBar.progress = 0
        mediaTimeView.text = "0:00 / 0:00"
        setIcon(mediaPlayIcon, "ic_pause")
        runtime?.stopSpeechForMedia()
        val player = MediaPlayer()
        mediaPlayer = player
        mediaPlayerReady = false
        mediaVideoWidth = 0
        mediaVideoHeight = 0
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(
                        if (ref.kind == MediaKind.VIDEO) {
                            AudioAttributes.CONTENT_TYPE_MOVIE
                        } else {
                            AudioAttributes.CONTENT_TYPE_MUSIC
                        }
                    )
                    .build()
            )
            if (ref.kind == MediaKind.VIDEO &&
                mediaVideoSurface != null
            ) {
                player.setSurface(mediaVideoSurface)
            }
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { prepared ->
                if (generation != mediaGeneration ||
                    mediaPlayer !== prepared
                ) {
                    return@setOnPreparedListener
                }
                mediaPlayerReady = true
                mediaSeekBar.max =
                    prepared.duration.coerceAtLeast(1)
                prepared.start()
                Log.i(
                    "AtomGadget",
                    "media: playing kind=${ref.kind} " +
                        "durationMs=${prepared.duration}"
                )
                updateMediaControls()
                motionHandler.removeCallbacks(mediaTicker)
                motionHandler.post(mediaTicker)
            }
            player.setOnCompletionListener {
                if (generation == mediaGeneration) {
                    updateMediaControls()
                }
            }
            player.setOnErrorListener { _, what, extra ->
                if (generation == mediaGeneration &&
                    screen == Screen.MEDIA_VIEWER
                ) {
                    Log.i(
                        "AtomGadget",
                        "media: player error kind=${ref.kind} " +
                            "what=$what extra=$extra"
                    )
                    file.delete()
                    mediaError(
                        "再生できませんでした" +
                            "（コーデック非対応の可能性）"
                    )
                }
                true
            }
            player.setOnVideoSizeChangedListener { _, w, h ->
                mediaVideoWidth = w
                mediaVideoHeight = h
                applyMediaVideoTransform()
            }
            player.prepareAsync()
        } catch (e: Exception) {
            Log.w("AtomGadget", "media: player setup failed "
                + "(${e.javaClass.simpleName})")
            file.delete()
            mediaError("再生できませんでした")
        }
    }

    private fun stopMediaPlayer() {
        motionHandler.removeCallbacks(mediaTicker)
        val player = mediaPlayer ?: return
        mediaPlayer = null
        mediaPlayerReady = false
        try { player.stop() } catch (e: Exception) { }
        try { player.release() } catch (e: Exception) { }
    }

    private fun toggleMediaPlay() {
        val player = mediaPlayer ?: return
        if (!mediaPlayerReady) return
        try {
            if (player.isPlaying) {
                player.pause()
            } else {
                runtime?.stopSpeechForMedia()
                if (player.duration > 0 &&
                    player.currentPosition >=
                        player.duration - 250
                ) {
                    player.seekTo(0)
                }
                player.start()
                motionHandler.removeCallbacks(mediaTicker)
                motionHandler.post(mediaTicker)
            }
        } catch (e: Exception) {
            Log.w("AtomGadget", "media: play toggle failed "
                + "(${e.javaClass.simpleName})")
        }
        updateMediaControls()
    }

    private fun updateMediaControls() {
        if (!::mediaControlsRow.isInitialized) return
        val player = mediaPlayer
        if (player == null || !mediaPlayerReady) {
            setIcon(mediaPlayIcon, "ic_play_arrow")
            return
        }
        try {
            val playing = player.isPlaying
            setIcon(
                mediaPlayIcon,
                if (playing) "ic_pause" else "ic_play_arrow"
            )
            val duration = player.duration.coerceAtLeast(0)
            val position = player.currentPosition
                .coerceIn(0, duration)
            if (!mediaScrubbing) {
                mediaSeekBar.max = duration.coerceAtLeast(1)
                mediaSeekBar.progress = position
                mediaTimeView.text =
                    "${MediaFormat.timeMs(position.toLong())} / " +
                        MediaFormat.timeMs(duration.toLong())
            }
        } catch (e: Exception) { /* player going away */ }
    }

    /** Fit-centre the video in its TextureView. */
    private fun applyMediaVideoTransform() {
        if (!::mediaVideoView.isInitialized) return
        val vw = mediaVideoView.width.toFloat()
        val vh = mediaVideoView.height.toFloat()
        if (vw <= 0f || vh <= 0f ||
            mediaVideoWidth <= 0 || mediaVideoHeight <= 0
        ) {
            return
        }
        val scale = minOf(
            vw / mediaVideoWidth, vh / mediaVideoHeight
        )
        val matrix = Matrix()
        matrix.setScale(
            scale * mediaVideoWidth / vw,
            scale * mediaVideoHeight / vh,
            vw / 2f, vh / 2f
        )
        mediaVideoView.setTransform(matrix)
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
        // New-activity blue dot (0.20.22), shared with LED.
        private val COLOR_BADGE = ChatBadges.COLOR_ARGB
        private val COLOR_WARN = Color.rgb(0xFF, 0xC1, 0x07)
        private val COLOR_BUTTON = Color.rgb(0x4D, 0xD0, 0xC4)
        private val COLOR_BUTTON_OFF = Color.rgb(0x37, 0x47, 0x4F)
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
