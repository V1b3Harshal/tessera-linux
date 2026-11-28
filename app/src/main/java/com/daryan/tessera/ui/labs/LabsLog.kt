// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reading the device's own log, which an app cannot do for itself: `READ_LOGS` has been
 * signature|privileged since Android 4.1, and the shell this app already holds is the way in.
 *
 * A capture polls `logcat -d` rather than holding a `logcat` process open: the shell here is a
 * request/answer backend, and the last few thousand lines are enough to see what a misbehaving app
 * is doing while it does it. Every poll is also appended to a file, so the part that scrolled off
 * the ring is still on disk afterwards.
 */
object LabLog {
    private const val MAX_LINES = 3000
    private const val POLL_MS = 1_500L
    private const val DIRECTORY = "logcat"
    private const val MARK = "#tessera-logcat"

    data class Line(
        val at: Long,
        val level: Char,
        val pid: Int,
        val tag: String,
        val message: String,
        val crash: Boolean = false,
        val id: Long = 0,
        /** The logcat timestamp as printed, which is when the line was written. */
        val stamp: String = "",
        val raw: String = "",
    )

    sealed interface Scope {
        val label: String
        data class App(val packageName: String, override val label: String, val uid: Int) : Scope
        data object Device : Scope {
            override val label = "device"
        }
    }

    data class Session(val file: File, val scope: String, val startedAt: Long, val bytes: Long)

    data class State(
        val running: Boolean = false,
        val scopeLabel: String = "",
        val lines: List<Line> = emptyList(),
        val bytes: Long = 0L,
        val file: File? = null,
        val stoppedBy: String? = null,
    )

    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var outFile: File? = null
    private var written = 0L
    private var lastRaw = ""
    private var lastId = 0L
    private var startedAt = 0L

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun isRunning(): Boolean = job != null

    fun start(context: Context, su: String?, scope: Scope): Boolean {
        if (job != null) return false
        val dir = directory(context)
        runCatching { dir.mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "$stamp-${scope.label}.log")
        val started = System.currentTimeMillis()
        if (!runCatching { file.writeText("$MARK scope=${scope.label} started=$started\n") }.isSuccess) return false

        outFile = file
        startedAt = started
        written = 0
        lastRaw = ""
        lastId = 0
        _state.value = State(running = true, scopeLabel = scope.label, file = file)

        job = work.launch {
            while (isActive) {
                val command = buildString {
                    append("logcat -d -v threadtime -t 1500")
                    if (scope is Scope.App) append(" --uid=${scope.uid}")
                }
                val output = runCatching { Lab.exec(context, su, command, timeoutMs = 20_000)?.out }.getOrNull()
                if (output != null) ingest(output, file)
                delay(POLL_MS)
            }
        }
        return true
    }

    private fun ingest(output: String, file: File) {
        val fresh = output.lineSequence().filter { it.isNotBlank() }.toList()
        val start = fresh.indexOfFirst { it == lastRaw }
        val added = if (lastRaw.isEmpty()) fresh else if (start >= 0) fresh.drop(start + 1) else fresh
        if (added.isEmpty()) return
        lastRaw = fresh.lastOrNull() ?: lastRaw

        val lines = ArrayList<Line>(added.size)
        added.forEach { raw ->
            lines += parse(raw).copy(id = ++lastId)
        }
        written += added.sumOf { it.length + 1L }
        runCatching { file.appendText(added.joinToString("\n", postfix = "\n")) }
        val ring = (_state.value.lines + lines).takeLast(MAX_LINES)
        _state.value = _state.value.copy(lines = ring, bytes = written)
    }

    fun stop(reason: String? = null) {
        val stopped = job ?: return
        job = null
        stopped.cancel()
        _state.value = _state.value.copy(running = false, stoppedBy = reason)
    }

    fun clearStopReason() {
        _state.value = _state.value.copy(stoppedBy = null)
    }

    fun parse(raw: String): Line {
        val match = LINE.matchEntire(raw)
            ?: return Line(System.currentTimeMillis(), 'I', 0, "", raw, crash = isCrash(raw), raw = raw)
        return Line(
            at = System.currentTimeMillis(),
            stamp = "${match.groupValues[1]} ${match.groupValues[2]}",
            level = match.groupValues[5].firstOrNull() ?: 'I',
            pid = match.groupValues[3].toIntOrNull() ?: 0,
            tag = match.groupValues[6].trim(),
            message = match.groupValues[7],
            crash = isCrash(match.groupValues[7]),
            raw = raw,
        )
    }

    private val LINE = Regex(
        "^(\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+(\\d+)\\s+(\\d+)\\s+" +
            "([VDIWEFAS])\\s+(.*?):\\s?(.*)$",
    )

    private val CRASH_MARKERS = listOf(
        "FATAL EXCEPTION", "Fatal signal", "ANR in ", "beginning of crash", "signal 6", "signal 11",
    )

    fun isCrash(message: String): Boolean = CRASH_MARKERS.any { message.contains(it) }

    fun directory(context: Context): File =
        File(context.applicationContext.getExternalFilesDir(null) ?: context.filesDir, DIRECTORY)

    fun sessions(context: Context): List<Session> {
        val files = runCatching { directory(context).listFiles() }.getOrNull() ?: return emptyList()
        return files.filter { it.isFile && it.name.endsWith(".log") }
            .sortedByDescending { it.name }
            .map { file ->
                val head = runCatching { file.bufferedReader().use { it.readLine() } }.getOrNull()
                Session(
                    file = file,
                    scope = head?.substringAfter("scope=", "")?.substringBefore(' ').orEmpty().ifEmpty { "device" },
                    startedAt = head?.substringAfter("started=", "")?.substringBefore(' ')?.toLongOrNull()
                        ?: file.lastModified(),
                    bytes = file.length(),
                )
            }
    }

    fun delete(session: Session): Boolean {
        if (isRunning() && session.file == outFile) return false
        return runCatching { session.file.delete() }.getOrDefault(false)
    }

    fun read(session: Session, limit: Int = MAX_LINES): List<Line> {
        val lines = mutableListOf<Line>()
        runCatching {
            session.file.bufferedReader().use { reader ->
                var first = true
                var id = 0L
                reader.forEachLine { raw ->
                    if (first) {
                        first = false
                        if (raw.startsWith(MARK)) return@forEachLine
                    }
                    lines += parse(raw).copy(id = ++id)
                    if (lines.size > limit) lines.removeAt(0)
                }
            }
        }
        return lines
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "${bytes / 1024} kB"
        else -> "$bytes B"
    }
}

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
