// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class)

package com.daryan.tessera.ui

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.agent.AgentApprovals
import com.daryan.tessera.agent.AgentPermissions
import com.daryan.tessera.agent.AgentTool
import com.daryan.tessera.agent.ApprovalDecision
import com.daryan.tessera.agent.ApprovalRequest
import com.daryan.tessera.agent.ToolAccess

/**
 * The prompt for one destructive call: a card over the window the user is in. It names the
 * tool, says what the tool does, and shows the arguments it was called with, so the answer is
 * about what will happen rather than a name.
 */
@Composable
fun AgentApprovalDialog(request: ApprovalRequest, onAnswer: (ApprovalDecision) -> Unit) {
    Dialog(
        onDismissRequest = { onAnswer(ApprovalDecision.DENY) },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
                modifier = Modifier.fillMaxWidth(0.92f),
            ) {
                Column(
                    Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "An agent wants to change this phone",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(request.title, style = MaterialTheme.typography.headlineSmall)
                    Text(request.description, style = MaterialTheme.typography.bodyMedium)
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 200.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                    Button(
                        onClick = { onAnswer(ApprovalDecision.ONCE) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Allow once") }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { onAnswer(ApprovalDecision.SESSION) },
                            modifier = Modifier.weight(1f),
                        ) { Text("This session", maxLines = 1) }
                        OutlinedButton(
                            onClick = { onAnswer(ApprovalDecision.ALWAYS) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Always", maxLines = 1) }
                    }
                    Text(
                        "This session: no more prompts for ${request.tool} until Tessera restarts. " +
                            "Always: no more prompts for it, kept.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { onAnswer(ApprovalDecision.DENY) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Deny") }
                }
            }
        }
    }
}

/** Draws whichever prompt is waiting, in the window in front. */
@Composable
fun AgentApprovalHost(approvals: AgentApprovals) {
    val request by approvals.current.collectAsStateWithLifecycle()
    request?.let { AgentApprovalDialog(it, onAnswer = approvals::answer) }
}

private val ToolAccess.label: String
    get() = when (this) {
        ToolAccess.ASK -> "Ask"
        ToolAccess.ALLOW -> "Allow"
        ToolAccess.DENY -> "Deny"
    }

private val ToolAccess.hint: String
    get() = when (this) {
        ToolAccess.ASK -> "Wait for your answer"
        ToolAccess.ALLOW -> "Run without asking"
        ToolAccess.DENY -> "Never run"
    }

/**
 * The policy for tools that change the phone. Every tool has the same three answers, and every
 * answer is written where the row can show it: there is no hidden "allow all" layer, so what a
 * row says is what happens. The top card sets all of them at once, and the search box narrows
 * 50-odd tools down to the one being looked for.
 */
@Composable
fun AgentPermissionsScreen(
    tools: List<AgentTool>,
    permissions: AgentPermissions,
    revision: Int,
    onAccess: (String, ToolAccess) -> Unit,
    onAllAccess: (ToolAccess) -> Unit,
    onClearSession: () -> Unit,
    onClose: () -> Unit,
) {
    val back = rememberBackSwipe(onBack = onClose)
    // revision is the cache key: the store is a file, and this is how a write shows up.
    val session = remember(revision) { permissions.sessionGrants() }
    val access = remember(revision, tools) {
        tools.associate { it.name to permissions.access(it.name) }
    }
    var query by remember { mutableStateOf("") }
    val shown = remember(tools, access, query) {
        val text = query.trim()
        tools.filter {
            text.isEmpty() ||
                it.name.contains(text, true) ||
                it.title.contains(text, true) ||
                it.group.contains(text, true)
        }
    }
    val groups = remember(shown) { shown.groupBy { it.group }.toSortedMap() }
    val common = remember(access) { access.values.distinct().singleOrNull() }
    val allowed = access.values.count { it == ToolAccess.ALLOW }
    val denied = access.values.count { it == ToolAccess.DENY }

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
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Only tools that change the phone are listed. Reading state, files and " +
                                "logs never asks.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("All ${tools.size} tools", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    when {
                                        common != null -> "All ${common.label.lowercase()}."
                                        else -> "$allowed allowed, $denied denied, the rest ask."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (common == null) {
                                Text("Mixed", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ToolAccess.entries.forEach { choice ->
                                AccessChip(choice, common == choice) { onAllAccess(choice) }
                            }
                        }
                        Text(
                            "Sets every tool at once. Change any tool below afterwards.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("This session", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    if (session.isEmpty()) {
                                        "Nothing allowed for this run of Tessera."
                                    } else {
                                        "${session.size} tool(s) allowed until Tessera restarts: " +
                                            session.sorted().joinToString(", ")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (session.isNotEmpty()) TextButton(onClick = onClearSession) { Text("Clear") }
                        }
                    }
                }
            }
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    singleLine = true,
                    placeholder = { Text("Find a tool") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "Clear search") }
                        }
                    },
                )
            }
            if (shown.isEmpty()) {
                item {
                    Text(
                        "No tool matches \"$query\".",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp),
                    )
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

/** One of the three answers, coloured by what it means: neutral, go, stop. */
@Composable
private fun AccessChip(access: ToolAccess, selected: Boolean, onClick: () -> Unit) {
    val colors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = when (access) {
            ToolAccess.ASK -> MaterialTheme.colorScheme.secondaryContainer
            ToolAccess.ALLOW -> MaterialTheme.colorScheme.primaryContainer
            ToolAccess.DENY -> MaterialTheme.colorScheme.errorContainer
        },
        selectedLabelColor = when (access) {
            ToolAccess.ASK -> MaterialTheme.colorScheme.onSecondaryContainer
            ToolAccess.ALLOW -> MaterialTheme.colorScheme.onPrimaryContainer
            ToolAccess.DENY -> MaterialTheme.colorScheme.onErrorContainer
        },
    )
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(access.label) },
        colors = colors,
    )
}

@Composable
private fun ToolPermissionRow(
    tool: AgentTool,
    access: ToolAccess,
    inSession: Boolean,
    onAccess: (ToolAccess) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tool.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (inSession) {
                Text(
                    "allowed this session",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Text(
            tool.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
        )
        Text(
            tool.name,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolAccess.entries.forEach { choice ->
                AccessChip(choice, access == choice) { onAccess(choice) }
            }
            Spacer(Modifier.weight(1f))
            Text(
                access.hint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    HorizontalDivider(Modifier.padding(start = 20.dp))
}
