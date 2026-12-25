package jav.dcm.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import jav.dcm.DcmEngine

/** Debug build: detailed notification; tapping it opens the debug UI. */
object NotificationLook {
    private const val CHANNEL = "dcm_dev"

    fun build(context: Context, engine: DcmEngine, stop: PendingIntent): Notification {
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Device control (dev)", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, DebugActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val link = engine.linkState.value
        val last = engine.actions.value.firstOrNull()
        return NotificationCompat.Builder(context, CHANNEL)
            .setContentTitle(if (link.connected) "Jav device control · connected" else "Jav device control · waiting for the proxy")
            .setContentText(last?.let { "Last: ${it.action} ${if (it.ok) "✓" else "✗"} · debug build, tap for the debug UI" } ?: "Debug build · tap for the debug UI")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "Stop", stop)
            .build()
    }
}
