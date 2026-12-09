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
 * Started only by the person's explicit tap; no boot autostart, no sticky restart after Stop.
 */
class GenieLinkService : Service() {
    companion object {
        private const val CH = "mc-genie-link"
        private const val ID = 18350
        private const val STOP = "dev.mobilecodex.GENIE_STOP"
        @Volatile var running = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, GenieLinkService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (_: Throwable) { /* background start refused: the screen starts it on tap */ }
        }

        fun stop(ctx: Context) {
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
            GenieLink.stop()
            running = false
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(ID, build(this))
        running = true
        GenieLink.start(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() { running = false; GenieLink.stop(); super.onDestroy() }
}
