package jav.dcm.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import jav.dcm.DcmEngine

/** Release build: minimal, silent. Still names the last action, so remote control is never invisible. */
object NotificationLook {
    private const val CHANNEL = "dcm_min"

    fun build(context: Context, engine: DcmEngine, stop: PendingIntent): Notification {
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Device control", NotificationManager.IMPORTANCE_MIN))
        val last = engine.actions.value.firstOrNull()
        return NotificationCompat.Builder(context, CHANNEL)
            .setContentTitle("Jav")
            .apply { if (last != null) setContentText("Last: ${last.action}") }
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }
}
