package jp.poi.atomgadget

import android.accessibilityservice.AccessibilityService
import android.util.Log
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
 * control keeps working. Events are logged in the same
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
 * and links there. See 35-HEADSET-SPIKE.md, 36-HEADSET-PTT.md.
 */
class HeadsetKeyService : AccessibilityService() {

    // Own tracker for when no runtime is alive (service enabled
    // before GadgetService starts, or after it stops). When the
    // runtime exists it does the logging/UI with its tracker.
    private val tracker = HeadsetPressTracker()

    override fun onServiceConnected() {
        super.onServiceConnected()
        HeadsetSpikeState.accessibilityConnected = true
        Log.i(TAG, "headset: accessibility service connected (key filter on)")
        HeadsetSpikeState.onAccessibilityChanged?.invoke()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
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
        HeadsetSpikeState.accessibilityConnected = false
        Log.i(TAG, "headset: accessibility service destroyed")
        HeadsetSpikeState.onAccessibilityChanged?.invoke()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AtomGadget"
    }
}
