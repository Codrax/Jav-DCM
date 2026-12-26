package jav.dcm.android

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred

/**
 * Reads the clipboard with the normal API (owner: "android has an api to read it"). Since Android 10 only the app with
 * the focused window may read it, so this invisible screen opens, reads the clipboard once it has focus, and closes.
 * Opened from the background by `openActivity` (Shizuku `am start` or "display over other apps").
 */
class ClipReader : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val clip = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val text = item?.let { runCatching { it.coerceToText(this).toString() }.getOrNull() }.orEmpty()
        val mime = clip?.description?.takeIf { it.mimeTypeCount > 0 }?.getMimeType(0)
        pending?.complete(Clip(text, mime, item?.uri?.toString()))
        pending = null
        finish()
        overridePendingTransition(0, 0)
    }

    data class Clip(val text: String, val mime: String?, val uri: String?)

    companion object {
        @Volatile internal var pending: CompletableDeferred<Clip>? = null

        fun intent(ctx: Context) = Intent(ctx, ClipReader::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }
}
