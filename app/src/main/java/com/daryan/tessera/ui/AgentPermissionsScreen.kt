// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class)

package com.daryan.tessera.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.daryan.tessera.agent.AgentPermissions
import com.daryan.tessera.agent.AgentTool
import com.daryan.tessera.agent.ApprovalDecision
import com.daryan.tessera.agent.ApprovalRequest
import com.daryan.tessera.agent.ToolAccess

/**
 * The prompt for one destructive call. It names the tool, says what the tool does, and shows
 * the arguments it was called with, so the answer is about what will happen rather than a name.
 */
@Composable
fun AgentApprovalDialog(request: ApprovalRequest, onAnswer: (ApprovalDecision) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(ApprovalDecision.DENY) },
        title = { Text(request.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.description)
                Text(
                    request.tool + (request.sessionId?.let { " · session $it" } ?: ""),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    request.arguments,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                )
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = { onAnswer(ApprovalDecision.ONCE) }) { Text("Allow once") }
                TextButton(onClick = { onAnswer(ApprovalDecision.SESSION) }) { Text("Allow for this session") }
                TextButton(onClick = { onAnswer(ApprovalDecision.ALWAYS) }) { Text("Always allow") }
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(ApprovalDecision.DENY) }) { Text("Deny") }
        },
    )
}

private val ToolAccess.label: String
    get() = when (this) {
        ToolAccess.ASK -> "Ask"
        ToolAccess.ALLOW -> "Allow"
        ToolAccess.DENY -> "Deny"
    }

/**
 * The policy for tools that change the phone. Every destructive tool has three answers; the
 * broad switch skips the prompt, and a per-tool Deny still wins over it.
 */
@Composable
fun AgentPermissionsScreen(
    tools: List<AgentTool>,
    permissions: AgentPermissions,
    revision: Int,
    onAccess: (String, ToolAccess) -> Unit,
    onAllowAll: (Boolean) -> Unit,
    onClearSession: () -> Unit,
    onReset: () -> Unit,
    onClose: () -> Unit,
) {
    val back = rememberBackSwipe(onBack = onClose)
    // revision is the cache key: the store is a file, and this is how a write shows up.
    val allowAll = remember(revision) { permissions.allowAll() }
    val session = remember(revision) { permissions.sessionGrants() }
    val access = remember(revision, tools) { tools.associate { it.name to permissions.access(it.name) } }
    val groups = remember(tools) { tools.groupBy { it.group }.toSortedMap() }

    Scaffold(
        modifier = Modifier.backSwipePage(back),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text("Agent permissions") },
                navigationIcon = {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 40.dp),
        ) {
            item {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Only tools that change the phone ask. Reading state, files and logs never does.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Allow every destructive tool", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "No prompts at all. A tool set to Deny below still refuses.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = allowAll, onCheckedChange = onAllowAll)
                        }
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("This session", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    if (session.isEmpty()) {
                                        "No tools allowed for this run of Tessera."
                                    } else {
                                        "${session.size} tool(s) allowed until Tessera restarts."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (session.isNotEmpty()) TextButton(onClick = onClearSession) { Text("Clear") }
                        }
                        TextButton(onClick = onReset) { Text("Put every tool back to Ask") }
                    }
                }
            }
            groups.forEach { (group, groupTools) ->
                item(key = "group-$group") {
                    Text(
                        group.replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 28.dp, end = 28.dp, top = 16.dp, bottom = 4.dp),
                    )
                }
                items(groupTools, key = { it.name }) { tool ->
                    ToolPermissionRow(
                        tool = tool,
                        access = access[tool.name] ?: ToolAccess.ASK,
                        inSession = tool.name in session,
                        onAccess = { onAccess(tool.name, it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolPermissionRow(
    tool: AgentTool,
    access: ToolAccess,
    inSession: Boolean,
    onAccess: (ToolAccess) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(tool.title) },
        supportingContent = {
            Column {
                Text(tool.description, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                Text(
                    tool.name + if (inSession) " · allowed this session" else "",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = { open = true }) { Text(access.label) }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    ToolAccess.entries.forEach { choice ->
                        DropdownMenuItem(
                            text = { Text(choice.label) },
                            onClick = {
                                open = false
                                onAccess(choice)
                            },
                        )
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
    HorizontalDivider(Modifier.padding(start = 28.dp))
}
