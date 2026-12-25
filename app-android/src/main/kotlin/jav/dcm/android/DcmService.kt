package jav.dcm.android

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import rikka.shizuku.Shizuku

/** Foreground service: keeps the link to the proxy and its listener alive. */
class DcmService : Service() {
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { _, _ -> DcmHolder.engine(this).capabilitiesChanged() }
    private val binderListener = Shizuku.OnBinderReceivedListener { DcmHolder.engine(this).capabilitiesChanged() }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, notification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        // Stay reachable with the screen off: the proxy may connect at any time.
        wifiLock = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "jav:dcm").apply { acquire() }
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jav:dcm").apply { acquire() }
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuListener) }
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderListener) }
        DcmHolder.engine(this).apply {
            start()
            if (!SpecialAccess.localNetworkGranted(this@DcmService))
                log(jav.dcm.LogLevel.WARN, "No local network access (Android 17+): the proxy can't reach this phone on the LAN. Open the app to allow it.")
        }
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        DcmHolder.engine(this).stop()
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuListener) }
        runCatching { Shizuku.removeBinderReceivedListener(binderListener) }
        wifiLock?.release(); wakeLock?.release()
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
