package jav.dcm

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NotifySettingsTest {
    // Owner: "pick how often to check and enable/disable this altogether for each module in the conf".
    @Test fun readAndKept() {
        val f = File.createTempFile("email", ".conf"); f.delete()
        assertEquals(NotifySettings(true, "5m"), NotifySettings.load(f), "no file: on, every 5 minutes")
        val c = DcmConfig.fresh("email")
        DcmConfigFile.save(f, c, emptyList(), extra = NotifySettings(false, "30s").section("New mail"))
        assertTrue("[notifications]" in f.readText())
        val n = NotifySettings.load(f)
        assertEquals(NotifySettings(false, "30s"), n)
        assertEquals(30_000L, n.everyMs)
        assertEquals(c.uuid, DcmConfigFile.load(f, "x").first.uuid, "the identity reads back with the extra section there")
        assertEquals(3_600_000L, NotifySettings.parse("1h")); assertEquals(10_000L, NotifySettings.parse("2s"))
        f.delete()
    }
}
