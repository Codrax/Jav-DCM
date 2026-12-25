package jav.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocket

/**
 * What a [Link] runs over: one JSON frame per message. Either a TLS socket (newline-delimited, the proxy dialing a
 * device, or the old device port 7721) or a WebSocket on the proxy's HTTPS port (`wss://proxy:7720/device`).
 */
interface FrameChannel {
    val remoteAddress: String
    suspend fun send(line: String)
    /** The next frame, or null once the channel is closed. With [timeoutMs] > 0, throws [LinkException] when nothing comes in time. */
    suspend fun receive(timeoutMs: Long = 0): String?
    fun close()
}

class SocketFrameChannel(private val socket: SSLSocket) : FrameChannel {
    override val remoteAddress: String = socket.remoteSocketAddress.toString().removePrefix("/")
    private val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
    private val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))

    override suspend fun send(line: String) = withContext(Dispatchers.IO) {
        synchronized(writer) { writer.write(line); writer.write("\n"); writer.flush() }
    }

    override suspend fun receive(timeoutMs: Long): String? = withContext(Dispatchers.IO) {
        socket.soTimeout = timeoutMs.toInt()
        try { reader.readLine() } catch (e: SocketTimeoutException) { throw LinkException("no answer in ${timeoutMs / 1000} s") }
        finally { runCatching { socket.soTimeout = 0 } }
    }

    override fun close() { runCatching { socket.close() } }
}

/**
 * Any message transport (a WebSocket session) as a [FrameChannel]: the transport hands frames in with [deliver]
 * and says [end] when it's gone; [sendFn] writes one frame out.
 */
class QueueFrameChannel(
    override val remoteAddress: String,
    private val sendFn: suspend (String) -> Unit,
    private val closeFn: () -> Unit,
) : FrameChannel {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    private val sendLock = Mutex()
    private val closed = CompletableDeferred<Unit>()

    fun deliver(line: String) { incoming.trySend(line) }
    fun end() { incoming.close(); closed.complete(Unit) }
    /** Suspends until the channel is closed (a WebSocket handler must stay open that long). */
    suspend fun awaitClosed() = closed.await()

    override suspend fun send(line: String) = sendLock.withLock { sendFn(line) }

    override suspend fun receive(timeoutMs: Long): String? {
        if (timeoutMs <= 0) return incoming.receiveCatching().getOrNull()
        val r = withTimeoutOrNull(timeoutMs) { incoming.receiveCatching() } ?: throw LinkException("no answer in ${timeoutMs / 1000} s")
        return r.getOrNull()
    }

    override fun close() {
        if (closed.isCompleted) return
        end()
        runCatching { closeFn() }
    }
}
