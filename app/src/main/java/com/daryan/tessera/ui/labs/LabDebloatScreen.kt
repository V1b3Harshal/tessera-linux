// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.daryan.tessera.ui.labs

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * The debloater: every installed package with its UAD rating, and the three things the shell can
 * do to it. The rating is advice, not a lock: the buttons are the same `pm` commands a terminal
 * would type, and every one is shown before it runs.
 */
@Composable
fun DebloatScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(Filter.ALL) }
    var apps by remember { mutableStateOf<List<Debloat.App>?>(null) }
    var picked by remember { mutableStateOf<Debloat.App?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var nonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(session, nonce) {
        apps = Debloat.apps(context, session.su)
    }

    fun act(app: Debloat.App, action: Debloat.Action) {
        scope.launch {
            busy = app.packageName
            error = null
            val outcome = Debloat.run(context, session.su, Debloat.Spec(app.packageName, action))
            busy = null
            picked = null
            nonce++
            if (outcome.code != 0) {
                error = "${action.label} ${app.label}: exit ${outcome.code ?: "?"}\n${outcome.output}"
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 2.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            Column(Modifier.weight(1f)) {
                Text("Debloater", style = MaterialTheme.typography.titleLarge, maxLines = 1)
                Text(
                    apps?.let { list ->
                        val removable = list.count { it.state == Debloat.State.ACTIVE && it.risk != Debloat.Risk.UNSAFE }
                        "${list.size} packages · $removable removable"
                    } ?: "Reading the packages…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        PrimaryTabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Apps") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Plan") })
        }

        if (tab == 1) {
            DebloatPlan(session, padding.calculateBottomPadding())
            return@Column
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            LabSearch(query, { query = it }, "Find a package or an app")
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 16.dp),
        ) {
            items(Filter.entries) { item ->
                FilterChip(
                    selected = filter == item,
                    onClick = { filter = item },
                    label = { Text(item.label) },
                )
            }
        }

        val list = apps
        if (list == null) {
            Text(
                "Reading the package list and the UAD database…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
            return@Column
        }

        val trimmed = query.trim()
        val shown = remember(list, filter, trimmed) {
            list.filter { app ->
                val matches = trimmed.isBlank() ||
                    app.label.contains(trimmed, true) ||
                    app.packageName.contains(trimmed, true)
                matches && when (filter) {
                    Filter.ALL -> true
                    Filter.REMOVED -> app.state == Debloat.State.REMOVED
                    Filter.RECOMMENDED -> app.risk == Debloat.Risk.RECOMMENDED
                    Filter.ADVANCED -> app.risk == Debloat.Risk.ADVANCED
                    Filter.EXPERT -> app.risk == Debloat.Risk.EXPERT
                    Filter.UNSAFE -> app.risk == Debloat.Risk.UNSAFE
                    Filter.SYSTEM -> app.risk == Debloat.Risk.SYSTEM
                }
            }.sortedWith(compareBy({ it.risk.ordinal }, { it.label.lowercase() }))
        }

        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            error?.let { message -> item(key = "error") { LabError(message) } }
            if (shown.isEmpty()) item(key = "empty") { LabNote("No package matches \"$trimmed\".") }
            items(shown, key = { it.packageName }) { app ->
                LabCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        LabAppIcon(app.packageName)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                app.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                app.risk.label + " · " + app.state.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = when (app.risk) {
                                    Debloat.Risk.UNSAFE -> MaterialTheme.colorScheme.error
                                    Debloat.Risk.EXPERT -> MaterialTheme.colorScheme.tertiary
                                    Debloat.Risk.ADVANCED -> MaterialTheme.colorScheme.secondary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        TextButton(onClick = { picked = app }, enabled = busy == null) {
                            Text(if (busy == app.packageName) "…" else "Open")
                        }
                    }
                }
            }
        }
    }

    picked?.let { app ->
        DebloatDialog(
            app = app,
            busy = busy == app.packageName,
            onAction = { act(app, it) },
            onDismiss = { picked = null },
        )
    }
}

private enum class Filter(val label: String) {
    ALL("All"),
    RECOMMENDED("Recommended"),
    ADVANCED("Advanced"),
    EXPERT("Expert"),
    UNSAFE("Unsafe"),
    SYSTEM("System"),
    REMOVED("Removed"),
}

