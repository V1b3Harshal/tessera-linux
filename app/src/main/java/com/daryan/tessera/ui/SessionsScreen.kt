@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import com.daryan.tessera.container.GuestProcess
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.daryan.tessera.container.DisplayServer
import com.daryan.tessera.container.RunningSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.daryan.tessera.core.PermissionManifest

/** Lines a log shows before it is opened. */
private const val PREVIEW_LINES = 8

private val ANSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B[()][0-9A-B]|\r")

@Composable
fun SessionsScreen(
    sessions: androidx.compose.runtime.State<List<RunningSession>>,
    padding: PaddingValues,
    onOpen: (String) -> Unit,
    onStop: (String) -> Unit,
    onDismiss: (String) -> Unit,
    /** Every container process, sampled live; null until the first sample. */
    processes: List<GuestProcess>? = null,
    onCloseAll: () -> Unit = {},
    onEndProcess: (GuestProcess) -> Unit = {},
    /** What an ended session said it was missing, when a package would bring it. */
    missingFor: (RunningSession) -> com.daryan.tessera.container.store.Missing? = { null },
    onInstallMissing: (com.daryan.tessera.core.PermissionManifest, com.daryan.tessera.container.store.Missing) -> Unit = { _, _ -> },
    /** Linux screens that are up right now; each opens in AVNC. */
    displays: List<DisplayServer.State> = emptyList(),
    onOpenDisplay: (DisplayServer.State) -> Unit = {},
    onStopDisplay: (String) -> Unit = {},
    onNewDisplay: () -> Unit = {},
    /** True while a screen starts; "New screen" waits, open rows do not. */
    displayStarting: Boolean = false,
    /** The screen being ended, so only that row's End button waits. */
    displayStopping: String? = null,
    /** Whether AVNC is installed; null before it is checked. */
    viewerInstalled: Boolean? = null,
    onInstallViewer: () -> Unit = {},
) {
    val runningNow by sessions
    val ids = runningNow.map { it.session.id }.toSet()
    // Linux work that isn't an app the user opened: the Files tab's shells, apt.
    val background = processes.orEmpty().filter { it.session !in ids }.groupBy { it.session }
    if (runningNow.isEmpty() && background.isEmpty() && displays.isEmpty()) {
        EmptyState(
            title = "No sessions running",
            body = "Open an app from Apps, or start a screen here. Everything stays here when you leave.",
            padding = padding,
        )
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = padding.calculateTopPadding() + 8.dp,
            bottom = padding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "summary") {
            TaskSummary(
                processes,
                running = runningNow.count { it.running },
                onCloseAll = onCloseAll,
                modifier = Modifier.animateItem(),
            )
        }
        if (displays.isNotEmpty()) {
            item(key = "screens") {
                ScreenCard(
                    displays,
                    displayStarting,
                    displayStopping,
                    viewerInstalled,
                    onOpenDisplay,
                    onStopDisplay,
                    onNewDisplay,
                    onInstallViewer,
                    Modifier.animateItem(),
                )
            }
        }
        items(runningNow.asReversed(), key = { it.session.id }) { s ->
            val mine = processes?.filter { it.session == s.session.id }
            SessionCard(s, mine, onOpen, onStop, onDismiss, onEndProcess, missingFor(s), onInstallMissing, Modifier.animateItem())
        }
        if (background.isNotEmpty()) {
            item(key = "background") {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().animateItem(),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text("In the background", style = MaterialTheme.typography.titleMedium)
                        background.toSortedMap().forEach { (session, procs) ->
                            Spacer(Modifier.height(12.dp))
                            Text(backgroundLabel(session), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            SessionLoad(procs, onEndProcess)
                        }
                    }
                }
            }
        }
    }
}

