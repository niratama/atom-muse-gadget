package jp.poi.atomgadget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * W4 practicality (0.10.0-w4): start the gadget service after an
 * Atom reboot, so carrying the gadget does not need an app open
 * first (the open item left by 022-M4-RESIDENT.md). On Android 9 a
 * BOOT_COMPLETED receiver may start a foreground service (the
 * background-start restrictions exempt boot; the service calls
 * startForeground in onCreate as usual).
 *
 * Guard: only auto-start when setup is already done — the same
 * isSetUp() definition the runtime uses (paired flag + stored
 * access token, read straight from prefs because no runtime
 * exists yet). A never-provisioned or forgotten Atom stays quiet.
 * Permissions persist across reboot, so the service-start path
 * needs no Activity; if Bluetooth is still off at boot, the
 * runtime's adapter-state receiver brings BLE up when it turns on.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
        val setUp = W4Policy.shouldAutoStartOnBoot(
            paired = prefs.getBoolean("paired", false),
            accessTokenPresent = !prefs.getString("access_token", null).isNullOrEmpty()
        )
        if (setUp) {
            try {
                context.startForegroundService(Intent(context, GadgetService::class.java))
                Log.i(TAG, "boot: set up; gadget service auto-started")
                // The service re-arms stored alarms from
                // onStartCommand; scheduleAll() here too
                // registered every alarm twice (record 83
                // #14-1).
                return
            } catch (e: Exception) {
                Log.e(TAG, "boot: service auto-start failed: ${e.message}")
                // Fall through: still re-arm alarms below
                // so they ring (and revive the service)
                // even though auto-start failed.
            }
        } else {
            Log.i(TAG, "boot: not set up; gadget service not auto-started")
        }
        // Alarms (0.18.13): AlarmManager registrations do
        // not survive reboot, so re-arm stored alarms even
        // when the gadget service does not auto-start
        // (never set up / forgotten / start failed).
        // Long-stale ones are pruned; just-missed ones
        // fire at once via AlarmReceiver.
        try {
            val ui = context.getSharedPreferences(
                "ui", Context.MODE_PRIVATE
            )
            val stored = Alarm.parse(ui.getString("alarms", null))
            val kept = Alarm.pruneStale(
                stored, System.currentTimeMillis()
            )
            if (kept.size != stored.size) {
                ui.edit()
                    .putString("alarms", Alarm.serialize(kept))
                    .apply()
            }
            AlarmScheduler.scheduleAll(context, kept)
            if (kept.isNotEmpty()) {
                Log.i(TAG, "boot: ${kept.size} alarm(s) re-armed")
            }
        } catch (e: Exception) {
            Log.e(TAG, "boot: alarm re-arm failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "AtomGadget"
    }
}
