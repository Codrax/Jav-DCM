package jav.link

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * A device dialing the proxy's HTTPS port: `wss://host:port/device`. The server certificate is self-signed and
 * accepted, but its fingerprint is captured for the handshake's channel binding (as on the TLS socket).
 * Returns the channel and that fingerprint.
 */
object WebSocketDial {
    suspend fun connect(host: String, port: Int, timeoutMs: Long = 10_000): Pair<FrameChannel, String> {
        val tm = object : X509TrustManager {
            @Volatile var fingerprint: String? = null
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) { fingerprint = TlsIdentity.fingerprint(chain[0]) }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val client = HttpClient(CIO) {
            install(WebSockets) { pingIntervalMillis = 20_000 }
            engine { https { trustManager = tm } }
        }
        val session = try {
            withTimeout(timeoutMs) { client.webSocketSession("wss://$host:$port/device") }
        } catch (e: Exception) {
            client.close(); throw LinkException("can't reach wss://$host:$port/device: ${e.message ?: e::class.simpleName}")
        }
        val fp = tm.fingerprint ?: run { client.close(); throw LinkException("no server certificate") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var ch: QueueFrameChannel
        ch = QueueFrameChannel("$host:$port", { session.send(Frame.Text(it)) }, {
            scope.launch { runCatching { session.close() }; client.close(); scope.cancel() }
        })
        scope.launch {
            try { for (f in session.incoming) if (f is Frame.Text) ch.deliver(f.readText()) }
            finally { ch.end(); client.close() }
        }
        return ch to fp
    }
}
