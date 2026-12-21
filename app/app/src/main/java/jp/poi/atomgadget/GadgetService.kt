package jp.poi.atomgadget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * M4 residency (0.6.0): the foreground service that owns the gadget
 * runtime. Until 0.5.5 everything lived in MainActivity with
 * keep-screen-on, so screen-off or Activity death could take the BLE
 * connection with it — and after a disconnect, reconnect is
 * impossible (the advertising RPA rotates and the Muse app keys its
 * association to the recorded address; recovery is delete -> re-add).
 * Keeping the connection up is therefore the whole game: this service
 * holds the runtime (advertising, GATT server, capture, PTT receiver)
 * independent of the Activity, with a persistent low-importance
 * notification. START_STICKY so the system restarts it after process
 * death; a restart is a fresh advertising run, exactly like an app
 * restart was before. See 022-M4-RESIDENT.md.
 */
class GadgetService : Service() {

    inner class LocalBinder : Binder() {
        val runtime: GadgetRuntime get() = this@GadgetService.runtime
    }

    private val binder = LocalBinder()
    private lateinit var runtime: GadgetRuntime

    override fun onCreate() {
        super.onCreate()
        runtime = GadgetRuntime(applicationContext)
        runtime.onConnectionChanged = { connected -> updateNotification(connected) }
        createChannel()
        // startForeground FIRST (record 83 low): the
        // startForegroundService 5 s grace runs from the
        // start call, and runtime.start() (identity load,
        // receiver registration, BLE setup) must not eat
        // it — a slow start or an exception in start()
        // would otherwise ANR / never go foreground. The
        // identity suffix is not loaded yet, so the first
        // notification carries no device name; it is
        // replaced right after start().
        startForeground(
            NOTIFICATION_ID,
            buildNotification(connected = false, named = false)
        )
        runtime.start()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(connected = runtime.isConnected())
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Repeated starts (Activity re-entry, sticky restart) are
        // no-ops inside the runtime.
        runtime.start()
        // Alarm trigger (0.18.13): AlarmReceiver revives
        // this service with the alarm id; ringing lives in
        // the runtime. Delivered after start() so a cold
        // process rings with the runtime fully up.
        if (intent?.action == ACTION_ALARM_FIRE) {
            intent.getStringExtra(AlarmScheduler.EXTRA_ID)
                ?.let { runtime.onAlarmFired(it) }
        }
        // Re-arm the remaining stored alarms only after a
        // cold-start fire above has taken its entry out
        // of the registry (record 83 #14-1): rescheduling
        // in runtime.start() (onCreate, before this
        // intent) re-armed the firing id for an immediate
        // second fire, or pruned it as stale when the
        // fire was >15 min late. Boot with setup done
        // relies on this too (BootReceiver no longer
        // scheduleAll()s in that case, so no double
        // registration); repeated start commands simply
        // replace the same PendingIntents.
        runtime.rescheduleAlarms("service start command")
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        // Detach the notification callback FIRST (record
        // 83 low): a connection change landing during
        // teardown would otherwise re-post the ongoing
        // notification after the service is gone.
        if (::runtime.isInitialized) {
            runtime.onConnectionChanged = null
            runtime.stop()
        }
        super.onDestroy()
    }

    private fun createChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Atom Gadget",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Muse Gadget connection status"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun buildNotification(
        connected: Boolean,
        named: Boolean = true
    ): Notification {
        // Own request code + FLAG_IMMUTABLE (record 83
        // low): requestCode 0 collided with
        // AlarmScheduler's status-bar show intent (same
        // MainActivity intent), so the two PendingIntents
        // were one and the same object.
        val open = PendingIntent.getActivity(
            this, REQUEST_CODE_OPEN,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(
                if (named) "Atom Gadget ${runtime.deviceName}"
                else "Atom Gadget"
            )
            .setContentText(if (connected) "接続中" else "待機中（広告中）")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(connected: Boolean) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(connected))
    }

    companion object {
        /** AlarmReceiver -> service: ring this alarm id. */
        const val ACTION_ALARM_FIRE =
            "jp.poi.atomgadget.ALARM_FIRE_SERVICE"
        internal const val CHANNEL_ID = "gadget"
        private const val NOTIFICATION_ID = 1
        // Distinct from AlarmScheduler's show intent (3)
        // and the a11y prompt (1).
        private const val REQUEST_CODE_OPEN = 2
    }
}
