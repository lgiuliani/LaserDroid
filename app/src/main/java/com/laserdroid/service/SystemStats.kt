package com.laserdroid.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.Locale

/**
 * System statistics for the web page: memory, CPU, temperatures.
 *
 * CPU percentages are computed between two calls. Since Android 8,
 * /proc/stat and the thermal zones are often unreadable by apps: they
 * are then read through a root shell when one is available (kept open,
 * one round trip per sample), otherwise reported as null.
 *
 * Thread-safe; meant to be called every few seconds while somebody
 * watches the page.
 */
class SystemStats(
    context: Context,
    private val log: (String) -> Unit = {}
) {

    data class Camera(
        val enabled: Boolean,
        val running: Boolean,
        val size: String?,
        val mode: String?,
        val viewers: Int
    )

    private val appContext = context.applicationContext
    private val activityManager = appContext.getSystemService(ActivityManager::class.java)
    private val ticksPerSecond = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }
        .getOrDefault(100L).coerceAtLeast(1L)
    private val cores = Runtime.getRuntime().availableProcessors()

    private var lastAt = 0L
    private var lastAppTicks = -1L
    private var lastCpu: LongArray? = null
    private var lastFrameNumber = -1L

    /*
     * Debug.getMemoryInfo walks /proc/self/smaps (tens of ms of CPU
     * on old phones, under the process memory lock): refreshed every
     * PSS_REFRESH_MILLIS only, not at every 2 s page poll.
     */
    private var pssKb = 0
    private var pssAt = 0L

    /* thermal_zoneN -> type, read once through root. */
    private var zoneTypes: Map<String, String>? = null

    private var rootShell: RootShell? = null
    private var rootTried = false

    @Synchronized
    fun json(camera: Camera, frameNumber: Long): String {
        val now = SystemClock.elapsedRealtime()
        val elapsedSeconds = if (lastAt > 0L) (now - lastAt) / 1_000.0 else 0.0

        // LaserDroid process.
        if (pssAt == 0L || now - pssAt >= PSS_REFRESH_MILLIS) {
            pssKb = appPssKb()
            pssAt = now
        }
        val appTicks = readAppTicks()
        val appCpu = if (appTicks >= 0 && lastAppTicks >= 0 && elapsedSeconds > 0.2) {
            100.0 * (appTicks - lastAppTicks) / ticksPerSecond / elapsedSeconds
        } else null

        // Phone.
        val memory = ActivityManager.MemoryInfo().also { activityManager?.getMemoryInfo(it) }
        val raw = readRaw()
        val cpu = raw.cpuLine?.let { parseCpu(it) }
        val phoneCpu = previousCpuPercent(cpu, elapsedSeconds)
        val soc = raw.zones.let { socTemperature(it) }
        val battery = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val batteryTemp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }?.let { it / 10.0 }
        val batteryLevel = battery?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) 100 * level / scale else null
        }
        val charging = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 }

        // Camera frame rate actually produced.
        val fps = if (camera.running && lastFrameNumber >= 0 && elapsedSeconds > 0.2 && frameNumber >= lastFrameNumber) {
            (frameNumber - lastFrameNumber) / elapsedSeconds
        } else null

        lastAt = now
        lastAppTicks = appTicks
        if (cpu != null) lastCpu = cpu
        lastFrameNumber = if (camera.running) frameNumber else -1L

        return buildString {
            append("{\"appPssMb\":").append(number(pssKb / 1024.0))
            append(",\"appCpu\":").append(number(appCpu))
            append(",\"cores\":").append(cores)
            append(",\"phoneCpu\":").append(number(phoneCpu))
            append(",\"ramAvailMb\":").append(number(memory.availMem / 1_048_576.0))
            append(",\"ramTotalMb\":").append(number(memory.totalMem / 1_048_576.0))
            append(",\"lowMemory\":").append(memory.lowMemory)
            append(",\"batteryTemp\":").append(number(batteryTemp))
            append(",\"batteryLevel\":").append(batteryLevel?.toString() ?: "null")
            append(",\"charging\":").append(charging?.toString() ?: "null")
            append(",\"socTemp\":").append(number(soc?.second))
            append(",\"socSensor\":").append(jsonString(soc?.first))
            // true: no known SoC sensor name, hottest other zone shown.
            append(",\"socFallback\":").append(soc != null && !isSocSensor(soc.first))
            append(",\"root\":").append(rootShell != null)
            append(",\"camera\":{\"enabled\":").append(camera.enabled)
            append(",\"running\":").append(camera.running)
            append(",\"size\":").append(jsonString(camera.size))
            append(",\"mode\":").append(jsonString(camera.mode))
            append(",\"fps\":").append(number(fps))
            append(",\"viewers\":").append(camera.viewers)
            append("}}")
        }
    }

    @Synchronized
    fun close() {
        rootShell?.close()
        rootShell = null
    }

    /*
     * Total PSS as in "dumpsys meminfo" TOTAL. Debug.getMemoryInfo reads
     * /proc/self/smaps on every call (fresh) but leaves out the GPU
     * memory known only to memtrack. ActivityManager adds it, but its
     * value is cached by Android for minutes. So: fresh local PSS +
     * memtrack part from ActivityManager (changes slowly).
     */
    private fun appPssKb(): Int {
        val local = runCatching { Debug.MemoryInfo().also { Debug.getMemoryInfo(it) } }.getOrNull()
        val localPss = local?.totalPss ?: 0
        val tracked = runCatching {
            activityManager?.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))?.firstOrNull()
        }.getOrNull()
        val memtrackKb = tracked?.let { info ->
            val total = info.getMemoryStat("summary.total-pss")?.toIntOrNull() ?: return@let 0
            (total - info.totalPss).coerceAtLeast(0)
        } ?: 0
        return localPss + memtrackKb
    }

    /* utime + stime of this process, in clock ticks; -1 when unreadable. */
    private fun readAppTicks(): Long = runCatching {
        val fields = File("/proc/self/stat").readText().substringAfterLast(')').trim().split(' ')
        // After "(comm)": state is field 3, utime 14, stime 15.
        fields[11].toLong() + fields[12].toLong()
    }.getOrDefault(-1L)

    private class Raw(val cpuLine: String?, val zones: List<Pair<String, String>>)

    private fun readRaw(): Raw {
        val cpuLine = runCatching { File("/proc/stat").useLines { it.first() } }.getOrNull()
            ?.takeIf { it.startsWith("cpu ") }
        val zones = readZonesDirect()
        if (cpuLine != null && zones.isNotEmpty()) return Raw(cpuLine, zones)
        val shell = root() ?: return Raw(cpuLine, zones)
        val output = shell.run(ROOT_SCRIPT) ?: return Raw(cpuLine, zones)
        val rootCpu = output.firstOrNull { it.startsWith("cpu ") }
        if (zoneTypes == null) {
            zoneTypes = shell.run(ROOT_TYPES_SCRIPT).orEmpty()
                .filter { it.startsWith("T ") }
                .mapNotNull { line ->
                    val parts = line.split(' ')
                    if (parts.size >= 3) parts[1] to parts.drop(2).joinToString("_") else null
                }.toMap()
        }
        val types = zoneTypes.orEmpty()
        val rootZones = output.filter { it.startsWith("Z ") }.mapNotNull { line ->
            val parts = line.split(' ')
            if (parts.size >= 3) (types[parts[1]] ?: parts[1]) to parts[2] else null
        }
        return Raw(cpuLine ?: rootCpu, zones.ifEmpty { rootZones })
    }

    private fun readZonesDirect(): List<Pair<String, String>> = runCatching {
        File("/sys/class/thermal").listFiles { file -> file.name.startsWith("thermal_zone") }
            .orEmpty()
            .mapNotNull { zone ->
                runCatching {
                    File(zone, "type").readText().trim() to File(zone, "temp").readText().trim()
                }.getOrNull()
            }
    }.getOrDefault(emptyList())

    private fun root(): RootShell? {
        rootShell?.let { if (it.isAlive) return it }
        if (rootTried) return null
        rootTried = true
        rootShell = RootShell.open()
        log(if (rootShell != null) "System stats: root shell for /proc/stat and thermal zones." else "System stats: no root, CPU and SoC temperature of the phone unavailable.")
        return rootShell
    }

    private fun parseCpu(line: String): LongArray? = runCatching {
        line.removePrefix("cpu").trim().split(Regex("\\s+")).map { it.toLong() }.toLongArray()
    }.getOrNull()

    /*
     * Busy % of all cores since the previous sample, as "top" (100 % =
     * every core busy). Busy ticks over wall time x cores: cores taken
     * offline by the kernel (hotplug) count as idle instead of being
     * left out of the total.
     */
    private fun previousCpuPercent(current: LongArray?, elapsedSeconds: Double): Double? {
        val previous = lastCpu ?: return null
        if (current == null || current.size < 5 || previous.size != current.size) return null
        if (elapsedSeconds < 0.5) return null
        // user nice system irq softirq steal: everything but idle (3) and iowait (4).
        val busy = current.indices.filter { it != 3 && it != 4 && it < 8 }
            .sumOf { current[it] - previous[it] }
        if (busy < 0L) return null
        return (100.0 * busy / ticksPerSecond / elapsedSeconds / cores).coerceIn(0.0, 100.0)
    }

    /* Hottest CPU / SoC sensor, in °C (sysfs gives °C or m°C). */
    private fun socTemperature(zones: List<Pair<String, String>>): Pair<String, Double>? {
        val values = zones.mapNotNull { (type, raw) ->
            val value = raw.toDoubleOrNull() ?: return@mapNotNull null
            val celsius = if (kotlin.math.abs(value) >= 1_000) value / 1_000.0 else value
            if (celsius in 1.0..150.0) type to celsius else null
        }
        val cpuLike = values.filter { (type, _) -> isSocSensor(type) }
        return (cpuLike.ifEmpty { values.filterNot { it.first.lowercase(Locale.US).contains("batt") } })
            .maxByOrNull { it.second }
    }

    private fun isSocSensor(type: String): Boolean =
        SOC_SENSORS.any { type.lowercase(Locale.US).contains(it) }

    private fun number(value: Double?): String =
        if (value == null || value.isNaN() || value.isInfinite()) "null"
        else String.format(Locale.US, "%.1f", value)

    private fun jsonString(value: String?): String =
        com.laserdroid.communication.network.LiveStreamServer.jsonString(value)

    private companion object {
        const val PSS_REFRESH_MILLIS = 10_000L
        val SOC_SENSORS = listOf("tsens", "cpu", "soc", "apc", "krait", "mtktscpu")
        // Shell built-ins only: no process started per sample (would load the CPU being measured).
        const val ROOT_SCRIPT =
            "read -r l < /proc/stat; echo \"\$l\"; for z in /sys/class/thermal/thermal_zone*; do " +
                    "t=; read -r t 2>/dev/null < \$z/temp; echo \"Z \${z##*/} \$t\"; done"
        const val ROOT_TYPES_SCRIPT =
            "for z in /sys/class/thermal/thermal_zone*; do " +
                    "t=; read -r t 2>/dev/null < \$z/type; echo \"T \${z##*/} \$t\"; done"
    }
}

