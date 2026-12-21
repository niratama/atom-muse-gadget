package jp.poi.atomgadget

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Headset spike 3 (0.10.4): AccessibilityService key capture.
 *
 * Spikes 1-2 proved the MediaSession route dead on this device:
 * PAUSED and PLAYING+focus claims both received zero button
 * events, the foreground window got KEYCODE_HEADSETHOOK, and
 * long-press opened the system assist app-selection. An
 * AccessibilityService with canRequestFilterKeyEvents sees raw
 * hardware key events before the system's long-press = assist
 * decision, and returning true from onKeyEvent consumes the
 * event, blocking assist launch and media handling alike.
 *
 * Scope is deliberately narrow: only the center button
 * (KEYCODE_HEADSETHOOK / KEYCODE_MEDIA_PLAY_PAUSE) is
 * intercepted. Volume keys pass through untouched so volume
 * control keeps working. Since 0.20.12 candidate remote-shutter
 * keys (volume/enter/camera/dpad-center) additionally get one
 * "btkey:" diagnostic log line with the input device identity,
 * still passed through (BtKeyDiag, record 115). Events are logged in the same
 * "headset:" format as the MediaSession spikes
 * (via=accessibility) and forwarded to the runtime, which
 * since 0.11.0 routes them into the turn path (pairing
 * confirm / voice memo / BLE turn); since 0.11.2 a completed
 * click toggles recording, because holding the button mutes
 * the headset mic.
 *
 * Screen-off, capture needs the CPU awake: spike 3 measured
 * zero events with the screen off and no wake lock. The
 * runtime therefore holds a dedicated PARTIAL_WAKE_LOCK while
 * a wired headset is plugged in and this service is enabled
 * (HeadsetWakePolicy); bind/unbind here notifies it via
 * HeadsetSpikeState.onAccessibilityChanged.
 *
 * The user must enable this service manually in
 * Settings > Accessibility; the detail view shows the state
 * and links there. See 035-HEADSET-SPIKE.md, 036-HEADSET-PTT.md.
 */
class HeadsetKeyService : AccessibilityService() {

    // Own tracker for when no runtime is alive (service enabled
    // before GadgetService starts, or after it stops). When the
    // runtime exists it does the logging/UI with its tracker.
    private val tracker = HeadsetPressTracker()

    // Screen-off capture spike (0.20.14, record 117): log
    // stream-volume changes with the interactive state so a
    // screen-off shutter press can be split into "system
    // raised the volume" vs "key dropped". Diagnostic only.
    private var volObserver: ContentObserver? = null
    private var volReceiver: BroadcastReceiver? = null
    private val lastVolIndex = mutableMapOf<Int, Int>()

    private fun interactive(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isInteractive ?: true
    } catch (e: Exception) {
        true
    }

    private fun logVolumeChanges(source: String) {
        val am = getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager ?: return
        for (stream in BtVolDiag.STREAMS) {
            val index = try {
                am.getStreamVolume(stream)
            } catch (e: Exception) {
                continue
            }
            if (lastVolIndex[stream] == index) continue
            lastVolIndex[stream] = index
            Log.i(
                TAG,
                BtVolDiag.format(
                    source, stream, index,
                    am.getStreamMaxVolume(stream), interactive()
                )
            )
        }
    }

