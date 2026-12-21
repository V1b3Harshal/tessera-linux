@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.daryan.tessera.container.PhantomLimit
import com.daryan.tessera.ui.common.ConfirmDialog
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.container.Distro
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.container.InstallState
import com.daryan.tessera.core.Permissions

private enum class ItemState { Done, Todo, Warn }

@Composable
fun SetupScreen(
    state: SetupState,
    actions: SetupActions,
    padding: PaddingValues,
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
        item { SectionLabel("Permissions") }
        item { AndroidPermissionsCard() }
        item {
            SetupItem(
                state = when {
                    !state.storagePermission -> ItemState.Todo
                    state.phoneStorageApps > 0 -> ItemState.Done
                    else -> ItemState.Warn
                },
                title = "Phone files in Linux",
                body = buildString {
                    append(if (state.storagePermission) "Android storage: granted." else "Android storage: not granted.")
                    append(if (state.phoneStorageApps > 0) "\n${state.phoneStorageApps} app${if (state.phoneStorageApps == 1) "" else "s"} see them at /home/user/Phone." else "\nNo app shares phone storage yet.")
                },
            ) {
                if (!state.storagePermission) {
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = actions.onRequestStoragePermission) { Text("Allow Android storage") }
                }
                if (state.phoneStorageApps == 0) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = actions.onSharePhoneStorage) { Text("Share with every app") }
                }
            }
        }
        item {
            val s = state.privilege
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
                },
            ) {
                Spacer(Modifier.height(8.dp))
                if (su == null) when (z) {
                    Privilege.ShizukuState.Absent -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { Privilege.openInstall(context) }) { Text("Install Shizuku") }
                        TextButton(onClick = { Privilege.openInstall(context, Privilege.OMNI_URL) }) { Text("Omni") }
                    }
                    Privilege.ShizukuState.Stopped -> FilledTonalButton(onClick = { Privilege.openApp(context) }) { Text("Start Shizuku") }
                    Privilege.ShizukuState.NeedsPermission -> FilledTonalButton(onClick = actions.onAllowShizuku) { Text("Allow in Shizuku") }
                    Privilege.ShizukuState.Shell, Privilege.ShizukuState.Root -> TextButton(onClick = { Privilege.openApp(context) }) { Text("Shizuku settings") }
                    else -> Unit
                }
            }
        }

        item { SectionLabel("Linux") }
        item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(BackendMode.PROOT, BackendMode.CHROOT).forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = state.mode == m,
                        onClick = { actions.onMode(m) },
                        enabled = m == BackendMode.PROOT || state.status?.su != null,
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(m.short, maxLines = 1) }
                }
            }
        }
        if (state.status == null) {
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp)) {
                    ContainedLoadingIndicator(Modifier.size(56.dp))
                    Spacer(Modifier.height(12.dp))
                    Text("Checking your device", style = MaterialTheme.typography.bodyLarge)
                }
            }
            return@LazyColumn
        }
        item {
            val chroot = state.mode == BackendMode.CHROOT
            val installed = if (chroot) state.status.chrootRootfs == true else state.status.prootRootfs
            SetupItem(
                state = if (installed) ItemState.Done else ItemState.Todo,
                title = if (chroot) "Debian (chroot)" else "Debian (PRoot)",
                body = when {
                    installed -> "Installed. Updates, repairs and caches are in the terminal updater above."
                    chroot && state.status.chrootRootfs == null -> "Root wasn't granted. Allow Tessera in your root manager, then ask again."
                    state.install is InstallState.Failed -> "Install failed: ${state.install.message}"
                    state.install.running -> "Installing Debian. You can leave the app."
                    chroot -> "About ${Distro.DEBIAN.downloadMb} MB, installed as root at /data/local/linux/debian."
                    else -> "About ${Distro.DEBIAN.downloadMb} MB to download."
                },
            ) {
                if (chroot && state.status.chrootRootfs == null) {
                    FilledTonalButton(onClick = actions.onRefresh, modifier = Modifier.padding(top = 8.dp)) {
                        Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Ask for root again")
                    }
                } else if (!installed) {
                    InstallControls(state.install, if (chroot) state.status.su != null else state.status.prootBinary, actions.onInstall, actions.onCancelInstall)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilledTonalButton(onClick = actions.onOpenLinuxUpdater) {
                            Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Check and update")
                        }
                        Text(
                            "Opens the terminal updater: checks and installs updates, removes what they leave behind, "
                                + "and restarts anything still on the old libraries.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (chroot) RemoveLinux(state.removingLinux, actions.onRemoveLinux)
                    }
                }
            }
        }
        if (state.status.prootBinary.not() && state.mode == BackendMode.PROOT) {
            item {
                SetupItem(
                    state = ItemState.Warn,
                    title = "PRoot engine",
                    body = "This build doesn't include libproot.so. See docs/native-binaries.md.",
                )
            }
        }
        if ((if (state.mode == BackendMode.CHROOT) state.status.chrootRootfs == true else state.status.prootRootfs)) {
            item { LinuxToolsItem(state.linuxTools, actions.onRefreshLinuxTools, actions.onInstallLinuxTool, actions.onOpenLinuxUpdater) }
        }

        item { SectionLabel("Agent") }
        item {
            SetupItem(
                state = if (state.mcp) ItemState.Done else ItemState.Todo,
                title = "MCP",
                body = if (state.mcp) {
                    "On: agents in Linux can call Tessera's tools. Destructive ones still ask unless allowed."
                } else {
                    "Off: agents can't reach Tessera. Turn on to let a harness in Linux call Tessera's tools."
                },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Switch(checked = state.mcp, onCheckedChange = actions.onMcp)
                    Spacer(Modifier.width(12.dp))
                    Text(if (state.mcp) "On" else "Off")
                }
            }
        }
        if (state.mcp) item { AgentConnectCard() }
        item { AssistantRoleItem() }

        item {
            val chroot = state.mode == BackendMode.CHROOT
            val installed = if (chroot) state.status.chrootRootfs == true else state.status.prootRootfs
            BackupItem(chroot, installed, state.install.running, state.backup, actions.onBackup, actions.onRestore, actions.onPickFile)
        }
        if (state.status.phantomProcessLimit) {
            item { PhantomProcessItem(rooted = state.status.su != null, onLift = actions.onLiftPhantomLimit) }
        }
        item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                FilledTonalButton(onClick = actions.onRefresh, modifier = Modifier.padding(top = 8.dp)) {
                    Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Check again")
                }
            }
        }
    }
}

