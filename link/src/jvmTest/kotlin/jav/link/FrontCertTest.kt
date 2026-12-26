package jav.link

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** The proxy behind a TLS front (nginx + Let's Encrypt): devices see the front's certificate (owner's setup). */
class FrontCertTest {
    private class Pipe(private val inbox: Channel<String>, private val out: Channel<String>) : FrameChannel {
        override val remoteAddress = "pipe"
        override suspend fun send(line: String) { out.send(line) }
        override suspend fun receive(timeoutMs: Long): String? =
            if (timeoutMs > 0) withTimeout(timeoutMs) { inbox.receiveCatching().getOrNull() } else inbox.receiveCatching().getOrNull()
        override fun close() { inbox.close(); out.close() }
    }

    private fun pair(): Pair<FrameChannel, FrameChannel> {
        val a = Channel<String>(16); val b = Channel<String>(16)
        return Pipe(a, b) to Pipe(b, a)
    }

    /** The device saw [seen]; the proxy has its own certificate OWN and the front certificate list [fronts]. */
    private fun link(seen: String, fronts: List<String>): Boolean = runBlocking {
        val (dev, prx) = pair()
        val key = Auth.newKey()
        coroutineScope {
            val d = async { runCatching { Link.handshake(dev, seen, LocalSide.Device("u1", "phone", "android", emptyList(), key), dialedByDevice = true, timeoutMs = 3_000) } }
            val p = async { runCatching { Link.handshake(prx, "OWN", LocalSide.Proxy("cap", { key }), dialedByDevice = true, timeoutMs = 3_000, frontFingerprints = { fronts }) } }
            val ok = d.await().isSuccess && p.await().isSuccess
            dev.close(); prx.close()
            ok
        }
    }

    @Test fun deviceThatSawTheFrontGetsIn() = assertTrue(link("FRONT", listOf("FRONT")))
    @Test fun directDeviceStillGetsInWithAFrontSet() = assertTrue(link("OWN", listOf("FRONT")))
    @Test fun withoutFrontCertTheFrontIsRefused() = assertEquals(false, link("FRONT", emptyList()))
    @Test fun aManInTheMiddleIsRefused() = assertEquals(false, link("EVIL", listOf("FRONT")))
}
