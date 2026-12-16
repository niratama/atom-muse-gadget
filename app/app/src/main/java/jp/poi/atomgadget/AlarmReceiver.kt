package jp.poi.atomgadget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Alarm trigger (0.18.13, record 72): AlarmManager fires
 * here, and ringing itself lives in GadgetRuntime (alarm
 * sound + vibration + label TTS + stop/snooze state), so
 * this receiver just revives the gadget service with the
 * alarm id and brings MainActivity forward to show the
 * stop / snooze screen.
 *
 * Starting the service even when the owner stopped it is
 * deliberate: an alarm that does not ring because the
 * gadget service was stopped would be a broken alarm.
 * On Android 9 / targetSdk 28 a broadcast receiver may
 * start a foreground service and an activity; the
 * service calls startForeground in onCreate as usual.
 * exported=false in the manifest: only our own
 * PendingIntents (and the system delivering them) reach
 * this receiver.
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AlarmScheduler.ACTION_FIRE) return
        val id = intent.getStringExtra(AlarmScheduler.EXTRA_ID)
            ?: return
        Log.i(TAG, "alarm: trigger id=$id")
        try {
            context.startForegroundService(
                Intent(context, GadgetService::class.java)
                    .setAction(GadgetService.ACTION_ALARM_FIRE)
                    .putExtra(AlarmScheduler.EXTRA_ID, id)
            )
        } catch (e: Exception) {
            Log.e(TAG, "alarm: service start failed: ${e.message}")
        }
        try {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    .putExtra(AlarmScheduler.EXTRA_ID, id)
            )
        } catch (e: Exception) {
            // Ringing continues in the service; the owner
            // can still stop it with the PTT key.
            Log.e(TAG, "alarm: activity start failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "AtomGadget"
    }
}
