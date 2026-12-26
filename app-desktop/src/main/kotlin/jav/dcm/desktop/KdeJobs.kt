package jav.dcm.desktop

import jav.dcm.DownloadInfo
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import java.io.File

@DBusInterfaceName("org.kde.JobViewServerV2")
interface JobViewServerV2 : DBusInterface {
    fun requestView(desktopEntry: String, capabilities: Int, hints: Map<String, Variant<*>>): DBusPath
}

@DBusInterfaceName("org.kde.JobViewV2")
interface JobViewV2 : DBusInterface {
    fun terminate(errorMessage: String)
    fun setTotalAmount(amount: UInt64, unit: String)
    fun setProcessedAmount(amount: UInt64, unit: String)
    fun setPercent(percent: UInt32)
    fun setSpeed(bytesPerSecond: UInt64)
    fun setInfoMessage(message: String)
    fun setDescriptionField(number: UInt32, name: String, value: String): Boolean
    fun setDestUrl(destUrl: Variant<*>)
}

/**
 * Downloads in Plasma's job tracker (owner: "use the KDE progress bar and one notification"): the same entry Dolphin's
 * transfers get, one per download, with a bar, size and speed; it turns into "Finished" (open buttons from the
 * destination) by itself. Plasma drops an entry when the connection that made it closes, so one connection stays open.
 */
internal object KdeJobs {
    private var conn: DBusConnection? = null
    private val views = java.util.concurrent.ConcurrentHashMap<String, JobViewV2>()

    @Synchronized private fun connection(): DBusConnection = conn ?: DBusConnectionBuilder.forSessionBus().build().also { conn = it }

    /** False when Plasma's tracker isn't reachable (the caller falls back to notify-send). */
    @Synchronized fun show(d: DownloadInfo): Boolean = runCatching {
        val c = connection()
        val v = views[d.id] ?: run {
            val server = c.getRemoteObject("org.kde.JobViewServer", "/JobViewServer", JobViewServerV2::class.java)
            val path = server.requestView("javy", 0, emptyMap())
            c.getRemoteObject("org.kde.JobViewServer", path.path, JobViewV2::class.java).also { v ->
                views[d.id] = v
                v.setInfoMessage("Downloading ${d.name}")
                v.setDescriptionField(UInt32(0), "Source", d.url)
                v.setDescriptionField(UInt32(1), "Destination", d.path)
                v.setDestUrl(Variant(File(d.path).toURI().toString()))
            }
        }
        when (d.state) {
            "downloading" -> {
                if (d.size > 0) v.setTotalAmount(UInt64(d.size), "bytes")
                v.setProcessedAmount(UInt64(d.done), "bytes")
                if (d.percent >= 0) v.setPercent(UInt32(d.percent.toLong()))
                if (d.bytesPerSec > 0) v.setSpeed(UInt64(d.bytesPerSec))
            }
            else -> {
                if (d.state == "done") {
                    v.setDestUrl(Variant(File(d.path).toURI().toString()))
                    v.setTotalAmount(UInt64(d.done), "bytes"); v.setProcessedAmount(UInt64(d.done), "bytes"); v.setPercent(UInt32(100))
                }
                v.terminate(when (d.state) { "done" -> ""; "cancelled" -> "Cancelled"; else -> d.error ?: "failed" })
                views.remove(d.id)
            }
        }
        true
    }.getOrElse { false }
}
