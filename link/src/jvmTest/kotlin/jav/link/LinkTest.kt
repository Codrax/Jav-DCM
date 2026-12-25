package jav.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LinkTest {
    private val dir: File = Files.createTempDirectory("jav-link").toFile()
    private val proxyId = TlsIdentity.loadOrCreate(File(dir, "proxy.p12"), "proxy")
    private val deviceId = TlsIdentity.loadOrCreate(File(dir, "device.p12"), "device")
    private val uuid = Auth.newUuid()
    private val key = Auth.newKey()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterTest fun cleanup() { scope.cancel(); dir.deleteRecursively() }

    private fun device(k: String = key) = LocalSide.Device(uuid, "test", "jvm", listOf("echo"), k)
    private fun proxy(known: Map<String, String> = mapOf(uuid to key), expect: String? = null) =
        LocalSide.Proxy("proxy-1", { known[it.uuid] }, expect)

    /** acceptor = proxy, dialer = device. Returns (proxy link, device link). */
    private fun deviceDials(dev: LocalSide.Device, prx: LocalSide.Proxy, via: TlsIdentity = proxyId) = runBlocking {
        val server = via.serverSocket("127.0.0.1", 0)
        val accepted = async(Dispatchers.IO) {
            val s = server.accept() as SSLSocket
            Link.handshake(s, proxyId.fingerprint, prx, dialedByDevice = true)
        }
        try {
            val (sock, fp) = withContext(Dispatchers.IO) { deviceId.connect("127.0.0.1", server.localPort) }
            val d = Link.handshake(sock, fp, dev, dialedByDevice = true)
            accepted.await() to d
        } finally {
            server.close()
        }
    }

    @Test fun handshakeAndRequest() = runBlocking {
        val (p, d) = deviceDials(device(), proxy())
        assertEquals(uuid, p.peer.uuid)
        assertEquals("proxy-1", d.peer.uuid)
        d.start(scope, onRequest = { f -> Frame("res", ok = true, data = buildJsonObject { put("echo", f.args!!["x"]!!) }) })
        p.start(scope)
        val res = p.request("echo", buildJsonObject { put("x", JsonPrimitive("hi")) })
        assertEquals("hi", res.data!!["echo"]!!.jsonPrimitive.content)
        p.close("done")
    }

    @Test fun proxyDialsDevice() = runBlocking {
        val server = deviceId.serverSocket("127.0.0.1", 0)
        val accepted = async(Dispatchers.IO) {
            Link.handshake(server.accept() as SSLSocket, deviceId.fingerprint, device(), dialedByDevice = false)
        }
        val (sock, fp) = withContext(Dispatchers.IO) { proxyId.connect("127.0.0.1", server.localPort) }
        val p = Link.handshake(sock, fp, proxy(expect = uuid), dialedByDevice = false)
        val d = accepted.await()
        server.close()
        assertEquals(uuid, p.peer.uuid)
        assertTrue(!d.dialedByDevice)
    }

    @Test fun wrongKeyIsRejected() {
        assertFailsWith<LinkException> { deviceDials(device(k = Auth.newKey()), proxy()) }
    }

    @Test fun unknownDeviceIsRejected() {
        assertFailsWith<LinkException> { deviceDials(device(), proxy(known = emptyMap())) }
    }

    /** Someone in the middle with their own certificate relays every line: both sides must refuse. */
    @Test fun relayInTheMiddleIsDetected() = runBlocking {
        val mitmId = TlsIdentity.loadOrCreate(File(dir, "mitm.p12"), "mitm")
        val proxyServer = proxyId.serverSocket("127.0.0.1", 0)
        val mitmServer = mitmId.serverSocket("127.0.0.1", 0)
        val proxySide = async(Dispatchers.IO) {
            runCatching { Link.handshake(proxyServer.accept() as SSLSocket, proxyId.fingerprint, proxy(), dialedByDevice = true) }
        }
        thread {
            val fromDevice = mitmServer.accept()
            val (toProxy, _) = mitmId.connect("127.0.0.1", proxyServer.localPort)
            thread { runCatching { fromDevice.inputStream.copyTo(toProxy.outputStream) } }
            runCatching { toProxy.inputStream.copyTo(fromDevice.outputStream) }
        }
        val deviceSide = runCatching {
            val (sock, fp) = withContext(Dispatchers.IO) { deviceId.connect("127.0.0.1", mitmServer.localPort) }
            Link.handshake(sock, fp, device(), dialedByDevice = true)
        }
        assertTrue(deviceSide.isFailure, "device must refuse")
        assertTrue(proxySide.await().isFailure, "proxy must refuse")
        proxyServer.close(); mitmServer.close()
    }

    @Test fun identityIsReloaded() {
        val again = TlsIdentity.loadOrCreate(File(dir, "proxy.p12"), "proxy")
        assertEquals(proxyId.fingerprint, again.fingerprint)
    }
}