/** The Linux screens that are up, each a row that hands it to AVNC. */
@Composable
private fun ScreenCard(
    displays: List<DisplayServer.State>,
    starting: Boolean,
    stopping: String?,
    viewerInstalled: Boolean?,
    onOpen: (DisplayServer.State) -> Unit,
    onStop: (String) -> Unit,
    onNew: () -> Unit,
    onInstallViewer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(LauncherIcons.Monitor, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("Screens", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    if (displays.isEmpty()) "None" else "${displays.size} ${if (displays.size == 1) "screen" else "screens"}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(onClick = onNew, enabled = !starting && stopping == null) { Text("New screen") }
            }
            if (displays.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Apps on one screen trust each other: any of them can read the others' windows, " +
                        "clipboard and keys. Keep unrelated apps on separate screens.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (viewerInstalled == false) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("AVNC shows these screens", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Install AVNC once; after that tapping a screen opens it straight there.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(8.dp))
                        FilledTonalButton(onClick = onInstallViewer) { Text("Get AVNC") }
                    }
                }
            }
            displays.forEach { state ->
                Spacer(Modifier.height(8.dp))
                val ending = stopping == state.id
                Surface(
                    onClick = { onOpen(state) },
                    // A dead screen has nothing to show; End stays available to reap it.
                    enabled = state.ready && !ending,
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Linux :${state.display}",
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (state.ready) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                                maxLines = 1,
                            )
                            Text(
                                when {
                                    ending -> "Ending…"
                                    state.ready -> "vnc://127.0.0.1:${state.vnc} · AVNC"
                                    state.stale -> "Not answering: ${state.failed.joinToString()} missing"
                                    else -> "Not answering"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        if (state.ready && !ending) {
                            Icon(LauncherIcons.Globe, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                        IconButton(onClick = { onStop(state.id) }, enabled = stopping == null) {
                            Icon(Icons.Rounded.Close, "End screen", Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionCard(
    s: RunningSession,
    /** Its processes right now; null before the first sample. */
    processes: List<GuestProcess>?,
    onOpen: (String) -> Unit,
    onStop: (String) -> Unit,
    onDismiss: (String) -> Unit,
    onEndProcess: (GuestProcess) -> Unit,
    missing: com.daryan.tessera.container.store.Missing?,
    onInstallMissing: (com.daryan.tessera.core.PermissionManifest, com.daryan.tessera.container.store.Missing) -> Unit,
    modifier: Modifier,
) {
    Surface(
        onClick = { onOpen(s.session.id) },
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (container, onContainer) = appColors(s.app)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(44.dp).clip(appShape(s.app)).background(container),
                ) {
                    AppGlyph(s.app, 22.dp, onContainer)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.app.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        buildString {
                            append(s.statusLabel)
                            append(" · ${s.backend}")
                            append(if (s.app.permissions.root) " · root" else " · user")
                            s.session.display?.let { append(" · display :$it") }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (s.running) {
                    ConfirmButton("End task", onConfirm = { onStop(s.session.id) })
                } else {
                    IconButton(onClick = { onDismiss(s.session.id) }) {
                        Icon(Icons.Rounded.Close, "Dismiss")
                    }
                }
            }
            // What it uses; what it printed is under Logs in the title bar.
            if (s.running && !processes.isNullOrEmpty()) {
                Spacer(Modifier.height(16.dp))
                SessionMeters(processes, gpu = s.session.gpu)
                Spacer(Modifier.height(8.dp))
                SessionLoad(processes, onEndProcess, totals = false)
            }
            // It stopped for want of something a package brings: name it, and offer to get it.
            if (missing != null) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Missing ${missing.label}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    androidx.compose.material3.FilledTonalButton(onClick = { onInstallMissing(s.app, missing) }) { Text("Find and install") }
                }
            }
        }
    }
}

/**
 * What sessions printed, from the title bar's Logs or an app that stopped: one at a time,
 * picked from chips when there are several, selectable, with Copy. Opens on [initial], else
 * the newest.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SessionLogSheet(
    sessions: androidx.compose.runtime.State<List<RunningSession>>,
    initial: String?,
    onDismiss: () -> Unit,
) {
    // Deferred on purpose: the list changes on every line an app prints, and only this sheet
    // should pay for that, not the launcher behind it.
    val logSessions by sessions
    val context = androidx.compose.ui.platform.LocalContext.current
    var picked by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(initial) }
    val s = logSessions.firstOrNull { it.session.id == picked } ?: logSessions.lastOrNull()
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberBottomSheetState(
            initialValue = androidx.compose.material3.SheetValue.Hidden,
            enabledValues = setOf(androidx.compose.material3.SheetValue.Hidden, androidx.compose.material3.SheetValue.Expanded),
        ),
    ) {
        if (s == null) {
            Text(
                "Nothing has run yet. Apps' output shows here while they run and after they stop.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp),
            )
            return@ModalBottomSheet
        }
        // A running session appends output continuously; without the key the whole log is
        // stripped and split again on every frame the sheet draws.
        val text = remember(s.session.id, s.log) {
            s.log.replace(ANSI, "").trim().ifEmpty { "${s.app.name} printed nothing." }
        }
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            if (logSessions.size > 1) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(androidx.compose.foundation.rememberScrollState()).padding(bottom = 12.dp),
                ) {
                    logSessions.asReversed().forEach { o ->
                        androidx.compose.material3.FilterChip(
                            selected = o.session.id == s.session.id,
                            onClick = { picked = o.session.id },
                            label = { Text(o.app.name) },
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(s.app.name, style = MaterialTheme.typography.headlineSmall)
                    Text("${s.statusLabel} · ${s.backend}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                FilledTonalButton(onClick = {
                    context.getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("${s.app.name} log", "${s.app.name}: ${s.statusLabel}\n$text"))
                }) { Text("Copy") }
            }
            Spacer(Modifier.height(12.dp))
            // The last lines first; a tap opens all of it, selectable (Copy takes all either way).
            val lines = remember(text) { text.lines() }
            var expanded by androidx.compose.runtime.saveable.rememberSaveable(s.session.id) { androidx.compose.runtime.mutableStateOf(false) }
            val box = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            if (expanded || lines.size <= PREVIEW_LINES) {
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(
                        text,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = box
                            .heightIn(max = 480.dp)
                            .verticalScroll(androidx.compose.foundation.rememberScrollState())
                            .padding(12.dp),
                    )
                }
            } else {
                Text(
                    lines.takeLast(PREVIEW_LINES).joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = box.clickable { expanded = true }.padding(12.dp),
                )
            }
            if (lines.size > PREVIEW_LINES) {
                androidx.compose.material3.TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "Show less" else "Show all ${lines.size} lines")
                }
            }
        }
    }
}
