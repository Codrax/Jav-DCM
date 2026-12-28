package jav.dcm.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import jav.dcm.ActionException
import jav.dcm.Capability
import jav.dcm.FilesystemCapability
import jav.dcm.act
import jav.dcm.b64
import jav.dcm.boolOr
import jav.dcm.intOr
import jav.dcm.longOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import jav.dcm.unb64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A capability that needs runtime permissions and/or Shizuku. */
abstract class AndroidCapability(
    protected val ctx: Context,
    id: String, title: String, description: String,
    enabledByDefault: Boolean = true,
    val permissions: List<String> = emptyList(),
    val needsShizuku: Boolean = false,
) : Capability(id, title, description, enabledByDefault) {
    override fun unavailableReason(): String? {
        if (needsShizuku) ShizukuShell.problem(DcmHolder.shizukuEnabled(ctx))?.let { return it }
        val m = Grants.missing(ctx, permissions)
        if (m.isNotEmpty()) return "permission not granted: " + m.joinToString { it.substringAfterLast('.') } + " (open the app to allow)"
        return extraReason()
    }
    open fun extraReason(): String? = null
    override fun onEnabled() { Grants.request(ctx, permissions) }
}

private val shizukuOn get() = ShizukuShell.ready()

/** Opens an activity from the background: Shizuku `am start`, else directly with "display over other apps", else a tap-to-open notification. */
internal suspend fun Context.openActivity(intent: Intent, amArgs: String, label: String): Map<String, Any?> {
    if (DcmHolder.shizukuEnabled(this) && shizukuOn) {
        shizuku("am start --user current $amArgs")
        return mapOf("opened" to true, "via" to "shizuku")
    }
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (Settings.canDrawOverlays(this)) {
        withContext(Dispatchers.Main) { startActivity(intent) }
        return mapOf("opened" to true, "via" to "overlay permission")
    }
    // Android blocks background activity starts: leave it one tap away.
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel(CHANNEL_REQUESTS, "Requests from Jav", NotificationManager.IMPORTANCE_HIGH))
    val pi = PendingIntent.getActivity(this, label.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    nm.notify(label.hashCode(), NotificationCompat.Builder(this, CHANNEL_REQUESTS)
        .setSmallIcon(android.R.drawable.ic_menu_send).setContentTitle("Jav: tap to open").setContentText(label)
        .setContentIntent(pi).setAutoCancel(true).build())
    return mapOf("opened" to false, "via" to "notification (tap to open; turn on Shizuku or \"display over other apps\" to open directly)")
}

private const val CHANNEL_REQUESTS = "dcm_requests"
private const val CHANNEL_NOTIFY = "dcm_notify"
private const val CHANNEL_BACKGROUND = "dcm_background"

/** The stopwatch, visible while it runs or holds a time: a notification with a running clock (Android's chronometer). */
private class PhoneStopwatchNote(private val ctx: Context) : jav.dcm.StopwatchListener {
    override fun changed(running: Boolean, elapsedMs: Long, startedAtMs: Long) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (!running && elapsedMs == 0L) { nm.cancel(NOTE_STOPWATCH); return }
        nm.createNotificationChannel(NotificationChannel(CHANNEL_BACKGROUND, "Background task", NotificationManager.IMPORTANCE_LOW))
        val b = NotificationCompat.Builder(ctx, CHANNEL_BACKGROUND).setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(if (running) "Stopwatch" else "Stopwatch stopped").setOnlyAlertOnce(true).setOngoing(running)
        if (running) b.setUsesChronometer(true).setShowWhen(true).setWhen(startedAtMs)
        else b.setContentText(jav.dcm.Lengths.clock(elapsedMs)).setShowWhen(false)
        runCatching { nm.notify(NOTE_STOPWATCH, b.build()) }
    }
}
private const val NOTE_STOPWATCH = 7741

