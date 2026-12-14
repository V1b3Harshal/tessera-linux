// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp

/**
 * An intent, described by hand.
 *
 * The activity list answers "what does this app have"; this answers "make this happen". Every
 * field is written out because none of it can be inferred: an action, data, a type, a component,
 * categories, and whatever extras and flags the receiver expects. It also takes an intent as a URI
 * (`Intent.URI_INTENT_SCHEME`), which is the format automation tools and the Activity Launcher
 * plugin pass around.
 */
class IntentDraft {
    var uri by mutableStateOf("")
    var action by mutableStateOf("")
    var data by mutableStateOf("")
    var type by mutableStateOf("")
    var component by mutableStateOf("")
    var packageName by mutableStateOf("")
    var categories by mutableStateOf("")
    var extras by mutableStateOf<List<Extra>>(emptyList())
    var flags by mutableStateOf<Set<Int>>(emptySet())
    var operation by mutableStateOf(IntentOperation.ACTIVITY)
    var targets by mutableStateOf<List<LabActivities.Target>>(emptyList())
    var message by mutableStateOf<String?>(null)
    var warning by mutableStateOf<String?>(null)

    private var nextId = 1

    fun prefill(packageName: String, name: String) {
        this.packageName = packageName
        component = name
        operation = IntentOperation.ACTIVITY
        message = null
        warning = null
    }

    fun addExtra() {
        extras = extras + Extra("", ExtraType.STRING, "", nextId++)
    }

    fun removeExtra(id: Int) {
        extras = extras.filterNot { it.id == id }
    }

    fun editExtra(id: Int, edit: (Extra) -> Extra) {
        extras = extras.map { if (it.id == id) edit(it) else it }
    }

    fun sendable(): Boolean =
        action.isNotBlank() || data.isNotBlank() || component.isNotBlank() || packageName.isNotBlank()

    fun spec(): IntentSpec = IntentSpec(
        operation = operation,
        action = action,
        data = data,
        type = type,
        component = component,
        packageName = packageName,
        categories = categories,
        extras = extras,
        flags = flags,
    )

    fun build(): Intent = spec().build()

    fun load() {
        val parsed = IntentSpec.parse(uri)
        if (parsed == null) {
            message = "That is not an intent URI."
            return
        }
        action = parsed.action
        data = parsed.data
        type = parsed.type
        packageName = parsed.packageName
        component = parsed.component
        categories = parsed.categories
        flags = parsed.flags
        extras = parsed.extras.mapIndexed { index, extra -> extra.copy(id = index + 1) }
        message = null
        warning = null
    }
}

/** The form: one field per thing an intent can be. [onPick] goes to the activity list. */
@Composable
fun IntentForm(
    draft: IntentDraft,
    onPick: () -> Unit,
    /** Room for the dock, so the last flag chip is not left under it. */
    bottomInset: Dp = 0.dp,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {},
) {
    IntentFormBody(draft, onPick, bottomInset, content)
}

