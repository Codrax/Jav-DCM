package jav.dcm.desktop

import jav.dcm.Capability
import jav.dcm.act
import jav.dcm.result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.management.ManagementFactory

/**
 * usage.get (owner: "one for usage, like CPU, RAM, GPU, network usage"): how busy this PC is right now, measured over
 * one second. Linux reads /proc and /sys (GPU: amdgpu's sysfs, else nvidia-smi); Windows its performance counters.
 */
fun usageCapability(): Capability = object : Capability("usage", "Usage", "CPU, memory, GPU and network use right now") {
    override val actions = mapOf("get" to act { _ -> if (isWindows) windowsUsage() else linuxUsage() })
}

/** "1.2 MB/s" */
internal fun rate(bytesPerSecond: Double): String = when {
    bytesPerSecond >= 1e9 -> "%.1f GB/s".format(bytesPerSecond / 1e9)
    bytesPerSecond >= 1e6 -> "%.1f MB/s".format(bytesPerSecond / 1e6)
    bytesPerSecond >= 1e3 -> "%.0f KB/s".format(bytesPerSecond / 1e3)
    else -> "%.0f B/s".format(bytesPerSecond)
}

private fun pct(v: Double) = Math.round(v * 10) / 10.0

// ---------------------------------------------------------------- Linux

private class CpuTimes(val busy: Long, val total: Long)

private fun cpuTimes(): CpuTimes? = runCatching {
    val f = File("/proc/stat").useLines { it.first() }.split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
    val idle = f[3] + f.getOrElse(4) { 0 }   // idle + iowait
    val total = f.take(8).sum()              // user nice system idle iowait irq softirq steal
    CpuTimes(total - idle, total)
}.getOrNull()

/** Bytes received / sent on real interfaces (not loopback, containers, bridges or VPN tunnels, counted twice). */
private fun netBytes(): Pair<Long, Long>? = runCatching {
    var rx = 0L; var tx = 0L
    File("/proc/net/dev").readLines().drop(2).forEach { line ->
        val name = line.substringBefore(':').trim()
        if (name == "lo" || listOf("veth", "docker", "br-", "virbr", "tun", "wg", "tailscale", "vnet").any { name.startsWith(it) }) return@forEach
        val f = line.substringAfter(':').trim().split(Regex("\\s+")).map { it.toLong() }
        rx += f[0]; tx += f[8]
    }
    rx to tx
}.getOrNull()

/** pid → (name, utime + stime ticks). */
private fun procTicks(): Map<Int, Pair<String, Long>> {
    val out = HashMap<Int, Pair<String, Long>>()
    File("/proc").listFiles()?.forEach { d ->
        val pid = d.name.toIntOrNull() ?: return@forEach
        runCatching {
            val s = File(d, "stat").readText()
            val name = s.substring(s.indexOf('(') + 1, s.lastIndexOf(')'))
            val f = s.substring(s.lastIndexOf(')') + 2).split(' ')
            out[pid] = name to (f[11].toLong() + f[12].toLong())   // utime, stime (fields 14, 15)
        }
    }
    return out
}

private fun memInfo(): Map<String, Long> = runCatching {
    File("/proc/meminfo").readLines().associate { l -> l.substringBefore(':') to (l.substringAfter(':').trim().substringBefore(' ').toLong() * 1024) }
}.getOrDefault(emptyMap())

private fun hwmonTemp(vararg names: String): Double? = File("/sys/class/hwmon").listFiles()?.firstNotNullOfOrNull { h ->
    if (runCatching { File(h, "name").readText().trim() }.getOrNull() !in names) null
    else runCatching { File(h, "temp1_input").readText().trim().toLong() / 1000.0 }.getOrNull()
}

private suspend fun gpuLinux(): Map<String, Any?> {
    // AMD: amdgpu's sysfs (the card with gpu_busy_percent).
    File("/sys/class/drm").listFiles()?.filter { Regex("card\\d+").matches(it.name) }?.sortedBy { it.name }?.forEach { card ->
        val dev = File(card, "device")
        val busy = runCatching { File(dev, "gpu_busy_percent").readText().trim().toInt() }.getOrNull() ?: return@forEach
        val used = runCatching { File(dev, "mem_info_vram_used").readText().trim().toLong() }.getOrNull()
        val total = runCatching { File(dev, "mem_info_vram_total").readText().trim().toLong() }.getOrNull()
        val temp = File(dev, "hwmon").listFiles()?.firstNotNullOfOrNull { runCatching { File(it, "temp1_input").readText().trim().toLong() / 1000.0 }.getOrNull() }
        return mapOf("gpu" to gpuName(), "gpuPercent" to busy, "gpuMemoryUsed" to used, "gpuMemoryTotal" to total, "gpuTemperature" to temp?.let { "${it.toInt()} °C" })
    }
    // NVIDIA
    if (has("nvidia-smi")) {
        val r = exec(listOf("nvidia-smi", "--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu", "--format=csv,noheader,nounits"), 5_000)
        val f = r.stdout.lines().firstOrNull()?.split(",")?.map { it.trim() }
        if (r.exit == 0 && f != null && f.size >= 5) return mapOf("gpu" to f[0], "gpuPercent" to f[1].toIntOrNull(),
            "gpuMemoryUsed" to f[2].toLongOrNull()?.times(1L shl 20), "gpuMemoryTotal" to f[3].toLongOrNull()?.times(1L shl 20), "gpuTemperature" to "${f[4]} °C")
    }
    return mapOf("gpu" to (gpuName() ?: "unknown (no usage reported)"))
}