    private fun startVolumeDiag() {
        val am = getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager
        if (am != null) {
            for (stream in BtVolDiag.STREAMS) {
                try {
                    lastVolIndex[stream] = am.getStreamVolume(stream)
                } catch (e: Exception) { /* ignore */ }
            }
        }
        val observer = object : ContentObserver(
            Handler(Looper.getMainLooper())
        ) {
            override fun onChange(selfChange: Boolean) {
                logVolumeChanges("observer")
            }
        }
        try {
            contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI, true, observer
            )
            volObserver = observer
        } catch (e: Exception) {
            Log.w(TAG, "btvol: observer register failed: $e")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                logVolumeChanges("broadcast")
            }
        }
        try {
            registerReceiver(
                receiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            )
            volReceiver = receiver
        } catch (e: Exception) {
            Log.w(TAG, "btvol: receiver register failed: $e")
        }
        Log.i(TAG, "btvol: volume diag started")
    }

    private fun stopVolumeDiag() {
        volObserver?.let {
            try { contentResolver.unregisterContentObserver(it) }
            catch (e: Exception) { /* ignore */ }
        }
        volObserver = null
        volReceiver?.let {
            try { unregisterReceiver(it) }
            catch (e: Exception) { /* ignore */ }
        }
        volReceiver = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        HeadsetSpikeState.accessibilityConnected = true
        Log.i(TAG, "headset: accessibility service connected (key filter on)")
        startVolumeDiag()
        HeadsetSpikeState.onAccessibilityChanged?.invoke()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (BtKeyDiag.isCandidate(event.keyCode)) {
            // BT remote-shutter diagnostic (0.20.12, record 115):
            // log which key arrived from which input device, then
            // pass through untouched so volume etc. keep working.
            val dev = try {
                InputDevice.getDevice(event.deviceId)
            } catch (e: Exception) {
                null
            }
            Log.i(
                TAG,
                BtKeyDiag.format(
                    event.keyCode, event.action, event.repeatCount,
                    event.eventTime - event.downTime,
                    event.deviceId, dev?.name,
                    dev?.vendorId ?: 0, dev?.productId ?: 0,
                    event.source
                )
            )
            // BT remote-shutter PTT (0.20.13, record 116):
            // only the shutter's own VOLUME_UP is consumed
            // (volume unchanged); every other candidate,
            // including the body volume key, passes through.
            if (BtShutter.isShutter(
                    event.keyCode, dev?.name,
                    dev?.vendorId ?: 0, dev?.productId ?: 0
                )
            ) {
                val listener = HeadsetSpikeState.btShutterListener
                if (listener != null) {
                    return listener(
                        event.action, event.repeatCount,
                        maxOf(0L, event.eventTime - event.downTime)
                    )
                }
                // No runtime: still consume so a shutter press
                // never changes the volume by surprise.
                return true
            }
            return super.onKeyEvent(event)
        }
        if (BtMediaDiag.isMediaKey(event.keyCode)) {
            // BT earphone media-button diagnostic (0.20.15,
            // record 118): log media keys in btkey: format so
            // we can tell whether a BT AVRCP/HFP button ever
            // reaches the accessibility filter. Log only --
            // center-button interception below and pass-through
            // of the rest are unchanged.
            val dev = try {
                InputDevice.getDevice(event.deviceId)
            } catch (e: Exception) {
                null
            }
            Log.i(
                TAG,
                BtKeyDiag.format(
                    event.keyCode, event.action, event.repeatCount,
                    event.eventTime - event.downTime,
                    event.deviceId, dev?.name,
                    dev?.vendorId ?: 0, dev?.productId ?: 0,
                    event.source
                )
            )
        }
        if (!HeadsetKeys.isCenterButton(event.keyCode)) {
            // Volume and everything else: untouched.
            return super.onKeyEvent(event)
        }
        val listener = HeadsetSpikeState.listener
        if (listener != null) {
            listener(
                event.keyCode, event.action, event.repeatCount,
                event.eventTime, "accessibility"
            )
        } else {
            val line = tracker.onEvent(
                event.keyCode, event.action, event.repeatCount,
                event.eventTime, "accessibility"
            )
            Log.i(TAG, "headset: $line (no runtime)")
        }
        // Consume: blocks assist long-press and media handling.
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Key filtering only; no window/content observation.
    }

    override fun onInterrupt() {
        Log.i(TAG, "headset: accessibility service interrupted")
    }

    override fun onDestroy() {
        stopVolumeDiag()
        HeadsetSpikeState.accessibilityConnected = false
        Log.i(TAG, "headset: accessibility service destroyed")
        HeadsetSpikeState.onAccessibilityChanged?.invoke()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AtomGadget"
    }
}
