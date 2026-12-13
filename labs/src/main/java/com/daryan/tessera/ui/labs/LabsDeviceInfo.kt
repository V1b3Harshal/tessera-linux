// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * The device as the shell sees it: battery, what it is spending, how warm and how busy it is.
 *
 * Every figure here comes from a dump the shell can read and an app cannot: the live battery
 * service answers any app, but the learned capacity, the history and the CPU list live in
 * `dumpsys`, so the screen is a Labs feature and not a battery widget.
 */
object LabDeviceInfo {
    data class Battery(
        val level: Int?,
        val status: Int?,
        val health: Int?,
        val plugged: Int?,
        val temperatureC: Double?,
        val voltageMv: Int?,
        val currentUa: Int?,
        val currentAverageUa: Int?,
        val chargeCounterUah: Long?,
        val technology: String?,
        val maxChargingCurrentMa: Int?,
        val maxChargingVoltageMv: Int?,
    )

    data class Capacity(
        val estimated: Int?,
        val last: Int?,
        val min: Int?,
        val max: Int?,
        val rated: Int?,
        val typical: Int?,
    ) {
        val present: Boolean get() = estimated != null || last != null || rated != null
    }

    data class Sample(val level: Int?, val temperatureC: Double?)

    data class Usage(val screenOn: String?, val onBattery: String?, val screenOff: String?, val doze: String?) {
        val present: Boolean get() = screenOn != null || onBattery != null
    }

    data class Facts(
        val model: String,
        val android: String,
        val sdk: Int,
        val kernel: String,
        val abi: String,
        val cores: Int,
        val uptimeMillis: Long,
        val memoryTotalMb: Int?,
        val memoryUsedMb: Int?,
        val storageTotalMb: Int?,
        val storageFreeMb: Int?,
    )

    data class Zone(val name: String, val temperatureC: Double)

    data class Thermal(val zones: List<Zone>, val total: Int)

    data class Process(val name: String, val percent: Double)

    data class Cpu(val load: List<Double>, val processes: List<Process>) {
        val present: Boolean get() = load.isNotEmpty() || processes.isNotEmpty()
    }

    data class Snapshot(
        val battery: Battery,
        val capacity: Capacity,
        val history: List<Sample>,
        val usage: Usage,
        val drain: List<Pair<String, Double>>,
        val facts: Facts,
        val thermal: Thermal,
        val cpu: Cpu,
    )

    suspend fun snapshot(context: Context, su: String?): Snapshot = withContext(Dispatchers.IO) {
        val batteryDump = Lab.out(context, su, "dumpsys battery")
        val stats = Lab.out(context, su, "dumpsys batterystats")
        val charged = Lab.out(context, su, "dumpsys batterystats --charged")
        val cpuDump = Lab.out(context, su, "dumpsys cpuinfo")
        val thermalDump = Lab.out(context, su, THERMAL)
        Snapshot(
            battery = battery(context, batteryDump),
            capacity = capacity(stats),
            history = history(stats),
            usage = usage(stats),
            drain = drain(charged),
            facts = facts(context, su),
            thermal = thermal(thermalDump),
            cpu = cpu(cpuDump),
        )
    }

    // ---- battery -------------------------------------------------------------------