/**
 * Persistent "su" shell: one process for all samples. Reads are
 * bounded in time so that a stuck or refused su never blocks.
 */
internal class RootShell private constructor(private val process: Process) {

    val isAlive: Boolean
        get() = runCatching { process.exitValue(); false }.getOrDefault(true)

    /** Output lines of [script], or null on failure / timeout. */
    fun run(script: String, timeoutMillis: Long = 1_500): List<String>? = runCatching {
        val input = process.inputStream
        // Drop anything left by a previous timed-out command.
        while (input.available() > 0) input.read(ByteArray(input.available()))
        process.outputStream.apply {
            write("$script; echo $MARKER\n".toByteArray())
            flush()
        }
        val output = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        val buffer = ByteArray(8_192)
        while (!output.contains(MARKER)) {
            if (SystemClock.elapsedRealtime() > deadline) return@runCatching null
            val available = input.available()
            if (available > 0) {
                val read = input.read(buffer, 0, minOf(available, buffer.size))
                if (read < 0) return@runCatching null
                output.append(String(buffer, 0, read))
            } else {
                Thread.sleep(10)
            }
        }
        output.substring(0, output.indexOf(MARKER)).lines()
    }.getOrNull()

    fun close() {
        runCatching { process.outputStream.close() }
        process.destroy()
    }

    companion object {
        private const val MARKER = "__LASERDROID_END__"

        fun open(): RootShell? {
            val process = runCatching {
                ProcessBuilder("su").redirectErrorStream(true).start()
            }.getOrNull() ?: return null
            val shell = RootShell(process)
            val id = shell.run("id", timeoutMillis = 5_000)
            if (id == null || id.none { it.contains("uid=0") }) {
                shell.close()
                return null
            }
            return shell
        }
    }
}