/**
 * Every Android permission Tessera can hold, as one collapsible checklist: a tick when granted,
 * and the way to grant it when not. Kept folded so the page stays short.
 */
@Composable
private fun AndroidPermissionsCard() {
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) revision++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { revision++ }
    fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    val storage = com.daryan.tessera.files.StorageAccess.readable(context)
    val microphone = granted(Manifest.permission.RECORD_AUDIO)
    val bluetooth = granted(Manifest.permission.BLUETOOTH) || granted("android.permission.BLUETOOTH_CONNECT")
    val notifications = com.daryan.tessera.agent.notificationListenerGranted(context)
    val overlay = Settings.canDrawOverlays(context)
    // revision is read so a grant, or a return from Settings, redraws the ticks.
    val rows = remember(revision, storage, microphone, bluetooth, notifications, overlay) {
        listOf(
            PermissionRowState("Files and media", "Read and write the phone's shared storage", storage) {
                ask.launch(com.daryan.tessera.files.StorageAccess.all())
            },
            PermissionRowState("Microphone", "For Linux apps that record sound and voice.listen", microphone) {
                ask.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            },
            PermissionRowState("Notification access", "For notification automation rules and assistant prompts", notifications) {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            },
            PermissionRowState("Display over other apps", "For assistant.point_out marks over the current app", overlay) {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                }.onFailure {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }
            },
            PermissionRowState("Bluetooth", "For the trackpad's Bluetooth keyboard and mouse", bluetooth) {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
            },
        )
    }
    val done = rows.count { it.granted }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Android permissions", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "$done of ${rows.size} granted",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (done == rows.size) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(if (expanded) "Hide" else "Show", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                rows.forEach { row ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Icon(
                            if (row.granted) Icons.Rounded.Check else Icons.Rounded.Warning,
                            null,
                            Modifier.size(20.dp),
                            tint = if (row.granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(row.title, style = MaterialTheme.typography.bodyLarge)
                            Text(row.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (!row.granted) TextButton(onClick = row.ask) { Text("Allow") }
                    }
                }
            }
        }
    }
}

/**
 * Android's digital assistant role. The manifest's ACTION_ASSIST filter puts Tessera in the
 * system picker; Android no longer lets an app request ROLE_ASSISTANT itself, so this row checks
 * the role and opens the system picker where the user selects Tessera.
 */
