package jav.dcm

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DownloadsTest {
    private fun args(vararg p: Pair<String, String>) = JsonObject(p.associate { it.first to JsonPrimitive(it.second) })

    // Owner: "download the latest CachyOS ISO … in the background, a progress bar".
    @Test fun downloadsInTheBackgroundWithProgress() = runBlocking<Unit> {
        val body = ByteArray(3 shl 20) { (it % 251).toByte() }
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/os.iso") { ex ->
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { out -> body.toList().chunked(256 shl 10).forEach { out.write(it.toByteArray()); out.flush(); Thread.sleep(150) } }
        }
        server.createContext("/page") { ex ->
            val b = "<html>hi</html>".toByteArray(); ex.responseHeaders.add("Content-Type", "text/html"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start()
        try {
            val home = Files.createTempDirectory("jav-home").toFile()
            val seen = mutableListOf<DownloadInfo>()
            val dl = DownloadsCapability(FilesystemCapability(home)::resolveInHome, listener = { seen += it })
            val base = "http://127.0.0.1:${server.address.port}"
            val r = dl.actions.getValue("start")(args("url" to "$base/os.iso"))
            val id = r["id"]!!.jsonPrimitive.content
            assertEquals("os.iso", r["name"]!!.jsonPrimitive.content)
            var state = ""
            repeat(100) { if (state != "done") { delay(100)
                val s = dl.actions.getValue("status")(args("id" to id))
                state = ((s["downloads"] as JsonArray)[0] as JsonObject)["state"]!!.jsonPrimitive.content } }
            assertEquals("done", state)
            val f = java.io.File(home, "Downloads/os.iso")
            assertTrue(f.readBytes().contentEquals(body))
            assertTrue(seen.any { it.state == "downloading" && it.done > 0 } && seen.last().state == "done", seen.map { it.state to it.done }.toString())
            assertFailsWith<ActionException> { dl.actions.getValue("start")(args("url" to "$base/page")) }
            // Never over an existing file.
            val r2 = dl.actions.getValue("start")(args("url" to "$base/os.iso"))
            assertEquals("os (1).iso", r2["name"]!!.jsonPrimitive.content)
            dl.actions.getValue("cancel")(args())
        } finally { server.stop(0) }
    }
}