/** Download progress (owner: the notification category "Background task"). */
private class PhoneDownloadNotes(private val ctx: Context) : jav.dcm.DownloadListener {
    private val lastAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    override fun changed(d: jav.dcm.DownloadInfo) {
        val now = System.currentTimeMillis()
        if (d.state == "downloading" && now - (lastAt[d.id] ?: 0) < 1_000) return
        lastAt[d.id] = now
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_BACKGROUND, "Background task", NotificationManager.IMPORTANCE_LOW))
        val r = jav.dcm.DownloadsCapability::readable
        val open = PendingIntent.getActivity(ctx, 7, Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(ctx, CHANNEL_BACKGROUND).setContentIntent(open).setOnlyAlertOnce(true)
        when (d.state) {
            "downloading" -> b.setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("Downloading ${d.name}")
                .setContentText((if (d.size > 0) "${d.percent} % · ${r(d.done)} of ${r(d.size)}" else r(d.done)) + (if (d.bytesPerSec > 0) " · ${r(d.bytesPerSec)}/s" else ""))
                .setProgress(100, d.percent.coerceAtLeast(0), d.size <= 0).setOngoing(true)
            "done" -> b.setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle("Download finished").setContentText("${d.name} is in ${java.io.File(d.path).parentFile?.name}").setAutoCancel(true)
            "failed" -> b.setSmallIcon(android.R.drawable.stat_notify_error).setContentTitle("Download failed").setContentText("${d.name}: ${d.error}").setAutoCancel(true)
            else -> b.setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle("Download cancelled").setContentText(d.name).setAutoCancel(true)
        }
        runCatching { nm.notify("download-${d.id}".hashCode(), b.build()) }
        if (d.state != "downloading") lastAt.remove(d.id)
    }
}