@Composable
private fun AssistantRoleItem() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(android.app.role.RoleManager::class.java) }
    if (manager == null) return
    var revision by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) revision++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val available = remember(revision, manager) {
        manager.isRoleAvailable(android.app.role.RoleManager.ROLE_ASSISTANT)
    }
    val held = remember(revision, manager) {
        manager.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)
    }
    if (!available) return
    SetupItem(
        state = if (held) ItemState.Done else ItemState.Todo,
        title = "Digital assistant",
        body = if (held) {
            "On: Tessera is the phone's digital assistant. The AI button or assistant gesture opens Tessera; harnesses in Linux reach the assistant.* tools."
        } else {
            "Off: Tessera is in Android's digital assistant picker but is not selected. Choose Tessera in the system picker so the AI button or assistant gesture opens it."
        },
    ) {
        if (!held) {
            FilledTonalButton(
                onClick = {
                    // Android rejects createRequestRoleIntent(ROLE_ASSISTANT) on 11+, so open the
                    // system picker directly; fall back to Default apps when the OEM lacks it.
                    val opened = runCatching {
                        context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                    }.isSuccess || runCatching {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                    }.isSuccess
                    if (opened) revision++
                },
                modifier = Modifier.padding(top = 8.dp),
            ) { Text("Open assistant picker") }
        }
    }
}

private data class PermissionRowState(val title: String, val detail: String, val granted: Boolean, val ask: () -> Unit)

/** A small heading between Setup's sections. */
@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 8.dp, top = 8.dp),
    )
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
    onRestore: (android.net.Uri) -> Unit,
    onPickFile: () -> Unit,
) {
    val context = LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    var choosing by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<android.net.Uri?>(null) }
    var confirmRestore by remember { mutableStateOf(false) }
    var needsRemoval by remember { mutableStateOf(false) }
    SetupItem(
        state = ItemState.Done.takeIf { installed } ?: ItemState.Todo,
        title = "Back up and restore",
        body = when {
            progress != null -> (if (progress.restoring) "Restoring" else "Backing up") +
                " · ${android.text.format.Formatter.formatShortFileSize(context, progress.bytes)} so far. Keep Tessera open."
            chroot -> "A compressed .tar.gz of chroot mode's whole Linux system: apps, settings and home folder. " +
                "Restore it on a fresh start; it needs the same processor and roughly its size in free space."
            else -> "A compressed .tar.gz of the whole Linux system: apps, settings and home folder. " +
                "Keep it anywhere on the phone, and restore it after a reinstall or reset."
        },
    ) {
        if (progress != null) {
            Column {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                Text(
                    if (progress.restoring) "Restoring. Keep Tessera open." else "Backing up. Keep Tessera open.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                FilledTonalButton(onClick = onBackup, enabled = installed && !installing) { Text("Back up") }
                TextButton(
                    onClick = { choosing = true },
                    enabled = !installing,
                ) { Text("Restore") }
            }
        }
    }
    if (choosing) {
        val backups = remember { findBackupFiles(context) }
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("Restore a backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (backups.isEmpty()) {
                        Text("No .tar.gz backups in Downloads or Documents. Choose one from anywhere on the phone.")
                    } else {
                        Text("Backups on this phone", style = MaterialTheme.typography.labelLarge)
                        LazyColumn(Modifier.heightIn(max = 300.dp)) {
                            items(backups, key = { it.path }) { file ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            choosing = false
                                            val uri = android.net.Uri.fromFile(file)
                                            pending = uri
                                            when {
                                                chroot && installed -> needsRemoval = true
                                                installed -> confirmRestore = true
                                                else -> onRestore(uri)
                                            }
                                        }
                                        .padding(vertical = 8.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            android.text.format.Formatter.formatShortFileSize(context, file.length()) + " · " +
                                                java.text.SimpleDateFormat("d MMM yyyy, HH:mm", configuration.locales[0])
                                                    .format(java.util.Date(file.lastModified())),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { choosing = false; onPickFile() }) { Text("Choose another file") }
            },
            dismissButton = { TextButton(onClick = { choosing = false }) { Text("Cancel") } },
        )
    }
    if (needsRemoval) {
        AlertDialog(
            onDismissRequest = { needsRemoval = false },
            title = { Text("Remove the current Linux system first") },
            text = { Text("Chroot mode's backups are put back beside the system, never over it. In Setup, remove Linux, then restore the backup.") },
            confirmButton = { TextButton(onClick = { needsRemoval = false }) { Text("OK") } },
        )
    }
    val chosen = pending
    if (confirmRestore && chosen != null) {
        ConfirmDialog(
            title = "Replace this Linux system?",
            text = "Restoring deletes the Linux system installed now, its apps and everything in its " +
                "home folder, and puts the backup's in its place. Files on the phone's own " +
                "storage aren't touched. The system is updated afterwards.",
            confirmLabel = "Restore",
            danger = true,
            onConfirm = { onRestore(chosen) },
            onDismiss = { confirmRestore = false },
        )
    }
}

