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
        context: Context, id: String
    ): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("atomgadget-alarm://$id"))
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            context, id.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Arm (or re-arm) one alarm. Past times fire at once. */
    fun schedule(context: Context, entry: Alarm.Entry) {
        val mgr = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager
        // Tapping the status-bar alarm icon opens the app.
        val show = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        mgr.setAlarmClock(
            AlarmManager.AlarmClockInfo(entry.atMs, show),
            pendingIntent(context, entry.id)
        )
    }

    fun cancel(context: Context, id: String) {
        val mgr = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager
        mgr.cancel(pendingIntent(context, id))
    }

    /** Re-arm every stored alarm (boot / service start). */
    fun scheduleAll(context: Context, entries: List<Alarm.Entry>) {
        for (entry in entries) schedule(context, entry)
    }
}
