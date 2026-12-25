package jav.dcm.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jav.dcm.debugui.DcmDebugScreen
import kotlinx.coroutines.delay

class DebugActivity : ComponentActivity() {
    private var tick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val engine = DcmHolder.engine(this)
        if (!DcmService.running) DcmService.start(this)
        SpecialAccess.requestForEnabled(this)   // LAN access + notifications first
        setContent {
            DcmDebugScreen(
                engine, Modifier.safeDrawingPadding(),
                hostSettings = { AndroidSettings(tick) },
                hostActions = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("phone  " + DcmHolder.localAddresses().joinToString().ifEmpty { "no network" } + "  ·  port ${engine.config.value.listenPort}",
                            fontSize = 12.sp, color = Color.Gray, modifier = Modifier.weight(1f))
                        TextButton(onClick = { if (DcmService.running) DcmService.stop(this@DebugActivity) else DcmService.start(this@DebugActivity) }) {
                            Text(if (DcmService.running) "Stop service" else "Start service")
                        }
                    }
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        Grants.attach(this)
        tick++
        DcmHolder.engine(this).capabilitiesChanged()
    }

    override fun onPause() { Grants.detach(this); super.onPause() }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        tick++
        DcmHolder.engine(this).capabilitiesChanged()
    }

    @Composable
    private fun AndroidSettings(tick: Int) {
        val ctx = this
        var shizuku by remember { mutableStateOf(DcmHolder.shizukuEnabled(ctx)) }
        var poll by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (true) { delay(1_500); poll++ } }   // Shizuku can start/stop any time
        @Suppress("UNUSED_EXPRESSION") tick; poll
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Shizuku", style = MaterialTheme.typography.titleSmall)
                        Text("Shell-level actions: screenshots, input, installs, power, background app launch.", fontSize = 12.sp, color = Color.Gray)
                        val st = when {
                            !shizuku -> "off"
                            ShizukuShell.ready() -> if (ShizukuShell.isRoot()) "ready (root)" else "ready (shell)"
                            else -> ShizukuShell.problem(true) ?: "?"
                        }
                        Text(st, fontSize = 12.sp, color = if (shizuku && ShizukuShell.ready()) Color(0xFF3DDC84) else Color(0xFFFFB300))
                    }
                    Switch(shizuku, { shizuku = it; DcmHolder.setShizukuEnabled(ctx, it) })
                }
                if (shizuku && ShizukuShell.running() && !ShizukuShell.ready())
                    OutlinedButton(onClick = { ShizukuShell.requestPermission() }) { Text("Allow in Shizuku") }
                Spacer(Modifier.padding(2.dp))
                Text("Android access", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { SpecialAccess.requestForEnabled(ctx) }) { Text("Permissions") }
                    OutlinedButton(onClick = { SpecialAccess.openAllFiles(ctx) }) { Text(if (SpecialAccess.allFilesGranted()) "Files ✓" else "All files") }
                    OutlinedButton(onClick = { SpecialAccess.openOverlay(ctx) }) { Text(if (SpecialAccess.overlayGranted(ctx)) "Overlay ✓" else "Overlay") }
                }
                OutlinedButton(onClick = { SpecialAccess.openNotificationAccess(ctx) }) {
                    Text(if (SpecialAccess.notificationAccessGranted(ctx)) "What's playing ✓" else "What's playing (notification access)")
                }
                Text("\"Overlay\" (display over other apps) lets browser/launch open things directly without Shizuku. Notification access lets media.info see what's playing.", fontSize = 11.sp, color = Color.Gray)
            }
        }
    }
}
