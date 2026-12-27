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

class LevelsTest {
    private val fs = FilesystemCapability(Files.createTempDirectory("jav-home").toFile())

    @Test fun defaultsAndOverrides() {
        val c = DcmConfig("u", "k".repeat(16), "PC")
        assertEquals(Levels.ON, c.level(fs))
        assertEquals(Levels.ASK, c.actionLevel(fs, "delete"))
        assertEquals(Levels.ON, c.actionLevel(fs, "read"))
        val off = c.copy(levels = mapOf("filesystem" to "off"))
        assertEquals(Levels.OFF, off.actionLevel(fs, "read"))
        val askAll = c.copy(levels = mapOf("filesystem" to "ask", "filesystem.delete" to "on"))
        assertEquals(Levels.ASK, askAll.actionLevel(fs, "delete"), "never above its capability")
        assertEquals(Levels.ON, c.copy(levels = mapOf("filesystem.delete" to "on")).actionLevel(fs, "delete"))
        // No popup (the standalone DCM): switches only, an enabled capability's actions are all on.
        assertEquals(Levels.OFF, c.actionLevel(fs, "delete", ask = false), "no popup: an Ask default is off")
        assertEquals(Levels.ON, c.actionLevel(fs, "read", ask = false))
        assertEquals(Levels.ON, c.copy(levels = mapOf("filesystem.delete" to "on")).actionLevel(fs, "delete", ask = false))
        // Power off: Ask with Javy's popup, off without one (it used to count as on there).
        val power = object : Capability("poweroff", "Power off", "", enabledByDefault = false) { override val actions = emptyMap<String, Action>() }
        assertEquals(Levels.ASK, c.level(power)); assertEquals(Levels.OFF, c.level(power, ask = false))
        assertEquals(false, c.isEnabled(power, ask = false)); assertEquals(Levels.OFF, c.actionLevel(power, "now", ask = false))
        assertEquals(Levels.OFF, off.actionLevel(fs, "delete", ask = false))
        // The old switches still count until a level is set.
        assertEquals(Levels.OFF, c.copy(capabilities = mapOf("filesystem" to false)).level(fs))
    }

    @Test fun iniRoundTrip() {
        val f = File(Files.createTempDirectory("jav-conf").toFile(), "dcm.conf")
        val c = DcmConfig("123e4567-e89b-42d3-a456-426614174000", "k".repeat(32), "PC", levels = mapOf("filesystem.delete" to "on", "filesystem" to "ask"))
        DcmConfigFile.save(f, c, listOf(fs))
        val (back, _) = DcmConfigFile.load(f, "x")
        assertEquals(Levels.ASK, back.level(fs)); assertEquals(Levels.ASK, back.actionLevel(fs, "delete"))
        assertEquals("on", back.levels["filesystem.delete"])
    }

    @Test fun confirmTexts() {
        assertEquals("Delete these 2 files and folders?\n~/a.txt\n~/b", ConfirmRequest.describe("filesystem.delete",
            JsonObject(mapOf("paths" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("~/a.txt"), JsonPrimitive("~/b")))))))
        assertEquals("Delete ~/a.txt?", ConfirmRequest.describe("filesystem.delete", JsonObject(mapOf("path" to JsonPrimitive("~/a.txt")))))
    }
}

class AskTest {
    @Test fun askNeedsTheOwnersOk() = runBlocking {
        val home = Files.createTempDirectory("jav-home").toFile()
        File(home, "a.txt").writeText("x"); File(home, "b.txt").writeText("y")
        val id = jav.link.TlsIdentity.loadOrCreate(File(home, "id.p12"), "test")
        val e = DcmEngine(DcmConfig("123e4567-e89b-42d3-a456-426614174000", "k".repeat(32), "PC"), id, "linux", listOf(FilesystemCapability(home)))
        val args = JsonObject(mapOf("paths" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("~/a.txt"), JsonPrimitive("~/b.txt")))))
        var asked = ""
        e.confirm = { asked = it.text; false }
        assertFailsWith<ActionException> { e.run("filesystem.delete", args) }
        assertTrue(File(home, "a.txt").exists())
        assertTrue(asked.startsWith("Delete these 2 files"), asked)
        e.confirm = { true }
        e.run("filesystem.delete", args)
        assertTrue(!File(home, "a.txt").exists() && !File(home, "b.txt").exists())
        // Disabled: not announced at all.
        e.setLevel("filesystem.delete", "off")
        assertTrue("filesystem.delete" !in e.capabilityInfo().first().actions)
        e.close(); home.deleteRecursively(); Unit
    }
}

