package jp.poi.atomgadget

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * AlarmManager side of the alarm feature (0.18.13,
 * record 72). setAlarmClock so the alarm rings through
 * Doze and shows in the status bar; Atom is Android 9 /
 * targetSdk 28, so exact-alarm permissions are not a
 * concern. The trigger broadcast goes to AlarmReceiver,
 * which revives the gadget service to ring.
 *
 * One PendingIntent per alarm id (request code = id hash,
 * data URI carries the id so intent equality cannot
 * collide across ids). Scheduling the same id again
 * replaces the previous trigger, which is also how
 * snooze re-arms.
 */
object AlarmScheduler {

    const val ACTION_FIRE = "jp.poi.atomgadget.ALARM_FIRE"
    const val EXTRA_ID = "alarm_id"

    private fun pendingIntent(
        context: Context, id: String, flags: Int =
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
    ): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("atomgadget-alarm://$id"))
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            context, id.hashCode(), intent, flags
        )
    }

    /** Arm (or re-arm) one alarm. Past times fire at once. */
    fun schedule(context: Context, entry: Alarm.Entry) {
        val mgr = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager
        // Tapping the status-bar alarm icon opens the
        // app. Own request code (record 83 low): 0
        // collided with GadgetService's notification
        // intent (same MainActivity intent).
        val show = PendingIntent.getActivity(
            context, REQUEST_CODE_SHOW,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        mgr.setAlarmClock(
            AlarmManager.AlarmClockInfo(entry.atMs, show),
            // FLAG_UPDATE_CURRENT always creates one.
            pendingIntent(context, entry.id)!!
        )
    }

    fun cancel(context: Context, id: String) {
        val mgr = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager
        // FLAG_NO_CREATE (record 83 low): only cancel a
        // PendingIntent that actually exists, and cancel
        // the PendingIntent itself too — creating one
        // just to cancel the alarm left it registered
        // with the system.
        val pi = pendingIntent(
            context, id,
            PendingIntent.FLAG_NO_CREATE or
                PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        mgr.cancel(pi)
        pi.cancel()
    }

    // Distinct from GadgetService's notification intent
    // (2) and the a11y prompt (1).
    private const val REQUEST_CODE_SHOW = 3

    /** Re-arm every stored alarm (boot / service start). */
    fun scheduleAll(context: Context, entries: List<Alarm.Entry>) {
        for (entry in entries) schedule(context, entry)
    }
}
