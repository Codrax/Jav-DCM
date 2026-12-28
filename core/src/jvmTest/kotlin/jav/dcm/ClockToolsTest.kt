package jav.dcm

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ClockToolsTest {
    @Test fun lengths() {
        assertEquals(600, Lengths.parse("10 minutes"))
        assertEquals(5400, Lengths.parse("1 hour and 30 minutes"))
        assertEquals(5400, Lengths.parse("1h30m"))
        assertEquals(90, Lengths.parse("90s"))
        assertEquals(9000, Lengths.parse("2.5 hours"))
        assertEquals(600, Lengths.parse("10"))
        assertEquals(1800, Lengths.parse("half an hour"))
        assertEquals(3600, Lengths.parse("an hour"))
        for (bad in listOf("", "soon", "10 parsecs", "25 hours", "0")) assertFailsWith<ActionException>(bad) { Lengths.parse(bad) }
        assertEquals("1 h 05 min", Lengths.text(3_900_000))
        assertEquals("4 min 10 s", Lengths.text(250_000))
        assertEquals("1:05:03.0", Lengths.clock(3_903_000))
    }

    @Test fun stopwatch() = runBlocking {
        var t = 0L
        val seen = mutableListOf<Boolean>()
        val sw = StopwatchCapability({ t }) { running, _, _ -> seen += running }
        suspend fun run(v: String) = sw.actions.getValue(v)(JsonObject(emptyMap()))
        fun JsonObject.s(k: String) = (this[k] as JsonPrimitive).content
        run("start"); t = 65_000
        assertEquals("1:05.0", run("lap").s("lap"))
        t = 100_000
        assertEquals("1:40.0", run("stop").s("time"))
        t = 500_000
        assertEquals("1:40.0", run("status").s("time"))
        run("resume"); t = 510_000
        assertEquals("1:50.0", run("status").s("time"))
        assertEquals(listOf(true, false, true), seen)
        assertTrue(run("reset").s("running") == "true")
        assertEquals("0:00.0", run("status").s("time"))
    }

    @Test fun ownTimers() = runBlocking {
        val rang = mutableListOf<String>()
        val tc = OwnTimersCapability({ l, _ -> rang += l })
        suspend fun run(v: String, vararg a: Pair<String, String>) = tc.actions.getValue(v)(JsonObject(a.associate { it.first to JsonPrimitive(it.second) }))
        run("settimer", "length" to "1s", "label" to "tea")
        run("settimer", "length" to "10 minutes", "label" to "pasta")
        kotlinx.coroutines.delay(1500)
        assertEquals(listOf("tea"), rang)
        assertTrue("pasta" in run("viewtimers").toString())
        run("stoptimer", "label" to "Pasta")
        assertTrue("pasta" !in run("viewtimers").toString())
        assertFailsWith<ActionException> { run("stoptimer") }
        Unit
    }
}
