package jav.dcm.debugui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jav.dcm.ActionRecord
import jav.dcm.CapabilityInfo
import jav.dcm.DcmEngine
import jav.dcm.LogEntry
import jav.dcm.LogLevel

private val Ok = Color(0xFF3DDC84)
private val Off = Color(0xFF7A8290)
private val Warn = Color(0xFFFFB300)
private val Bad = Color(0xFFFF5370)

/** Realtime debug view of the device control module. Desktop window + Android debug APK. */
@Composable
fun DcmDebugScreen(
    engine: DcmEngine,
    modifier: Modifier = Modifier,
    /** Extra settings from the host (Android: the Shizuku toggle). */
    hostSettings: @Composable () -> Unit = {},
    hostActions: @Composable () -> Unit = {},
) {
    val link by engine.linkState.collectAsState()
    val actions by engine.actions.collectAsState()
    val log by engine.log.collectAsState()
    val config by engine.config.collectAsState()
    val capsVersion by engine.capsVersion.collectAsState()
    val caps = remember(config, capsVersion) { engine.capabilityInfo() }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(modifier.fillMaxSize()) {
            DebugTabs(
                dashboard = {
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(14.dp).clip(CircleShape).background(if (link.connected) Ok else Off))
                                    Spacer(Modifier.width(10.dp))
                                    Text(if (link.connected) "CONNECTED" else "NOT CONNECTED", color = if (link.connected) Ok else Off,
                                        fontWeight = FontWeight.Bold, fontSize = 22.sp)
                                }
                                Spacer(Modifier.height(8.dp))
                                Kv("proxy", link.proxyId?.let { "$it @ ${link.remote}" } ?: "–")
                                Kv("via", link.dialedByDevice?.let { if (it) "this device dialed" else "proxy dialed in" } ?: "–")
                                Kv("since", link.since?.let(::clock) ?: "–")
                                Kv("listen", link.listening ?: "off")
                                Kv("dial", link.dialing ?: "off (waits for the proxy)")
                                link.lastError?.let { Kv("last", it, Warn) }
                                hostActions()
                            }
                        }
                    }
                    item { PairingCard(engine) }
                    item { Text("Actions (${actions.size})", style = MaterialTheme.typography.titleSmall) }
                    if (actions.isEmpty()) item { Text("Nothing done yet.", color = Color.Gray, fontSize = 13.sp) }
                    items(actions.take(60)) { ActionRow(it) }
                },
                settings = {
                    item { ConfigCard(engine) }
                    item { hostSettings() }
                    item { Text("Capabilities · on = the proxy may use it", style = MaterialTheme.typography.titleSmall) }
                    items(caps, key = { it.id }) { CapRow(it) { on -> engine.setEnabled(it.id, on) } }
                },
                logs = { items(log.asReversed().take(400)) { LogRow(it) } },
            )
        }
    }
}

@Composable
private fun Kv(k: String, v: String, color: Color = Color.Unspecified) {
    Row {
        Text(k, Modifier.width(72.dp), fontSize = 12.sp, color = Color.Gray)
        Text(v, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = color)
    }
}

@Composable
private fun PairingCard(engine: DcmEngine) {
    val c by engine.config.collectAsState()
    var showKey by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text("Pairing", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text("Add this to the proxy's device list (cap.conf). Add host= and port= if the proxy should connect to this device.",
                fontSize = 12.sp, color = Color.Gray)
            Spacer(Modifier.height(6.dp))
            SelectionContainer {
                Text(
                    if (showKey) c.proxyEntry().trim() else c.proxyEntry().trim().replace(c.key, "•".repeat(12)),
                    fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().background(Color(0xFF15171C)).padding(10.dp),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "Hide key" else "Show key") }
                Spacer(Modifier.weight(1f))
            }
            Kv("TLS", engine.identity.fingerprint.take(47) + "…")
            Kv("platform", engine.platform)
            if (engine.elevated()) Kv("rights", "ELEVATED (admin capabilities available)", Warn) else Kv("rights", "user (run with sudo / as administrator for admin capabilities)")
        }
    }
}

