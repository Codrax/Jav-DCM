package jav.dcm

import jav.link.Frame
import jav.link.Link
import jav.link.LinkException
import jav.link.LocalSide
import jav.link.TlsIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import java.net.ServerSocket
import javax.net.ssl.SSLSocket

enum class LogLevel { DEBUG, INFO, WARN, ERROR }
data class LogEntry(val time: Long, val level: LogLevel, val message: String)

/** One action the proxy made this device do: what the owner sees (the "visible indicator" and audit log). */
data class ActionRecord(
    val time: Long, val action: String, val args: String, val ok: Boolean, val error: String?, val ms: Long, val summary: String,
)

data class LinkState(
    val connected: Boolean = false,
    val proxyId: String? = null,
    val remote: String? = null,
    val dialedByDevice: Boolean? = null,
    val since: Long? = null,
    val lastError: String? = null,
    val listening: String? = null,
    val dialing: String? = null,
)

/**
 * Device control module. Keeps one authenticated link to the proxy, whoever dialed, and runs the proxy's
 * requests through the enabled capabilities.
 */
/** The proxy's old separate device port (raw TLS). Any other proxy port is its HTTPS port, reached by WebSocket. */
const val LEGACY_DEVICE_PORT = 7721

class DcmEngine(
    initialConfig: DcmConfig,
    val identity: TlsIdentity,
    /** e.g. "linux", "windows", "android". */
    val platform: String,
    capabilities: List<Capability>,
    /** Persist config changes (file on desktop, prefs on Android). */
    private val saveConfig: (DcmConfig) -> Unit = {},
    /** Called after every action (Android updates its notification). */
    private val onAction: (ActionRecord) -> Unit = {},
    /**
     * True when the DCM runs elevated (desktop: sudo/root or Windows administrator; Android: Shizuku as root).
     * Elevated, the [Capability.requiresElevation] capabilities become available and everything runs with those rights.
     */
    val elevated: () -> Boolean = { false },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val caps = capabilities.associateBy { it.id }
    val allCapabilities: List<Capability> = capabilities

    private val _config = MutableStateFlow(initialConfig)
    val config: StateFlow<DcmConfig> = _config.asStateFlow()
    private val _link = MutableStateFlow(LinkState())
    val linkState: StateFlow<LinkState> = _link.asStateFlow()
    private val _actions = MutableStateFlow<List<ActionRecord>>(emptyList())
    /** Newest first. */
    val actions: StateFlow<List<ActionRecord>> = _actions.asStateFlow()
    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    val log: StateFlow<List<LogEntry>> = _log.asStateFlow()
    private val _logEvents = MutableSharedFlow<LogEntry>(extraBufferCapacity = 256)
    val logEvents: SharedFlow<LogEntry> = _logEvents.asSharedFlow()
    /** Bumped whenever availability may have changed (Shizuku granted, permission given…), for the UI. */
    private val _capsVersion = MutableStateFlow(0)
    val capsVersion: StateFlow<Int> = _capsVersion.asStateFlow()

    @Volatile private var current: Link? = null
    private var listener: ServerSocket? = null
    private var jobs = mutableListOf<Job>()

    private fun reasonFor(c: Capability): String? =
        if (c.requiresElevation && !elevated()) "needs the DCM to run elevated (sudo / root / administrator)"
        else runCatching { c.unavailableReason() }.getOrElse { it.message }

    fun capabilityInfo(): List<CapabilityInfo> = allCapabilities.map { c ->
        val reason = reasonFor(c)
        val cfg = _config.value
        val levels = c.actions.keys.associate { "${c.id}.$it" to cfg.actionLevel(c, it, ask = canAsk) }
        val missing = c.actions.keys.mapNotNull { v -> runCatching { c.actionUnavailable(v) }.getOrElse { it.message }?.let { "${c.id}.$v" to it } }.toMap()
        // Disabled actions aren't announced (owner: "they will not be visible if not toggled"): the brain never sees them.
        // Nor are the ones this device can't do.
        CapabilityInfo(c.id, c.title, c.description, levels.filter { (k, v) -> v != Levels.OFF && k !in missing }.keys.sorted(),
            enabled = cfg.isEnabled(c, canAsk), available = reason == null, reason = reason, admin = c.requiresElevation,
            level = cfg.level(c, canAsk), actionLevels = levels.toSortedMap(), unavailableActions = missing.toSortedMap())
    }

    /** What the device announces: enabled and usable right now. */
    fun activeCapabilities(): List<String> = capabilityInfo().filter { it.enabled && it.available }.map { it.id }

    // ------------------------------------------------------------ lifecycle

    fun start() {
        val c = _config.value
        log(LogLevel.INFO, "Device ${c.name} · ${c.uuid} · TLS ${identity.fingerprint.take(23)}…")
        if (elevated()) log(LogLevel.WARN, "Running ELEVATED: administrative capabilities are available")
        log(LogLevel.INFO, "Capabilities on: ${activeCapabilities().joinToString()}")
        if (c.listenPort > 0) jobs += scope.launch(Dispatchers.IO) { listenLoop(c.listenHost, c.listenPort) }
        if (c.proxyHost.isNotBlank()) jobs += scope.launch { dialLoop(c.proxyHost, c.proxyPort) }
        if (c.listenPort <= 0 && c.proxyHost.isBlank()) log(LogLevel.WARN, "Neither listening nor dialing: the proxy can't reach this device")
    }

    fun stop() {
        jobs.forEach { it.cancel() }; jobs.clear()
        runCatching { listener?.close() }; listener = null
        current?.close("stopped"); current = null
        _link.value = LinkState()
    }

    fun close() { stop(); scope.cancel() }

    /** Applies a new config; restarts listening/dialing if the network part changed. */
    fun updateConfig(c: DcmConfig) {
        val old = _config.value
        _config.value = c
        saveConfig(c)
        if (old.copy(capabilities = emptyMap()) != c.copy(capabilities = emptyMap())) { stop(); start() }
        if (old.capabilities != c.capabilities || old.levels != c.levels) {
            allCapabilities.filter { c.isEnabled(it, canAsk) && !old.isEnabled(it, canAsk) }.forEach { runCatching { it.onEnabled() } }
            capabilitiesChanged()
        }
    }

    fun setEnabled(id: String, on: Boolean) = setLevel(id, if (on) Levels.ON else Levels.OFF)

    /** [key] = a capability id or one action ("filesystem.delete"); [level] = off / ask / on. */
    fun setLevel(key: String, level: String) = updateConfig(_config.value.let { c ->
        c.copy(levels = c.levels + (key to Levels.norm(level)), capabilities = if ('.' in key) c.capabilities else c.capabilities - key)
    })

    /**
     * Ask (owner): the host app shows a confirm popup and answers true (allowed) or false; null = no screen to ask on,
     * so "ask" actions are refused. Times out after [ConfirmRequest.timeoutMs] as a no.
     */
    @Volatile var confirm: (suspend (ConfirmRequest) -> Boolean)? = null
        set(v) { val changed = (field == null) != (v == null); field = v; if (changed) capabilitiesChanged() }

    /**
     * A device with no screen of its own (the CalDAV / email / Matrix servers): an "ask" action is confirmed on the
     * owner's screen by the brain instead. Without `_confirmed: true` it fails with "CONFIRM: <what to ask>"; the brain
     * shows that, and on the owner's OK sends it again with `_confirmed`.
     */
    @Volatile var askThroughClient = false
    /** "ask" can be used here: a popup on this device, or the brain asks on the owner's screen (screenless servers). */
    val canAsk get() = confirm != null || askThroughClient

    /** Tell the proxy (and the UI) the capability list changed. */
    /** Notifications waiting for the proxy link (sent as soon as it's up; the newest 200 kept). */
    private val pendingNotes = ArrayDeque<JsonObject>()

    /**
     * Something new for the owner (owner: "the email client, matrix client can push to the notification stack when something
     * new happens"): a `notification` event on the proxy link, into the proxy's notification bucket. [source] = the
     * capability ("email", "message"), [key] = what makes it one thing (a message id) so the proxy keeps it once.
     */
    fun notify(source: String, title: String, text: String = "", key: String = "", at: Long = System.currentTimeMillis()) {
        val note = buildJsonObject {
            put("source", JsonPrimitive(source)); put("title", JsonPrimitive(title)); put("text", JsonPrimitive(text))
            put("key", JsonPrimitive(key)); put("at", JsonPrimitive(at))
        }
        synchronized(pendingNotes) { pendingNotes.addLast(note); while (pendingNotes.size > 200) pendingNotes.removeFirst() }
        flushNotes()
    }

    private fun flushNotes() {
        val l = current?.takeIf { it.isOpen } ?: return
        scope.launch {
            while (true) {
                val n = synchronized(pendingNotes) { pendingNotes.firstOrNull() } ?: break
                if (runCatching { l.event("notification", n) }.isFailure) break
                synchronized(pendingNotes) { if (pendingNotes.firstOrNull() === n) pendingNotes.removeFirst() }
            }
        }
    }

    fun capabilitiesChanged() {
        _capsVersion.update { it + 1 }
        val l = current ?: return
        scope.launch {
            runCatching { l.event("capabilities", buildJsonObject { put("active", JsonArray(activeCapabilities().map(::JsonPrimitive))) }) }
        }
    }

    // ------------------------------------------------------------ connections

    private suspend fun listenLoop(host: String, port: Int) {
        val server = try {
            identity.serverSocket(host, port)
        } catch (e: Exception) {
            log(LogLevel.ERROR, "Can't listen on $host:$port: ${e.message}")
            return
        }
        listener = server
        _link.update { it.copy(listening = "$host:$port") }
        log(LogLevel.INFO, "Listening for the proxy on $host:$port")
        while (scope.isActive && !server.isClosed) {
            val s = try { server.accept() as SSLSocket } catch (e: Exception) { break }
            scope.launch {
                try {
                    adopt(Link.handshake(s, identity.fingerprint, local(), dialedByDevice = false))
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    log(LogLevel.WARN, "Refused ${s.remoteSocketAddress}: ${e.message}")
                }
            }
        }
    }

    private suspend fun dialLoop(host: String, port: Int) {
        _link.update { it.copy(dialing = "$host:$port") }
        var backoff = 2_000L
        while (scope.isActive) {
            if (current?.isOpen == true) { delay(5_000); continue }
            try {
                // The proxy's HTTPS port (7720): a WebSocket at /device. 7721: the old separate TLS device port.
                if (port == LEGACY_DEVICE_PORT) {
                    val (sock, fp) = withContext(Dispatchers.IO) { identity.connect(host, port) }
                    adopt(Link.handshake(sock, fp, local(), dialedByDevice = true))
                } else {
                    val (ch, fp) = jav.link.WebSocketDial.connect(host, port)
                    adopt(Link.handshake(ch, fp, local(), dialedByDevice = true))
                }
                backoff = 2_000L
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                _link.update { it.copy(lastError = "dial $host:$port: ${e.message}") }
                if (backoff == 2_000L || backoff >= 30_000L) log(LogLevel.DEBUG, "Can't reach proxy at $host:$port: ${e.message}")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun local() = _config.value.let { LocalSide.Device(it.uuid, it.name, platform, activeCapabilities(), it.key) }

    @Synchronized
    private fun adopt(l: Link) {
        val cur = current
        if (!Link.replaces(l, cur)) {
            log(LogLevel.DEBUG, "Duplicate link from ${l.remoteAddress} dropped, keeping ${cur?.remoteAddress}")
            l.close("duplicate")
            return
        }
        current = l
        cur?.close("replaced by a newer link")
        l.start(scope, onRequest = ::handle, onClosed = { closed, reason ->
            if (current === closed) {
                current = null
                _link.update { it.copy(connected = false, lastError = reason) }
                log(LogLevel.WARN, "Proxy link closed: $reason")
            }
        })
        _link.update {
            it.copy(connected = true, proxyId = l.peer.uuid, remote = l.remoteAddress, dialedByDevice = l.dialedByDevice,
                since = System.currentTimeMillis(), lastError = null)
        }
        log(LogLevel.INFO, "Connected to proxy ${l.peer.uuid} at ${l.remoteAddress} (${if (l.dialedByDevice) "we dialed" else "proxy dialed"})")
        flushNotes()
    }

    // ------------------------------------------------------------ actions

    /** A request from the proxy. */
    private suspend fun handle(req: Frame): Frame {
        val action = req.action ?: return Frame("res", ok = false, error = "no action")
        val args = req.args ?: JsonObject(emptyMap())
        val t0 = System.currentTimeMillis()
        val (ok, data, error) = try {
            Triple(true, run(action, args), null)
        } catch (e: CancellationException) { throw e
        } catch (e: ActionException) {
            Triple(false, null, e.message)
        } catch (e: Exception) {
            Triple(false, null, "${e::class.simpleName}: ${e.message}")
        }
        val ms = System.currentTimeMillis() - t0
        if (action != "capabilities") record(action, args, ok, error, ms, data)
        return Frame("res", ok = ok, data = data, error = error)
    }

    /** Runs an action locally (also used by the debug UI's "try" buttons). */
    suspend fun run(action: String, args: JsonObject): JsonObject {
        if (action == "capabilities") {
            return buildJsonObject {
                put("platform", JsonPrimitive(platform))
                put("elevated", JsonPrimitive(elevated()))
                put("active", JsonArray(activeCapabilities().map(::JsonPrimitive)))
                put("all", jav.link.LinkJson.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(CapabilityInfo.serializer()), capabilityInfo()))
            }
        }
        val capId = action.substringBefore('.')
        val verb = action.substringAfter('.', "")
        val cap = caps[capId] ?: throw ActionException("unknown capability \"$capId\" (see the \"capabilities\" action)")
        if (!_config.value.isEnabled(cap, canAsk)) throw ActionException("capability \"$capId\" is turned off on this device")
        reasonFor(cap)?.let { throw ActionException("capability \"$capId\" is unavailable: $it") }
        val fn = cap.actions[verb] ?: throw ActionException("\"$capId\" has no action \"$verb\" (has: ${cap.actions.keys.joinToString()})")
        runCatching { cap.actionUnavailable(verb) }.getOrNull()?.let { throw ActionException("\"$action\" isn't possible on this device: $it") }
        when (_config.value.actionLevel(cap, verb, ask = canAsk)) {
            Levels.OFF -> throw ActionException("\"$action\" is disabled on this device")
            Levels.ASK -> if (confirm == null && askThroughClient) {
                if (args["_confirmed"] != kotlinx.serialization.json.JsonPrimitive(true))
                    throw ActionException("CONFIRM: " + ConfirmRequest.describe(action, args))
            } else {
                val ask = confirm ?: throw ActionException("\"$action\" needs the owner's OK on this device, and there's no screen here to ask on")
                val req = ConfirmRequest(action, args, ConfirmRequest.describe(action, args), _config.value.name)
                log(LogLevel.INFO, "asking the owner: ${req.text}")
                val ok = withTimeoutOrNull(req.timeoutMs) { runCatching { ask(req) }.getOrDefault(false) } ?: false
                if (!ok) throw ActionException("the owner didn't allow it (${req.text})")
            }
        }
        return withTimeout(args.longOr("timeoutMs", 60_000L) + 5_000L) { fn(args) }
    }

    private fun record(action: String, args: JsonObject, ok: Boolean, error: String?, ms: Long, data: JsonObject?) {
        val argText = args.entries.joinToString(", ") { (k, v) ->
            val s = v.toString().let { if (it.length > 60) it.take(57) + "…\"" else it }
            "$k=$s"
        }
        val summary = data?.entries?.firstOrNull()?.let { (k, v) -> "$k=" + v.toString().take(60) } ?: ""
        val r = ActionRecord(System.currentTimeMillis(), action, argText, ok, error, ms, summary)
        _actions.update { (listOf(r) + it).take(200) }
        log(if (ok) LogLevel.INFO else LogLevel.WARN, "ACTION $action($argText) → ${if (ok) "ok" else "error: $error"} · $ms ms")
        runCatching { onAction(r) }
    }

    fun log(level: LogLevel, message: String) {
        val e = LogEntry(System.currentTimeMillis(), level, message)
        _log.update { (it + e).takeLast(400) }
        _logEvents.tryEmit(e)
    }
}