fun androidCapabilities(ctx: Context): List<Capability> {
    val audio = ctx.getSystemService(AudioManager::class.java)
    return listOf(
        object : AndroidCapability(ctx, "info", "Device info", "Model, Android version, battery, storage, network") {
            override val actions = mapOf("get" to act { _ ->
                val bm = ctx.getSystemService(BatteryManager::class.java)
                val data = Environment.getDataDirectory()
                result(
                    "model" to "${Build.MANUFACTURER} ${Build.MODEL}", "device" to Build.DEVICE, "android" to Build.VERSION.RELEASE,
                    "sdk" to Build.VERSION.SDK_INT, "battery" to bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
                    "charging" to bm.isCharging, "storageFree" to data.freeSpace, "storageTotal" to data.totalSpace,
                    "uptimeSeconds" to SystemClock.elapsedRealtime() / 1000, "addresses" to DcmHolder.localAddresses(),
                    "shizuku" to when { shizukuOn && ShizukuShell.isRoot() -> "root"; shizukuOn -> "shell"; else -> "off" },
                )
            })
        },
        object : AndroidCapability(ctx, "notify", "Notifications", "Show a notification on this phone") {
            override fun extraReason() = if (!Grants.notificationsAllowed(ctx)) "notifications are blocked for this app" else null
            override val actions = mapOf("show" to act { a ->
                val nm = ctx.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel(CHANNEL_NOTIFY, "Messages from Jav", NotificationManager.IMPORTANCE_HIGH))
                val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
                nm.notify(id, NotificationCompat.Builder(ctx, CHANNEL_NOTIFY).setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(a.strOrNull("title") ?: "Jav").setContentText(a.str("text"))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(a.str("text"))).setAutoCancel(true).build())
                result("shown" to true, "id" to id)
            })
        },
        object : AndroidCapability(ctx, "browser", "Browser", "Open a web page") {
            override val actions = mapOf("open" to act { a ->
                val url = a.str("url")
                if (!url.startsWith("http://") && !url.startsWith("https://")) throw ActionException("only http(s) URLs")
                result("url" to url, *ctx.openActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                    "-a android.intent.action.VIEW -d ${shellQuote(url)}", url).toList().toTypedArray())
            })
        },
        object : AndroidCapability(ctx, "launch", "Launch apps", "List installed apps and open them") {
            override val actions = mapOf(
                "list" to act { a ->
                    val pm = ctx.packageManager
                    val q = a.strOrNull("query")?.lowercase()
                    val apps = withContext(Dispatchers.IO) {
                        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                            .filter { q == null || jav.dcm.SearchText.matches(it.first, q) || it.second.contains(q) }
                            .distinctBy { it.second }.sortedBy { it.first.lowercase() }
                    }
                    result("apps" to apps.map { mapOf("label" to it.first, "package" to it.second) })
                },
                // Closing another app needs the shell user (am force-stop): Shizuku.
                "close" to act { a ->
                    val pkg = a.strOrNull("package") ?: ctx.packageForName(a.str("name"))
                    if (!shizukuOn) throw ActionException("closing apps on the phone needs Shizuku (turn it on in Jav DCM)")
                    shizuku("am force-stop ${shellQuote(pkg)}")
                    result("closed" to pkg)
                },
                "app" to act { a ->
                    // package (exact), or name: matched against the installed apps' names ("WhatsApp", "Chrome").
                    val pkg = a.strOrNull("package") ?: ctx.packageForName(a.strOrNull("name") ?: a.strOrNull("command")
                        ?: throw ActionException("say which app: name or package"))
                    val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: throw ActionException("no app $pkg (see launch.list)")
                    val comp = intent.component!!.flattenToShortString()
                    result("package" to pkg, *ctx.openActivity(intent, "-n ${shellQuote(comp)}", pkg).toList().toTypedArray())
                },
            )
        },
        object : AndroidCapability(ctx, "clipboard", "Clipboard", "Read and set the clipboard (reads text; sets text or an image)") {
            override val actions = mapOf(
                // {text} or {image: base64, mime?}: an image is shared as a file of this app (ClipFiles, a FileProvider).
                "set" to act { a ->
                    val image = a.strOrNull("image")
                    val clip = if (image != null) {
                        val mime = a.strOrNull("mime") ?: "image/png"
                        val dir = java.io.File(ctx.cacheDir, "clipboard").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                        val f = java.io.File(dir, "clip-${System.currentTimeMillis()}." + (mime.substringAfter('/').takeIf { it.length in 3..4 } ?: "png"))
                        withContext(Dispatchers.IO) { f.writeBytes(java.util.Base64.getDecoder().decode(image)) }
                        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".dcmclip", f)
                        ClipData.newUri(ctx.contentResolver, "Jav", uri)
                    } else ClipData.newPlainText("Jav", a.str("text"))
                    withContext(Dispatchers.Main) { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip) }
                    result("set" to (if (image != null) "image" else "text"))
                },
                "get" to act { _ ->
                    // Android only lets the focused app (or the keyboard) read it: ClipReader opens for a moment and reads it.
                    // (Android 17 has no `cmd clipboard`: the old Shizuku shell read always came back empty.)
                    val wait = kotlinx.coroutines.CompletableDeferred<ClipReader.Clip>()
                    ClipReader.pending = wait
                    val how = ctx.openActivity(ClipReader.intent(ctx), "-n ${ctx.packageName}/jav.dcm.android.ClipReader --activity-no-animation", "Read the clipboard")
                    if (how["opened"] != true) { ClipReader.pending = null; throw ActionException("can't open a screen to read the clipboard from the background: turn on Shizuku or \"display over other apps\" (a notification to tap was posted)") }
                    val clip = kotlinx.coroutines.withTimeoutOrNull(5_000) { wait.await() }
                        ?: run { ClipReader.pending = null; throw ActionException("couldn't read the clipboard (is the phone's screen on?)") }
                    if (clip.text.isEmpty() && clip.uri != null) throw ActionException("the clipboard holds ${clip.mime ?: "a file"}, and only text can be read from it")
                    result("text" to clip.text)
                },
            )
        },
        object : AndroidCapability(ctx, "media", "Media & volume", "Play/pause/next/previous and the media volume") {
            override val actions = mapOf(
                "key" to act { a ->
                    val code = when (a.str("key")) {
                        "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE; "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                        "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS; "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                        "play" -> KeyEvent.KEYCODE_MEDIA_PLAY; "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                        else -> throw ActionException("key: play|pause|play_pause|next|previous|stop")
                    }
                    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                    result("key" to a.str("key"))
                },
                "volume" to act { a ->
                    val s = AudioManager.STREAM_MUSIC
                    val max = audio.getStreamMaxVolume(s)
                    a.strOrNull("level")?.toIntOrNull()?.let { audio.setStreamVolume(s, (it.coerceIn(0, 100) * max + 50) / 100, AudioManager.FLAG_SHOW_UI) }
                    a.intOr("change", 0).takeIf { it != 0 }?.let { ch ->
                        val now = audio.getStreamVolume(s)
                        audio.setStreamVolume(s, (now + (ch * max + (if (ch > 0) 99 else -99)) / 100).coerceIn(0, max), AudioManager.FLAG_SHOW_UI)
                    }
                    a.strOrNull("mute")?.let {
                        audio.adjustStreamVolume(s, when (it) { "toggle" -> AudioManager.ADJUST_TOGGLE_MUTE; "true" -> AudioManager.ADJUST_MUTE; else -> AudioManager.ADJUST_UNMUTE }, 0)
                    }
                    result("level" to audio.getStreamVolume(s) * 100 / max, "muted" to audio.isStreamMute(s))
                },
                // Like / shuffle / repeat (owner: "if available, like on android, the media playing notification may offer these").
                "like" to act { _ -> result(*MediaInfo.like(ctx).toList().toTypedArray()) },
                "shuffle" to act { a -> result(*MediaInfo.shuffle(ctx, a.strOrNull("on")?.lowercase()?.ifBlank { null } ?: "toggle").toList().toTypedArray()) },
                "repeat" to act { a -> result(*MediaInfo.repeat(ctx, a.strOrNull("mode")?.ifBlank { null } ?: "all").toList().toTypedArray()) },
                // What's playing: every media session (needs notification access, see MediaListener).
                "info" to act { _ ->
                    val players = MediaInfo.players(ctx)
                    result("players" to players, "playing" to players.firstOrNull { it["state"] == "playing" },
                        "volume" to audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                },
            )
        },
        // Where the phone is (owner: "location (current location, if device offers capability)", "pizza places nearby"):
        // a fresh fix from the fused / network / GPS provider (10 s), else the last known one. Only asked for, never kept.
        object : AndroidCapability(ctx, "location", "Location", "Tell Jav where this phone is (for places nearby)",
            permissions = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) {
            private val lm get() = ctx.getSystemService(android.location.LocationManager::class.java)
            override fun extraReason() = if (runCatching { lm.isLocationEnabled }.getOrDefault(true)) null else "location is off in the phone's settings"
            override val actions = mapOf("get" to act { _ ->
                val m = lm
                val providers = listOf(if (Build.VERSION.SDK_INT >= 31) android.location.LocationManager.FUSED_PROVIDER else null,
                    android.location.LocationManager.NETWORK_PROVIDER, android.location.LocationManager.GPS_PROVIDER)
                    .filterNotNull().filter { runCatching { m.isProviderEnabled(it) }.getOrDefault(false) }
                @android.annotation.SuppressLint("MissingPermission")
                suspend fun fresh(p: String): android.location.Location? = if (Build.VERSION.SDK_INT < 30) null else kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    kotlinx.coroutines.suspendCancellableCoroutine { c ->
                        val cancel = android.os.CancellationSignal()
                        c.invokeOnCancellation { cancel.cancel() }
                        m.getCurrentLocation(p, cancel, ctx.mainExecutor) { l -> if (c.isActive) c.resumeWith(Result.success(l)) }
                    }
                }
                @android.annotation.SuppressLint("MissingPermission")
                fun last() = providers.mapNotNull { runCatching { m.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
                val l = providers.firstNotNullOfOrNull { fresh(it) } ?: last() ?: throw ActionException("no location fix (is location on?)")
                result("lat" to l.latitude, "lon" to l.longitude, "accuracy_m" to l.accuracy.toInt(),
                    "age_s" to ((System.currentTimeMillis() - l.time) / 1000).coerceAtLeast(0))
            })
        },
        object : AndroidCapability(ctx, "torch", "Flashlight", "Turn the flashlight on or off") {
            private val cam = ctx.getSystemService(CameraManager::class.java)
            private val torchId get() = cam.cameraIdList.firstOrNull { cam.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            override fun extraReason() = if (runCatching { torchId }.getOrNull() == null) "no flash" else null
            override val actions = mapOf("set" to act { a ->
                cam.setTorchMode(torchId!!, a.boolOr("on", true)); result("on" to a.boolOr("on", true))
            })
        },
        object : AndroidCapability(ctx, "process", "Shell", "Run shell commands (as the shell user with Shizuku, else inside this app's sandbox)") {
            override val actions = mapOf("run" to act { a ->
                val cmd = a.str("command")
                val viaShizuku = shizukuOn && !a.boolOr("sandbox", false)
                val p = if (viaShizuku) ShizukuShell.process(cmd) else withContext(Dispatchers.IO) { ProcessBuilder("sh", "-c", cmd).start() }
                val r = collect(p, a.longOr("timeoutMs", 60_000), a.strOrNull("stdin")?.toByteArray(), maxOut = 1 shl 20)
                result("exit" to r.exit, "stdout" to r.text, "stderr" to r.stderr, "timedOut" to r.timedOut,
                    "as" to if (viaShizuku) (if (ShizukuShell.isRoot()) "root" else "shell") else "app")
            })
        },
        usageCapability(ctx),
        // Owner: a command line Jav may use, off by default. Shizuku's shell when it's on, else this app's sandbox.
        object : AndroidCapability(ctx, "terminal", "Command line", "Jav may run shell commands (Shizuku's shell, else the app sandbox)", enabledByDefault = false) {
            override val actions = mapOf("run" to act { a ->
                val cmd = a.str("command")
                val viaShizuku = shizukuOn
                val p = if (viaShizuku) ShizukuShell.process(cmd) else withContext(Dispatchers.IO) { ProcessBuilder("sh", "-c", cmd).start() }
                val r = collect(p, a.longOr("timeoutMs", 60_000), null, maxOut = 1 shl 20)
                result("exit" to r.exit, "output" to r.text.trim().takeLast(4_000), "errors" to r.stderr.trim().takeLast(1_500).ifEmpty { null },
                    "timedOut" to r.timedOut.takeIf { it }, "as" to if (viaShizuku) (if (ShizukuShell.isRoot()) "root" else "shell") else "app")
            })
        },
        jav.dcm.DownloadsCapability(FilesystemCapability(Environment.getExternalStorageDirectory())::resolveInHome, {
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) "needs \"All files access\" (switch Files on first)" else null
        }, PhoneDownloadNotes(ctx), java.io.File(ctx.cacheDir, "downloads")),
        object : FilesystemCapability(Environment.getExternalStorageDirectory(), {
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) "needs \"All files access\" (open the app, or turn on Shizuku and re-enable)" else null
        }) {
            override fun onEnabled() {
                // With Shizuku we can grant all-files access ourselves; otherwise the app shows the settings button.
                if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager() && shizukuOn) DcmHolder.launch {
                    runCatching { shizuku("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow") }
                    DcmHolder.engine(ctx).capabilitiesChanged()
                }
            }
        },
        object : AndroidCapability(ctx, "screenshot", "Screenshot", "Capture the screen", needsShizuku = true) {
            override val actions = mapOf("take" to act { a ->
                val png = jav.dcm.OwnWindows.without { shizuku("screencap -p", 15_000).stdout }
                val bmp = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: throw ActionException("screencap gave no image")
                val maxW = a.intOr("maxWidth", 1080)
                val out = if (bmp.width > maxW) android.graphics.Bitmap.createScaledBitmap(bmp, maxW, bmp.height * maxW / bmp.width, true) else bmp
                val bytes = java.io.ByteArrayOutputStream().also { out.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                result("format" to "png", "width" to out.width, "height" to out.height, "base64" to bytes.b64())
            }, "save" to act { _ ->
                // Saved by the shell (Shizuku) into the phone's Screenshots folder; the media scan makes it show in the gallery.
                val name = "Screenshot_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".png"
                val path = "/sdcard/Pictures/Screenshots/$name"
                jav.dcm.OwnWindows.without { shizuku("mkdir -p /sdcard/Pictures/Screenshots && screencap -p ${shellQuote(path)}", 15_000) }
                runCatching { shizuku("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d ${shellQuote("file://$path")}") }
                result("path" to path)
            })
        },
        object : AndroidCapability(ctx, "input", "Input", "Tap, swipe, type text and press keys", needsShizuku = true) {
            override val actions = mapOf(
                "tap" to act { a -> shizuku("input tap ${a.intOr("x", -1)} ${a.intOr("y", -1)}"); result("ok" to true) },
                "swipe" to act { a ->
                    shizuku("input swipe ${a.intOr("x1", 0)} ${a.intOr("y1", 0)} ${a.intOr("x2", 0)} ${a.intOr("y2", 0)} ${a.intOr("ms", 300)}")
                    result("ok" to true)
                },
                "text" to act { a -> shizuku("input text ${shellQuote(a.str("text").replace(" ", "%s"))}"); result("ok" to true) },
                "key" to act { a -> shizuku("input keyevent ${shellQuote(a.str("key"))}"); result("ok" to true) },
            )
        },
        object : AndroidCapability(ctx, "lock", "Lock screen", "Turn the screen off", needsShizuku = true) {
            override val actions = mapOf("screen" to act { _ -> shizuku("input keyevent 223"); result("locked" to true) })
        },
        object : AndroidCapability(ctx, "poweroff", "Power off", "Shut the phone down", enabledByDefault = false, needsShizuku = true) {
            override val actions = mapOf("now" to act { _ -> shizuku("svc power shutdown"); result("poweringOff" to true) })
        },
        object : AndroidCapability(ctx, "reboot", "Reboot", "Restart the phone", enabledByDefault = false, needsShizuku = true) {
            override val actions = mapOf("now" to act { _ -> shizuku("svc power reboot"); result("rebooting" to true) })
        },
        // ---- Android-only
        object : AndroidCapability(ctx, "android-install", "Install apps", "Install and uninstall APKs", enabledByDefault = false, needsShizuku = true) {
            override val actions = mapOf(
                "apk" to act { a ->
                    val bytes = a.strOrNull("base64")?.unb64() ?: a.strOrNull("path")?.let { File(it).readBytes() } ?: throw ActionException("base64 or path")
                    val r = shizuku("pm install -r -S ${bytes.size}", 120_000, stdin = bytes)
                    result("output" to r.text.trim())
                },
                "uninstall" to act { a -> result("output" to shizuku("pm uninstall ${shellQuote(a.str("package"))}").text.trim()) },
            )
        },
        // The phone's calendar (owner: as complete as the tasks): calendar.viewcalendars / viewevents / viewevent / createevent / editevent / deleteevent.
        object : AndroidCapability(ctx, "calendar", "Calendar", "View, add, change and delete your calendar events", enabledByDefault = false,
            permissions = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) {
            override val actions = PhoneCalendar.actions(ctx)
        },
        // Alarms (owner: view, create, edit, delete (Ask), each greyed out where the clock app can't): Alarms.kt.
        object : AndroidCapability(ctx, "alarm", "Alarms", "See the next alarm, set, change and delete alarms in the clock app") {
            override fun extraReason(): String? =
                if (!PhoneAlarms.canCreate(ctx) && !PhoneAlarms.canDismiss(ctx)) "no clock app here takes alarms from other apps" else null
            override fun actionUnavailable(verb: String) = PhoneAlarms.unavailable(ctx, verb)
            override val actions = PhoneAlarms.actions(ctx)
        },
        // Timers in the clock app and Jav's own stopwatch (owner: "start timer/stopwatch too"): Alarms.kt PhoneTimers, ClockTools.kt.
        object : AndroidCapability(ctx, "timer", "Timers", "Start timers in the clock app, see how long is left, stop them") {
            override fun extraReason(): String? = PhoneTimers.unavailable(ctx, "settimer")
            override fun actionUnavailable(verb: String) = PhoneTimers.unavailable(ctx, verb)
            override val actions = PhoneTimers.actions(ctx)
        },
        jav.dcm.StopwatchCapability(listener = PhoneStopwatchNote(ctx)),
        // Tasks.org (owner: its own permission, like Shizuku's): android.createtask / viewtasks / edittask.
        object : AndroidCapability(ctx, "android", "Tasks (Tasks.org)", "Create, view and edit your Tasks.org tasks", enabledByDefault = false,
            permissions = listOf(TasksOrg.READ, TasksOrg.WRITE)) {
            override fun extraReason(): String? = when {
                !TasksOrg.installed(ctx) -> "Tasks.org isn't installed"
                !TasksOrg.hasApi(ctx) -> "this Tasks.org has no API for other apps: update it"
                else -> null
            }
            override fun unavailableReason(): String? = if (!TasksOrg.installed(ctx)) "Tasks.org isn't installed" else super.unavailableReason()
            override val actions = TasksOrg.actions(ctx)
        },
        // Contacts (owner: lists like the calendar's; find, create (Ask), edit (Ask), delete (off by default)).
        object : AndroidCapability(ctx, "contacts", "Contacts", "Find, add, change and delete your contacts", enabledByDefault = false,
            permissions = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)) {
            override val actions = PhoneContacts.actions(ctx)
        },
        object : AndroidCapability(ctx, "android-call", "Phone calls", "Place and end calls", enabledByDefault = false,
            permissions = listOf(Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS)) {
            override val actions = mapOf(
                // to: a contact's name ("Alex") or a number. Names are looked up in the contacts.
                "dial" to act { a ->
                    val (name, number) = ctx.resolveContact(a.strOrNull("to") ?: a.str("number"))
                    @Suppress("MissingPermission")
                    ctx.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", number, null), null)
                    result("calling" to name, "number" to number)
                },
                "end" to act { _ ->
                    @Suppress("MissingPermission", "DEPRECATION")
                    val ok = ctx.getSystemService(TelecomManager::class.java).endCall()
                    result("ended" to ok)
                },
            )
        },
        object : AndroidCapability(ctx, "android-message", "SMS", "Send SMS and read recent ones", enabledByDefault = false,
            permissions = listOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_SMS)) {
            override val actions = mapOf(
                "send" to act { a ->
                    val sms = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
                    val parts = sms.divideMessage(a.str("text"))
                    val (name, number) = ctx.resolveContact(a.str("to"))
                    sms.sendMultipartTextMessage(number, null, parts, null, null)
                    result("sent" to true, "to" to name, "number" to number, "parts" to parts.size)
                },
                // Owner: "I received a 2FA code, give it to me": newest first, with the contact's name, the time in words
                // and any one-time code found in it. from: a name or number; search: words in the text; minutes: only that recent.
                "list" to act { a ->
                    val rows = mutableListOf<Map<String, Any?>>()
                    val from = a.strOrNull("from")?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() != "any" }
                    val search = a.strOrNull("search")?.trim()?.takeIf { it.isNotEmpty() }
                    val minutes = a.intOr("minutes", 0)
                    val limit = a.intOr("limit", 10).coerceIn(1, 50)
                    val since = if (minutes > 0) System.currentTimeMillis() - minutes * 60_000L else 0L
                    val names = HashMap<String, String?>()
                    fun nameOf(number: String) = names.getOrPut(number) { runCatching {
                        ctx.contentResolver.query(Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                            arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    }.getOrNull() }
                    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.query(Uri.parse("content://sms/" + (a.strOrNull("box")?.trim()?.ifEmpty { null } ?: "inbox")),
                            arrayOf("address", "body", "date", "read"), if (since > 0) "date >= ?" else null, if (since > 0) arrayOf(since.toString()) else null, "date DESC")?.use { c ->
                            while (c.moveToNext() && rows.size < limit) {
                                val number = c.getString(0).orEmpty(); val body = c.getString(1).orEmpty(); val at = c.getLong(2)
                                val who = nameOf(number)
                                if (from != null && !(jav.dcm.SearchText.matches(who ?: "", from) || number.filter(Char::isDigit).let { d -> d.isNotEmpty() && from.filter(Char::isDigit).let { f -> f.length >= 3 && d.endsWith(f.takeLast(9)) } } ||
                                        jav.dcm.SearchText.matches(number, from))) continue
                                if (search != null && !jav.dcm.SearchText.matches(body, search)) continue
                                rows += buildMap {
                                    put("from", if (who != null) "$who ($number)" else number); put("text", body)
                                    put("at", fmt.format(java.util.Date(at))); put("ago", spokenAgo(System.currentTimeMillis() - at))
                                    jav.dcm.OneTimeCode.find(body)?.let { put("code", it) }
                                    if (c.getInt(3) == 0) put("unread", true)
                                }
                            }
                        }
                    }
                    result("messages" to rows, "count" to rows.size)
                },
            )
        },
    )
}

