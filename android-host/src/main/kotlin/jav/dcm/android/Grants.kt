package jav.dcm.android

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.lang.ref.WeakReference

/**
 * Runtime permissions for capabilities. The service can't ask, so it asks through whichever of our
 * activities is open; if none is, the capability shows "permission not granted" until the owner opens the app.
 */
object Grants {
    private var activity: WeakReference<Activity>? = null
    const val REQUEST_CODE = 7731

    fun attach(a: Activity) { activity = WeakReference(a) }
    fun detach(a: Activity) { if (activity?.get() === a) activity = null }

    fun missing(context: Context, perms: List<String>) =
        perms.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    /** Asks for [perms] if an activity is open. Returns false if nobody could be asked. */
    fun request(context: Context, perms: List<String>): Boolean {
        val m = missing(context, perms)
        if (m.isEmpty()) return true
        val a = activity?.get()?.takeIf { !it.isFinishing } ?: return false
        a.runOnUiThread { a.requestPermissions(m.toTypedArray(), REQUEST_CODE) }
        return true
    }

    fun notificationsAllowed(context: Context) =
        Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}
