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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.daryan.tessera.core.ShellApp
import com.daryan.tessera.ui.LauncherIcons

/**
 * Shell work goes to aShellYou, a real ADB/root shell app with OTG, wireless debugging, fastboot,
 * logcat and port forwarding. Tessera keeps `shell.device` for commands an agent runs itself;
 * this page is for a shell the user drives, and for other devices Tessera does not drive.
 */
@Composable
fun ShellScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    var installed by remember { mutableStateOf(ShellApp.installed(context)) }
    var version by remember { mutableStateOf(ShellApp.version(context)) }
    var command by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var nonce by remember { mutableIntStateOf(0) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, nonce) {
        fun refresh() {
            installed = ShellApp.installed(context)
            version = ShellApp.version(context)
        }
        refresh()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycle.addObserver(observer)
        try {
            kotlinx.coroutines.awaitCancellation()
        } finally {
            lifecycle.removeObserver(observer)
        }
    }

    fun open(screen: String? = null, withCommand: String? = null) {
        if (!installed) {
            message = "Install aShellYou first."
            return
        }
        val ok = if (screen != null) ShellApp.open(context, screen) else ShellApp.open(context, withCommand)
        message = if (ok) {
            if (withCommand.isNullOrBlank()) null else "aShellYou opens with that command ready; it runs when you press run."
        } else {
            "aShellYou didn't open."
        }
    }

    LabPage(
        padding = padding,
        title = "Shell",
        subtitle = "ADB and root shells through aShellYou",
        onBack = onBack,
        actions = {
            IconButton(onClick = { nonce++ }) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
            }
        },
    ) {
        if (installed) {
            item {
                LabCard {
                    LabRow(
                        icon = LauncherIcons.Terminal,
                        title = "aShellYou${version?.let { " $it" } ?: ""}",
                        detail = "Local ADB and root shells, OTG and wireless debugging, fastboot",
                        onClick = { open() },
                    )
                }
            }
            item { LabSection("Shortcuts") }
            item {
                LabCard {
                    LabRow(
                        icon = LauncherIcons.Bug,
                        title = "Logcat",
                        detail = "aShellYou's own real-time log viewer",
                        onClick = { open("logcat") },
                    )
                    LabRow(
                        icon = LauncherIcons.Link,
                        title = "Port forwarding",
                        detail = "Forward a device port to this phone or the other way",
                        onClick = { open("ports") },
                    )
                    LabRow(
                        icon = LauncherIcons.Spark,
                        title = "AI chat",
                        detail = "Ask aShellYou's assistant for a command",
                        onClick = { open("ai") },
                    )
                }
            }
            item { LabSection("Open with a command") }
            item {
                LabCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            command,
                            { command = it },
                            label = { Text("Command") },
                            placeholder = { Text("pm list packages -3") },
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = { open(withCommand = command) },
                            enabled = command.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Open in aShellYou") }
                    }
                }
            }
            item {
                LabNote(
                    "The command is placed in aShellYou's input, never run for you. Start aShellYou " +
                        "fresh for it to appear; its local shell needs root, Shizuku or wireless debugging.",
                )
            }
        } else {
            item {
                LabCard {
                    LabRow(
                        icon = LauncherIcons.Install,
                        title = "Get aShellYou",
                        detail = "Free and open source: ADB, root, OTG, wireless debugging and fastboot",
                        onClick = {
                            if (!ShellApp.install(context)) message = "No store answered; search for aShellYou in your app store."
                        },
                    )
                }
            }
            item {
                LabNote(
                    "Tessera no longer drives other devices itself. aShellYou pairs with wireless " +
                        "debugging and talks to USB devices over OTG, with its own keys and profiles.",
                )
            }
        }

        item {
            LabNote(
                if (session.root) "Root is available: Tessera's own tools and aShellYou's local shell both have it."
                else "No root? Enable wireless debugging, or run Shizuku and allow both apps.",
            )
        }
        message?.let { text -> item { LabOutput(text) } }
    }
}
