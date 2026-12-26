package jav.dcm.android

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import jav.dcm.DcmConfig
import jav.dcm.DcmConfigFile
import jav.dcm.DcmEngine
import jav.link.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * One engine per process, shared by the service and the activities. Config: `dcm.conf` in the app's private files
 * (owner: the same file as the desktop CLI's; private because it holds the pairing key), read with DcmConfigFile.
 * The old SharedPreferences config is copied into it once. Only the Shizuku switch stays in preferences (Android-only).
 */
object DcmHolder {
    private var engine: DcmEngine? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    fun launch(block: suspend CoroutineScope.() -> Unit) = scope.launch(block = block)
    /** After every action the proxy ran (the host refreshes its notification: the visible sign of what was done). */
    @Volatile var onAction: (Context) -> Unit = {}

    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var shizukuListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener? = null
    private var binderListener: rikka.shizuku.Shizuku.OnBinderReceivedListener? = null

    /** Called by the host's foreground service: links to the proxy and stays reachable with the screen off. */
    @Synchronized
    fun startLinked(context: Context) {
        val ctx = context.applicationContext
        if (wakeLock != null) return
        wifiLock = ctx.getSystemService(android.net.wifi.WifiManager::class.java)
            .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "jav:dcm").apply { acquire() }
        wakeLock = ctx.getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "jav:dcm").apply { acquire() }
        shizukuListener = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { _, _ -> engine(ctx).capabilitiesChanged() }
        binderListener = rikka.shizuku.Shizuku.OnBinderReceivedListener { engine(ctx).capabilitiesChanged() }
        runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuListener!!) }
        runCatching { rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(binderListener!!) }
        engine(ctx).apply {
            start()
            if (!SpecialAccess.localNetworkGranted(ctx))
                log(jav.dcm.LogLevel.WARN, "No local network access (Android 17+): the proxy can't reach this phone on the LAN. Open the app to allow it.")
        }
    }

    @Synchronized
    fun stopLinked(context: Context) {
        engine(context).stop()
        shizukuListener?.let { runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(it) } }
        binderListener?.let { runCatching { rikka.shizuku.Shizuku.removeBinderReceivedListener(it) } }
        wifiLock?.release(); wakeLock?.release()
        wifiLock = null; wakeLock = null; shizukuListener = null; binderListener = null
    }

    private fun prefs(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences("dcm", Context.MODE_PRIVATE)

    fun shizukuEnabled(ctx: Context) = prefs(ctx).getBoolean("shizuku", false)

    fun setShizukuEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("shizuku", on).apply()
        if (on) ShizukuShell.requestPermission()
        engine?.capabilitiesChanged()
    }

    @Synchronized
    fun engine(context: Context): DcmEngine {
        engine?.let { return it }
        val ctx = context.applicationContext
        val caps = androidCapabilities(ctx)
        val config = load(ctx, caps)
        val identity = TlsIdentity.loadOrCreate(File(ctx.filesDir, "dcm-tls.p12"), "jav-dcm ${config.uuid}")
        return DcmEngine(
            config, identity, "android", caps,
            saveConfig = { DcmConfigFile.save(confFile(ctx), it, caps) },
            onAction = { onAction(ctx) },
            // Shizuku started with root: shell actions (process.run etc.) run as root.
            elevated = { shizukuEnabled(ctx) && ShizukuShell.isRoot() },
        ).also { engine = it }
    }

    fun confFile(ctx: Context) = File(ctx.applicationContext.filesDir, "dcm.conf")

    private fun load(ctx: Context, caps: List<jav.dcm.Capability>): DcmConfig {
        val f = confFile(ctx)
        if (!f.isFile) fromPrefs(ctx)?.let { DcmConfigFile.save(f, it, caps) }
        val (cfg, created) = DcmConfigFile.load(f, "${Build.MANUFACTURER} ${Build.MODEL}")
        if (created) DcmConfigFile.save(f, cfg, caps)
        return cfg
    }

    /** The config the app kept in SharedPreferences before dcm.conf (null = none): same uuid / key, so the proxy still knows it. */
    private fun fromPrefs(ctx: Context): DcmConfig? {
        val p = prefs(ctx)
        val uuid = p.getString("uuid", null) ?: return null
        val key = p.getString("key", null) ?: return null
        return DcmConfig(
            uuid = uuid, key = key,
            name = p.getString("name", null) ?: "${Build.MANUFACTURER} ${Build.MODEL}",
            proxyHost = p.getString("proxyHost", "")!!, proxyPort = p.getInt("proxyPort", 7720),
            listenHost = "0.0.0.0", listenPort = p.getInt("listenPort", 7730),
            capabilities = p.all.filterKeys { it.startsWith("cap.") }.mapNotNull { (k, v) -> (v as? Boolean)?.let { k.removePrefix("cap.") to it } }.toMap(),
            levels = p.all.filterKeys { it.startsWith("lvl.") }.mapNotNull { (k, v) -> (v as? String)?.let { k.removePrefix("lvl.") to jav.dcm.Levels.norm(it) } }.toMap(),
        )
    }

    /** This phone's LAN addresses, for the proxy's `host=`. */
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().map { it.hostAddress!! } }
    }.getOrDefault(emptyList())
}