    fun battery(context: Context, dump: String?): Battery {
        val manager = context.getSystemService(BatteryManager::class.java)
        fun property(id: Int): Int? = runCatching { manager?.getIntProperty(id) }
            .getOrNull()
            ?.takeIf { it != Int.MIN_VALUE }

        if (dump == null) {
            val sticky = runCatching {
                context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            fun extra(name: String): Int? = sticky?.getIntExtra(name, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }
            val level = extra(BatteryManager.EXTRA_LEVEL)
            val scale = extra(BatteryManager.EXTRA_SCALE)?.takeIf { it > 0 }
            return Battery(
                level = if (level != null && scale != null) level * 100 / scale else level,
                status = extra(BatteryManager.EXTRA_STATUS),
                health = extra(BatteryManager.EXTRA_HEALTH),
                plugged = extra(BatteryManager.EXTRA_PLUGGED),
                temperatureC = extra(BatteryManager.EXTRA_TEMPERATURE)?.div(10.0),
                voltageMv = extra(BatteryManager.EXTRA_VOLTAGE),
                currentUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
                currentAverageUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
                chargeCounterUah = property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.toLong(),
                technology = sticky?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY),
                maxChargingCurrentMa = null,
                maxChargingVoltageMv = null,
            )
        }

        fun value(name: String): String? = dump.lineSequence()
            .firstOrNull { it.trim().startsWith("$name:") }
            ?.substringAfter(':')?.trim()
        fun int(name: String): Int? = value(name)?.toIntOrNull()

        return Battery(
            level = int("level"),
            status = int("status"),
            health = int("health"),
            plugged = when {
                value("USB powered") == "true" -> BatteryManager.BATTERY_PLUGGED_USB
                value("AC powered") == "true" -> BatteryManager.BATTERY_PLUGGED_AC
                value("Wireless powered") == "true" -> BatteryManager.BATTERY_PLUGGED_WIRELESS
                else -> 0
            },
            temperatureC = int("temperature")?.div(10.0),
            voltageMv = int("voltage"),
            currentUa = int("current now") ?: int("current_now")
                ?: property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            currentAverageUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            chargeCounterUah = value("charge counter")?.toLongOrNull()
                ?: value("Charge counter")?.toLongOrNull()
                ?: property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.toLong(),
            technology = value("technology"),
            maxChargingCurrentMa = int("Max charging current"),
            maxChargingVoltageMv = int("Max charging voltage"),
        )
    }

    // ---- what the platform remembers -----------------------------------------------