@Composable
private fun IntentFormBody(
    draft: IntentDraft,
    onPick: () -> Unit,
    bottomInset: Dp,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    val draftContext = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.foundation.lazy.LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp,
            top = 8.dp,
            end = 16.dp,
            bottom = bottomInset + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "intro") { FormNote("An intent is sent as the shell, so it can reach components this app cannot start itself.") }

        draft.message?.let { text -> item(key = "message") { FormNote(text, error = true) } }

        draft.warning?.let { text -> item(key = "warning") { FormNote(text) } }

        item(key = "operations") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IntentOperation.entries.forEach { operation ->
                    FilterChip(
                        selected = draft.operation == operation,
                        onClick = { draft.operation = operation },
                        label = { Text(operation.label) },
                    )
                }
            }
        }

        if (draft.sendable()) {
            val broadcast = draft.operation == IntentOperation.BROADCAST
            item(key = "targets") {
                FormNote(
                    text = when {
                        draft.targets.isNotEmpty() ->
                            "${draft.targets.size} receiver(s): " +
                                draft.targets.take(3).joinToString(", ") { it.label }
                        broadcast ->
                            "No exported receiver is visible for that intent; non-exported ones never appear in this check."
                        else -> "Nothing on this phone answers that intent."
                    },
                    error = draft.targets.isEmpty() && !broadcast,
                )
            }
        }

        item(key = "uri") {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FormField(draft.uri, { draft.uri = it }, "Intent URI")
                    OutlinedButton(onClick = { draft.load() }) { Text("Load the URI into the fields") }
                }
            }
        }

        item(key = "fields") {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FormField(draft.action, { draft.action = it }, "Action")
                    FormField(draft.data, { draft.data = it }, "Data")
                    FormField(draft.type, { draft.type = it }, "Type")
                    FormField(draft.component, { draft.component = it }, "Component")
                    OutlinedButton(onClick = onPick) {
                        Icon(Icons.Filled.Search, contentDescription = null)
                        Text("Choose an activity", Modifier.padding(start = 8.dp))
                    }
                    FormField(draft.packageName, { draft.packageName = it }, "Package")
                    FormField(draft.categories, { draft.categories = it }, "Categories, comma separated")
                }
            }
        }

        item(key = "extras-title") { FormTitle("Extras") }

        // Keyed by the extra, not the row: removing one must not slide another extra's text
        // field out from under the keyboard.
        items(draft.extras, key = { it.id }) { extra ->
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f)) {
                            FormField(extra.key, { value -> draft.editExtra(extra.id) { it.copy(key = value) } }, "Key")
                        }
                        ExtraTypeMenu(extra.type) { chosen -> draft.editExtra(extra.id) { it.copy(type = chosen) } }
                        IconButton(onClick = { draft.removeExtra(extra.id) }) {
                            Icon(Icons.Filled.Close, contentDescription = "Remove the extra")
                        }
                    }
                    FormField(extra.value, { value -> draft.editExtra(extra.id) { it.copy(value = value) } }, "Value")
                }
            }
        }

        item(key = "add-extra") {
            OutlinedButton(onClick = { draft.addExtra() }) {
                Icon(Icons.Filled.Add, contentDescription = null)
                Text("Add an extra", Modifier.padding(start = 8.dp))
            }
        }

        item(key = "flags-title") { FormTitle("Flags") }

        item(key = "flags") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IntentFlags.forEach { flag ->
                    FilterChip(
                        selected = flag.value in draft.flags,
                        onClick = {
                            draft.flags = if (flag.value in draft.flags) {
                                draft.flags - flag.value
                            } else {
                                draft.flags + flag.value
                            }
                        },
                        label = { Text(flag.label) },
                    )
                }
            }
        }

        if (draft.sendable()) {
            val broadcast = draft.operation == IntentOperation.BROADCAST
            val command = LabActivities.command(draft.build(), broadcast)
            item(key = "command") {
                LabCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FormTitle("Command")
                        LabOutput(command)
                        OutlinedButton(
                            onClick = {
                                val context = draftContext
                                context.getSystemService(android.content.ClipboardManager::class.java)
                                    .setPrimaryClip(
                                        android.content.ClipData.newPlainText("am", command),
                                    )
                                android.widget.Toast.makeText(context, "Command copied", android.widget.Toast.LENGTH_SHORT)
                                    .show()
                            },
                        ) { Text("Copy the command") }
                    }
                }
            }
        }

        content()
    }
}

@Composable
private fun ExtraTypeMenu(selected: ExtraType, onSelect: (ExtraType) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Text(selected.name.lowercase().replaceFirstChar { it.uppercase() })
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ExtraType.entries.forEach { candidate ->
                DropdownMenuItem(
                    text = { Text(candidate.name.lowercase().replaceFirstChar { it.uppercase() }) },
                    onClick = {
                        onSelect(candidate)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun FormField(value: String, onValueChange: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun FormTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
}

@Composable
private fun FormNote(text: String, error: Boolean = false) {
    Text(
        text,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
