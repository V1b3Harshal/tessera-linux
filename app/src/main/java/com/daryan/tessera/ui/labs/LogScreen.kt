@file:OptIn(ExperimentalMaterial3Api::class)

package com.daryan.tessera.ui.labs


import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.daryan.tessera.ui.LauncherIcons
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

private enum class LogFilter { ALL, PROBLEMS, CRASHES }

@Composable
fun LogScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    LabPage(
        padding = padding,
        title = "Log",
        subtitle = when (tab) {
            0 -> "Record what the device is saying"
            else -> "What has been recorded"
        },
        onBack = onBack,
    ) {
        item {
            PrimaryTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Capture") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Saved") })
            }
        }
        if (tab == 0) captureItems(session) else savedItems()
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.captureItems(session: LabSession) {
    item {
        CapturePanel(session)
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.savedItems() {
    item {
        SavedPanel()
    }
}

@Composable
private fun CapturePanel(session: LabSession) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by LabLog.state.collectAsState()
    var chosen by remember { mutableStateOf<LabLog.Scope?>(null) }
    var picking by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(LogFilter.ALL) }
    var apps by remember { mutableStateOf<List<LabApp>?>(null) }

    LaunchedEffect(picking) {
        if (picking && apps == null) apps = Lab.apps(context, session.su)
    }

    val shown = remember(state.lines, query, filter) {
        state.lines.filter { line ->
            when (filter) {
                LogFilter.ALL -> true
                LogFilter.PROBLEMS -> line.level == 'W' || line.level == 'E' || line.level == 'F'
                LogFilter.CRASHES -> line.crash
            }
        }.filter {
            query.isBlank() || it.message.contains(query, true) || it.tag.contains(query, true)
        }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    if (LabLog.isRunning()) {
                        LabLog.stop()
                    } else {
                        val picked = chosen ?: LabLog.Scope.Device
                        if (!LabLog.start(context, session.su, picked)) {
                            LabLog.clearStopReason()
                        }
                    }
                },
            ) {
                Text(if (state.running) "Stop" else "Start")
            }
            TextButton(onClick = { picking = true }, enabled = !state.running) {
                Text(chosen?.label ?: "Whole device", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(
            if (state.running) {
                "Recording ${state.scopeLabel} · ${state.lines.size} lines · ${LabLog.sizeText(state.bytes)}"
            } else {
                "Idle"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(selected = filter == LogFilter.ALL, onClick = { filter = LogFilter.ALL }, label = { Text("All ${state.lines.size}") })
            FilterChip(
                selected = filter == LogFilter.PROBLEMS,
                onClick = { filter = LogFilter.PROBLEMS },
                label = { Text("Problems ${state.lines.count { it.level == 'W' || it.level == 'E' || it.level == 'F' }}") },
            )
            FilterChip(
                selected = filter == LogFilter.CRASHES,
                onClick = { filter = LogFilter.CRASHES },
                label = { Text("Crashes ${state.lines.count { it.crash }}") },
            )
        }
        LabSearch(query, { query = it }, "Find a line or a tag")
        if (state.running) LabNote("New lines arrive every 1.5 seconds. Stop before sharing.")
        state.file?.let { file ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { share(context, file) }) { Text("Share the file") }
                TextButton(
                    onClick = {
                        val text = shown.takeLast(300).joinToString("\n") { lineText(it) }
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(ClipData.newPlainText("logcat", text))
                    },
                ) { Text("Copy shown") }
            }
        }
        if (shown.isEmpty()) {
            LabNote(if (state.running) "Waiting for the first lines…" else "Nothing recorded yet.")
        } else {
            LazyColumn(Modifier.fillMaxWidth().height(460.dp)) {
                items(shown, key = { it.id }) { line ->
                    Text(
                        lineText(line),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = when (line.level) {
                            'E', 'F', 'A' -> MaterialTheme.colorScheme.error
                            'W' -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
                    )
                }
            }
        }
    }

    if (picking) {
        val list = apps
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text("Record which log?") },
            text = {
                Column(Modifier.height(380.dp)) {
                    if (list == null) {
                        LabLoading("Reading installed apps…")
                    } else {
                        LazyColumn(Modifier.fillMaxSize()) {
                            item {
                                androidx.compose.material3.ListItem(
                                    headlineContent = { Text("Whole device") },
                                    colors = androidx.compose.material3.ListItemDefaults.colors(
                                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                                    modifier = Modifier.clickable {
                                        chosen = LabLog.Scope.Device
                                        picking = false
                                    },
                                )
                            }
                            items(list, key = { it.packageName }) { app ->
                                androidx.compose.material3.ListItem(
                                    headlineContent = { Text(app.label) },
                                    supportingContent = { Text(app.packageName, style = MaterialTheme.typography.bodySmall) },
                                    colors = androidx.compose.material3.ListItemDefaults.colors(
                                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                                    modifier = Modifier.clickable {
                                        val uid = runCatching {
                                            context.packageManager.getApplicationInfo(app.packageName, 0).uid
                                        }.getOrDefault(0)
                                        chosen = LabLog.Scope.App(app.packageName, app.label, uid)
                                        picking = false
                                    },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SavedPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sessions by remember { mutableStateOf<List<LabLog.Session>>(emptyList()) }
    var viewing by remember { mutableStateOf<LabLog.Session?>(null) }
    var version by remember { mutableIntStateOf(0) }

    LaunchedEffect(version) {
        sessions = withContext(Dispatchers.IO) { LabLog.sessions(context) }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { version++ }) { Text("Refresh") }
            if (sessions.isNotEmpty()) {
                TextButton(
                    onClick = {
                        scope.launch {
                            sessions.forEach { LabLog.delete(it) }
                            version++
                        }
                    },
                ) { Text("Delete all") }
            }
        }
        if (sessions.isEmpty()) {
            LabNote("No capture yet. Start one on the Capture tab.")
        } else {
            LazyColumn(Modifier.fillMaxWidth().height(520.dp)) {
                items(sessions, key = { it.file.name }) { entry ->
                    LabCard {
                        androidx.compose.material3.ListItem(
                            headlineContent = { Text(entry.file.name) },
                            supportingContent = {
                                Text(
                                    "${entry.scope} · ${LabLog.sizeText(entry.bytes)} · " +
                                        SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(entry.startedAt)),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            leadingContent = {
                                androidx.compose.material3.Icon(
                                    LauncherIcons.Bug,
                                    contentDescription = null,
                                )
                            },
                            trailingContent = {
                                Row {
                                    TextButton(onClick = { viewing = entry }) { Text("Open") }
                                    TextButton(onClick = { share(context, entry.file) }) { Text("Share") }
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                LabLog.delete(entry)
                                                version++
                                            }
                                        },
                                    ) { Text("Delete") }
                                }
                            },
                            colors = androidx.compose.material3.ListItemDefaults.colors(
                                containerColor = androidx.compose.ui.graphics.Color.Transparent,
                            ),
                        )
                    }
                }
            }
        }
    }

    viewing?.let { entry ->
        val lines = remember(entry) { LabLog.read(entry) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { viewing = null },
            title = { Text(entry.file.name) },
            text = {
                LazyColumn(Modifier.height(460.dp)) {
                    items(lines, key = { it.id }) { line ->
                        Text(
                            lineText(line),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = when (line.level) {
                                'E', 'F', 'A' -> MaterialTheme.colorScheme.error
                                'W' -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { viewing = null }) { Text("Close") } },
        )
    }
}

private fun lineText(line: LabLog.Line): String {
    val stamp = line.stamp.ifEmpty {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(line.at))
    }
    return "$stamp ${line.level}/${line.tag}(${line.pid}): ${line.message}"
}

private fun share(context: Context, file: File) {
    runCatching {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share the log"))
    }
}
