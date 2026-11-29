@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import com.daryan.tessera.container.PhantomLimit
import com.daryan.tessera.container.Privilege
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.io.File
import com.daryan.tessera.BackendMode
import com.daryan.tessera.container.Distro
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.container.InstallState

private enum class ItemState { Done, Todo, Warn }

@Composable
fun SetupScreen(
    status: HostStatus?,
    mode: BackendMode,
    install: InstallState,
    padding: PaddingValues,
    onMode: (BackendMode) -> Unit,
    onRefresh: () -> Unit,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onLiftPhantomLimit: () -> Unit,
    /** Whether chroot mode's Linux system is being deleted, and what deletes it. */
    removingLinux: Boolean,
    onRemoveLinux: (restoreLimit: Boolean) -> Unit,
    /** Debian package updates: last check, and an upgrade under way. */
    linuxUpdate: com.daryan.tessera.container.LinuxUpdateState = com.daryan.tessera.container.LinuxUpdateState(),
    onCheckLinuxUpdate: () -> Unit = {},
    onUpdateLinux: () -> Unit = {},
    diagnosticsEnabled: Boolean,
    onDiagnostics: (Boolean) -> Unit,
    /** Puts the notes and recent session logs on the clipboard, for any assistant. */
    onCopyDiagnostics: () -> Unit,
    /** The last structured state snapshot, and how writing it went. */
    readiness: com.daryan.tessera.container.ReadinessSnapshot? = null,
    diagnosticsStatus: com.daryan.tessera.LauncherViewModel.DiagnosticsStatus = com.daryan.tessera.LauncherViewModel.DiagnosticsStatus(),
    onRefreshDiagnostics: () -> Unit = {},
    /** Coding agents: whether each is installed, connected, and the log of the last action. */
    agents: List<com.daryan.tessera.agent.AgentInstallState> = emptyList(),
    onInstallAgent: (String) -> Unit = {},
    onConnectAgent: (String) -> Unit = {},
    onRefreshAgents: () -> Unit = {},
    /** Opens the tool-by-tool allow/ask/deny policy for agents. */
    onAgentPermissions: () -> Unit = {},
    onShowIntro: () -> Unit,
    /** A backup or restore under way, and what starts one (#19). */
    backup: com.daryan.tessera.LauncherViewModel.BackupProgress? = null,
    onBackup: () -> Unit = {},
    onRestore: () -> Unit = {},
    /** What Droidspaces mode can do with its containers; null where there's no such mode. */
    droidspaces: DroidspacesActions? = null,
    /** What the picked Droidspaces container is being made to do ("Starting web"), while it does it. */
    containerBusy: String? = null,
    /** su and Shizuku: what can run a command above the app's own identity. */
    privilege: Privilege.Status? = null,
    onAllowShizuku: () -> Unit = {},
) {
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
        item {
            Text("Container engine", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                BackendMode.entries.forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = mode == m,
                        onClick = { onMode(m) },
                        enabled = m == BackendMode.PROOT || status?.su != null,
                        shape = SegmentedButtonDefaults.itemShape(i, BackendMode.entries.size),
                    ) { Text(m.short, maxLines = 1) }
                }
            }
        }

        item {
            val s = privilege
            val context = LocalContext.current
            val su = s?.su
            val z = s?.shizuku
            SetupItem(
                state = when {
                    su != null || z == Privilege.ShizukuState.Shell || z == Privilege.ShizukuState.Root -> ItemState.Done
                    z == Privilege.ShizukuState.NeedsPermission -> ItemState.Warn
                    else -> ItemState.Todo
                },
                title = "Root or Shizuku",
                body = buildString {
                    append("Root (su): ")
                    append(su ?: "not found")
                    append("\nShizuku: ")
                    append(z?.label ?: "not checked")
                    when {
                        su != null -> append("\nRoot is used for entering Linux, adb and other root-only features.")
                        z == Privilege.ShizukuState.Root -> append("\nShizuku runs as root; every root-only feature works.")
                        z == Privilege.ShizukuState.Shell -> append("\nShizuku gives adb's identity; adb-only features work, root-only ones stay off.")
                        z == Privilege.ShizukuState.NeedsPermission -> append("\nAllow Tessera in Shizuku to use it.")
                        z == Privilege.ShizukuState.Stopped -> append("\nOpen it and start it: Wireless debugging on Android 11+, or root.")
                        else -> append("\nInstall a manager to get adb's identity without root.")
                    }
                },
            ) {
                if (su == null) {
                    Spacer(Modifier.height(8.dp))
                    when (z) {
                        Privilege.ShizukuState.Absent -> {
                            FilledTonalButton(onClick = { Privilege.openInstall(context) }) {
                                Text("Install Shizuku Next")
                            }
                            TextButton(onClick = { Privilege.openInstall(context, Privilege.OMNI_URL) }) {
                                Text("OmniShizuku")
                            }
                        }
                        Privilege.ShizukuState.Stopped -> FilledTonalButton(onClick = { Privilege.openApp(context) }) {
                            Text("Start Shizuku")
                        }
                        Privilege.ShizukuState.NeedsPermission -> FilledTonalButton(onClick = onAllowShizuku) {
                            Text("Allow in Shizuku")
                        }
                        Privilege.ShizukuState.Shell, Privilege.ShizukuState.Root -> TextButton(onClick = { Privilege.openApp(context) }) {
                            Text("Shizuku settings")
                        }
                        null -> Unit
                    }
                }
            }
        }

        item {
            val context = LocalContext.current
            val agent = (context.applicationContext as? com.daryan.tessera.LauncherApplication)
                ?.container?.agent
            var on by remember { mutableStateOf(com.daryan.tessera.agent.AgentBridge.enabled(context)) }
            var editing by remember { mutableStateOf(false) }
            SetupItem(
                state = if (on) ItemState.Done else ItemState.Todo,
                title = "Agents (MCP)",
                body = buildString {
                    append("Any harness in Linux (OpenCode, Claude Code, Hermes, Codex, or your own) ")
                    append("gets Tessera's tools at /run/tessera/tessera-mcp: launch apps, read sessions ")
                    append("and files, run shell as root or adb, and use Labs.")
                    append("\n${agent?.registry?.size ?: 0} tools, revision ${agent?.registry?.revision() ?: "-"}.")
                    append("\nYour rules live in /run/tessera/instructions.md, skill.md and config.json ")
                    append("(~/.tessera links to them), editable here or from inside Linux.")
                },
            ) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = on,
                        onCheckedChange = {
                            on = it
                            com.daryan.tessera.agent.AgentBridge.setEnabled(context, it)
                            if (it) agent?.start() else agent?.stop()
                        },
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(if (on) "On" else "Off")
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onAgentPermissions) { Text("Permissions") }
                    TextButton(onClick = { editing = true }) { Text("Agent rules") }
                }
            }
            if (editing) {
                AgentRulesDialog(context) { editing = false }
            }
        }

        item {
            val snapshot = readiness
            val failed = snapshot?.checks?.count { it.state == com.daryan.tessera.container.CheckState.FAIL && !it.optional } ?: 0
            SetupItem(
                state = when {
                    snapshot == null -> ItemState.Todo
                    failed > 0 -> ItemState.Warn
                    else -> ItemState.Done
                },
                title = "Readiness",
                body = buildString {
                    if (snapshot == null) {
                        append("Not checked yet. Refresh diagnostics to check the bridge, Linux, network and agents.")
                    } else {
                        snapshot.checks.forEach { check ->
                            val mark = when (check.state) {
                                com.daryan.tessera.container.CheckState.OK -> "OK"
                                com.daryan.tessera.container.CheckState.WARN -> "WARN"
                                com.daryan.tessera.container.CheckState.FAIL -> "FAIL"
                                com.daryan.tessera.container.CheckState.UNKNOWN -> "?"
                            }
                            append("[$mark] ${check.label}: ${check.detail}")
                            if (check.optional) append(" (optional)")
                            append("\n")
                        }
                    }
                },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onRefreshDiagnostics) {
                            Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (diagnosticsStatus.writing) "Refreshing…" else "Refresh diagnostics")
                        }
                    }
                    Text(
                        when {
                            diagnosticsStatus.writing -> "Writing the snapshot…"
                            diagnosticsStatus.error != null -> "Couldn't write the snapshot: ${diagnosticsStatus.error}"
                            diagnosticsStatus.at > 0 -> "Last snapshot: " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                                .format(java.util.Date(diagnosticsStatus.at))
                            else -> "No snapshot written yet."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (diagnosticsStatus.error != null) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 8.dp, end = 4.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Coding agents", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (agents.isEmpty()) "Checking…"
                        else "${agents.count { it.installed == true }} of ${agents.size} installed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onRefreshAgents) {
                    Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Check")
                }
            }
        }

        items(agents, key = { it.id }) { agent ->
            AgentCard(agent, onInstallAgent, onConnectAgent)
        }

        item {
            Text(
                "Install once here, then open the agent from its tile; tiles never download anything. " +
                    "Detected means its folder is there, connected means Tessera's MCP server is registered " +
                    "with it, and Hermes also has to pass `hermes mcp test tessera`.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }

        if (status == null) {
            item {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                ) {
                    ContainedLoadingIndicator(Modifier.size(72.dp))
                    Spacer(Modifier.height(16.dp))
                    Text("Checking your device", style = MaterialTheme.typography.bodyLarge)
                }
            }
            return@LazyColumn
        }

        item {
            SetupItem(
                state = if (status.prootBinary) ItemState.Done else ItemState.Todo,
                title = "PRoot engine",
                body = if (status.prootBinary) "Bundled and ready."
                else "This build doesn't include libproot.so yet. See docs/native-binaries.md.",
            )
        }
        if (mode == BackendMode.DROIDSPACES) {
            item { DroidspacesEngineItem(status) }
            item { DroidspacesContainerItem(status, droidspaces, containerBusy) }
        } else item {
            val distro = Distro.DEBIAN
            // Each mode has its own system: in app storage for PRoot, under /data/local for chroot.
            val chroot = mode == BackendMode.CHROOT
            val installed = if (chroot) status.chrootRootfs == true else status.prootRootfs
            SetupItem(
                state = if (installed) ItemState.Done else ItemState.Todo,
                title = if (chroot) "Linux system (chroot)" else "Linux system",
                body = when {
                    installed && chroot -> "${distro.label} is in place at /data/local/linux/debian."
                    installed -> "${distro.label} is installed."
                    // A reinstalled Tessera is a new app to Magisk, and a frozen Magisk app (HyperOS
                    // freezes it in the background) shows no prompt: the request just times out.
                    // KernelSU and its forks never prompt: an app not in their list is refused.
                    chroot && status.chrootRootfs == null ->
                        "Root access wasn't granted, so /data/local/linux/debian couldn't be checked. " +
                            "Magisk: allow Tessera when it asks; no prompt? Open Magisk first. " +
                            "KernelSU, SukiSU or APatch: turn Tessera on in its Superuser list. Then ask again."
                    install is InstallState.Failed -> "Install failed: ${install.message}"
                    install.running -> "Installing ${distro.label}. You can leave the app; it keeps going."
                    chroot -> "Chroot mode has no ${distro.label} yet. It's installed as root at /data/local/linux/debian, about ${distro.downloadMb} MB to download."
                    else -> "${distro.label} isn't installed yet. About ${distro.downloadMb} MB to download."
                },
            ) {
                if (chroot && status.chrootRootfs == null) {
                    FilledTonalButton(onClick = onRefresh, modifier = Modifier.padding(top = 8.dp)) {
                        Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Ask for root again")
                    }
                } else if (!installed) {
                    InstallControls(install, if (chroot) status.su != null else status.prootBinary, onInstall, onCancelInstall)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinuxUpdateControls(linuxUpdate, onCheckLinuxUpdate, onUpdateLinux)
                        if (chroot) RemoveLinux(removingLinux, onRemoveLinux)
                    }
                }
            }
        }
        if (mode != BackendMode.DROIDSPACES) item {
            val chroot = mode == BackendMode.CHROOT
            val installed = if (chroot) status.chrootRootfs == true else status.prootRootfs
            BackupItem(chroot, installed, install.running, backup, onBackup, onRestore)
        }
        item {
            SetupItem(
                state = if (status.su != null) ItemState.Done else ItemState.Warn,
                title = "Root access (optional)",
                body = if (status.su != null) "Found ${status.su}. Chroot and Droidspaces modes can enforce every permission with the kernel."
                else "Not rooted. PRoot mode still works, but its permissions are best-effort.",
            )
        }
        if (status.phantomProcessLimit) {
            item {
                PhantomProcessItem(rooted = status.su != null, onLift = onLiftPhantomLimit)
            }
        }
        item {
            val context = LocalContext.current
            SetupItem(
                state = if (diagnosticsEnabled) ItemState.Done else ItemState.Warn,
                title = "Help and diagnostics",
                body = if (diagnosticsEnabled) {
                    "Tessera keeps notes on how it works, and what the last few apps printed as " +
                        "they closed. The Claude Code shortcut reads both, so it can tell you why " +
                        "an app won't start."
                } else {
                    "Off. Nothing is kept, so anyone helping you has only what you can describe."
                },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Keep what apps print",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = diagnosticsEnabled, onCheckedChange = onDiagnostics)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onCopyDiagnostics) { Text("Copy diagnostics") }
                        TextButton(onClick = onShowIntro) { Text("Show intro") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onRefreshDiagnostics) { Text("Refresh diagnostics") }
                    }
                    Text(
                        when {
                            diagnosticsStatus.writing -> "Writing the snapshot…"
                            diagnosticsStatus.error != null -> "Couldn't write the snapshot: ${diagnosticsStatus.error}"
                            diagnosticsStatus.at > 0 -> "Last snapshot: " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                                .format(java.util.Date(diagnosticsStatus.at))
                            else -> "No snapshot written yet."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (diagnosticsStatus.error != null) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "From inside Linux, `tessera-mcp tools` talks to Tessera directly. " +
                            "/run/tessera is on PATH, and /usr/local/bin/tessera-mcp points at it, so a " +
                            "script or a non-login shell finds it too.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val command = "tessera-mcp tools"
                    Text(
                        command,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .padding(12.dp),
                    )
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("tessera-mcp command", command))
                    }) { Text("Copy command") }
                    Text(
                        "Copy puts those notes and the recent logs on your clipboard, to paste " +
                            "into any AI you like. It names your apps and folders, so read it " +
                            "before sending it anywhere.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                FilledTonalButton(onClick = onRefresh, modifier = Modifier.padding(top = 8.dp)) {
                    Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Check again")
                }
            }
        }
    }
}