private fun spokenAgo(ms: Long): String {
    val m = ms / 60_000
    return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ${m % 60} min ago"; else -> "${m / 1440} days ago" }
}

/** An installed launcher app by its name: exact, then starts-with, then contains (label or package). */
private suspend fun Context.packageForName(name: String): String = withContext(Dispatchers.IO) {
    val want = name.trim().lowercase()
    val pm = packageManager
    val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }.distinctBy { it.second }
    // Every word said found in the label or the package: "YouTube Music" is labelled "YT Music", but its package is
    // …youtube.music (and plain YouTube's has no "music").
    // Forgiving names (owner: case, spaces, symbols, accents, "&" / "and" don't matter): "whats app" = WhatsApp.
    val words = jav.dcm.SearchText.words(name).filter { it.length >= 2 && it != "app" }
    val k = jav.dcm.SearchText.key(name)
    fun key(l: String) = jav.dcm.SearchText.key(l)
    (apps.firstOrNull { key(it.first) == k }
        ?: apps.filter { k.isNotEmpty() && key(it.first).startsWith(k) }.minByOrNull { it.first.length }
        ?: apps.filter { (l, pk) -> words.isNotEmpty() && words.all { w -> key(l).contains(w) || pk.lowercase().contains(w) } }
            .minByOrNull { it.first.length + it.second.length }
        ?: apps.filter { k.isNotEmpty() && (key(it.first).contains(k) || key(it.second).contains(k)) }.minByOrNull { it.first.length })
        ?.second
        ?: throw ActionException("no app called \"$name\" on this phone" +
            apps.filter { a -> want.length >= 3 && a.first.lowercase().contains(want.take(3)) }.map { it.first }.take(5)
                .takeIf { it.isNotEmpty() }?.let { " (similar: ${it.joinToString()})" }.orEmpty())
}

