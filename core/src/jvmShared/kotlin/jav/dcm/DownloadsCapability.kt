package jav.dcm

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** One download (the brain watches it with download.status; the host shows it as a progress notification). */
data class DownloadInfo(
    val id: String, val url: String, val path: String, val name: String,
    val done: Long, val size: Long,   // size -1 = unknown
    /** downloading | done | failed | cancelled */
    val state: String, val error: String? = null,
    val bytesPerSec: Long = 0, val startedAt: Long = System.currentTimeMillis(),
) {
    val percent: Int get() = if (size > 0) (done * 100 / size).toInt().coerceIn(0, 100) else -1
}

/** The host's progress notification (Android: a notification; Linux: notify-send). Called ~every second and on the end. */
fun interface DownloadListener { fun changed(d: DownloadInfo) }

/**
 * Background downloads (owner: "download the latest CachyOS ISO … a progress bar, in the background, a notification").
 * `download.start {url, to?}` answers as soon as the file starts coming (its name and size) and keeps going on its own;
 * `download.status {id?}` reports progress; `download.cancel {id?}`. Files go to ~/Downloads unless `to` says otherwise
 * (inside home only, never over an existing file); web pages are refused (not a file: find the file's link).
 */
class DownloadsCapability(
    private val resolve: (String) -> File,
    private val reason: () -> String? = { null },
    var listener: DownloadListener? = null,
) : Capability("download", "Downloads", "Download files in the background, with progress") {
    override fun unavailableReason() = reason()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = ConcurrentHashMap<String, DownloadInfo>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val ids = AtomicInteger(0)

    private fun put(d: DownloadInfo) { downloads[d.id] = d; runCatching { listener?.changed(d) } }

    private fun map(d: DownloadInfo) = buildMap<String, Any?> {
        put("id", d.id); put("name", d.name); put("path", d.path); put("state", d.state)
        put("done", readable(d.done)); if (d.size > 0) { put("size", readable(d.size)); put("percent", d.percent) }
        put("done_bytes", d.done); put("size_bytes", d.size)
        if (d.state == "downloading" && d.bytesPerSec > 0) {
            put("speed", readable(d.bytesPerSec) + "/s")
            if (d.size > 0) put("left", spokenSeconds((d.size - d.done) / d.bytesPerSec))
        }
        d.error?.let { put("error", it) }
    }

    override val actions: Map<String, Action> = mapOf(
        "start" to act { a ->
            val url = a.str("url").trim()
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw ActionException("not a web link: $url")
            val to = a.strOrNull("to")?.trim().orEmpty()
            val target = resolve(to.ifEmpty { "~/Downloads" })
            val (c, file) = withContext(Dispatchers.IO) {
                val c = open(url)
                val type = c.contentType.orEmpty().substringBefore(';').trim().lowercase()
                if (c.responseCode !in 200..299) { c.disconnect(); throw ActionException("${c.responseCode} from $url") }
                if (type == "text/html" || type == "application/xhtml+xml") {
                    c.disconnect(); throw ActionException("that link is a web page, not a file: read the page (web.read) and use one of its download links")
                }
                val file = free(if (to.isEmpty() || to.endsWith("/") || target.isDirectory) { target.mkdirs(); File(target, fileName(c.url.toString(), c.contentType)) } else target)
                file.parentFile?.mkdirs()
                c to file
            }
            val id = "d${ids.incrementAndGet()}"
            val first = DownloadInfo(id, url, file.path, file.name, 0, c.contentLengthLong, "downloading")
            put(first)
            jobs[id] = scope.launch { run(first, c, file) }
            result("id" to id, "name" to file.name, "path" to file.path, "size" to (if (first.size > 0) readable(first.size) else "unknown"),
                "note" to "it downloads in the background; Jav tells the owner when it's done")
        },
        "status" to act { a ->
            val id = a.strOrNull("id")?.trim().orEmpty()
            val list = if (id.isNotEmpty()) listOfNotNull(downloads[id]) else downloads.values.sortedByDescending { it.startedAt }.take(10)
            if (id.isNotEmpty() && list.isEmpty()) throw ActionException("no download $id")
            result("downloads" to list.map(::map), "running" to downloads.values.count { it.state == "downloading" })
        },
        "cancel" to act { a ->
            val id = a.strOrNull("id")?.trim().orEmpty()
            val d = (if (id.isNotEmpty()) downloads[id] else downloads.values.filter { it.state == "downloading" }.maxByOrNull { it.startedAt })
                ?: throw ActionException(if (id.isNotEmpty()) "no download $id" else "nothing is downloading")
            if (d.state != "downloading") throw ActionException("${d.name} isn't downloading (${d.state})")
            jobs[d.id]?.cancel()
            put(d.copy(state = "cancelled"))
            result("cancelled" to d.name)
        },
    )

    private fun open(url: String): HttpURLConnection {
        var u = URL(url)
        repeat(8) {   // redirects by hand: HttpURLConnection won't follow http → https
            val c = u.openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 60_000; c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) Jav/0.1")
            if (c.responseCode in 300..399) {
                val loc = c.getHeaderField("Location") ?: return c
                c.disconnect(); u = URL(u, loc); return@repeat
            }
            return c
        }
        throw ActionException("too many redirects from $url")
    }

    private suspend fun run(first: DownloadInfo, c: HttpURLConnection, file: File) {
        val part = File(file.parentFile, file.name + ".part")
        var d = first
        try {
            c.inputStream.use { inp -> part.outputStream().use { out ->
                val buf = ByteArray(256 shl 10)
                var total = 0L; var lastAt = System.currentTimeMillis(); var lastBytes = 0L
                while (scope.isActive && jobs[d.id]?.isActive != false) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); total += n
                    val now = System.currentTimeMillis()
                    if (now - lastAt >= 1_000) {
                        val speed = (total - lastBytes) * 1000 / (now - lastAt)
                        d = d.copy(done = total, bytesPerSec = if (d.bytesPerSec == 0L) speed else (d.bytesPerSec * 2 + speed) / 3)
                        lastAt = now; lastBytes = total
                        if (downloads[d.id]?.state == "cancelled") return
                        put(d)
                    }
                }
                d = d.copy(done = total)
            } }
            if (downloads[d.id]?.state == "cancelled") return
            if (d.size > 0 && d.done < d.size) throw ActionException("the connection ended at ${readable(d.done)} of ${readable(d.size)}")
            val dest = if (file.exists()) free(file) else file   // its own .part is still there: free() would skip the name
            if (!part.renameTo(dest)) throw ActionException("can't write $dest")
            put(d.copy(state = "done", path = dest.path, name = dest.name, size = d.done))
        } catch (e: kotlinx.coroutines.CancellationException) {
            put((downloads[d.id] ?: d).copy(state = "cancelled"))
        } catch (e: Exception) {
            put(d.copy(state = "failed", error = e.message ?: e.toString()))
        } finally {
            c.disconnect()
            if (part.exists()) part.delete()
        }
    }

    /** A name not taken yet: "x.iso" → "x (1).iso". */
    private fun free(f: File): File {
        if (!f.exists() && !File(f.parentFile, f.name + ".part").exists()) return f
        val base = f.name.substringBeforeLast('.'); val ext = f.name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(1) { it + 1 }.map { File(f.parentFile, "$base ($it)$ext") }.first { !it.exists() && !File(it.parentFile, it.name + ".part").exists() }
    }

    companion object {
        fun readable(b: Long): String = when {
            b >= 1L shl 30 -> "%.1f GB".format(b / (1L shl 30).toDouble())
            b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
            b >= 1L shl 10 -> "%.0f KB".format(b / 1024.0)
            else -> "$b bytes"
        }
        fun spokenSeconds(s: Long): String = when {
            s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min"
            s >= 60 -> "${s / 60} min ${s % 60} s"
            else -> "$s s"
        }
    }
}
