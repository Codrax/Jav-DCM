package jav.dcm.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings

/** Settings screens for access Android only grants there (not as a runtime prompt). */
object SpecialAccess {
    fun allFilesGranted() = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
    fun overlayGranted(a: Activity) = Settings.canDrawOverlays(a)

    fun openAllFiles(a: Activity) = a.startActivity(
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${a.packageName}")))

    fun openOverlay(a: Activity) = a.startActivity(
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${a.packageName}")))

    fun notificationAccessGranted(a: Activity) = MediaInfo.granted(a)
    fun openNotificationAccess(a: Activity) = a.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))

    const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    /** What the app needs to work at all: LAN access (Android 17+) and its notification. */
    fun basePermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 37) add(LOCAL_NETWORK)
        if (Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    fun localNetworkGranted(a: android.content.Context) =
        Build.VERSION.SDK_INT < 37 || a.checkSelfPermission(LOCAL_NETWORK) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * The "Allow" of one capability (owner: the buttons didn't open the prompt): asks for its own missing permissions,
     * whether or not it's switched on. Android shows no prompt again for a permission denied twice: then (asked before
     * and no rationale due) its app info page opens, where the permission is turned on by hand. False = nothing missing.
     */
    fun requestFor(a: Activity, capabilityId: String): Boolean {
        val cap = DcmHolder.engine(a).allCapabilities.filterIsInstance<AndroidCapability>().firstOrNull { it.id == capabilityId } ?: return false
        val missing = Grants.missing(a, cap.permissions)
        if (missing.isEmpty()) return false
        val prefs = a.getSharedPreferences("dcm_asked", android.content.Context.MODE_PRIVATE)
        val blocked = missing.any { prefs.getBoolean(it, false) && !a.shouldShowRequestPermissionRationale(it) }
        if (blocked) openAppInfo(a)
        else {
            prefs.edit().apply { missing.forEach { putBoolean(it, true) } }.apply()
            a.requestPermissions(missing.toTypedArray(), Grants.REQUEST_CODE)
        }
        return true
    }

    fun openAppInfo(a: Activity) = a.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** Runtime permissions of every enabled capability that are still missing. */
    fun requestForEnabled(a: Activity) {
        val engine = DcmHolder.engine(a)
        val perms = engine.allCapabilities.filterIsInstance<AndroidCapability>()
            .filter { engine.config.value.isEnabled(it) }.flatMap { it.permissions }.distinct()
        val ask = Grants.missing(a, perms + basePermissions())
        if (ask.isNotEmpty()) a.requestPermissions(ask.toTypedArray(), Grants.REQUEST_CODE)
    }
}