@Composable
private fun DebloatDialog(
    app: Debloat.App,
    busy: Boolean,
    onAction: (Debloat.Action) -> Unit,
    onDismiss: () -> Unit,
) {
    val entry = app.entry
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(app.label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(app.packageName, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Text(
                    app.risk.label + " · " + app.state.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (app.risk == Debloat.Risk.UNSAFE) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
                if (!entry?.description.isNullOrBlank()) {
                    Text(entry!!.description, style = MaterialTheme.typography.bodySmall)
                }
                if (entry != null && entry.neededBy.isNotEmpty()) {
                    Text("Needed by: " + entry.neededBy.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                }
                if (entry != null && entry.dependencies.isNotEmpty()) {
                    Text("Depends on: " + entry.dependencies.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                }
                LabOutput(Debloat.command(app.packageName, Debloat.Action.UNINSTALL))
            }
        },
        confirmButton = {
            TextButton(onClick = { onAction(Debloat.Action.UNINSTALL) }, enabled = !busy) { Text("Uninstall") }
        },
        dismissButton = {
            Row {
                when (app.state) {
                    Debloat.State.ACTIVE -> TextButton(onClick = { onAction(Debloat.Action.DISABLE) }, enabled = !busy) { Text("Disable") }
                    Debloat.State.DISABLED -> TextButton(onClick = { onAction(Debloat.Action.ENABLE) }, enabled = !busy) { Text("Enable") }
                    Debloat.State.REMOVED -> TextButton(onClick = { onAction(Debloat.Action.RESTORE) }, enabled = !busy) { Text("Restore") }
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

/** The same batch the screen runs, as text: one action and package per line, or JSON. */
@Composable
private fun DebloatPlan(session: LabSession, bottomInset: Dp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Debloat.Outcome>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (text.isBlank()) Debloat.readFile(context)?.let { text = it }
    }

    val parsed = remember(text) { Debloat.parse(text) }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomInset + 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "box") {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 280.dp),
                        label = { Text("Debloat plan") },
                        placeholder = {
                            Text(
                                "One per line:\n" +
                                    "uninstall com.example.bloat\n" +
                                    "disable com.example.background\n" +
                                    "restore com.example.removed\n" +
                                    "or a JSON array: [{\"package\":\"…\",\"action\":\"uninstall\"}]",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !busy && parsed.isNotEmpty(),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    results = parsed.map { Debloat.run(context, session.su, it) }
                                    busy = false
                                }
                            },
                        ) { Text(if (busy) "Running…" else "Run all (${parsed.size})") }
                        OutlinedButton(
                            onClick = {
                                val file = Debloat.readFile(context)
                                if (file == null) {
                                    error = "No ${Debloat.file(context).absolutePath} yet."
                                } else {
                                    text = file
                                    results = emptyList()
                                    error = null
                                }
                            },
                        ) { Text("Load file") }
                        OutlinedButton(
                            onClick = {
                                if (Debloat.writeFile(context, text)) {
                                    Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
                                } else {
                                    error = "Couldn't write ${Debloat.file(context).absolutePath}"
                                }
                            },
                        ) { Text("Save file") }
                    }
                }
            }
        }

        error?.let { message -> item(key = "error") { LabError(message) } }

        item(key = "hint") {
            LabNote(
                "${parsed.size} step(s) read · file ${Debloat.file(context).absolutePath}\n" +
                    "An agent can write that file and run it without this screen:\n" +
                    "content call --uri content://com.daryan.tessera.labs --method debloat\n" +
                    "The answer lands in ${Debloat.outputFile(context).absolutePath}.",
            )
        }

        itemsIndexed(results, key = { index, _ -> "result:$index" }) { _, outcome ->
            LabCard {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            outcome.spec.action.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("pm", outcome.command))
                                Toast.makeText(context, "Command copied", Toast.LENGTH_SHORT).show()
                            },
                        ) { Text("Copy") }
                    }
                    LabOutput(outcome.command)
                    if (outcome.output.isNotBlank()) LabOutput(outcome.output.take(1600))
                    Text(
                        when (outcome.code) {
                            null -> "No shell: grant Shizuku or root."
                            0 -> "Exit 0"
                            else -> "Exit ${outcome.code}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (outcome.code == 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}