class ProxyUrlTest {
    private val c = DcmConfig(uuid = "u", name = "n", key = "k")
    @Test fun urls() {
        kotlin.test.assertEquals("x.example" to 443, c.withProxyUrl("https://x.example/").let { it.proxyHost to it.proxyPort })
        kotlin.test.assertEquals("x.example" to 7720, c.withProxyUrl("wss://x.example:7720/device").let { it.proxyHost to it.proxyPort })
        kotlin.test.assertEquals("10.0.0.2" to 7720, c.withProxyUrl("10.0.0.2").let { it.proxyHost to it.proxyPort })
        kotlin.test.assertEquals("", c.withProxyUrl("  ").proxyHost)
        kotlin.test.assertEquals("https://x.example", c.withProxyUrl("https://x.example").proxyUrl())
        kotlin.test.assertEquals("https://x.example:7720", c.withProxyUrl("x.example:7720").proxyUrl())
        for (bad in listOf("not a url://", "a b", "host:99999")) kotlin.test.assertFailsWith<IllegalArgumentException>(bad) { c.withProxyUrl(bad) }
    }
    @Test fun oldKeysStillLoad() {
        val f = java.io.File.createTempFile("dcm", ".conf").apply { deleteOnExit() }
        f.writeText("[dcm]\nuuid=u\nname=n\nkey=k\nproxy_host=old.example\nproxy_port=7720\n")
        kotlin.test.assertEquals("https://old.example:7720", DcmConfigFile.load(f, "h").first.proxyUrl())
        f.writeText("[dcm]\nuuid=u\nname=n\nkey=k\nproxy=https://new.example\n")
        kotlin.test.assertEquals("new.example" to 443, DcmConfigFile.load(f, "h").first.let { it.proxyHost to it.proxyPort })
    }
}

class DefaultsNotPinnedTest {
    @Test fun unsetCapabilitiesAreComments() {
        val power = object : Capability("poweroff", "Power off", "", enabledByDefault = false) { override val actions = emptyMap<String, Action>() }
        val f = java.io.File.createTempFile("dcm", ".conf").apply { deleteOnExit() }
        val c = DcmConfig(uuid = "a0841223-c22e-4620-9e10-73c45db472e9", name = "n", key = "kkkkkkkkkkkkkkkkkkkk")
        DcmConfigFile.save(f, c, listOf(power), ask = false)
        assert("#poweroff=off" in f.readText()) { f.readText() }
        val back = DcmConfigFile.load(f, "h").first
        assertEquals(Levels.ASK, back.level(power)); assertEquals(Levels.OFF, back.level(power, ask = false))
        DcmConfigFile.save(f, back.copy(levels = mapOf("poweroff" to "on")), listOf(power), ask = false)
        assertEquals(Levels.ON, DcmConfigFile.load(f, "h").first.level(power))
    }

    @Test fun everyActionIsListed() {
        val noop: Action = { it }
        val mail = object : Capability("email", "Email", "") {
            override val actions = mapOf("read" to noop, "send" to noop)
        }
        val f = java.io.File.createTempFile("dcm", ".conf").apply { deleteOnExit() }
        val c = DcmConfig(uuid = "a0841223-c22e-4620-9e10-73c45db472e9", name = "n", key = "kkkkkkkkkkkkkkkkkkkk", levels = mapOf("email" to "on"))
        DcmConfigFile.save(f, c, listOf(mail), ask = true)
        val t = f.readText()
        assert("email=on" in t && "#email.read=on" in t && "#email.send=off" in t) { t }
        DcmConfigFile.save(f, c.copy(levels = c.levels + ("email.send" to "ask")), listOf(mail), ask = true)
        assert("\nemail.send=ask" in f.readText()) { f.readText() }
        assertEquals(Levels.ASK, DcmConfigFile.load(f, "h").first.actionLevel(mail, "send"))
    }

    // Owner: "find my CV, it should be somewhere in the sync folder": the brain asked for /home/…/sync, the folder is ~/Sync
    // ("no folder"), and it searched the whole home instead.
    @Test fun foldersMatchLooselyAndAreFoundByName() = runBlocking {
        fun args(vararg p: Pair<String, String>) = JsonObject(p.associate { it.first to JsonPrimitive(it.second) })
        val home = Files.createTempDirectory("jav-home").toFile()
        val fs = FilesystemCapability(home)
        val search = fs.actions.getValue("search")
        File(home, "Sync/Work").mkdirs(); File(home, "Sync/Work/Codrut CV.pdf").writeText("x")
        File(home, "Repositories/old").mkdirs(); File(home, "Repositories/old/Lab_CV.pdf").writeText("x")
        val r = search(args("query" to "CV", "path" to "${home.path}/sync"))
        assertEquals(File(home, "Sync").canonicalPath, File(r["searched"]!!.jsonPrimitive.content).canonicalPath)
        assertEquals(1, r["found"]!!.jsonPrimitive.content.toInt())
        // Not where the brain guessed: the folder of that name elsewhere in home.
        val w = search(args("query" to "CV", "path" to "~/Documents/work"))
        assertEquals(File(home, "Sync/Work").canonicalPath, File(w["searched"]!!.jsonPrimitive.content).canonicalPath)
        assertTrue(w["note"]!!.jsonPrimitive.content.contains("used"))
        assertFailsWith<ActionException> { search(args("query" to "CV", "path" to "~/Nowhere")) }
        home.deleteRecursively(); Unit
    }
}