    fun capacity(dump: String?): Capacity {
        if (dump == null) return Capacity(null, null, null, null, null, null)
        fun capacityOf(label: String): Int? = dump.lineSequence()
            .firstOrNull { it.contains(label, true) }
            ?.let { Regex("""(\d+)\s*mAh""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val ratedLine = dump.lineSequence().firstOrNull { it.contains("Rated:") }
        fun rated(name: String): Int? = ratedLine
            ?.let { Regex("""$name:\s*(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        return Capacity(
            estimated = capacityOf("Estimated battery capacity"),
            last = capacityOf("Last learned battery capacity"),
            min = capacityOf("Min learned battery capacity"),
            max = capacityOf("Max learned battery capacity"),
            rated = rated("Rated"),
            typical = rated("Typical"),
        )
    }

    fun usage(dump: String?): Usage {
        if (dump == null) return Usage(null, null, null, null)
        fun span(label: String): String? = dump.lineSequence()
            .firstOrNull { it.startsWith("  $label:") }
            ?.substringAfter(':')?.trim()
            ?.substringBefore('(')?.trim()
            ?.takeIf { it.isNotEmpty() }
        return Usage(
            screenOn = span("Screen on"),
            onBattery = span("Time on battery"),
            screenOff = span("Time on battery screen off"),
            doze = span("Time on battery screen doze"),
        )
    }

    fun drain(dump: String?): List<Pair<String, Double>> {
        if (dump == null) return emptyList()
        val lines = dump.lines()
        val start = lines.indexOfFirst { it.contains("Estimated power use") }
        if (start < 0) return emptyList()
        val values = mutableListOf<Pair<String, Double>>()
        for (line in lines.drop(start + 1)) {
            if (line.contains("(")) break
            val match = DRAIN.find(line) ?: continue
            val name = match.groupValues[1]
            val amount = match.groupValues[2].toDoubleOrNull() ?: continue
            if (amount > 0.0) values += name to amount
        }
        return values.sortedByDescending { it.second }
    }

    private val DRAIN = Regex("""^\s{4}([a-z_]+):\s*([0-9.]+)""")

    fun drainLabel(name: String): String = when (name) {
        "scrn", "screen" -> "Screen"
        "cpu" -> "CPU"
        "blue", "bluetooth" -> "Bluetooth"
        "mobile_radio", "radio" -> "Mobile radio"
        "gnss" -> "Location"
        "wifi" -> "Wi-Fi"
        "sensors" -> "Sensors"
        "audio" -> "Audio"
        "video" -> "Video"
        "camera" -> "Camera"
        "flashlight" -> "Flashlight"
        "wakelock" -> "Wake locks"
        else -> name.replaceFirstChar { it.uppercase() }.replace('_', ' ')
    }

    fun history(dump: String?): List<Sample> {
        if (dump == null) return emptyList()
        val samples = mutableListOf<Sample>()
        var lastLevel: Int? = null
        var lastTemp: Double? = null
        // Only the values are wanted; the timestamp beside each line is not shown, so it is not
        // parsed. Formatting a date per line is what made this screen ANR on a long dump.
        dump.lineSequence().forEach { line ->
            val stamp = HISTORY_STAMP.find(line) ?: return@forEach
            val level = stamp.groupValues[1].toIntOrNull()
            val temperature = FIELD_TEMP.find(line)?.groupValues?.get(1)?.toIntOrNull()?.div(10.0)
            val moved = level != null && level != lastLevel
            if (!moved && temperature == null) return@forEach
            if (!moved && temperature == lastTemp) return@forEach
            samples += Sample(level ?: lastLevel, temperature ?: lastTemp)
            lastLevel = level ?: lastLevel
            lastTemp = temperature ?: lastTemp
        }
        return samples.takeLast(400)
    }

    private val HISTORY_STAMP = Regex("""^\s*\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}\s+(\d+)""")
    private val FIELD_TEMP = Regex("""\btemp=(\d+)""")

    // ---- the rest of the device ----------------------------------------------------

    private suspend fun facts(context: Context, su: String?): Facts {
        val activity = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { activity?.getMemoryInfo(it) }
        val storage = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val totalMb = (memory.totalMem / 1024 / 1024).toInt()
        val availMb = (memory.availMem / 1024 / 1024).toInt()
        val kernel = System.getProperty("os.version").orEmpty().ifBlank {
            Lab.out(context, su, "cat /proc/version")
                ?.substringAfter("version ")?.substringBefore(" #") ?: "—"
        }
        return Facts(
            model = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            android = Build.VERSION.RELEASE,
            sdk = Build.VERSION.SDK_INT,
            kernel = Regex("""^\d+(\.\d+)+""").find(kernel)?.value ?: kernel,
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
            cores = Runtime.getRuntime().availableProcessors(),
            uptimeMillis = SystemClock.elapsedRealtime(),
            memoryTotalMb = totalMb,
            memoryUsedMb = (totalMb - availMb).coerceAtLeast(0),
            storageTotalMb = storage?.let { (it.totalBytes / 1024 / 1024).toInt() },
            storageFreeMb = storage?.let { (it.availableBytes / 1024 / 1024).toInt() },
        )
    }

    private const val THERMAL =
        "cat /sys/class/thermal/thermal_zone*/type; echo ---; cat /sys/class/thermal/thermal_zone*/temp"

    fun thermal(dump: String?): Thermal {
        if (dump == null) return Thermal(emptyList(), 0)
        val lines = dump.lines()
        val split = lines.indexOf("---")
        if (split < 0) return Thermal(emptyList(), 0)
        val names = lines.subList(0, split)
        val temps = lines.subList(split + 1, lines.size)
        val count = minOf(names.size, temps.size)
        val zones = (0 until count).mapNotNull { i ->
            val celsius = temps[i].trim().toIntOrNull()?.div(1000.0) ?: return@mapNotNull null
            if (celsius <= 0.0) null else Zone(names[i].trim(), celsius)
        }.sortedByDescending { it.temperatureC }
        return Thermal(zones, count)
    }

    fun cpu(dump: String?): Cpu {
        if (dump == null) return Cpu(emptyList(), emptyList())
        val load = dump.lineSequence().firstOrNull { it.startsWith("Load:") }
            ?.substringAfter(':')?.split('/')?.mapNotNull { it.trim().toDoubleOrNull() }
            ?: emptyList()
        val processes = mutableListOf<Process>()
        for (line in dump.lineSequence()) {
            if (line.contains("TOTAL")) break
            val match = CPU_PROCESS.find(line) ?: continue
            val percent = match.groupValues[1].toDoubleOrNull() ?: continue
            if (percent <= 0.0) continue
            processes += Process(match.groupValues[2], percent)
        }
        return Cpu(load, processes.sortedByDescending { it.percent })
    }

    private val CPU_PROCESS = Regex("""^\s*\+?([0-9.]+)%\s+\d+/(.+?):\s""")

    // ---- formatting ----------------------------------------------------------------

    fun loadAverage(load: List<Double>): String =
        if (load.size < 3) "—" else load.take(3).joinToString(" / ") { String.format(Locale.US, "%.2f", it) }

    fun uptime(millis: Long): String {
        val minutes = millis / 60_000
        val days = minutes / (60 * 24)
        val hours = minutes % (60 * 24) / 60
        val mins = minutes % 60
        return buildString {
            if (days > 0) append("$days d ")
            if (days > 0 || hours > 0) append("$hours h ")
            append("$mins m")
        }
    }

    fun gigabytes(mb: Int?): String =
        if (mb == null) "—" else String.format(Locale.US, "%.1f GB", mb / 1024.0)

    fun percent(part: Int?, whole: Int?): Int? {
        if (part == null || whole == null || whole <= 0) return null
        return ((part.toLong() * 100) / whole).toInt().coerceIn(0, 100)
    }

    fun volts(mv: Int?): String = if (mv == null) "—" else String.format(Locale.US, "%.3f V", mv / 1000.0)

    fun amps(ua: Int?): String = if (ua == null) "—" else String.format(Locale.US, "%.1f mA", ua / 1000.0)

    fun celsius(t: Double?): String = if (t == null) "—" else String.format(Locale.US, "%.1f °C", t)

    fun percentText(percent: Double): String = String.format(Locale.US, "%.1f%%", percent)

    fun statusText(status: Int?): String = when (status) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
        BatteryManager.BATTERY_STATUS_FULL -> "Full"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
        else -> "—"
    }

    fun healthText(health: Int?): String = when (health) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheating"
        BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
        BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Failure"
        else -> "—"
    }

    fun plugText(plugged: Int?): String = when (plugged) {
        BatteryManager.BATTERY_PLUGGED_AC -> "AC"
        BatteryManager.BATTERY_PLUGGED_USB -> "USB"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
        else -> "Not plugged in"
    }
}

@Composable
fun DeviceInfoScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    var snapshot by remember { mutableStateOf<LabDeviceInfo.Snapshot?>(null) }
    var nonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(session, nonce) {
        snapshot = null
        snapshot = LabDeviceInfo.snapshot(context, session.su)
    }