/** A phone number, or a contact's name looked up in the contacts (mobile number preferred). Returns (name, number). */
private suspend fun Context.resolveContact(who: String): Pair<String, String> = withContext(Dispatchers.IO) {
    val w = who.trim()
    if (w.count { it.isDigit() } >= 3 && w.all { it.isDigit() || it in "+-() .#*" }) return@withContext w to w
    if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
        throw ActionException("can't look up \"$w\": contacts access is off (turn on Contacts)")
    val all = mutableListOf<Triple<String, String, Int>>()
    contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.TYPE),
        null, null, null,
    )?.use { c -> while (c.moveToNext()) all += Triple(c.getString(0) ?: "", c.getString(1) ?: "", c.getInt(2)) }
    // "call my mom": the people the owner's card names that way (or nicknamed so); else names, the forgiving way.
    val related = PhoneContacts.relationNames(this@resolveContact, w).orEmpty()
    val rows = all.filter { r -> related.any { it == r.first } }.ifEmpty { all.filter { jav.dcm.SearchText.matches(it.first, w) } }
    if (rows.isEmpty()) throw ActionException("no contact called \"$w\"")
    val exact = rows.filter { jav.dcm.SearchText.same(it.first, w) }
        .ifEmpty { rows.filter { jav.dcm.SearchText.words(it.first).contains(jav.dcm.SearchText.key(w)) } }
    val pool = exact.ifEmpty { rows }
    val names = pool.map { it.first }.distinct()
    if (names.size > 1) throw ActionException("several contacts match \"$w\": ${names.take(6).joinToString()}. Which one?")
    val pick = pool.firstOrNull { it.third == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE } ?: pool.first()
    pick.first to pick.second
}