/**
 * The Linux system as one file to keep (#19): saved wherever Android's picker reaches, and put
 * back after a reinstall or a reset without downloading Debian and the apps again.
 */
@Composable
private fun BackupItem(
    chroot: Boolean,
    installed: Boolean,
    installing: Boolean,
    progress: com.daryan.tessera.LauncherViewModel.BackupProgress?,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
) {
    var confirmRestore by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    SetupItem(
        state = ItemState.Done.takeIf { installed } ?: ItemState.Todo,
        title = "Back up and restore",
        body = when {
            progress != null -> (if (progress.restoring) "Restoring" else "Backing up") +
                " · ${android.text.format.Formatter.formatShortFileSize(context, progress.bytes)} so far. Keep Tessera open."
            chroot -> "Saves chroot mode's whole Linux system, apps and home folder included, as one file. " +
                "Restoring needs the system removed first, and as much free space again as the backup."
            else -> "Saves the whole Linux system, apps and home folder included, as one file to keep off the phone. " +
                "Restore it after reinstalling Tessera, instead of downloading everything again."
        },
    ) {
        if (progress != null) {
            LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                FilledTonalButton(onClick = onBackup, enabled = installed && !installing) { Text("Back up") }
                // Chroot's restore never replaces a system; PRoot's does, so it asks.
                TextButton(onClick = { if (installed && !chroot) confirmRestore = true else onRestore() }, enabled = !installing && !(chroot && installed)) {
                    Text("Restore")
                }
            }
        }
    }
    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text("Replace this Linux system?") },
            text = { Text("Restoring a backup deletes the Linux system that's installed now, its apps and everything in its home folder, and puts the backup's in its place. Files on the phone's own storage aren't touched.") },
            confirmButton = { TextButton(onClick = { confirmRestore = false; onRestore() }) { Text("Choose a backup") } },
            dismissButton = { TextButton(onClick = { confirmRestore = false }) { Text("Cancel") } },
        )
    }
}

