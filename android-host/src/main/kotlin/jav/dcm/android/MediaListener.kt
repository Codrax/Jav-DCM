package jav.dcm.android

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import jav.dcm.ActionException

/**
 * Exists so the owner can grant "notification access": Android only lets a listed notification listener
 * read the active media sessions (what's playing). Nothing is done with notifications.
 */
class MediaListener : NotificationListenerService()

object MediaInfo {
    fun granted(ctx: Context) = ctx.packageName in NotificationManagerCompat.getEnabledListenerPackages(ctx)

    /** Every active media session: app, playing/paused, title, artist, album, position. */
    fun players(ctx: Context): List<Map<String, Any?>> {
        if (!granted(ctx)) throw ActionException("needs notification access for Jav DCM (Android settings → Notification access)")
        val msm = ctx.getSystemService(MediaSessionManager::class.java)
        val pm = ctx.packageManager
        return msm.getActiveSessions(ComponentName(ctx, MediaListener::class.java)).map { c ->
            val m = c.metadata
            val st = c.playbackState
            val app = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(c.packageName, 0)).toString() }.getOrDefault(c.packageName)
            mapOf(
                "app" to app, "package" to c.packageName,
                "state" to when (st?.state) {
                    PlaybackState.STATE_PLAYING -> "playing"; PlaybackState.STATE_PAUSED -> "paused"
                    PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "loading"
                    PlaybackState.STATE_STOPPED -> "stopped"; else -> "idle"
                },
                "title" to m?.getString(MediaMetadata.METADATA_KEY_TITLE),
                "artist" to (m?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: m?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)),
                "album" to m?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                "positionMs" to st?.position?.takeIf { it >= 0 },
                "durationMs" to m?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 },
            )
        }
    }
}
