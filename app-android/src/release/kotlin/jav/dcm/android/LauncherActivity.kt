package jav.dcm.android

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Release build: no debug UI. Start/stop, pairing info, Shizuku and the capability switches. */
class LauncherActivity : Activity() {
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        setContentView(ScrollView(this).apply { addView(root) })
        if (!DcmService.running) DcmService.start(this)
        SpecialAccess.requestForEnabled(this)   // LAN access + notifications first
    }

    override fun onResume() {
        super.onResume()
        Grants.attach(this)
        DcmHolder.engine(this).capabilitiesChanged()
        build()
    }

    override fun onPause() { Grants.detach(this); super.onPause() }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        DcmHolder.engine(this).capabilitiesChanged(); build()
    }

    private fun build() {
        val engine = DcmHolder.engine(this)
        val c = engine.config.value
        root.removeAllViews()
        fun text(s: String, size: Float = 14f, mono: Boolean = false) = root.addView(TextView(this).apply {
            text = s; textSize = size; setPadding(0, 8, 0, 8); if (mono) typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
        })
        val link = engine.linkState.value
        text("Jav device control: " + if (link.connected) "connected to ${link.remote}" else if (DcmService.running) "waiting for the proxy" else "stopped", 18f)
        text("Add to the proxy's device list (cap.conf):", 13f)
        text(c.proxyEntry(DcmHolder.localAddresses().firstOrNull()).trim(), 13f, mono = true)
        root.addView(Button(this).apply {
            text = if (DcmService.running) "Stop" else "Start"
            setOnClickListener { if (DcmService.running) DcmService.stop(this@LauncherActivity) else DcmService.start(this@LauncherActivity); postDelayed({ build() }, 400) }
        })
        root.addView(CheckBox(this).apply {
            text = "Use Shizuku (advanced actions)" + if (DcmHolder.shizukuEnabled(context)) " · " + (ShizukuShell.problem(true) ?: "ready") else ""
            isChecked = DcmHolder.shizukuEnabled(context)
            setOnCheckedChangeListener { _, on -> DcmHolder.setShizukuEnabled(context, on); postDelayed({ build() }, 300) }
        })
        root.addView(Button(this).apply { text = "Grant permissions"; setOnClickListener { SpecialAccess.requestForEnabled(this@LauncherActivity) } })
        if (!SpecialAccess.notificationAccessGranted(this)) root.addView(Button(this).apply { text = "Let Jav see what's playing"; setOnClickListener { SpecialAccess.openNotificationAccess(this@LauncherActivity) } })
        if (!SpecialAccess.allFilesGranted()) root.addView(Button(this).apply { text = "All files access"; setOnClickListener { SpecialAccess.openAllFiles(this@LauncherActivity) } })
        text("What the proxy may do on this phone:", 15f)
        for (info in engine.capabilityInfo()) {
            root.addView(CheckBox(this).apply {
                text = info.title + if (!info.available) "  (${info.reason})" else ""
                isChecked = info.enabled
                setOnCheckedChangeListener { _, on -> engine.setEnabled(info.id, on); postDelayed({ build() }, 300) }
            })
        }
    }
}