/**
 * Deletes chroot mode's system, which uninstalling Tessera leaves behind: it's outside the app's
 * storage, where Android doesn't look. Says what goes, as there's no getting it back.
 */
@Composable
private fun LinuxUpdateControls(
    update: com.daryan.tessera.container.LinuxUpdateState,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            update.running -> {
                Text("Updating Debian packages…", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Your files, installed apps and settings stay. This can take a while.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            update.checking -> Text("Checking Debian's package lists…", style = MaterialTheme.typography.bodyMedium)
            update.error != null -> {
                Text(
                    "Update failed: ${update.error}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(onClick = onCheck) { Text("Retry") }
            }
            update.count == null -> TextButton(onClick = onCheck) { Text("Check for updates") }
            update.count == 0 -> {
                Text(
                    "Debian packages are up to date.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onCheck) { Text("Check again") }
            }
            else -> {
                val count = update.count ?: 0
                Text("$count package ${if (count == 1) "update" else "updates"} available.", style = MaterialTheme.typography.bodyMedium)
                FilledTonalButton(onClick = { confirm = true }) { Text("Update Linux") }
                Text(
                    "Updates Debian packages in place. Files, installed apps and settings stay; a package " +
                        "upgrade can still break something, so back up first if you want a way back.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if ((update.running || update.error != null) && update.log.isNotBlank()) {
            Text(
                update.log,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState())
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .padding(10.dp),
            )
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Update Linux packages?") },
            text = {
                Text(
                    "Tessera runs apt-get update and apt-get upgrade inside Linux. Every installed package " +
                        "moves to its current Debian version; apt won't remove a package to do it, so a " +
                        "held-back one stays as it is. Your home folder, installed apps and settings stay. " +
                        "Close running Linux apps first. A package upgrade can still break something: " +
                        "Setup → Back up gives you a way back.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    onUpdate()
                }) { Text("Update") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun RemoveLinux(removing: Boolean, onRemove: (restoreLimit: Boolean) -> Unit) {
    var asking by remember { mutableStateOf(false) }
    var restoreLimit by remember { mutableStateOf(false) }
    val danger = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
    TextButton(
        onClick = { asking = true },
        enabled = !removing,
        colors = danger,
        modifier = Modifier.padding(top = 4.dp),
    ) { Text(if (removing) "Removing Linux…" else "Remove Linux") }
    if (!asking) return
    AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Remove Linux from this phone?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "This deletes /data/local/linux/debian: every Linux app installed in chroot mode, " +
                        "their settings, and all files in the Linux home folder. It can't be undone. " +
                        "Linux apps open in chroot mode will close. Your phone's own storage isn't touched.",
                )
                Text(
                    "To remove Tessera completely, uninstall it as usual afterwards.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Also put back Android's limit on background processes. Leave this off if another app, like Termux, needs it lifted.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                    )
                    Switch(checked = restoreLimit, onCheckedChange = { restoreLimit = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    asking = false
                    onRemove(restoreLimit)
                },
                colors = danger,
            ) { Text("Remove") }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("Keep it") } },
    )
}

/** What Setup can do with Droidspaces containers; the view model's. */
class DroidspacesActions(
    val select: (String) -> Unit,
    val start: () -> Unit,
    val stop: () -> Unit,
    val prepare: () -> Unit,
    /** Installs what Tessera's launch script needs (util-linux) in the running container. */
    val installTools: () -> Unit,
)

@Composable
private fun DroidspacesEngineItem(status: HostStatus) {
    val found = status.droidspacesBinary
    SetupItem(
        state = when {
            found != null -> ItemState.Done
            status.droidspacesContainers == null -> ItemState.Todo
            else -> ItemState.Warn
        },
        title = "Droidspaces",
        body = when {
            status.su == null -> "Droidspaces needs root, and none was found."
            status.droidspacesContainers == null -> "Looking for Droidspaces."
            found == null -> "Couldn't find Droidspaces. Install it (github.com/ravindu644/Droidspaces-OSS), " +
                "make a Debian or Ubuntu container in it, then check again."
            else -> "Found at $found.\n\n$DROIDSPACES_WARNING"
        },
    )
}

/** Why Droidspaces mode is less safe than chroot; shown where the engine and its container are picked. */
internal const val DROIDSPACES_WARNING =
    "Less secure than chroot mode. Everything else running in the container (its services, your logins " +
        "into it) can reach every app's windows and keystrokes, and apps see all of the container's devices. " +
        "Use chroot mode for apps you don't trust."

@Composable
private fun DroidspacesContainerItem(status: HostStatus, actions: DroidspacesActions?, busy: String?) {
    var confirm by remember { mutableStateOf(false) }
    if (status.droidspacesBinary == null || actions == null) return
    val containers = status.droidspacesContainers.orEmpty()
    val picked = status.droidspacesSelected
    SetupItem(
        state = when {
            picked != null && picked.supported && picked.bridged && picked.running && picked.missingTools.isNullOrEmpty() -> ItemState.Done
            picked != null -> ItemState.Warn
            else -> ItemState.Todo
        },
        title = "Container",
        body = when {
            containers.isEmpty() -> "Droidspaces has no containers yet. Make a Debian or Ubuntu one in the Droidspaces app, then check again."
            picked == null -> "Pick the container Tessera runs apps in."
            !picked.supported -> "${picked.name} is ${picked.release?.label}. Tessera installs and runs apps with apt and " +
                "Debian's packages, so it can only use Debian and Ubuntu containers (and their derivatives) for now."
            !picked.bridged -> "${picked.name} needs a one-time setup before Tessera can use it."
            !picked.running -> "${picked.name} is stopped."
            !picked.missingTools.isNullOrEmpty() -> "${picked.name} lacks ${picked.missingTools.joinToString()}, which Tessera " +
                "needs to start apps in their own namespaces and as their own user."
            else -> "${picked.name} is running. Apps open inside it, and the Apps tab lists what it has."
        },
    ) {
        Column(Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(8.dp))
            containers.forEach { c ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .clickable(enabled = busy == null) { actions.select(c.name) }
                        .padding(vertical = 4.dp),
                ) {
                    RadioButton(selected = c.name == status.droidspacesName, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(c.name, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            listOfNotNull(
                                c.release?.label,
                                if (c.running) "running" else "stopped",
                                if (!c.supported) "not supported" else if (c.bridged) "set up" else "needs setup",
                                c.config.netMode,
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (busy != null) {
                Spacer(Modifier.height(8.dp))
                Text("$busy…", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(8.dp))
                LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (picked != null) {
                Spacer(Modifier.height(8.dp))
                when {
                    // Nothing to set up in a system Tessera can't install into.
                    !picked.supported -> {}
                    !picked.bridged -> Button(onClick = { confirm = true }) { Text("Set up for Tessera") }
                    !picked.running -> Button(onClick = actions.start) { Text("Start") }
                    !picked.missingTools.isNullOrEmpty() -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = actions.installTools) { Text("Install util-linux") }
                        TextButton(onClick = actions.stop) { Text("Stop") }
                    }
                    else -> FilledTonalButton(onClick = actions.stop) { Text("Stop") }
                }
                val hints = listOfNotNull(
                    "Phone storage isn't in this container, so apps won't see Android folders. Turn on Android storage for it in Droidspaces."
                        .takeIf { !picked.config.androidStorage },
                    "This container has no network, so apps in it won't either.".takeIf { picked.config.netMode == "none" },
                    "Tessera installs apps with apt: use a Debian or Ubuntu container."
                        .takeIf { picked.release == null },
                )
                hints.forEach {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (confirm && picked != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Set up ${picked.name}?") },
            text = {
                Text(
                    "Tessera adds two folders to this container's settings in Droidspaces, so it can start apps inside it; " +
                        "a copy of the original settings is kept. " +
                        (if (picked.running) "The container restarts now, which ends everything running in it. " else "") +
                        "Tessera then installs graphics and app libraries in it with apt, and its GPU driver and theme files " +
                        "in /opt/tessera-gpu and /opt/tessera-theme.\n\n" +
                        "Apps run as Tessera's own user, so the container's \"user\" account takes Tessera's uid and " +
                        "/home/user is handed over to it. Best on a container made for Tessera, not one you work in.\n\n" +
                        DROIDSPACES_WARNING,
                )
            },
            confirmButton = {
                TextButton(onClick = { confirm = false; actions.prepare() }) { Text(if (picked.running) "Set up and restart" else "Set up") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun AgentRulesDialog(context: Context, onClose: () -> Unit) {
    val agent = (context.applicationContext as? com.daryan.tessera.LauncherApplication)
        ?.container?.agent
    val file = agent?.let { File(it.dir, "instructions.md") }
    var text by remember { mutableStateOf(file?.takeIf { it.exists() }?.readText().orEmpty()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Agent rules") },
        text = {
            Column {
                Text(
                    "Added to Tessera's instructions for every agent, after its own. The same file " +
                        "is /run/tessera/instructions.md in Linux (~/.tessera/instructions.md), so " +
                        "an agent can edit it too. New sessions see changes.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 6,
                    maxLines = 14,
                    placeholder = { Text("e.g. Ask before installing packages. Prefer Firefox for browsing.") },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                file?.let { runCatching { it.writeText(text) } }
                onClose()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

@Composable
private fun SetupItem(
    state: ItemState,
    title: String,
    body: String,
    extra: @Composable (() -> Unit)? = null,
) {
    val c = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.extraLarge, color = c.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp)) {
            val (shape, bg, fg) = when (state) {
                ItemState.Done -> Triple(MaterialShapes.Cookie9Sided, c.tertiaryContainer, c.onTertiaryContainer)
                ItemState.Warn -> Triple(MaterialShapes.Sunny, c.secondaryContainer, c.onSecondaryContainer)
                ItemState.Todo -> Triple(MaterialShapes.Circle, c.surfaceContainerHighest, c.onSurfaceVariant)
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(44.dp).clip(shape.toShape()).background(bg),
            ) {
                when (state) {
                    ItemState.Done -> Icon(Icons.Rounded.Check, null, tint = fg)
                    ItemState.Warn -> Icon(Icons.Rounded.Warning, null, Modifier.size(20.dp), tint = fg)
                    ItemState.Todo -> Box(Modifier.size(10.dp).clip(MaterialShapes.Circle.toShape()).background(fg))
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(body, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                extra?.invoke()
            }
        }
    }
}

@Composable
private fun InstallControls(
    install: InstallState,
    canInstall: Boolean,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
) {
    Spacer(Modifier.height(12.dp))
    if (install.running) {
        val label = when (install) {
            InstallState.Resolving -> "Finding the image"
            is InstallState.Downloading ->
                "Downloading ${install.done / 1_000_000} of ${install.total / 1_000_000} MB"
            InstallState.Extracting -> "Unpacking files"
            InstallState.Configuring -> "Setting up"
            else -> ""
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(8.dp))
        if (install is InstallState.Downloading && install.total > 0) {
            val progress by animateFloatAsState(
                install.done.toFloat() / install.total, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "dl",
            )
            LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        TextButton(onClick = onCancel) { Text("Cancel") }
    } else {
        Button(onClick = onInstall, enabled = canInstall) {
            Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (install is InstallState.Failed) "Try again" else "Install")
        }
    }
}

@Composable
private fun AgentCard(
    agent: com.daryan.tessera.agent.AgentInstallState,
    onInstall: (String) -> Unit,
    onConnect: (String) -> Unit,
) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    var confirmInstall by remember(agent.id) { mutableStateOf(false) }
    var showDetails by remember(agent.id) { mutableStateOf(false) }
    var showLog by remember(agent.id) { mutableStateOf(false) }
    val hasDetails = listOf(agent.version, agent.path, agent.home, agent.provider, agent.verifyError)
        .any { !it.isNullOrBlank() }
    val statusColor = when {
        agent.error != null -> c.error
        agent.connected -> c.primary
        else -> c.onSurfaceVariant
    }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = c.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AgentBadge(agent)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(agent.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        agentStatus(agent),
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                    )
                }
                Spacer(Modifier.width(8.dp))
                when {
                    agent.busy -> Unit
                    agent.installed == true -> FilledTonalButton(onClick = { onConnect(agent.id) }) {
                        Text(if (agent.connected) "Reconnect" else "Connect")
                    }
                    else -> Button(onClick = { confirmInstall = true }) { Text("Install") }
                }
            }

            if (agent.busy) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            agent.phase ?: "Working…",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        if (agent.startedAt > 0) {
                            Text(
                                elapsedSince(agent.startedAt),
                                style = MaterialTheme.typography.bodySmall,
                                color = c.onSurfaceVariant,
                            )
                        }
                    }
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        "A phone install can take 10–20 minutes. The log fills in as each step finishes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.onSurfaceVariant,
                    )
                }
            }

            agent.error?.let { message ->
                Surface(color = c.errorContainer, shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = c.onErrorContainer)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = {
                                if (agent.installed == true) onConnect(agent.id) else confirmInstall = true
                            }) { Text("Retry") }
                            TextButton(onClick = {
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("${agent.name} error", message))
                            }) { Text("Copy error") }
                        }
                    }
                }
            }

            if (hasDetails || agent.log.isNotBlank()) {
                TextButton(onClick = { showDetails = !showDetails }) {
                    Text(if (showDetails) "Hide details" else "Details")
                }
                if (showDetails) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        AgentDetail("Version", agent.version)
                        AgentDetail("Location", agent.path)
                        AgentDetail("Home", agent.home)
                        AgentDetail("Provider", agent.provider)
                        AgentDetail(
                            "Verification",
                            agent.verifyError ?: if (agent.verified) "Passed" else null,
                        )
                        if (agent.log.isNotBlank()) {
                            TextButton(onClick = { showLog = !showLog }) {
                                Text(if (showLog) "Hide install log" else "Install log")
                            }
                            if (showLog) {
                                Text(
                                    agent.log,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 220.dp)
                                        .verticalScroll(rememberScrollState())
                                        .clip(MaterialTheme.shapes.medium)
                                        .background(c.surfaceContainerHighest)
                                        .padding(10.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirmInstall) {
        AlertDialog(
            onDismissRequest = { confirmInstall = false },
            title = { Text("Install ${agent.name}?") },
            text = {
                Text(
                    "This downloads and runs ${agent.name}'s official installer inside Linux, as your Linux user. " +
                        "It needs a network connection, and its packages are installed with apt (root is asked for in chroot mode).",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmInstall = false
                    onInstall(agent.id)
                }) { Text("Install") }
            },
            dismissButton = { TextButton(onClick = { confirmInstall = false }) { Text("Cancel") } },
        )
    }
}

/** One line for the card: what the user has to do next, not every flag at once. */
private fun agentStatus(agent: com.daryan.tessera.agent.AgentInstallState): String = when {
    agent.busy -> "Working…"
    agent.error != null -> "Needs attention"
    agent.connected && agent.verified -> "Connected and verified"
    agent.connected -> "Connected"
    agent.installed == true -> "Installed, not connected"
    agent.detected -> "Found in Linux, not set up"
    agent.installed == false -> "Not installed"
    else -> "Waiting for Linux"
}

@Composable
private fun AgentBadge(agent: com.daryan.tessera.agent.AgentInstallState) {
    val c = MaterialTheme.colorScheme
    val (bg, fg) = when {
        agent.error != null -> c.errorContainer to c.onErrorContainer
        agent.busy -> c.surfaceContainerHighest to c.onSurfaceVariant
        agent.installed == true -> c.tertiaryContainer to c.onTertiaryContainer
        else -> c.surfaceContainerHighest to c.onSurfaceVariant
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(40.dp).clip(MaterialShapes.Circle.toShape()).background(bg),
    ) {
        when {
            agent.busy -> ContainedLoadingIndicator(Modifier.size(22.dp))
            agent.error != null -> Icon(Icons.Rounded.Warning, null, Modifier.size(20.dp), tint = fg)
            agent.installed == true -> Icon(Icons.Rounded.Check, null, tint = fg)
            else -> Icon(Icons.Rounded.Add, null, tint = fg)
        }
    }
}

@Composable
private fun AgentDetail(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Row {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(92.dp),
        )
        Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}

/** How long the current install or connect has run, ticking while it does. */
@Composable
private fun elapsedSince(startedAt: Long): String {
    var now by remember(startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAt) {
        while (startedAt > 0) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(1_000)
        }
    }
    val seconds = ((now - startedAt) / 1000).coerceAtLeast(0)
    return if (seconds >= 3600) {
        "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    } else {
        "%d:%02d".format(seconds / 60, seconds % 60)
    }
}

@Composable
private fun PhantomProcessItem(rooted: Boolean, onLift: () -> Unit) {
    val context = LocalContext.current
    val command = "adb shell \"" + PhantomLimit.COMMANDS.joinToString("; ") + "\""
    SetupItem(
        state = ItemState.Warn,
        title = "Background process limit",
        body = if (rooted) "Android 12+ kills apps that run more than 32 processes, which a busy Linux system does. With root, this can be lifted here."
        else "Android 12+ kills apps that run more than 32 processes, which a busy Linux system does. Run this once from a computer:",
    ) {
        if (rooted) {
            Spacer(Modifier.height(10.dp))
            Button(onClick = onLift) { Text("Lift it") }
            return@SetupItem
        }
        Spacer(Modifier.height(10.dp))
        Text(
            command,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(12.dp),
        )
        TextButton(onClick = {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("adb command", command))
        }) { Text("Copy command") }
    }
}
