package dev.mobilecodex

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * Keeps the Genie Link up while the app is in the background (copied from Storage Genie's
 * LinkService.kt). Never hidden: while it runs there is a persistent notification with Stop.
 * Tami AC192E9B: once paired it is a standing connection. The person's tap turns it on; after that
 * it comes back by itself (app update, reboot, app open, process restart) until the person taps
 * Stop or Forget. It never auto-starts for an unpaired phone.
 */
class GenieLinkService : Service() {
    companion object {
        private const val CH = "mc-genie-link"
        private const val ID = 18350
        private const val STOP = "dev.mobilecodex.GENIE_STOP"
        private const val PREFS = "mobilecodex.genie.link"
        @Volatile var running = false
            private set

        private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /**
         * The person wants the link on (set by their Start tap, cleared by Stop). Before this flag
         * existed, a paired phone counts as "on": Tami asked for a standing link (AC192E9B), and his
         * phone is already paired, so the update itself must bring it back.
         */
        fun wanted(ctx: Context): Boolean {
            val p = prefs(ctx)
            return if (p.contains("wanted")) p.getBoolean("wanted", false) else GenieBinding.isBound(ctx)
        }

        private fun setWanted(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean("wanted", on).commit() }

        /** Brings the link back without a tap, only for a paired phone whose owner left it on. */
        fun autoStart(ctx: Context) {
            try {
                if (!running && wanted(ctx) && GenieBinding.isBound(ctx)) launch(ctx)
            } catch (_: Throwable) { /* best effort: the screen still has Start link */ }
        }

        fun start(ctx: Context) {
            setWanted(ctx, true)
            launch(ctx)
        }

        private fun launch(ctx: Context) {
            val i = Intent(ctx, GenieLinkService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (_: Throwable) { /* background start refused: the screen starts it on tap */ }
        }

        fun stop(ctx: Context) {
            setWanted(ctx, false)
            try { ctx.startService(Intent(ctx, GenieLinkService::class.java).setAction(STOP)) } catch (_: Throwable) { GenieLink.stop() }
        }

        private fun build(ctx: Context): Notification {
            val b = if (Build.VERSION.SDK_INT >= 26) {
                ctx.getSystemService(NotificationManager::class.java)
                    .createNotificationChannel(NotificationChannel(CH, "Genie link", NotificationManager.IMPORTANCE_LOW))
                Notification.Builder(ctx, CH)
            } else @Suppress("DEPRECATION") Notification.Builder(ctx)
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, GenieLinkActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getService(ctx, 1, Intent(ctx, GenieLinkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
            return b.setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Genie link on")
                .setContentText("Your genie can read Mobile Codex status and logs. Tap Stop to end.")
                .setContentIntent(open).setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            setWanted(this, false) // also covers the notification's Stop button
            GenieLink.stop()
            running = false
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null && (!wanted(this) || !GenieBinding.isBound(this))) {
            // A system restart of a link the person since stopped or forgot: stay off.
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(ID, build(this))
        running = true
        GenieLink.start(this)
        return START_STICKY // the system brings a killed link back (intent == null above)
    }

    override fun onDestroy() { running = false; GenieLink.stop(); super.onDestroy() }
}