private suspend fun gpuName(): String? = if (!has("lspci")) null else
    exec(listOf("lspci"), 3_000).stdout.lines().firstOrNull { Regex("VGA|3D controller|Display controller").containsMatchIn(it) }
        ?.substringAfter(": ")?.let { n -> Regex("\\[([^\\]]+)\\]").findAll(n).lastOrNull()?.groupValues?.get(1)?.substringBefore(" /") ?: n }

private suspend fun linuxUsage() = withContext(Dispatchers.IO) {
    val c0 = cpuTimes(); val n0 = netBytes(); val p0 = procTicks(); val t0 = System.nanoTime()
    delay(1_000)
    val c1 = cpuTimes(); val n1 = netBytes(); val p1 = procTicks(); val secs = (System.nanoTime() - t0) / 1e9
    val cpu = if (c0 != null && c1 != null && c1.total > c0.total) 100.0 * (c1.busy - c0.busy) / (c1.total - c0.total) else null
    // Busiest programs, as a share of the whole CPU (all cores), processes of one program added up.
    val hz = 100.0; val cores = Runtime.getRuntime().availableProcessors()
    val byName = HashMap<String, Double>()
    p1.forEach { (pid, v) -> p0[pid]?.let { old -> val d = v.second - old.second; if (d > 0) byName.merge(v.first, d / hz / secs / cores * 100, Double::plus) } }
    val top = byName.entries.filter { it.value >= 1.0 }.sortedByDescending { it.value }.take(3).joinToString(", ") { "${it.key} ${pct(it.value)} %" }
    val m = memInfo()
    val total = m["MemTotal"]; val avail = m["MemAvailable"]
    val swapUsed = m["SwapTotal"]?.let { it - (m["SwapFree"] ?: 0) }?.takeIf { it > 0 }
    result(
        "cpuPercent" to cpu?.let { pct(it) }, "cpuTemperature" to hwmonTemp("coretemp", "k10temp", "zenpower")?.let { "${it.toInt()} °C" },
        "cores" to cores, "busiest" to top.ifEmpty { "nothing busy" },
        "memoryUsed" to if (total != null && avail != null) total - avail else null, "memoryTotal" to total,
        "memoryPercent" to if (total != null && avail != null) pct(100.0 * (total - avail) / total) else null, "swapUsed" to swapUsed,
        *gpuLinux().toList().toTypedArray(),
        "download" to if (n0 != null && n1 != null) rate((n1.first - n0.first) / secs) else null,
        "upload" to if (n0 != null && n1 != null) rate((n1.second - n0.second) / secs) else null,
    )
}

// ---------------------------------------------------------------- Windows (not tried on a real Windows PC yet)

private suspend fun windowsUsage(): kotlinx.serialization.json.JsonObject {
    val os = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
    // One second of counters: CPU, network, GPU engines (3D), the busiest processes.
    val script = "\$c = Get-Counter -SampleInterval 1 -MaxSamples 1 -ErrorAction SilentlyContinue -Counter " +
        "'\\Processor(_Total)\\% Processor Time','\\Network Interface(*)\\Bytes Received/sec','\\Network Interface(*)\\Bytes Sent/sec'," +
        "'\\GPU Engine(*engtype_3D)\\Utilization Percentage','\\Process(*)\\% Processor Time'; " +
        "\$c.CounterSamples | ForEach-Object { \$_.Path + '|' + \$_.InstanceName + '|' + \$_.CookedValue }"
    val r = exec(listOf("powershell", "-NoProfile", "-NonInteractive", "-Command", script), 15_000)
    var cpu: Double? = null; var rx = 0.0; var tx = 0.0; var gpu = 0.0; var gpuSeen = false
    val procs = HashMap<String, Double>()
    r.stdout.lines().forEach { l ->
        val f = l.split('|'); if (f.size < 3) return@forEach
        val path = f[0].lowercase(); val v = f[2].replace(',', '.').toDoubleOrNull() ?: return@forEach
        when {
            "processor(_total)" in path -> cpu = v
            "bytes received/sec" in path -> rx += v
            "bytes sent/sec" in path -> tx += v
            "gpu engine" in path -> { gpu += v; gpuSeen = true }
            "\\process(" in path && f[1] != "_total" && f[1] != "idle" -> procs.merge(f[1].substringBefore('#'), v, Double::plus)
        }
    }
    val cores = Runtime.getRuntime().availableProcessors()
    val top = procs.entries.map { it.key to it.value / cores }.filter { it.second >= 1.0 }.sortedByDescending { it.second }.take(3)
        .joinToString(", ") { "${it.first} ${pct(it.second)} %" }
    val total = os?.totalMemorySize; val free = os?.freeMemorySize
    return result(
        "cpuPercent" to (cpu ?: os?.cpuLoad?.times(100))?.let { pct(it) }, "cores" to cores, "busiest" to top.ifEmpty { "nothing busy" },
        "memoryUsed" to if (total != null && free != null) total - free else null, "memoryTotal" to total,
        "memoryPercent" to if (total != null && free != null) pct(100.0 * (total - free) / total) else null,
        "gpuPercent" to if (gpuSeen) pct(gpu.coerceAtMost(100.0)) else null,
        "download" to rate(rx), "upload" to rate(tx),
    )
}
