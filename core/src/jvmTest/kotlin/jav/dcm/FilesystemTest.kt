package jav.dcm

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FilesystemTest {
    private fun args(vararg p: Pair<String, String>) = JsonObject(p.associate { it.first to JsonPrimitive(it.second) })

    @Test fun createStaysInHomeAndNeverOverwrites() = runBlocking {
        val home = Files.createTempDirectory("jav-home").toFile()
        val fs = FilesystemCapability(home)
        val create = fs.actions.getValue("create")
        // "~Downloads" (no slash) is the home's Downloads, not a folder named "~Downloads" wherever it runs.
        val r = create(args("path" to "~Downloads/hello.txt", "text" to "hello world"))
        assertEquals(File(home, "Downloads/hello.txt").canonicalPath, r["path"]!!.jsonPrimitive.content)
        assertEquals("hello world\n", File(home, "Downloads/hello.txt").readText())
        assertFailsWith<ActionException> { create(args("path" to "~/Downloads/hello.txt", "text" to "again")) }
        assertFailsWith<ActionException> { create(args("path" to "/tmp/jav-outside.txt", "text" to "x")) }
        assertFailsWith<ActionException> { create(args("path" to "~/../outside.txt", "text" to "x")) }
        home.deleteRecursively(); Unit
    }

    // Owner: "I asked it to add something to the file" (there was no way to).
    @Test fun appendAddsALineToAnExistingTextFile() = runBlocking {
        val home = Files.createTempDirectory("jav-home").toFile()
        val fs = FilesystemCapability(home)
        val append = fs.actions.getValue("append")
        File(home, "notes.txt").writeText("milk")   // no newline at the end
        append(args("path" to "~/notes.txt", "text" to "eggs"))
        append(args("path" to "~/notes.txt", "text" to "bread\n"))
        assertEquals("milk\neggs\nbread\n", File(home, "notes.txt").readText())
        assertFailsWith<ActionException> { append(args("path" to "~/missing.txt", "text" to "x")) }
        File(home, "pic.bin").writeBytes(byteArrayOf(1, 0, 2))
        assertFailsWith<ActionException> { append(args("path" to "~/pic.bin", "text" to "x")) }
        assertFailsWith<ActionException> { append(args("path" to "/etc/hosts", "text" to "x")) }
        home.deleteRecursively(); Unit
    }

        @Test fun downloadsMeansTheFolderThatExists() = runBlocking {
        val home = Files.createTempDirectory("jav-home").toFile()
        File(home, "Download").mkdirs()   // Android's name
        val r = FilesystemCapability(home).actions.getValue("create")(args("path" to "~/Downloads/a.txt", "text" to "x"))
        assertEquals(File(home, "Download/a.txt").canonicalPath, r["path"]!!.jsonPrimitive.content)
        assertTrue(!File(home, "Downloads").exists())
        home.deleteRecursively(); Unit
    }

    @Test fun downloadNames() {
        assertEquals("Cat.jpg", fileName("https://upload.wikimedia.org/a/b/Cat.jpg?x=1", "image/jpeg"))
        assertEquals("photo.png", fileName("https://example.com/photo", "image/png"))
        assertEquals("download", fileName("https://example.com/", null))
        assertTrue(fileName("https://e.com/a%20b.jpg", null) == "a b.jpg")
    }
}
