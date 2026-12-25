package jav.dcm.android

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import jav.dcm.DcmConfig
import jav.dcm.DcmEngine
import jav.link.Auth
import jav.link.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/** One engine per process, shared by the service and the activities. Config lives in SharedPreferences. */
object DcmHolder {
    private var engine: DcmEngine? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    fun launch(block: suspend CoroutineScope.() -> Unit) = scope.launch(block = block)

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
        val config = load(ctx)
        val identity = TlsIdentity.loadOrCreate(File(ctx.filesDir, "dcm-tls.p12"), "jav-dcm ${config.uuid}")
        return DcmEngine(
            config, identity, "android", androidCapabilities(ctx),
            saveConfig = { save(ctx, it) },
            onAction = { DcmService.refreshNotification(ctx) },
            // Shizuku started with root: shell actions (process.run etc.) run as root.
            elevated = { shizukuEnabled(ctx) && ShizukuShell.isRoot() },
        ).also { engine = it }
    }

    private fun load(ctx: Context): DcmConfig {
        val p = prefs(ctx)
        var uuid = p.getString("uuid", null)
        var key = p.getString("key", null)
        if (uuid == null || key == null) {
            uuid = Auth.newUuid(); key = Auth.newKey()
            p.edit().putString("uuid", uuid).putString("key", key).apply()
        }
        val caps = p.all.filterKeys { it.startsWith("cap.") }.mapNotNull { (k, v) -> (v as? Boolean)?.let { k.removePrefix("cap.") to it } }.toMap()
        return DcmConfig(
            uuid = uuid, key = key,
            name = p.getString("name", null) ?: "${Build.MANUFACTURER} ${Build.MODEL}",
            proxyHost = p.getString("proxyHost", "")!!, proxyPort = p.getInt("proxyPort", 7720),
            listenHost = "0.0.0.0", listenPort = p.getInt("listenPort", 7730),
            capabilities = caps,
        )
    }

    private fun save(ctx: Context, c: DcmConfig) {
        val e = prefs(ctx).edit()
            .putString("name", c.name).putString("proxyHost", c.proxyHost).putInt("proxyPort", c.proxyPort).putInt("listenPort", c.listenPort)
        prefs(ctx).all.keys.filter { it.startsWith("cap.") }.forEach { e.remove(it) }
        c.capabilities.forEach { (k, v) -> e.putBoolean("cap.$k", v) }
        e.apply()
    }

    /** This phone's LAN addresses, for the proxy's `host=`. */
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().map { it.hostAddress!! } }
    }.getOrDefault(emptyList())
}
