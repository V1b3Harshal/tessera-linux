// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package com.daryan.tessera.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.daryan.tessera.LauncherApplication
import com.daryan.tessera.agent.AgentDoctor
import com.daryan.tessera.agent.HealthCheck
import com.daryan.tessera.agent.HealthReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the last run did, so the screen can say why there is no report. */
private class Run(val report: HealthReport?, val error: String?)

/**
 * The same checks `tessera.doctor` runs, with a Repair button: an agent is not the only one who
 * should be able to find out why a bridge or a display stopped working.
 */
@Composable
fun DoctorScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val bridge = (context.applicationContext as? LauncherApplication)?.container?.agent
    val scope = rememberCoroutineScope()
    var run by remember { mutableStateOf<Run?>(null) }
    var repairing by remember { mutableStateOf(false) }
    /** What the last repair did, kept after the report it produced was replaced. */
    var repaired by remember { mutableStateOf<String?>(null) }
    val back = rememberBackSwipe(onBack = onClose)

    suspend fun check() {
        val next = withContext(Dispatchers.IO) {
            if (bridge == null) Run(null, "Tessera is not set up here")
            else runCatching { AgentDoctor.run(bridge) }
                .fold({ Run(it, null) }, { Run(null, it.message ?: it.toString()) })
        }
        run = next
    }

    /** Runs the fixes and reports what they did; the report that follows says whether it worked. */
    suspend fun repair(installPackages: Boolean) {
        repairing = true
        repaired = withContext(Dispatchers.IO) {
            if (bridge == null) {
                "Nothing to repair here"
            } else {
                runCatching { AgentDoctor.repair(bridge, packages = installPackages, system = false) }
                    .fold(
                        { result ->
                            val failed = result.optJSONArray("errors")?.length() ?: 0
                            when {
                                failed > 0 -> "Repaired, but $failed step${if (failed == 1) "" else "s"} failed"
                                installPackages -> "Repaired what needed it, and installed what was missing"
                                else -> "Repaired what needed it"
                            }
                        },
                        { "Repair failed: ${it.message ?: it}" },
                    )
            }
        }
        repairing = false
        check()
    }

    LaunchedEffect(Unit) { check() }

    Scaffold(
        modifier = Modifier.backSwipePage(back),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text("Health check") },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        val report = run?.report
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 40.dp),
        ) {
            Card(Modifier.padding(16.dp).fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        when {
                            repairing -> "Repairing…"
                            report == null -> "Checking…"
                            report.healthy && report.warned == 0 -> "Everything checks out"
                            report.healthy -> "Working, with ${report.warned} warning${if (report.warned == 1) "" else "s"}"
                            else -> "${report.failed} problem${if (report.failed == 1) "" else "s"} found"
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        report?.summary
                            ?: run?.error
                            ?: "Checking the bridge, Linux and the displays, which starts Linux for a moment.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    repaired?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { scope.launch { repair(installPackages = false) } }, enabled = !repairing && bridge != null) {
                            Text("Repair")
                        }
                        if (report != null && report.checks.any { it.fix?.contains("packages") == true }) {
                            // A check that names packages is one no other fix can settle, and it
                            // downloads: asked for on its own, as the tool's own flag is.
                            OutlinedButton(onClick = { scope.launch { repair(installPackages = true) } }, enabled = !repairing && bridge != null) {
                                Text("Fix and install")
                            }
                        }
                        OutlinedButton(onClick = { scope.launch { check() } }, enabled = !repairing) {
                            Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                            Text("Check again", Modifier.padding(start = 8.dp))
                        }
                        if (report != null) {
                            TextButton(onClick = {
                                context.getSystemService(android.content.ClipboardManager::class.java)
                                    .setPrimaryClip(android.content.ClipData.newPlainText("Health check", report.toJson().toString(2)))
                            }) { Text("Copy") }
                        }
                    }
                }
            }

            if (run == null) {
                Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                }
                return@Column
            }

            val checks = report?.checks.orEmpty()
            listOf(
                "Needs fixing" to HealthCheck.State.FAIL,
                "Worth knowing" to HealthCheck.State.WARN,
                "Working" to HealthCheck.State.OK,
            ).forEach { (title, state) ->
                val rows = checks.filter { it.state == state }
                if (rows.isEmpty()) return@forEach
                Text(
                    title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp),
                )
                rows.forEach { check ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            when (state) {
                                HealthCheck.State.OK -> Icons.Rounded.Check
                                HealthCheck.State.WARN -> Icons.Rounded.Warning
                                HealthCheck.State.FAIL -> Icons.Rounded.Warning
                            },
                            null,
                            Modifier.padding(top = 2.dp, end = 12.dp).size(20.dp),
                            tint = when (state) {
                                HealthCheck.State.OK -> MaterialTheme.colorScheme.primary
                                HealthCheck.State.WARN -> MaterialTheme.colorScheme.tertiary
                                HealthCheck.State.FAIL -> MaterialTheme.colorScheme.error
                            },
                        )
                        Column(Modifier.weight(1f)) {
                            Text(check.title, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                check.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val fix = check.fix
                            if (fix != null && state != HealthCheck.State.OK) {
                                Text(
                                    fix,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }

            Text(
                "The same checks as tessera.doctor, the tool an agent runs. Repair applies its fixes: it " +
                    "rewrites the bridge files, clears stale records, and updates the agent configuration.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp),
            )
        }
    }
}
