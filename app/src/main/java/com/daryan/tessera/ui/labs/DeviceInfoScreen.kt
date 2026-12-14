package com.daryan.tessera.ui.labs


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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.Locale
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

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