    LabPage(
        padding = padding,
        title = "Device info",
        subtitle = "Battery, usage, temperature and load",
        onBack = onBack,
        actions = {
            androidx.compose.material3.IconButton(onClick = { nonce++ }) {
                androidx.compose.material3.Icon(
                    androidx.compose.material.icons.Icons.Rounded.Refresh,
                    contentDescription = "Refresh",
                )
            }
        },
    ) {
        val now = snapshot
        if (now == null) {
            item { LabLoading("Asking the phone…") }
            return@LabPage
        }

        val battery = now.battery
        item { LabSection("Battery") }
        item {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        battery.level?.let { "$it%" } ?: "—",
                        style = MaterialTheme.typography.displaySmall,
                    )
                    Text(
                        LabDeviceInfo.statusText(battery.status) + " · " + LabDeviceInfo.plugText(battery.plugged),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LabFact("Temperature", LabDeviceInfo.celsius(battery.temperatureC))
                LabFact("Voltage", LabDeviceInfo.volts(battery.voltageMv))
                LabFact("Current", LabDeviceInfo.amps(battery.currentUa))
                LabFact("Current average", LabDeviceInfo.amps(battery.currentAverageUa))
                battery.chargeCounterUah?.let { LabFact("Charge counter", "${it / 1000} mAh") }
                battery.technology?.let { LabFact("Technology", it) }
                LabFact("Health", LabDeviceInfo.healthText(battery.health))
                battery.maxChargingCurrentMa?.takeIf { it > 0 }?.let { LabFact("Max charging current", "$it mA") }
                battery.maxChargingVoltageMv?.takeIf { it > 0 }?.let { LabFact("Max charging voltage", "$it mV") }
            }
        }

        if (now.usage.present) {
            item { LabSection("Usage") }
            item {
                LabCard {
                    LabFact("Screen on", now.usage.screenOn ?: "—")
                    LabFact("Time on battery", now.usage.onBattery ?: "—")
                    LabFact("Screen off", now.usage.screenOff ?: "—")
                    LabFact("Doze", now.usage.doze ?: "—")
                }
            }
        }

        if (now.drain.isNotEmpty()) {
            item { LabSection("Drain") }
            item {
                LabCard {
                    now.drain.forEach { (name, mah) ->
                        LabFact(
                            LabDeviceInfo.drainLabel(name),
                            String.format(Locale.US, "%.1f mAh", mah),
                        )
                    }
                }
            }
        }