@Composable
private fun ConfigCard(engine: DcmEngine) {
    val c by engine.config.collectAsState()
    var name by remember(c) { mutableStateOf(c.name) }
    var host by remember(c) { mutableStateOf(c.proxyHost) }
    var port by remember(c) { mutableStateOf(c.proxyPort.toString()) }
    var listen by remember(c) { mutableStateOf(c.listenPort.toString()) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Connection", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("device name") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(host, { host = it }, Modifier.weight(2f), label = { Text("proxy host (empty = wait)") }, singleLine = true)
                OutlinedTextField(port, { port = it }, Modifier.weight(1f), label = { Text("port") }, singleLine = true)
            }
            OutlinedTextField(listen, { listen = it }, Modifier.fillMaxWidth(), label = { Text("listen port for the proxy (0 = off)") }, singleLine = true)
            Button(onClick = {
                engine.updateConfig(c.copy(
                    name = name.trim().ifEmpty { c.name }, proxyHost = host.trim(),
                    proxyPort = port.toIntOrNull() ?: c.proxyPort, listenPort = listen.toIntOrNull() ?: c.listenPort,
                ))
            }) { Text("Apply") }
        }
    }
}

@Composable
private fun CapRow(c: CapabilityInfo, onToggle: (Boolean) -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF23262E))) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(c.title, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.width(8.dp))
                    Text(c.id, fontSize = 11.sp, color = Color.Gray, fontFamily = FontFamily.Monospace)
                    if (c.admin) { Spacer(Modifier.width(6.dp)); Text("ADMIN", fontSize = 10.sp, color = Warn, fontWeight = FontWeight.Bold) }
                }
                Text(c.description, fontSize = 12.sp, color = Color.LightGray)
                if (!c.available) Text("unavailable: ${c.reason}", fontSize = 12.sp, color = Warn)
                else if (c.actions.isNotEmpty()) Text(c.actions.joinToString(" · "), fontSize = 10.sp, color = Color.Gray, fontFamily = FontFamily.Monospace)
            }
            Switch(c.enabled, onToggle)
        }
    }
}

@Composable
private fun ActionRow(r: ActionRecord) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (r.ok) Ok else Bad))
            Spacer(Modifier.width(6.dp))
            Text(r.action, fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.width(8.dp))
            Text("${clock(r.time)} · ${r.ms} ms", fontSize = 11.sp, color = Color.Gray)
        }
        if (r.args.isNotEmpty()) Text(r.args, fontSize = 11.sp, color = Color.LightGray, fontFamily = FontFamily.Monospace)
        Text(if (r.ok) r.summary else "error: ${r.error}", fontSize = 11.sp, color = if (r.ok) Color.Gray else Bad, fontFamily = FontFamily.Monospace)
    }
}

private fun clock(epochMs: Long): String {
    val t = epochMs % 86_400_000
    return "${(t / 3_600_000).toString().padStart(2, '0')}:${(t / 60_000 % 60).toString().padStart(2, '0')}:" +
        "${(t / 1000 % 60).toString().padStart(2, '0')} UTC"
}

@Composable
private fun LogRow(e: LogEntry) {
    val color = when (e.level) { LogLevel.DEBUG -> Color.Gray; LogLevel.INFO -> Color.White; LogLevel.WARN -> Warn; LogLevel.ERROR -> Bad }
    val t = e.time % 86_400_000
    val hms = "${(t / 3_600_000).toString().padStart(2, '0')}:${(t / 60_000 % 60).toString().padStart(2, '0')}:" +
        "${(t / 1000 % 60).toString().padStart(2, '0')}.${(t % 1000).toString().padStart(3, '0')}"
    Text("$hms UTC  ${e.message}", color = color, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
}