/** The .tar.gz backups it can find without asking for a folder: Downloads and Documents. */
private fun findBackupFiles(context: android.content.Context): List<java.io.File> {
    val home = android.os.Environment.getExternalStorageDirectory()
    val dirs = listOf(
        android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
        android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
        java.io.File(home, "Tessera"),
        java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "Tessera"),
    )
    return dirs.filter { it.isDirectory }
        .flatMap { it.listFiles().orEmpty().asList() }
        .filter { it.isFile && (it.name.endsWith(".tar.gz", true) || it.name.endsWith(".tgz", true)) }
        .sortedByDescending { it.lastModified() }
        .take(40)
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

@Composable
private fun LinuxToolsItem(
    state: com.daryan.tessera.LauncherViewModel.LinuxToolState,
    onRefresh: () -> Unit,
    onInstall: (String, Boolean) -> Unit,
    onOpenUpdater: () -> Unit,
) {
    val tools = com.daryan.tessera.container.LinuxTools.TOOLS
    val installed = state.versions.size
    if (state.versions.isEmpty() && !state.checking && state.installing == null) {
        LaunchedEffect(Unit) { onRefresh() }
    }
    SetupItem(
        state = when {
            state.error != null -> ItemState.Warn
            state.checking || state.installing != null -> ItemState.Warn
            installed == tools.size -> ItemState.Done
            else -> ItemState.Todo
        },
        title = "Linux tools",
        body = buildString {
            append("The command-line tools most installers expect. Install a missing one here; ")
            append("updates go through the same terminal updater as the rest of Linux.")
            when {
                state.installing != null ->
                    append("\nInstalling ${tools.firstOrNull { it.id == state.installing }?.name ?: state.installing}…")
                state.checking -> append("\nChecking what's installed…")
                state.error != null -> append("\n${state.error}")
                else -> append("\n$installed of ${tools.size} installed.")
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            tools.forEach { tool ->
                val version = state.versions[tool.id]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tool.name, style = MaterialTheme.typography.labelLarge)
                        Text(
                            if (version != null) "Installed · $version" else tool.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                    if (version == null) {
                        TextButton(
                            onClick = { onInstall(tool.id, false) },
                            enabled = state.installing == null && !state.checking,
                        ) { Text("Install") }
                    } else {
                        Text("Installed", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onRefresh, enabled = !state.checking && state.installing == null) {
                    Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.checking) "Checking…" else "Refresh")
                }
                Spacer(Modifier.weight(1f))
                if (installed > 0) TextButton(onClick = onOpenUpdater) { Text("Update installed tools") }
            }
        }
    }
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
            InstallState.InstallingTools -> "Installing curl, git and Python"
            else -> ""
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(8.dp))
        if (install is InstallState.Downloading && install.total > 0) {
            val progress by animateFloatAsState(
                install.done.toFloat() / install.total, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "dl",
            )
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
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

/**
 * The whole of Setup's agent story: install an agent in a terminal, then point its own MCP
 * settings at this one command. There is no harness list and no install button: Tessera can't
 * know which harness exists or where a future one keeps its config, and doesn't need to.
 */
@Composable
private fun AgentConnectCard() {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    var copied by remember { mutableStateOf(false) }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = c.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Connect an agent", style = MaterialTheme.typography.titleMedium)
            Text(
                "Install any agent in a Terminal the normal Linux way: `npm i -g …`, `curl … | bash`, " +
                    "`pip install …`, or whatever its own instructions say. Then open that agent's MCP " +
                    "settings and add a stdio server named `tessera`. The agent starts this command " +
                    "itself; you never type it:",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                com.daryan.tessera.agent.MCP_SERVER,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .background(c.surfaceContainerHighest)
                    .padding(12.dp),
            )
            FilledTonalButton(onClick = {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newPlainText("Tessera MCP server", com.daryan.tessera.agent.MCP_SERVER),
                )
                copied = true
            }) { Text(if (copied) "Copied" else "Copy command") }
            Text(
                "The server gets its tools, instructions and skill from Tessera over a socket. The " +
                    "generated skill at ~/.agents/skills/tessera/SKILL.md and an AGENTS.md note are " +
                    "installed automatically on first launch and refreshed when Tessera updates. " +
                    "Voice, notification automation, overlay marks and the optional guest browser " +
                    "need the grants and packages shown under Permissions and Health check. While " +
                    "MCP is on, the socket and its credential are reachable from inside the Linux " +
                    "container: treat any Linux app as able to call Tessera's tools. Destructive " +
                    "calls ask you first unless you allowed them. MCP is a standard, so every " +
                    "MCP-capable harness works; only where each harness keeps its server list " +
                    "differs. Tessera never installs, updates or removes agents.",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
        }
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
