package jav.dcm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Files, via java.io (same on desktop and Android). `~` = [home]. */
open class FilesystemCapability(
    private val home: File,
    private val reason: () -> String? = { null },
) : Capability("filesystem", "Files", "List, read and write files") {
    override fun unavailableReason() = reason()

    private fun path(p0: String): File {
        val p = p0.trim().replace("\$HOME", "~")
        return when {
            p == "~" -> home
            p.startsWith("~/") || p.startsWith("~\\") -> inHomeFolder(p.drop(2))
            p.startsWith("~") -> inHomeFolder(p.drop(1))   // "~Downloads": the brain dropped the slash
            else -> File(p)
        }
    }

    /**
     * `rest` under home, with its first folder matched to one that exists: "Downloads" is "Download" on Android,
     * "downloads" is "Downloads" on a PC (the brain says it however it likes; a new look-alike folder is never made).
     */
    private fun inHomeFolder(rest: String): File {
        val parts = rest.split('/', '\\').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return home
        val first = parts[0]
        fun key(n: String) = n.lowercase().removeSuffix("s")
        val match = if (File(home, first).exists()) first
            else home.listFiles()?.firstOrNull { it.isDirectory && key(it.name) == key(first) }?.name ?: first
        return File(home, (listOf(match) + parts.drop(1)).joinToString(File.separator))
    }

    /** For the actions the brain may call: only inside the home folder. */
    private fun inHome(f0: File): File {
        val f = f0.canonicalFile
        val root = home.canonicalFile
        if (f.path != root.path && !f.path.startsWith(root.path + File.separator)) throw ActionException("only inside ${root.path}")
        return f
    }

    /** [f], or "name (2).ext", "name (3).ext"… when it exists: never overwrites. */
    private fun free(f: File): File {
        if (!f.exists()) return f
        val base = f.nameWithoutExtension; val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        return (2..999).asSequence().map { File(f.parentFile, "$base ($it)$ext") }.first { !it.exists() }
    }

    override val actions = mapOf(
        "list" to act { a ->
            val dir = path(a.strOrNull("path") ?: "~")
            val entries = withContext(Dispatchers.IO) { dir.listFiles() } ?: throw ActionException("can't list $dir")
            result("path" to dir.absolutePath, "entries" to entries.sortedBy { it.name.lowercase() }.take(a.intOr("limit", 1000)).map {
                mapOf("name" to it.name, "dir" to it.isDirectory, "size" to it.length(), "modified" to it.lastModified())
            })
        },
        "stat" to act { a ->
            val f = path(a.str("path"))
            result("path" to f.absolutePath, "exists" to f.exists(), "dir" to f.isDirectory, "size" to f.length(), "modified" to f.lastModified())
        },
        "read" to act { a ->
            val f = path(a.str("path"))
            val max = a.intOr("maxBytes", 4 shl 20)
            if (!f.isFile) throw ActionException("not a file: $f")
            if (f.length() > max) throw ActionException("${f.length()} bytes > maxBytes $max")
            val bytes = withContext(Dispatchers.IO) { f.readBytes() }
            val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
            result("path" to f.absolutePath, "size" to bytes.size, "text" to text, "base64" to if (text == null) bytes.b64() else null)
        },
        "write" to act { a ->
            val f = path(a.str("path"))
            val bytes = a.strOrNull("text")?.toByteArray() ?: a.strOrNull("base64")?.unb64() ?: throw ActionException("text or base64")
            withContext(Dispatchers.IO) {
                f.absoluteFile.parentFile?.mkdirs()
                if (a.boolOr("append", false)) f.appendBytes(bytes) else f.writeBytes(bytes)
            }
            result("path" to f.absolutePath, "size" to f.length())
        },
        // A new text file (the brain may call this one): inside home, never over an existing file.
        "create" to act { a ->
            val f = inHome(path(a.str("path")))
            if (f.isDirectory) throw ActionException("$f is a folder: give a file name in it")
            if (f.exists()) throw ActionException("already exists: $f")
            val text = a.strOrNull("text") ?: ""
            withContext(Dispatchers.IO) { f.parentFile?.mkdirs(); f.writeText(if (text.isEmpty() || text.endsWith("\n")) text else text + "\n") }
            result("path" to f.path, "size" to f.length())
        },
        // Saves a web link to a file (the brain may call this one): http(s) only, inside home, `to` may be a folder,
        // never overwrites ("name (2).jpg"), at most 100 MB.
        "download" to act { a ->
            val url = a.str("url").trim()
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw ActionException("not a web link: $url")
            val target = inHome(path(a.strOrNull("to") ?: "~/Downloads"))
            val f = withContext(Dispatchers.IO) {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 15_000; c.readTimeout = 30_000; c.instanceFollowRedirects = true
                c.setRequestProperty("User-Agent", "Jav/0.1 (local voice assistant)")
                try {
                    if (c.responseCode !in 200..299) throw ActionException("${c.responseCode} from $url")
                    val max = 100L shl 20
                    if (c.contentLengthLong > max) throw ActionException("bigger than 100 MB")
                    val file = free(if (target.isDirectory || a.strOrNull("to").isNullOrBlank() || a.str("to").endsWith("/")) {
                        target.mkdirs()
                        File(target, fileName(url, c.contentType))
                    } else target)
                    file.parentFile?.mkdirs()
                    val part = File(file.parentFile, file.name + ".part")
                    try {
                        c.inputStream.use { inp -> part.outputStream().use { out ->
                            val buf = ByteArray(64 shl 10); var total = 0L
                            while (true) { val n = inp.read(buf); if (n < 0) break; total += n; if (total > max) throw ActionException("bigger than 100 MB"); out.write(buf, 0, n) }
                        } }
                        if (!part.renameTo(file)) throw ActionException("can't write $file")
                    } finally { part.delete() }
                    file
                } finally { c.disconnect() }
            }
            result("path" to f.path, "size" to f.length())
        },
        "mkdir" to act { a -> val f = path(a.str("path")); f.mkdirs(); result("path" to f.absolutePath, "dir" to f.isDirectory) },
        // Moves a file or folder inside the home folder (the brain may call this one): never overwrites, `to` may be a folder.
        "move" to act { a ->
            val from = inHome(path(a.str("from")))
            val to = inHome(path(a.str("to")).let { if (it.isDirectory) File(it, from.name) else it })
            if (!from.exists()) throw ActionException("not found: $from" + (from.parentFile?.list()?.take(8)?.let { " (there: ${it.joinToString()})" } ?: ""))
            if (to.exists()) throw ActionException("already exists: $to")
            if (to.path.startsWith(from.path + File.separator)) throw ActionException("can't move a folder into itself")
            withContext(Dispatchers.IO) {
                to.parentFile?.mkdirs()
                if (!from.renameTo(to)) { from.copyRecursively(to); from.deleteRecursively() }
            }
            result("from" to from.path, "to" to to.path)
        },
        "delete" to act { a ->
            val f = path(a.str("path"))
            if (f.isDirectory && !a.boolOr("recursive", false) && (f.list()?.isNotEmpty() == true)) throw ActionException("directory not empty (recursive=true)")
            val ok = withContext(Dispatchers.IO) { if (f.isDirectory) f.deleteRecursively() else f.delete() }
            result("deleted" to ok)
        },
    )
}

/** A file name for a download: the link's last part (no query), with an extension from the content type when it has none. */
internal fun fileName(url: String, contentType: String?): String {
    val path = runCatching { java.net.URI(url).rawPath }.getOrNull().orEmpty()
    val last = runCatching { java.net.URLDecoder.decode(path.trimEnd('/').substringAfterLast('/').replace("+", "%2B"), "UTF-8") }.getOrDefault("")
    val clean = last.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").take(120).ifBlank { "download" }
    if (clean.contains('.')) return clean
    val ext = when (contentType?.substringBefore(';')?.trim()?.lowercase()) {
        "image/jpeg" -> ".jpg"; "image/png" -> ".png"; "image/webp" -> ".webp"; "image/gif" -> ".gif"; "image/svg+xml" -> ".svg"
        "text/html" -> ".html"; "text/plain" -> ".txt"; "application/pdf" -> ".pdf"; "application/json" -> ".json"
        else -> ""
    }
    return clean + ext
}
