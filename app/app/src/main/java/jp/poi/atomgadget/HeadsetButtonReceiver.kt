package jp.poi.atomgadget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.KeyEvent

/**
 * Manifest media-button receiver for the headset spike (0.10.2).
 *
 * Why this exists alongside the MediaSession callback: on
 * Android 9 the media-button route is decided by
 * MediaSessionManager. While our session is active and is the
 * routed ("media button") session, ACTION_MEDIA_BUTTON is
 * delivered to MediaSession.Callback.onMediaButtonEvent. When it
 * is not routed (another app played more recently, our process
 * was dead), the system instead sends the broadcast to the
 * PendingIntent registered via setMediaButtonReceiver — which
 * must name a manifest receiver to be startable. ACTION_MEDIA_BUTTON
 * is exempt from the Android 8 implicit-broadcast ban, so a
 * manifest receiver still works at targetSdk 28.
 *
 * Behavior: log every event and forward to the runtime if one
 * is alive. This route proved dead on device (spikes 1-2) and
 * the runtime's PTT gate ignores non-accessibility sources, so
 * it is observation-only dead-route code, kept so a future
 * stack change would show up in logs. See 35-HEADSET-SPIKE.md,
 * 36-HEADSET-PTT.md.
 */
class HeadsetButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return
        @Suppress("DEPRECATION")
        val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
        if (event == null) {
            Log.i(TAG, "headset: receiver got ACTION_MEDIA_BUTTON without KeyEvent")
            return
        }
        Log.i(
            TAG,
            "headset: receiver ${HeadsetKeys.name(event.keyCode)} " +
                "${HeadsetKeys.actionName(event.action)} " +
                "repeat=${event.repeatCount} eventTime=${event.eventTime}"
        )
        HeadsetSpikeState.listener?.invoke(
            event.keyCode, event.action, event.repeatCount,
            event.eventTime, "receiver"
        )
    }

    companion object {
        private const val TAG = "AtomGadget"
    }
}
