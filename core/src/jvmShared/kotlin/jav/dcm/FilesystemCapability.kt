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

    private fun path(p: String): File = when {
        p == "~" -> home
        p.startsWith("~/") -> File(home, p.drop(2))
        else -> File(p)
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
        "mkdir" to act { a -> val f = path(a.str("path")); f.mkdirs(); result("path" to f.absolutePath, "dir" to f.isDirectory) },
        // Moves a file or folder inside the home folder (the brain may call this one): never overwrites, `to` may be a folder.
        "move" to act { a ->
            val from = path(a.str("from")).canonicalFile
            var to = path(a.str("to")).let { if (it.isDirectory) File(it, from.name) else it }.canonicalFile
            val root = home.canonicalFile
            fun inHome(f: File) = f.path == root.path || f.path.startsWith(root.path + File.separator)
            if (!inHome(from) || !inHome(to)) throw ActionException("only inside ${root.path}")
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
