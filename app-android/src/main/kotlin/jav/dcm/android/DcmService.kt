package jav.dcm.android

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/** Foreground service: keeps the link to the proxy and its listener alive. */
class DcmService : Service() {

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, notification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        DcmHolder.onAction = { refreshNotification(it) }
        DcmHolder.startLinked(this)
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        DcmHolder.stopLinked(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val NOTIFICATION_ID = 7730
        const val ACTION_STOP = "jav.dcm.STOP"
        @Volatile var running = false
            private set

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, DcmService::class.java))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, DcmService::class.java).setAction(ACTION_STOP))

        internal fun notification(ctx: Context) = NotificationLook.build(
            ctx, DcmHolder.engine(ctx),
            PendingIntent.getService(ctx, 0, Intent(ctx, DcmService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE),
        )

        /** Updates the ongoing notification: the visible sign of what the proxy is doing on this phone. */
        fun refreshNotification(ctx: Context) {
            if (running) ctx.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(ctx))
        }
    }
}
