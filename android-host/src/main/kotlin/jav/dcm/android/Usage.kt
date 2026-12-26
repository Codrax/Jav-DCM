package jav.dcm.android

import android.app.ActivityManager
import android.content.Context
import android.net.TrafficStats
import jav.dcm.Capability
import jav.dcm.act
import jav.dcm.result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * usage.get on the phone (owner: CPU, RAM, GPU, network usage), over one second. Apps can't read /proc/stat, so the
 * CPU comes from how long each core sat idle (cpuidle); the GPU from Adreno's kgsl; the busiest apps need Shizuku (top).
 */
fun usageCapability(ctx: Context): Capability = object : AndroidCapability(ctx, "usage", "Usage", "CPU, memory, GPU and network use right now") {
    override val actions = mapOf("get" to act { _ -> usage(ctx) })
}

/** Microseconds each core spent idle, summed over the cores whose idle states can be read; and how many. */
private fun idleMicros(): Pair<Long, Int> {
    var sum = 0L; var cores = 0
    File("/sys/devices/system/cpu").listFiles { f -> Regex("cpu\\d+").matches(f.name) }?.forEach { cpu ->
        val states = File(cpu, "cpuidle").listFiles { f -> f.name.startsWith("state") } ?: return@forEach
        val t = states.sumOf { runCatching { File(it, "time").readText().trim().toLong() }.getOrDefault(0L) }
        if (states.isNotEmpty()) { sum += t; cores++ }
    }
    return sum to cores
}

private fun read(path: String) = runCatching { File(path).readText().trim() }.getOrNull()

private fun rate(b: Double) = when {
    b >= 1e6 -> "%.1f MB/s".format(b / 1e6)
    b >= 1e3 -> "%.0f KB/s".format(b / 1e3)
    else -> "%.0f B/s".format(b)
}

private fun pct(v: Double) = Math.round(v * 10) / 10.0

private suspend fun usage(ctx: Context) = withContext(Dispatchers.IO) {
    coroutineScope {
        // The busiest apps (Shizuku's shell may run top; it takes about a second too).
        val top = async {
            if (!ShizukuShell.ready()) null else runCatching {
                val cores = Runtime.getRuntime().availableProcessors()
                shizuku("top -b -n 1 -q -m 6 -o %CPU,NAME -s 1", 8_000).text.lines().mapNotNull { l ->
                    val f = l.trim().split(Regex("\\s+"), 2); val v = f.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
                    val name = f.getOrNull(1) ?: return@mapNotNull null
                    if (name == "top" || name.startsWith("[")) null else name.substringAfterLast('.').let { it to v / cores }
                }.filter { it.second >= 1.0 }.take(3).joinToString(", ") { "${it.first} ${pct(it.second)} %" }.ifEmpty { "nothing busy" }
            }.getOrNull()
        }
        val (i0, cores) = idleMicros(); val rx0 = TrafficStats.getTotalRxBytes(); val tx0 = TrafficStats.getTotalTxBytes(); val t0 = System.nanoTime()
        delay(1_000)
        val (i1, _) = idleMicros(); val rx1 = TrafficStats.getTotalRxBytes(); val tx1 = TrafficStats.getTotalTxBytes()
        val secs = (System.nanoTime() - t0) / 1e9
        val cpu = if (cores > 0) (100.0 * (1 - (i1 - i0) / (cores * secs * 1e6))).coerceIn(0.0, 100.0) else null
        val mi = ActivityManager.MemoryInfo().also { ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val gpu = read("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage")?.substringBefore(' ')?.toIntOrNull()
        result(
            "cpuPercent" to cpu?.let { pct(it) }, "cores" to Runtime.getRuntime().availableProcessors(),
            "busiest" to (top.await() ?: "needs Shizuku to see which apps"),
            "memoryUsed" to mi.totalMem - mi.availMem, "memoryTotal" to mi.totalMem, "memoryPercent" to pct(100.0 * (mi.totalMem - mi.availMem) / mi.totalMem),
            "memoryLow" to mi.lowMemory,
            "gpu" to read("/sys/class/kgsl/kgsl-3d0/gpu_model"), "gpuPercent" to gpu,
            "download" to if (rx0 >= 0 && rx1 >= 0) rate((rx1 - rx0) / secs) else null,
            "upload" to if (tx0 >= 0 && tx1 >= 0) rate((tx1 - tx0) / secs) else null,
        )
    }
}
