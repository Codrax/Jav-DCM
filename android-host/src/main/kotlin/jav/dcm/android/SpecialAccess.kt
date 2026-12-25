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

    /** Runtime permissions of every enabled capability that are still missing. */
    fun requestForEnabled(a: Activity) {
        val engine = DcmHolder.engine(a)
        val perms = engine.allCapabilities.filterIsInstance<AndroidCapability>()
            .filter { engine.config.value.isEnabled(it) }.flatMap { it.permissions }.distinct()
        val ask = Grants.missing(a, perms + basePermissions())
        if (ask.isNotEmpty()) a.requestPermissions(ask.toTypedArray(), Grants.REQUEST_CODE)
    }
}
