// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.daryan.tessera.LauncherApplication
import com.daryan.tessera.container.RemoteDevices
import com.daryan.tessera.ui.LauncherIcons
import kotlinx.coroutines.launch

/**
 * Other Android devices this phone drives through the adb inside Linux. Wireless debugging is
 * the no-root path: the other phone shows an IP, a pairing port, a code and a connect port.
 * USB devices appear when the Linux system can see `/dev/bus/usb`, which needs root.
 */
@Composable
fun DevicesScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as LauncherApplication).container
    val remote = container.remoteDevices
    val state by remote.state.collectAsState()
    val scope = rememberCoroutineScope()

    var host by remember { mutableStateOf("") }
    var pairingPort by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var connectPort by remember { mutableStateOf("") }
    var serial by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    var nonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(nonce) {
        busy = true
        val result = remote.connected()
        output = result.text.takeIf { it.isNotBlank() }
        busy = false
    }

    fun run(block: suspend () -> RemoteDevices.Outcome) {
        scope.launch {
            busy = true
            val result = block()
            output = result.text.takeIf { it.isNotBlank() } ?: if (result.ok) "Done" else "Failed"
            busy = false
            nonce++
        }
    }

    LabPage(
        padding = padding,
        title = "Devices",
        subtitle = "Drive another Android with adb, over wireless or USB",
        onBack = onBack,
        actions = {
            IconButton(onClick = { nonce++ }, enabled = !busy) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
            }
        },
    ) {
        item {
            LabNote(
                "On the other phone: Developer options → Wireless debugging → Pair device with " +
                    "pairing code. The pairing port is the one in that dialog; the connect port is " +
                    "on the Wireless debugging screen itself.",
            )
        }

        if (state.devices.isNotEmpty()) {
            item { LabSection("Known devices") }
            state.devices.forEach { device ->
                val isDefault = state.default == device.serial
                item {
                    LabCard {
                        LabRow(
                            icon = LauncherIcons.Phone,
                            title = device.name,
                            detail = device.serial + " · " + device.transport + if (isDefault) " · default" else "",
                            onClick = { remote.setDefault(device.serial) },
                            action = {
                                TextButton(onClick = { run { remote.disconnect(device.serial) } }, enabled = !busy) {
                                    Text("Disconnect")
                                }
                                TextButton(onClick = { remote.forget(device.serial) }, enabled = !busy) {
                                    Text("Forget")
                                }
                            },
                        )
                    }
                }
            }
        }

        item { LabSection("Pair a wireless device") }
        item {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        host,
                        { host = it.trim() },
                        label = { Text("IP address") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        pairingPort,
                        { pairingPort = it.filter(Char::isDigit) },
                        label = { Text("Pairing port") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        code,
                        { code = it.filter(Char::isDigit).take(6) },
                        label = { Text("Pairing code") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        connectPort,
                        { connectPort = it.filter(Char::isDigit) },
                        label = { Text("Connect port (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            val p = pairingPort.toIntOrNull()
                            if (host.isBlank() || p == null || code.length != 6) {
                                output = "Fill in the IP, pairing port and six-digit code."
                            } else {
                                run { remote.pair(host, p, code, connectPort.toIntOrNull() ?: 0) }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (busy) "Working…" else "Pair and connect") }
                }
            }
        }

        item { LabSection("Connect again") }
        item {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        serial,
                        { serial = it.trim() },
                        label = { Text("IP:port of a paired device") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            val value = serial
                            if (value.isBlank()) output = "Enter the other phone's IP:port."
                            else run {
                                val port = value.substringAfter(':', "").toIntOrNull()
                                remote.connect(value.substringBefore(':'), port ?: 5555)
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Connect") }
                }
            }
        }

        item {
            LabNote(
                if (session.root) "Root is available: USB devices can be shared into Linux from Setup."
                else "USB needs root, or a Linux system that can already see /dev/bus/usb.",
            )
        }
        output?.let { text -> item { LabOutput(text) } }
    }
}
