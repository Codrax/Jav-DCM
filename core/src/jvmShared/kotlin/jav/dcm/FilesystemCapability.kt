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
            // "/home/codrut/sync" for ~/Sync (owner: a folder search failed on the case): the same forgiving match.
            File(p).isAbsolute && !File(p).exists() && (p + "/").startsWith(home.path.trimEnd('/') + "/") ->
                inHomeFolder(p.removePrefix(home.path.trimEnd('/')))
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
        // Every part (owner: "sync" was ~/Sync): case, spaces, symbols and a plural "s" don't matter; an exact name wins.
        fun key(n: String) = SearchText.key(n).removeSuffix("s")
        var f = home
        for (part in parts) {
            val exact = File(f, part)
            // Folders only: a file name to create or change is taken as written.
            f = if (exact.exists()) exact else f.listFiles()?.firstOrNull { it.isDirectory && key(it.name) == key(part) } ?: exact
        }
        return f
    }

    /** A folder called [name] somewhere in home (the brain guessed where it is), nearest first; hidden folders skipped. */
    private fun folderNamed(name: String): File? {
        val want = SearchText.key(name).removeSuffix("s").ifEmpty { return null }
        val queue = ArrayDeque(listOf(home to 0)); var seen = 0
        while (queue.isNotEmpty() && seen < 50_000) {
            val (d, depth) = queue.removeFirst()
            for (c in d.listFiles()?.sortedBy { it.name } ?: continue) {
                seen++
                if (!c.isDirectory || c.name.startsWith(".") || java.nio.file.Files.isSymbolicLink(c.toPath())) continue
                if (SearchText.key(c.name).removeSuffix("s") == want) return c
                if (depth < 4) queue.addLast(c to depth + 1)
            }
        }
        return null
    }
    /** [p] as a folder, else a folder of that name elsewhere in home: (folder, note). */
    private fun folder(p: String): Pair<File, String?> {
        val dir = path(p)
        if (dir.isDirectory) return dir to null
        val other = folderNamed(dir.name) ?: throw ActionException("no folder $dir")
        return other to "there's no $dir: used ${other.path}"
    }

    /** A path the brain gave ("~/Downloads", "Downloads/x.iso"), inside home only (downloads use it too). */
    fun resolveInHome(p: String): File = inHome(path(p))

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

    /**
     * Files and folders whose names have every word of [query] ("tax invoice", "*.pdf", "holiday photos"), under
     * [dir] (owner: "search all my files in my home dir or whichever path I ask"). Hidden folders, caches and build
     * output are skipped unless the path points into them; newest first; stops after 8 s or 300 000 entries.
     */
    private fun search(dir: File, query: String, limit: Int): Pair<List<File>, Boolean> {
        val q = query.trim().lowercase()
        val glob = if ('*' in q || '?' in q) Regex(q.map { c -> when (c) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(c.toString()) } }.joinToString("")) else null
        // Forgiving (owner: "all searches in general, even files"): case, spaces, symbols, accents and "&" / "and" don't matter.
        val words = SearchText.words(query).map { if (it.length > 3) it.removeSuffix("s") else it }
        val skip = setOf("node_modules", "__pycache__", "build", ".git", ".gradle", ".cache", "cache", "Cache", ".local", "proc", "sys", "dev")
        val found = ArrayList<File>(); val queue = ArrayDeque(listOf(dir))
        val until = System.currentTimeMillis() + 8_000; var seen = 0; var cut = false
        while (queue.isNotEmpty()) {
            if (System.currentTimeMillis() > until || seen > 300_000) { cut = true; break }
            val d = queue.removeFirst()
            val entries = d.listFiles() ?: continue
            for (f in entries) {
                seen++
                val hit = if (glob != null) glob.matches(f.name.lowercase()) else words.isNotEmpty() && SearchText.key(f.name).let { n -> words.all { it in n } }
                if (hit) found += f
                if (f.isDirectory && !java.nio.file.Files.isSymbolicLink(f.toPath()) && !f.name.startsWith(".") && f.name !in skip) queue.addLast(f)
            }
        }
        return found.sortedByDescending { it.lastModified() }.take(limit) to cut
    }

    override val actions = mapOf(
        // query: words of the name or a pattern (*.pdf); path: where to look (default: home).
        "search" to act { a ->
            val (dir, moved) = withContext(Dispatchers.IO) { folder(a.strOrNull("path")?.takeIf { it.isNotBlank() } ?: "~") }
            val q = a.str("query")
            if (q.isBlank()) throw ActionException("query: what the file is called")
            val (hits, cut) = withContext(Dispatchers.IO) { search(dir, q, a.intOr("limit", 15)) }
            val day = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")
            result("searched" to dir.absolutePath, "found" to hits.size,
                "files" to hits.map { f ->
                    mapOf("path" to f.absolutePath, "dir" to f.isDirectory, "size" to if (f.isFile) f.length() else null,
                        "modified" to java.time.Instant.ofEpochMilli(f.lastModified()).atZone(java.time.ZoneId.systemDefault()).format(day))
                },
                "note" to listOfNotNull(moved, if (cut) "stopped early: a big folder; search a smaller one for more" else null).joinToString("; ").ifEmpty { null })
        },
        "list" to act { a ->
            val (dir, moved) = withContext(Dispatchers.IO) { folder(a.strOrNull("path") ?: "~") }
            val entries = withContext(Dispatchers.IO) { dir.listFiles() } ?: throw ActionException("can't list $dir")
            result("path" to dir.absolutePath, "note" to moved, "entries" to entries.sortedBy { it.name.lowercase() }.take(a.intOr("limit", 1000)).map {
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
            val bytes = a.strOrNull("base64")?.let { runCatching { it.unb64() }.getOrElse { throw ActionException("base64: not valid") } }
            val text = a.strOrNull("text") ?: ""
            // base64 (owner: saving an email's attachments): any file, written as it is.
            withContext(Dispatchers.IO) { f.parentFile?.mkdirs(); if (bytes != null) f.writeBytes(bytes) else f.writeText(if (text.isEmpty() || text.endsWith("\n")) text else text + "\n") }
            result("path" to f.path, "size" to f.length())
        },
        // Adds text at the end of an existing text file (the brain may call this one; owner: "add something to the file"):
        // inside home, on a new line, text files only (no NUL bytes in the first 8 KB), up to 20 MB.
        "append" to act { a ->
            val f = inHome(path(a.str("path")))
            if (f.isDirectory) throw ActionException("$f is a folder: give a file in it")
            if (!f.exists()) throw ActionException("no such file: $f (make a new one with filesystem.create)")
            val text = a.str("text")
            withContext(Dispatchers.IO) {
                if (f.length() > 20L shl 20) throw ActionException("$f is too big to edit")
                val head = f.inputStream().use { s -> ByteArray(8192).let { b -> b.copyOf(maxOf(0, s.read(b))) } }
                if (head.any { it == 0.toByte() }) throw ActionException("$f isn't a text file")
                val endsWithNewline = f.length() == 0L || java.io.RandomAccessFile(f, "r").use { r -> r.seek(f.length() - 1); r.read() == '\n'.code }
                f.appendText((if (endsWithNewline) "" else "\n") + text + if (text.endsWith("\n")) "" else "\n")
            }
            result("path" to f.path, "size" to f.length())
        },
        // Saves a web link to a file (the brain may call this one): http(s) only, inside home, `to` may be a folder,
        // never overwrites ("name (2).jpg"), at most 100 MB.
        "download" to act { a ->
            val url = a.str("url").trim()
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw ActionException("not a web link: $url")
            // An empty `to` (the brain's grammar sends every key) is ~/Downloads too (owner: it landed in ~ itself).
            val to = a.strOrNull("to")?.trim().orEmpty()
            val target = inHome(path(to.ifEmpty { "~/Downloads" }))
            val f = withContext(Dispatchers.IO) {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 15_000; c.readTimeout = 30_000; c.instanceFollowRedirects = true
                c.setRequestProperty("User-Agent", "Jav/0.1 (local voice assistant)")
                try {
                    if (c.responseCode !in 200..299) throw ActionException("${c.responseCode} from $url")
                    val file = free(if (target.isDirectory || to.isEmpty() || to.endsWith("/")) {
                        target.mkdirs()
                        File(target, fileName(url, c.contentType))
                    } else target)
                    file.parentFile?.mkdirs()
                    val part = File(file.parentFile, file.name + ".part")
                    try {
                        c.inputStream.use { inp -> part.outputStream().use { out ->
                            val buf = ByteArray(64 shl 10); var total = 0L
                            while (true) { val n = inp.read(buf); if (n < 0) break; total += n; out.write(buf, 0, n) }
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
        // path, or paths (several at once: one confirm popup for all of them, owner).
        "delete" to act { a ->
            val names = (a["paths"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                ?.takeIf { it.isNotEmpty() } ?: listOf(a.str("path"))
            val files = names.map { path(it) }
            files.forEach { f -> if (f.isDirectory && !a.boolOr("recursive", false) && (f.list()?.isNotEmpty() == true)) throw ActionException("$f: folder not empty (recursive=true)") }
            val done = withContext(Dispatchers.IO) { files.filter { f -> if (f.isDirectory) f.deleteRecursively() else f.delete() } }
            if (names.size == 1) result("deleted" to done.isNotEmpty()) else result("deleted" to done.size, "of" to names.size, "paths" to done.map { it.path })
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
