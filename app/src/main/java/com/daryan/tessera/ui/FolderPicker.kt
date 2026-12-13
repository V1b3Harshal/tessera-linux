// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.files.FileEntry

/**
 * Picks a folder as the container sees it: the phone's storage at /home/user/Phone, Debian's own
 * folders anywhere else. Everything is listed through [browser], so both worlds browse the same.
 */
@Composable
fun FolderPickerDialog(
    browser: FileBrowser,
    start: String = "",
    title: String = "Start folder",
    /** Also list files, and pick one instead of the folder itself. */
    pickFile: Boolean = false,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val home = FileBrowser.HOME
    var dir by remember { mutableStateOf(start.ifBlank { home }.trimEnd('/').ifEmpty { "/" }) }
    var entries by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(dir) {
        loading = true
        error = null
        entries = runCatching {
            // Phone folders are stored as /home/user/Phone/...; browse them where they really are.
            browser.listAt(androidPath(dir)).map { it.copy(path = guestPath(it.path)) }
        }.getOrElse {
            error = it.message ?: "Couldn't read this folder"
            emptyList()
        }
        loading = false
    }
    val up = if (dir == "/") null else dir.substringBeforeLast('/').ifEmpty { "/" }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { dir = home }) { Text("Home") }
                    TextButton(onClick = { dir = Shortcut.PHONE_DIR }) { Text("Phone") }
                    TextButton(onClick = { dir = "/" }) { Text("Linux") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { up?.let { dir = it } }, enabled = up != null) {
                        Icon(Icons.Rounded.KeyboardArrowUp, "Up")
                    }
                    Text(
                        dir,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Box(Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp)) {
                    when {
                        loading -> CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp))
                        error != null -> Text(
                            error.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.align(Alignment.Center).padding(16.dp),
                        )
                        else -> {
                            val folders = entries.filter { !it.hidden && (it.isDir || pickFile) }
                            if (folders.isEmpty()) {
                                Text(
                                    "No folders here",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.align(Alignment.Center),
                                )
                            } else {
                                LazyColumn {
                                    items(folders, key = { it.path }) { e ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    if (e.isDir) dir = e.path
                                                    else onPick(e.path)
                                                }
                                                .padding(horizontal = 8.dp, vertical = 12.dp),
                                        ) {
                                            Icon(if (e.isDir) LauncherIcons.Folder else LauncherIcons.File, null, Modifier.size(20.dp))
                                            Spacer(Modifier.width(12.dp))
                                            Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!pickFile) TextButton(onClick = { onPick(dir) }) { Text("Use this folder") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** [guest] as Android's own path, for the phone's storage that the picker browses directly. */
private fun androidPath(guest: String): String = when {
    guest == Shortcut.PHONE_DIR -> Shortcut.PHONE_PATH
    guest.startsWith("${Shortcut.PHONE_DIR}/") -> Shortcut.PHONE_PATH + guest.removePrefix(Shortcut.PHONE_DIR)
    else -> guest
}

/** Android's path back as the container sees it; anything else stays as it is. */
private fun guestPath(android: String): String = Shortcut.guestFolder(android) ?: android
