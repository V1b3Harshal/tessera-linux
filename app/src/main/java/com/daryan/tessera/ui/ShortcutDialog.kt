// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalLayoutApi::class)

package com.daryan.tessera.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.daryan.tessera.Shortcut
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.files.Program
import com.daryan.tessera.files.shellQuote
import kotlinx.coroutines.launch

private val ICON_CHOICES = listOf(
    "terminal" to "Terminal", "code" to "Code", "globe" to "Web", "monitor" to "Desktop",
    "folder" to "Files", "spark" to "AI",
)

/** Makes a new shortcut ([shortcut] with an empty id) or edits one. */
@Composable
fun ShortcutDialog(
    shortcut: Shortcut,
    browser: FileBrowser,
    onDismiss: () -> Unit,
    onSave: (Shortcut) -> Unit,
    /** The guest's PATH, for picking an installed program; empty hides the button. */
    loadPrograms: suspend () -> List<Program> = { emptyList() },
) {
    var name by remember { mutableStateOf(shortcut.name) }
    var command by remember { mutableStateOf(shortcut.command) }
    var packages by remember { mutableStateOf(shortcut.packages.joinToString(" ")) }
    var startFolder by remember { mutableStateOf(shortcut.startFolder) }
    var window by remember { mutableStateOf(shortcut.window) }
    var root by remember { mutableStateOf(shortcut.root) }
    var storage by remember { mutableStateOf(shortcut.storage) }
    var icon by remember { mutableStateOf(shortcut.icon) }
    val scope = rememberCoroutineScope()
    // A folder picker over both worlds: the phone's storage and Debian's own folders.
    var picking by remember { mutableStateOf(false) }
    // The PATH picker: programs installed by npm, bun, curl, brew, pnpm or anything else.
    var pickingProgram by remember { mutableStateOf(false) }
    var programs by remember { mutableStateOf<List<Program>?>(null) }
    var programError by remember { mutableStateOf<String?>(null) }
    if (pickingProgram) {
        ProgramPickerDialog(
            programs = programs,
            error = programError,
            onPick = { program ->
                command = shellQuote(program.path)
                if (name.isBlank()) name = program.name
                pickingProgram = false
            },
            onDismiss = { pickingProgram = false },
        )
    }
    if (picking) {
        FolderPickerDialog(
            browser = browser,
            start = startFolder,
            onPick = { folder ->
                startFolder = folder
                if (folder == Shortcut.PHONE_DIR || folder.startsWith("${Shortcut.PHONE_DIR}/")) storage = true
                picking = false
            },
            onDismiss = { picking = false },
        )
    }
    if (!picking && !pickingProgram) AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (shortcut.id.isEmpty()) "New shortcut" else "Edit shortcut") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (shortcut.id.isNotEmpty()) {
                    Text(
                        "${shortcut.sourceLabel} · ${if (shortcut.advanced) "Advanced commands" else "Shortcuts"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    command, { command = it },
                    label = { Text("Command") },
                    placeholder = { Text("htop") },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                )
                Text(
                    "Runs in bash as a login shell. Several lines are fine.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = {
                        pickingProgram = true
                        if (programs == null) scope.launch {
                            programError = null
                            programs = runCatching { loadPrograms() }
                                .onFailure { programError = it.message ?: "Couldn't read Linux's PATH" }
                                .getOrDefault(emptyList())
                        }
                    },
                    enabled = true,
                ) { Text("Choose an installed program") }
                OutlinedTextField(
                    packages, { packages = it },
                    label = { Text("Packages (optional)") },
                    placeholder = { Text("python3 git ffmpeg") },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    supportingText = { Text("Debian packages it needs. Offered for install before the first run") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Type", style = MaterialTheme.typography.labelLarge)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(false to "Terminal", true to "Window").forEachIndexed { i, (value, label) ->
                        SegmentedButton(
                            selected = window == value,
                            onClick = { window = value },
                            shape = SegmentedButtonDefaults.itemShape(i, 2),
                        ) { Text(label) }
                    }
                }
                Text(
                    if (window) "Opens in a window with a display and sound, for graphical programs."
                    else "Opens in a terminal, for command-line programs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("Icon", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ICON_CHOICES.forEach { (key, label) ->
                        FilterChip(
                            selected = icon == key,
                            onClick = { icon = key },
                            leadingIcon = { Icon(appIcon(key), null, Modifier.size(18.dp)) },
                            label = { Text(label) },
                        )
                    }
                }
                Text("Start folder", style = MaterialTheme.typography.labelLarge)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        startFolder.ifBlank { "Home" },
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { picking = true }) { Text("Choose") }
                    if (startFolder.isNotBlank()) TextButton(onClick = { startFolder = "" }) { Text("Clear") }
                }
                Text(
                    "Where the command starts. Pick a phone folder (it appears as /home/user/Phone/...) or any folder in Debian's own filesystem",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SwitchLine("Phone storage", "Your phone's files at /home/user/Phone, for scripts that read or write them", storage) { storage = it }
                SwitchLine("Run as root", "Root inside the container", root) { root = it }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        shortcut.copy(
                            name = name.trim(),
                            command = command.trim(),
                            packages = packages.split(Regex("[\\s,]+")).filter { it.isNotBlank() },
                            window = window,
                            root = root,
                            storage = storage,
                            startFolder = startFolder,
                            icon = icon,
                        ),
                    )
                },
                enabled = name.isNotBlank() && command.isNotBlank(),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SwitchLine(title: String, detail: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

/** Searches the guest's PATH; picking one fills the shortcut's command with its path. */
@Composable
private fun ProgramPickerDialog(
    programs: List<Program>?,
    error: String?,
    onPick: (Program) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Installed programs") },
        text = {
            Column {
                OutlinedTextField(
                    query, { query = it },
                    label = { Text("Search") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                when {
                    error != null -> Text(error, color = MaterialTheme.colorScheme.error)
                    programs == null -> Text("Looking through Linux's PATH…")
                    programs.isEmpty() -> Text("No executables found. Install one in a terminal first.")
                    else -> {
                        val shown = programs.filter {
                            query.isBlank() || it.name.contains(query, ignoreCase = true) || it.path.contains(query, ignoreCase = true)
                        }
                        Text(
                            "${shown.size} of ${programs.size}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LazyColumn(Modifier.heightIn(max = 360.dp)) {
                            items(shown, key = { it.path }) { program ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { onPick(program) }.padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(program.name, style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            program.path,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/**
 * Offered after a terminal closes: the programs that appeared on PATH since the last scan. It
 * knows nothing about installers, so anything the user ran counts.
 */
@Composable
fun NewProgramsDialog(programs: List<Program>, onAdd: (List<Program>) -> Unit, onDismiss: () -> Unit) {
    val chosen = remember(programs) { mutableStateOf<Set<String>>(programs.mapTo(mutableSetOf()) { it.path }) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (programs.size == 1) "Add ${programs.first().name} to Apps?" else "Add ${programs.size} new programs?")
        },
        text = {
            Column {
                Text(
                    "These appeared in Linux while you were in a terminal. Pick the ones to put on the launcher.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    items(programs, key = { it.path }) { program ->
                        val on = program.path in chosen.value
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { chosen.value = if (on) chosen.value - program.path else chosen.value + program.path }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = on,
                                onCheckedChange = { checked ->
                                    chosen.value = if (checked) chosen.value + program.path else chosen.value - program.path
                                },
                            )
                            Column(Modifier.weight(1f)) {
                                Text(program.name, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    program.path,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onAdd(programs.filter { it.path in chosen.value }) },
                enabled = chosen.value.isNotEmpty(),
            ) { Text("Add to Apps") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
    )
}