        if (now.capacity.present) {
            item { LabSection("Capacity") }
            item {
                LabCard {
                    now.capacity.estimated?.let { LabFact("Estimated", "$it mAh") }
                    now.capacity.last?.let { LabFact("Last learned", "$it mAh") }
                    now.capacity.rated?.let { LabFact("Rated", "$it mAh") }
                    now.capacity.typical?.let { LabFact("Typical", "$it mAh") }
                    if (now.capacity.min != null && now.capacity.max != null) {
                        LabFact("Learned range", "${now.capacity.min} – ${now.capacity.max} mAh")
                    }
                }
            }
        }

        val levels = now.history.mapNotNull { it.level?.toFloat() }
        val temps = now.history.mapNotNull { it.temperatureC?.toFloat() }
        if (levels.size > 1) {
            item { LabSection("History") }
            item {
                LabChart(levels, MaterialTheme.colorScheme.primary, "Battery", "${levels.first().toInt()}% → ${levels.last().toInt()}%")
            }
        }
        if (temps.size > 1) {
            item {
                LabChart(
                    temps,
                    MaterialTheme.colorScheme.tertiary,
                    "Temperature",
                    String.format(Locale.US, "%.0f–%.0f °C", temps.min(), temps.max()),
                )
            }
        }

        val facts = now.facts
        item { LabSection("System") }
        item {
            LabCard {
                LabFact("Model", facts.model)
                LabFact("Android", "${facts.android} (SDK ${facts.sdk})")
                LabFact("Kernel", facts.kernel)
                LabFact("ABI", facts.abi)
                LabFact("Cores", facts.cores.toString())
                LabFact("Uptime", LabDeviceInfo.uptime(facts.uptimeMillis))
                LabFact("Memory", "${LabDeviceInfo.gigabytes(facts.memoryUsedMb)} / ${LabDeviceInfo.gigabytes(facts.memoryTotalMb)}")
                LabFact("Storage", "${LabDeviceInfo.gigabytes(facts.storageFreeMb)} free of ${LabDeviceInfo.gigabytes(facts.storageTotalMb)}")
            }
        }

        if (now.thermal.zones.isNotEmpty()) {
            item { LabSection("Thermal") }
            item {
                LabCard {
                    now.thermal.zones.take(8).forEach { zone ->
                        LabFact(zone.name.uppercase(Locale.US), LabDeviceInfo.celsius(zone.temperatureC))
                    }
                }
            }
            item { LabNote("${now.thermal.total} sensors read; the hottest eight are shown.") }
        }

        if (now.cpu.present) {
            item { LabSection("CPU") }
            item {
                LabCard {
                    LabFact("Load average", LabDeviceInfo.loadAverage(now.cpu.load))
                    now.cpu.processes.take(8).forEach { process ->
                        LabFact(process.name, LabDeviceInfo.percentText(process.percent))
                    }
                }
            }
        }

        item { LabSection("Backend") }
        item {
            LabCard {
                LabFact("Shell", session.shell)
                LabFact("Root", if (session.root) "Yes" else "No")
                LabFact("Watch", if (LabWatch.isRunning()) "Running" else "Stopped")
                LabFact("Hiding for", LabWatch.holdingFor ?: "—")
                LabFact("Hiding paused", if (Lab.isPaused(context)) "Yes" else "No")
                LabFact(
                    "Accessibility keep-alive",
                    if (AccessibilityKeepAlive.isEnabled(context)) "On" else "Off",
                )
            }
        }
    }
}

@Composable
private fun LabChart(values: List<Float>, colour: Color, caption: String, detail: String) {
    LabCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("$caption · $detail", style = MaterialTheme.typography.bodyMedium)
            Canvas(Modifier.fillMaxWidth().height(64.dp)) {
                if (values.size < 2) return@Canvas
                val min = values.min()
                val max = values.max()
                val span = (max - min).takeIf { it > 0f } ?: 1f
                val step = size.width / (values.size - 1)
                val path = Path()
                values.forEachIndexed { index, value ->
                    val x = index * step
                    val y = size.height - ((value - min) / span) * size.height
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, colour, style = Stroke(width = 3f))
                drawCircle(colour, radius = 4f, center = Offset(size.width, size.height - ((values.last() - min) / span) * size.height))
            }
        }
    }
}
