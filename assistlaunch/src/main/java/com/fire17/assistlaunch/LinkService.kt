package com.fire17.assistlaunch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps the Genie Link up while the app is in the background (copied from Storage Genie).
 * Nothing hidden: a persistent notification says the genie can read the app's state/log, with Stop.
 * Off until the person taps "Connect my genie"; Stop turns it off again (until the next Connect).
 */
class LinkService : Service() {
    companion object {
        private const val CH = "al-link"
        private const val ID = 1
        private const val STOP = "com.fire17.assistlaunch.STOP"
        private const val PREFS = "assistlaunch.service"
        @Volatile var running = false
            private set

        /** Start if the person turned the link on (Connect my genie) and didn't press Stop since. */
        fun start(ctx: Context) {
            if (!enabled(ctx)) return
            val i = Intent(ctx, LinkService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (_: Throwable) { /* background-start refused: the activity starts it on resume */ }
        }

        fun enable(ctx: Context) { prefs(ctx).edit().putBoolean("enabled", true).commit(); start(ctx) }
        fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled", false)
        private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        private fun build(ctx: Context): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH, "Connection to your genie", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getService(ctx, 1, Intent(ctx, LinkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(ctx, CH).setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Your genie can see Assistant Launcher")
                .setContentText("Read-only: state and log. Tap Stop to end it.")
                .setContentIntent(open).setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            prefs(this).edit().putBoolean("enabled", false).commit()
            Link.stop()
            running = false
            AppLog.add(this, "genie link: stopped from the notification")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            Link.onChange?.invoke()
            return START_NOT_STICKY
        }
        val n = build(this)
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, n)
        running = true
        Link.start(this)
        Link.onChange?.invoke()
        return START_STICKY
    }

    override fun onDestroy() { running = false; super.onDestroy() }
}
