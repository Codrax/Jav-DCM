package jav.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

class LinkException(message: String) : Exception(message)

/** This side of the handshake. */
sealed interface LocalSide {
    /** A device knows its own identity and key. */
    class Device(val uuid: String, val name: String, val platform: String, val caps: List<String>, val key: String) : LocalSide

    /**
     * The proxy looks the device's key up from its hello (uuid, name, platform; [keyFor] returns null for unknown devices).
     * When the proxy dialed a configured host, [expectUuid] is the device it meant to reach.
     */
    class Proxy(val id: String, val keyFor: (hello: Frame) -> String?, val expectUuid: String? = null) : LocalSide
}

/**
 * An authenticated link between a device and the proxy. Symmetric: either side may have dialed.
 * After [handshake], call [start]; then the proxy sends requests with [request] and the device answers them.
 */
class Link private constructor(
    private val channel: FrameChannel,
    /** The other side's hello (device: uuid, name, platform, caps; proxy: its id). */
    val peer: Frame,
    /** True if the device opened the TCP connection (device → proxy), false if the proxy dialed the device. */
    val dialedByDevice: Boolean,
    val remoteAddress: String,
) {
    val openedAt: Long = System.currentTimeMillis()
    @Volatile var lastReceived: Long = openedAt
        private set
    private val closed = AtomicBoolean(false)
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<Frame>>()
    private var onClosed: (Link, String) -> Unit = { _, _ -> }
    @Volatile var closeReason: String? = null
        private set
    val isOpen get() = !closed.get()

    /** Starts reading. [onRequest] answers proxy requests (device side); [onEvent] gets device events (proxy side). */
    fun start(
        scope: CoroutineScope,
        onRequest: suspend (Frame) -> Frame = { Frame("res", ok = false, error = "this side takes no requests") },
        onEvent: (Frame) -> Unit = {},
        onClosed: (Link, String) -> Unit = { _, _ -> },
    ) {
        this.onClosed = onClosed
        scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !closed.get()) {
                    val line = channel.receive() ?: break
                    lastReceived = System.currentTimeMillis()
                    val f = try { LinkJson.decodeFromString(Frame.serializer(), line) } catch (e: Exception) { continue }
                    when (f.t) {
                        "req" -> scope.launch {
                            val res = try { onRequest(f) } catch (e: Exception) {
                                Frame("res", ok = false, error = e.message ?: e::class.simpleName)
                            }
                            runCatching { send(res.copy(t = "res", id = f.id)) }
                        }
                        "res" -> f.id?.let { pending.remove(it)?.complete(f) }
                        "ping" -> runCatching { send(Frame("pong")) }
                        "pong" -> {}
                        "event" -> onEvent(f)
                        "error" -> { close("peer: ${f.error}"); return@launch }
                    }
                }
                close("connection closed")
            } catch (e: Exception) {
                close(e.message ?: e::class.simpleName ?: "read error")
            }
        }
        scope.launch {
            while (isActive && !closed.get()) {
                delay(PING_MS)
                if (System.currentTimeMillis() - lastReceived > DEAD_MS) { close("no reply for ${DEAD_MS / 1000} s"); break }
                runCatching { send(Frame("ping")) }
            }
        }
    }

    /** Proxy side: asks the device to run [action]. Throws [LinkException] on error, timeout or a closed link. */
    suspend fun request(action: String, args: JsonObject, timeoutMs: Long = 30_000): Frame {
        if (closed.get()) throw LinkException("link closed")
        val id = nextId.getAndIncrement()
        val d = CompletableDeferred<Frame>()
        pending[id] = d
        try {
            send(Frame("req", id = id, action = action, args = args))
            return try {
                withTimeout(timeoutMs) { d.await() }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw LinkException("no answer in ${timeoutMs / 1000} s")
            }
        } finally {
            pending.remove(id)
        }
    }

    /** Device side: an unsolicited message for the proxy. */
    suspend fun event(name: String, data: JsonObject) = send(Frame("event", action = name, data = data))

    fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        closeReason = reason
        channel.close()
        pending.values.forEach { it.completeExceptionally(LinkException("link closed: $reason")) }
        pending.clear()
        onClosed(this, reason)
    }

    private suspend fun send(f: Frame) = channel.send(LinkJson.encodeToString(Frame.serializer(), f))

    override fun toString() = "Link(${peer.role} ${peer.uuid} @ $remoteAddress, ${if (dialedByDevice) "device dialed" else "proxy dialed"})"

    companion object {
        const val PING_MS = 20_000L
        const val DEAD_MS = 65_000L

        /**
         * Runs the hello / auth exchange on a connected TLS socket. [serverFingerprint]: the fingerprint of the
         * TLS server certificate of this connection (the dialer's captured one, or the acceptor's own).
         * Closes the socket and throws [LinkException] if the other side can't prove it knows the key.
         */
        suspend fun handshake(
            socket: SSLSocket, serverFingerprint: String, local: LocalSide, dialedByDevice: Boolean, timeoutMs: Int = 10_000,
        ): Link = handshake(SocketFrameChannel(socket), serverFingerprint, local, dialedByDevice, timeoutMs)

        /** The same over any [FrameChannel] (a WebSocket on the proxy's HTTPS port). */
        /**
         * [frontFingerprints] (proxy side, device-dialed links): certificates of a TLS front such as nginx (owner: the proxy
         * behind nginx with a Let's Encrypt certificate). The device then saw the front's certificate, not ours: the proxy
         * reads the device's proof first, finds which certificate it was made with ([serverFingerprint] or one of these)
         * and answers with the same. A man in the middle has yet another certificate, so neither matches.
         */
        suspend fun handshake(
            channel: FrameChannel, serverFingerprint: String, local: LocalSide, dialedByDevice: Boolean, timeoutMs: Int = 10_000,
            frontFingerprints: () -> List<String> = { emptyList() },
        ): Link = withContext(Dispatchers.IO) {
            val remote = channel.remoteAddress
            suspend fun send(f: Frame) = channel.send(LinkJson.encodeToString(Frame.serializer(), f))
            suspend fun read(expect: String): Frame {
                val line = channel.receive(timeoutMs.toLong()) ?: throw LinkException("connection closed during handshake")
                val f = LinkJson.decodeFromString(Frame.serializer(), line)
                if (f.t == "error") throw LinkException("peer refused: ${f.error}")
                if (f.t != expect) throw LinkException("expected $expect, got ${f.t}")
                return f
            }
            suspend fun fail(msg: String): Nothing {
                runCatching { send(Frame("error", error = msg)) }
                throw LinkException(msg)
            }
            try {
                val myNonce = Auth.newNonce()
                val myRole = if (local is LocalSide.Device) Roles.DEVICE else Roles.PROXY
                send(when (local) {
                    is LocalSide.Device -> Frame("hello", v = LINK_VERSION, role = Roles.DEVICE, uuid = local.uuid, name = local.name,
                        platform = local.platform, caps = local.caps, nonce = myNonce)
                    is LocalSide.Proxy -> Frame("hello", v = LINK_VERSION, role = Roles.PROXY, uuid = local.id, nonce = myNonce)
                })
                val peer = read("hello")
                val peerNonce = peer.nonce ?: fail("hello without nonce")
                val key: String = when (local) {
                    is LocalSide.Device -> {
                        if (peer.role != Roles.PROXY) fail("expected a proxy, got ${peer.role}")
                        local.key
                    }
                    is LocalSide.Proxy -> {
                        if (peer.role != Roles.DEVICE) fail("expected a device, got ${peer.role}")
                        val uuid = peer.uuid ?: fail("hello without uuid")
                        if (local.expectUuid != null && local.expectUuid != uuid) fail("expected device ${local.expectUuid}, this is $uuid")
                        local.keyFor(peer) ?: fail("unknown device $uuid (add it to the proxy's device list)")
                    }
                }
                val (deviceNonce, proxyNonce) = if (myRole == Roles.DEVICE) myNonce to peerNonce else peerNonce to myNonce
                val peerRole = if (myRole == Roles.DEVICE) Roles.PROXY else Roles.DEVICE
                val fronts = if (local is LocalSide.Proxy && dialedByDevice) frontFingerprints() else emptyList()
                if (fronts.isEmpty()) {
                    send(Frame("auth", mac = Auth.mac(key, myRole, deviceNonce, proxyNonce, serverFingerprint)))
                    val auth = read("auth")
                    val expected = Auth.mac(key, peerRole, deviceNonce, proxyNonce, serverFingerprint)
                    if (auth.mac == null || !Auth.equal(auth.mac, expected)) fail("authentication failed (wrong key, or someone in the middle)")
                } else {
                    // The device proves itself first (it sends without waiting); then we answer with the certificate it saw.
                    val auth = read("auth")
                    val seen = (listOf(serverFingerprint) + fronts).firstOrNull { fp ->
                        auth.mac != null && Auth.equal(auth.mac, Auth.mac(key, peerRole, deviceNonce, proxyNonce, fp))
                    } ?: fail("authentication failed (wrong key, or someone in the middle)")
                    send(Frame("auth", mac = Auth.mac(key, myRole, deviceNonce, proxyNonce, seen)))
                }
                send(Frame("ready"))
                read("ready")
                Link(channel, peer, dialedByDevice, remote)
            } catch (e: Exception) {
                channel.close()
                throw e as? LinkException ?: LinkException(e.message ?: e::class.simpleName ?: "handshake failed")
            }
        }

        /**
         * Which of two links to the same peer survives when both sides dialed at once. Both ends apply the same rule,
         * so they converge on the same connection: prefer device-dialed links, else keep the existing one unless it's stale.
         */
        fun replaces(new: Link, current: Link?): Boolean = when {
            current == null || !current.isOpen -> true
            new.dialedByDevice && !current.dialedByDevice -> true
            !new.dialedByDevice && current.dialedByDevice -> false
            else -> System.currentTimeMillis() - current.lastReceived > PING_MS + 5_000
        }
    }
}
