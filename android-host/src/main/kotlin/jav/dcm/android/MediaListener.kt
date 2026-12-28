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

    /** The session to act on: the one playing, else the most recent one. */
    fun controller(ctx: Context): android.media.session.MediaController {
        if (!granted(ctx)) throw ActionException("needs notification access for Jav (Android settings → Notification access)")
        val list = ctx.getSystemService(MediaSessionManager::class.java).getActiveSessions(ComponentName(ctx, MediaListener::class.java))
        return list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
            ?: throw ActionException("nothing is playing")
    }

    /** The player's own button for [words] (what its notification offers: Spotify's Like / Shuffle / Repeat, YouTube Music's thumbs up…). */
    fun customAction(c: android.media.session.MediaController, words: Regex): PlaybackState.CustomAction? =
        c.playbackState?.customActions?.firstOrNull { words.containsMatchIn(it.name.toString()) || words.containsMatchIn(it.action) }

    // MediaSessionCompat's commands, the way androidx sends shuffle / repeat to any session over the framework API.
    private const val SET_SHUFFLE = "android.support.v4.media.session.action.SET_SHUFFLE_MODE"
    private const val ARG_SHUFFLE = "android.support.v4.media.session.action.ARGUMENT_SHUFFLE_MODE"
    private const val SET_REPEAT = "android.support.v4.media.session.action.SET_REPEAT_MODE"
    private const val ARG_REPEAT = "android.support.v4.media.session.action.ARGUMENT_REPEAT_MODE"

    private fun appOf(ctx: Context, c: android.media.session.MediaController) =
        runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(c.packageName, 0)).toString() }.getOrDefault(c.packageName)

    /** Like / love / thumbs up what's playing: the player's button, else a heart / thumbs rating. */
    fun like(ctx: Context): Map<String, Any?> {
        val c = controller(ctx)
        customAction(c, Regex("(?i)\\b(like|love|heart|thumbs? ?up|favou?rite|save|add to (liked|library|favou?rites))"))?.let {
            if (Regex("(?i)\\b(unlike|remove|dislike|liked)\\b").containsMatchIn(it.name.toString())) return mapOf("app" to appOf(ctx, c), "note" to "it's already liked (the button says \"${it.name}\")")
            c.transportControls.sendCustomAction(it, null); return mapOf("app" to appOf(ctx, c), "pressed" to it.name.toString())
        }
        when (c.ratingType) {
            android.media.Rating.RATING_HEART -> c.transportControls.setRating(android.media.Rating.newHeartRating(true))
            android.media.Rating.RATING_THUMB_UP_DOWN -> c.transportControls.setRating(android.media.Rating.newThumbRating(true))
            else -> throw ActionException("${appOf(ctx, c)} has no like button for other apps")
        }
        return mapOf("app" to appOf(ctx, c), "rated" to true)
    }

    /** Shuffle on / off / toggle: the player's own button when it has one (it toggles), else the compat command. */
    fun shuffle(ctx: Context, on: String): Map<String, Any?> {
        val c = controller(ctx)
        val btn = customAction(c, Regex("(?i)shuffle"))
        if (btn != null && (on == "toggle" || !Regex("(?i)\\b(on|off)\\b").containsMatchIn(btn.name.toString()) || btn.name.toString().contains(if (on == "true") "on" else "off", true))) {
            c.transportControls.sendCustomAction(btn, null); return mapOf("app" to appOf(ctx, c), "pressed" to btn.name.toString())
        }
        c.transportControls.sendCustomAction(SET_SHUFFLE, android.os.Bundle().apply { putInt(ARG_SHUFFLE, if (on == "false") 0 else 1) })
        return mapOf("app" to appOf(ctx, c), "shuffle" to (on != "false"))
    }

    /** Repeat: off / one (this song) / all; the player's button when it has one. */
    fun repeat(ctx: Context, mode: String): Map<String, Any?> {
        val c = controller(ctx)
        val m = when (mode.lowercase()) { "off", "none", "false" -> 0; "one", "track", "song", "this" -> 1; else -> 2 }
        val btn = customAction(c, Regex("(?i)repeat|loop"))
        if (btn != null && mode == "toggle") { c.transportControls.sendCustomAction(btn, null); return mapOf("app" to appOf(ctx, c), "pressed" to btn.name.toString()) }
        c.transportControls.sendCustomAction(SET_REPEAT, android.os.Bundle().apply { putInt(ARG_REPEAT, m) })
        return mapOf("app" to appOf(ctx, c), "repeat" to listOf("off", "one", "all")[m],
            "note" to btn?.let { "if it didn't change, ${appOf(ctx, c)}'s own repeat button is \"${it.name}\": ask to toggle repeat" })
    }
}
