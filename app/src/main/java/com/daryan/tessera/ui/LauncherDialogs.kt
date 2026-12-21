// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.core.DisplayViewer
import com.daryan.tessera.LauncherTab
import com.daryan.tessera.LauncherViewModel
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.TerminalActivity
import com.daryan.tessera.core.WebLinks
import com.daryan.tessera.agent.ApprovalRequest
import com.daryan.tessera.container.Appearance
import com.daryan.tessera.container.ConfigStore
import com.daryan.tessera.container.GpuDriverKind
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.container.LinuxTheme
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.RunningSession
import com.daryan.tessera.files.StorageAccess
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.container.store.Missing
import com.daryan.tessera.container.store.QueueJob
import com.daryan.tessera.container.store.SystemApps
import com.daryan.tessera.UpdateState
import kotlinx.coroutines.launch

/**
 * Every sheet, dialog and editor the launcher can put in front of itself. Each one is only built
 * while it is up, so nothing here costs anything until the user asks for it.
 */
@Composable
internal fun LauncherDialogs(
    vm: LauncherViewModel,
    ui: LauncherUi,
    destination: Destination,
    onDestination: (Destination) -> Unit,
    apps: List<PermissionManifest>,
    tabs: List<LauncherTab>,
    pagerState: PagerState,
    filesUi: FilesUi,
    sessions: State<List<RunningSession>>,
    status: HostStatus?,
    mode: BackendMode,
    blocker: String?,
    store: ConfigStore?,
    queue: List<QueueJob>,
    updates: UpdateState,
    agentApproval: ApprovalRequest?,
    flathubFsync: Boolean,
    gpuEnabled: Boolean,
    gpuDriver: GpuDriverKind,
    appearance: Appearance,
    linuxThemes: List<LinuxTheme>,
    androidLinks: Boolean,
    backupProgress: LauncherViewModel.BackupProgress?,
    phoneStorageApps: Int,
    storageGranted: Boolean,
    onStart: (PermissionManifest) -> Unit,
    onOpenInLinux: (PermissionManifest, List<String>) -> Unit,
    onInstallMissing: (PermissionManifest, Missing) -> Unit,
    onOpenLink: (String) -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gpuApps by vm.gpuApps.collectAsStateWithLifecycle()
    val permissionOverrides by vm.permissionOverrides.collectAsStateWithLifecycle()
    val homeLayout by vm.homeLayout.layout.collectAsStateWithLifecycle()
    val customTabs by vm.tabStore.tabs.collectAsStateWithLifecycle()
    val shortcuts by vm.shortcuts.collectAsStateWithLifecycle()
    val missingPrompt by vm.missingPrompt.collectAsStateWithLifecycle()
    val agentPermissionRevision by vm.agentPermissionRevision.collectAsStateWithLifecycle()
    val agentAllAllowed = remember(agentPermissionRevision) { vm.agentAllAllowed() }
    val motion = MaterialTheme.motionScheme
    val storagePromptPrefs = remember { context.getSharedPreferences("launcher", Context.MODE_PRIVATE) }
    var showStoragePrompt by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(phoneStorageApps) {
        if (phoneStorageApps == 0 && !storagePromptPrefs.getBoolean("phone-storage-prompt", false)) {
            showStoragePrompt = true
        }
    }
    // Any file: theme archives come as .tar.xz, .tar.gz or .zip, with types phones rarely know.
    val themePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importTheme)
    }
    // The Linux system's backup: saved and picked through Android's own file screens.
    val backupSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
        uri?.let(vm::backupLinux)
    }
    // A restore starts the one terminal updater when it's through: a restored system is as old as
    // the backup, so its packages are brought up to date in the same pass.
    val restoreChosen: (android.net.Uri) -> Unit = { picked ->
        vm.restoreLinux(picked) {
            vm.openLinuxUpdater { started ->
                if (started.terminal != null) TerminalActivity.open(context, started.session.id)
            }
        }
    }
    val backupPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(restoreChosen)
    }
    val phoneStorageRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.sharePhoneStorageWithAll()
    }
    fun sharePhoneStorage() {
        storagePromptPrefs.edit().putBoolean("phone-storage-prompt", true).apply()
        showStoragePrompt = false
        if (storageGranted) {
            vm.sharePhoneStorageWithAll()
        } else {
            phoneStorageRequest.launch(StorageAccess.all())
        }
    }
    /** Opens [app]'s web UI at [port] in the phone's browser. */
    fun openWeb(app: PermissionManifest, port: Int) {
        WebLinks.open(context, WebLinks.loopback(app, port))
    }
    val startWith: (PermissionManifest, List<String>) -> Unit = { app, args ->
        onOpenInLinux(app, args)
    }
    // Opening a file in an app: one that's already open is asked about first, as a second copy
    // may refuse to start (Firefox's profile is taken) and only the user can say to close the first.
    // "Install from a file": to the Files tab's Downloads, where tapping a .deb, .flatpak or
    // an AppImage offers to install it.
    val installFromFile: () -> Unit = {
        ui.showQueue = false
        ui.showSettings = false
        onDestination(Destination.Files)
        filesUi.goTo = FileBrowser.DOWNLOADS
        onMessage("Tap a .deb, .flatpak or AppImage file to install it")
    }
    /** Starts another copy of [app], even when one is already running. */
    val newSessionApp: (PermissionManifest) -> Unit = { app ->
        vm.launch(app, reuse = false) { started ->
            ui.openApp = null
            onDestination(Destination.Sessions)
            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
        }
    }
    val openWith: (PermissionManifest, List<String>) -> Unit = { app, args ->
        val running = vm.runningCopy(app)
        if (running != null) ui.alreadyOpen = AlreadyOpen(app, args, running.session.id) else startWith(app, args)
    }
    AnimatedVisibility(
        visible = ui.showSettings,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        SettingsScreen(
            filesUnavailable = when {
                store != null -> null
                mode == BackendMode.CHROOT -> "Root access is needed to edit the chroot container"
                else -> "Install Linux in Setup to edit its files"
            },
            onOpenFile = { ui.openConfig = it },
            flathubFsync = flathubFsync,
            onFlathubFsync = vm::setFlathubFsync,
            activeInstalls = queue.count { it.active },
            onOpenQueue = { ui.showQueue = true },
            onDisplaySettings = { context.startActivity(Intent().setClassName(context, "com.termux.x11.LoriePreferences")) },
            gpuEnabled = gpuEnabled.takeIf { vm.gpuAvailable() },
            onGpuEnabled = vm::setGpuEnabled,
            gpuDriver = gpuDriver,
            showGpuDriver = vm.gpuNodePresent(),
            onGpuDriver = vm::setGpuDriver,
            appearance = appearance,
            onAppearance = vm::setAppearance,
            linuxThemes = linuxThemes,
            onImportTheme = { themePicker.launch(arrayOf("*/*")) },
            onDeleteTheme = vm::deleteTheme,
            runningSessions = runningCount(sessions),
            onStopAll = vm.sessions::stopAll,
            androidLinks = androidLinks,
            onAndroidLinks = vm::setAndroidLinks,
            updates = updates,
            currentVersion = vm.updates.current,
            onUpdateChecks = vm.updates::setEnabled,
            onCheckUpdates = { vm.updates.check(force = true) },
            onOpenUpdate = { updates.available?.let { onOpenLink(it.url) } },
            onOpenDoctor = { ui.showDoctor = true },
            agentAllAllowed = agentAllAllowed,
            onAgentAllowAll = vm::setAgentAllowAll,
            onOpenAgentPermissions = { ui.showAgentPermissions = true },
            onOpenAssistants = { ui.showAssistantSettings = true },
            onClose = { ui.showSettings = false },
        )
    } }

    AnimatedVisibility(
        visible = ui.showAssistantSettings,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        AssistantSettingsScreen(
            runtime = vm.assistant,
            onClose = { ui.showAssistantSettings = false },
        )
    } }

    AnimatedVisibility(
        visible = ui.showDoctor,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown { DoctorScreen(onClose = { ui.showDoctor = false }) } }

    AnimatedVisibility(
        visible = ui.showAgentPermissions,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        val tools = remember(agentPermissionRevision) {
            vm.agentTools().filter { it.destructive || it.name == "device.ui" }
        }
        AgentPermissionsScreen(
            tools = tools,
            permissions = vm.agentPermissions,
            revision = agentPermissionRevision,
            onAccess = vm::setAgentToolAccess,
            onAllAccess = vm::setAgentAllAccess,
            onClearSession = vm::clearAgentSessionGrants,
            onClose = { ui.showAgentPermissions = false },
        )
    } }

    agentApproval?.let { request ->
        AgentApprovalDialog(request = request, onAnswer = vm::answerAgentApproval)
    }

    updates.available?.takeIf { updates.announce && !ui.updateLater }?.let { release ->
        UpdateDialog(
            release = release,
            current = vm.updates.current,
            onGet = { ui.updateLater = true; onOpenLink(release.url) },
            onLater = { ui.updateLater = true },
            onSkip = { vm.updates.skip(release.version) },
        )
    }

    // The updater replaced libraries the open Linux apps started with and cannot close them
    // from inside the guest; this is the container's reboot, done by the one process that can.
    val restartPending by vm.restartPending.collectAsStateWithLifecycle()
    if (restartPending && !ui.restartLater) {
        AlertDialog(
            onDismissRequest = { ui.restartLater = true },
            icon = { Icon(Icons.Rounded.Refresh, null) },
            title = { Text("Restart Linux?") },
            text = {
                Text(
                    "The update replaced libraries that the Linux apps you have open started with. " +
                        "Restarting closes them, so the next one you open uses the new ones. " +
                        "Nothing is uninstalled, and anything that was running has to be started again.",
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.restartLinux() }) { Text("Restart Linux") }
            },
            dismissButton = {
                TextButton(onClick = { ui.restartLater = true }) { Text("Later") }
            },
        )
    }

    ui.graphicsApp?.let { app ->
        // Read again whenever a switch changes (gpuApps), so the dialog follows them.
        val gpu = remember(app.id, gpuApps, gpuEnabled, mode) { vm.gpuFor(app) }
        val fixes = remember(app.id, gpuApps) { vm.gpuFixesFor(app) }
        val unthemed by vm.unthemed.collectAsStateWithLifecycle()
        val themed = (app.id !in unthemed).takeIf { appearance.enabled }
        val compositing = remember(app.id, gpuApps) { vm.compositingFor(app) }
        if (gpu == null && themed == null && compositing == null) ui.graphicsApp = null
        else GraphicsFixesDialog(
            appName = app.name,
            themed = themed,
            onThemed = { vm.setThemed(app, it) },
            gpu = gpu,
            onGpu = { vm.setGpuFor(app, it) },
            fixes = fixes,
            onFix = { fix, on -> vm.setGpuFix(app, fix, on) },
            compositing = compositing,
            onCompositing = { vm.setCompositing(app, it) },
            onDismiss = { ui.graphicsApp = null },
        )
    }

    ui.execApp?.let { app ->
        ExecDialog(
            appName = app.name,
            // From the apps list, so it is already the user's command where they changed it.
            exec = app.exec,
            default = vm.defaultExec(app.id) ?: app.exec,
            onSave = { vm.setExec(app, it) },
            onReset = { vm.resetExec(app.id) },
            onDismiss = { ui.execApp = null },
        )
    }

    ui.confirmInstall?.let { app ->
        AlertDialog(
            onDismissRequest = { ui.confirmInstall = null },
            title = { Text("Install ${app.name}?") },
            text = {
                Text(
                    "This runs apt inside Linux and changes your Linux system: " +
                        app.packages.joinToString() + ". It downloads from the internet, and you can follow it under Installs.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    ui.confirmInstall = null
                    if (vm.install(app)) {
                        ui.openApp = null
                        onMessage("${app.name} added to installs")
                    }
                }) { Text("Install") }
            },
            dismissButton = { TextButton(onClick = { ui.confirmInstall = null }) { Text("Cancel") } },
        )
    }

    ui.editingShortcut?.let { s ->
        ShortcutDialog(
            s,
            browser = vm.files,
            onDismiss = { ui.editingShortcut = null },
            onSave = { vm.saveShortcut(it); ui.editingShortcut = null },
            loadPrograms = { vm.programs() },
        )
    }

    missingPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = vm::dismissMissingPrompt,
            icon = { AppGlyph(prompt.app, 28.dp, MaterialTheme.colorScheme.onSurface) },
            title = { Text("${prompt.app.name} needs ${prompt.missing.label}") },
            text = {
                Text(
                    "It stopped because Linux doesn't have ${prompt.missing.label}. Tessera can look up which Debian package " +
                        "has it and install it, in the background under Installs. The first time, that downloads Debian's " +
                        "lists of every package's files, a few tens of MB.",
                )
            },
            confirmButton = { TextButton(onClick = { onInstallMissing(prompt.app, prompt.missing) }) { Text("Find and install") } },
            dismissButton = {
                TextButton(onClick = { vm.dismissMissingPrompt(); ui.logSession = prompt.sessionId }) { Text("Show log") }
            },
        )
    }

    ui.uninstallApp?.let { app ->
        AlertDialog(
            onDismissRequest = { ui.uninstallApp = null },
            icon = { AppGlyph(app, 28.dp, MaterialTheme.colorScheme.onSurface) },
            title = { Text("Uninstall ${app.name}?") },
            text = {
                Text(
                    "Removes ${
                        app.flatpak?.let { "${it.app} and the runtimes only it used" }
                            ?: com.daryan.tessera.container.AppImages.dirOf(app)?.let { "the unpacked AppImage ($it)" }
                            ?: app.packages.joinToString()
                    } from Linux. " +
                        "Its settings in your home folder stay, in case you install it again.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val ok = if (SystemApps.isSystemApp(app)) {
                        // Its package is looked up from dpkg first.
                        scope.launch {
                            val queued = vm.uninstallSystemApp(app)
                            onMessage(if (queued) "Removing ${app.name}" else "Couldn't tell which package ${app.name} came from")
                        }
                        ui.uninstallApp = null
                        return@TextButton
                    } else vm.uninstall(app)
                    ui.uninstallApp = null
                    onMessage(if (ok) "Removing ${app.name}" else "Install Linux first")
                }) { Text("Uninstall") }
            },
            dismissButton = { TextButton(onClick = { ui.uninstallApp = null }) { Text("Cancel") } },
        )
    }

    if (ui.showLogs || ui.logSession != null) {
        SessionLogSheet(sessions, initial = ui.logSession, onDismiss = { ui.logSession = null; ui.showLogs = false })
    }

    AnimatedVisibility(
        visible = ui.showQueue,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        InstallsScreen(
            jobs = queue,
            onCancel = vm::cancelJob,
            onRetry = vm::retryJob,
            onClearFinished = vm::clearFinishedJobs,
            onInstallFile = installFromFile,
            onClose = { ui.showQueue = false },
        )
    } }

    // Config editor slides up over the launcher, like a full-screen sheet.
    val editing = ui.openConfig
    AnimatedVisibility(
        visible = editing != null && store != null,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        val shown = remember { mutableStateOf(editing) }
        if (editing != null) shown.value = editing
        val file = shown.value
        if (file != null && store != null) {
            ConfigEditor(file, store, engine = mode.label, onClose = { ui.openConfig = null })
        }
    } }

    FilesDialogs(vm.files, filesUi, onMessage = onMessage)

    if (showStoragePrompt) {
        AlertDialog(
            onDismissRequest = {
                storagePromptPrefs.edit().putBoolean("phone-storage-prompt", true).apply()
                showStoragePrompt = false
            },
            title = { Text("Let Linux see your files?") },
            text = {
                Text(
                    "Agents like Hermes need the phone's photos and downloads by path. " +
                        "Sharing phone storage mounts all of /storage/emulated/0 at /home/user/Phone " +
                        "for every Linux app. You can narrow it per app later.",
                )
            },
            confirmButton = { TextButton(onClick = { sharePhoneStorage() }) { Text("Share phone storage") } },
            dismissButton = {
                TextButton(onClick = {
                    storagePromptPrefs.edit().putBoolean("phone-storage-prompt", true).apply()
                    showStoragePrompt = false
                }) { Text("Later") }
            },
        )
    }

    ui.webChoice?.let { (app, ports) ->
        AlertDialog(
            onDismissRequest = { ui.webChoice = null },
            title = { Text("${app.name} web UI") },
            text = {
                Column {
                    Text("More than one loopback port is listening. Pick the web UI:")
                    ports.forEach { port ->
                        TextButton(onClick = { ui.webChoice = null; openWeb(app, port) }) {
                            Text("http://127.0.0.1:$port")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { ui.webChoice = null }) { Text("Cancel") } },
        )
    }

    // Arranging ends with the Back button, or on leaving the home screen.
    androidx.activity.compose.BackHandler(enabled = ui.editingHome) { ui.editingHome = false }
    LaunchedEffect(destination) { if (destination != Destination.Apps) ui.editingHome = false }
    if (ui.homeSettings) {
        HomeSettingsSheet(
            layout = homeLayout,
            store = vm.homeLayout,
            apps = apps,
            onEditLayout = { ui.editingHome = true },
            onWidgets = { ui.addingWidget = true },
            onDismiss = { ui.homeSettings = false },
        )
    }
    if (ui.addingWidget) {
        // To the tab that's showing, which is where the sheet was opened from.
        val tabTitle = tabs.getOrNull(pagerState.currentPage)?.title ?: tabs.first().title
        WidgetsSheet(
            tab = tabTitle,
            targets = vm::widgetTargets,
            onAddHere = { kind, target -> vm.homeLayout.addWidget(kind, tabTitle, target) },
            onDismiss = { ui.addingWidget = false },
        )
    }
    ui.iconColorApp?.let { app -> key(app.id) {
        IconColorSheet(
            app = app,
            current = homeLayout.iconColors[app.id],
            onPick = { vm.homeLayout.setIconColor(app.id, it) },
            onDismiss = { ui.iconColorApp = null },
        )
    } }

    // Opening something in an app: one that's already open is asked about first, as a second copy
    // may refuse to start (Firefox's profile is taken) and only the user can say to close the first.
    ui.alreadyOpen?.let { open ->
        AlertDialog(
            onDismissRequest = { ui.alreadyOpen = null },
            title = { Text("${open.app.name} is already open") },
            text = { Text("Close it and open this instead? Unsaved work in it will be lost. Some apps can run a second copy, but others, like Firefox, can't.") },
            confirmButton = {
                TextButton(onClick = {
                    ui.alreadyOpen = null
                    vm.sessions.restart(open.sessionId, null) { startWith(open.app, open.args) }
                }) { Text("Close it and open this") }
            },
            dismissButton = {
                TextButton(onClick = { ui.alreadyOpen = null }) { Text("Cancel") }
                TextButton(onClick = {
                    ui.alreadyOpen = null
                    startWith(open.app, open.args)
                }) { Text("Open another copy") }
            },
        )
    }

    // Something another app sent through "Open with" or "Share", once Linux is checked.
    val sharedIn by vm.sharedRequests.collectAsStateWithLifecycle()
    sharedIn?.takeIf { status != null }?.let { shared -> key(shared) {
        SharedInSheet(
            shared = shared,
            prepare = vm::prepareShared,
            allApps = vm::openableApps,
            onDismiss = { vm.sharedRequests.value = null },
            onOpen = { opener, args ->
                vm.sharedRequests.value = null
                openWith(vm.appFor(opener), args)
            },
            onOpenApp = { app, args ->
                vm.sharedRequests.value = null
                openWith(app, args)
            },
        )
    } }

    filesUi.opening?.let { entry -> key(entry.path) {
        val done = { if (filesUi.opening?.path == entry.path) filesUi.opening = null }
        OpenWithSheet(
            b = vm.files,
            entry = entry,
            launcherApp = vm::linuxAppFor,
            allApps = vm::openableApps,
            onDismiss = done,
            onEdit = { done(); filesUi.editing = entry },
            onExtract = { done(); filesUi.dialog = FilesDialog.Extract(entry) },
            onInstallDeb = { info -> done(); vm.installDeb(entry, info) },
            onInstallFlatpak = { info -> done(); vm.installFlatpakBundle(entry, info) },
            onInstallAppImage = { done(); vm.installAppImage(entry) },
            onOpenLinux = { opener ->
                done()
                openWith(vm.appFor(opener), listOf(entry.path))
            },
            onOpenApp = { app ->
                done()
                openWith(app, listOf(entry.path))
            },
            onMessage = onMessage,
        )
    } }

    // A text file from the Files tab, in the same editor as the system files.
    val editingFile = filesUi.editing
    AnimatedVisibility(
        visible = editingFile != null,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        val shown = remember { mutableStateOf(editingFile) }
        if (editingFile != null) shown.value = editingFile
        shown.value?.let { e ->
            val store = remember(e.path) { vm.files.textStore() }
            ConfigEditor(
                editorFile(e), store, engine = mode.label,
                onClose = { filesUi.editing = null; vm.files.reload() },
                savedMessage = "Saved",
            )
        }
    } }

    // Looked up by id so the sheet follows permission changes made in it.
    // Keyed by app: opening another app while one sheet is still sliding away gets a sheet of
    // its own, rather than taking over the closing one (whose end would then close it too).
    apps.firstOrNull { it.id == ui.openApp?.id }?.let { app -> key(app.id) {
        val live = sessions.value.firstOrNull { it.app.id == app.id && it.running }
        AppSheet(
            app = app,
            backend = vm.backend(mode) ?: vm.backend(BackendMode.PROOT)!!,
            blocker = blocker,
            installed = vm.installed(app, status, mode),
            customTabs = customTabs,
            onToggleTab = { vm.tabStore.toggle(it, app.id) },
            running = live,
            onSwitch = live?.let {
                {
                    ui.openApp = null
                    if (it.terminal != null) TerminalActivity.open(context, it.session.id)
                    else vm.sessions.showWindow(it.session.id)
                }
            },
            onNewSession = { newSessionApp(app) },
            onOpenWeb = { ports ->
                val only = ports.singleOrNull()
                if (only != null) openWeb(app, only) else ui.webChoice = app to ports
            },
            // One desktop at a time: opening it again goes back to the one running.
            onLaunch = {
                val runningDesktop = if (app.desktop) sessions.value.firstOrNull { it.app.id == app.id && it.running } else null
                if (runningDesktop != null) {
                    ui.openApp = null
                    vm.sessions.showWindow(runningDesktop.session.id)
                } else onStart(app)
            },
            onLaunchIn = if (!app.gui &&
                shortcuts.firstOrNull { Shortcut.isShortcut(app) && it.id == Shortcut.idOf(app) }
                    ?.kind.let { it == null || it == Shortcut.KIND_COMMAND }
            ) ({
                ui.pickingFor = app
                ui.openApp = null
                onDestination(Destination.Files)
            }) else null,
            onInstall = { ui.confirmInstall = app },
            // Only if it's still this app's sheet that's open.
            onDismiss = { if (ui.openApp?.id == app.id) ui.openApp = null },
            permissionsChanged = app.id in permissionOverrides,
            onPermissions = { vm.setPermissions(app, it) },
            onResetPermissions = { vm.resetPermissions(app.id) },
            gpu = remember(app.id, gpuApps, gpuEnabled, mode) { vm.gpuFor(app) },
            onGpu = { vm.setGpuFor(app, it) },
            extras = if (app.desktop) ({ DesktopSheetNotes(running = sessions.value.any { it.app.id == app.id && it.running }) }) else null,
        )
    } }

    if (ui.addingTab) {
        var name by remember { mutableStateOf("") }
        var query by remember { mutableStateOf("") }
        var picked by remember { mutableStateOf(setOf<String>()) }
        AlertDialog(
            onDismissRequest = { ui.addingTab = false },
            title = { Text("New group tab") },
            text = {
                Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(24) },
                        singleLine = true,
                        label = { Text("Name") },
                    )
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        label = { Text("Find a tile") },
                    )
                    val shown = apps.filter {
                        query.isBlank() || it.name.contains(query, ignoreCase = true) ||
                            it.description.contains(query, ignoreCase = true)
                    }
                    androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(shown, key = { it.id }) { app ->
                            Row(
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    picked = if (app.id in picked) picked - app.id else picked + app.id
                                }.padding(vertical = 4.dp),
                            ) {
                                androidx.compose.material3.Checkbox(checked = app.id in picked, onCheckedChange = null)
                                Spacer(Modifier.width(8.dp))
                                AppGlyph(app, 24.dp, MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(app.name, maxLines = 1)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    vm.tabStore.add(name)
                    picked.forEach { vm.tabStore.toggle(name.trim(), it) }
                    ui.addingTab = false
                    scope.launch { pagerState.animateScrollToPage(tabs.size) }
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { ui.addingTab = false }) { Text("Cancel") } },
        )
    }

    ui.removingTab?.let { tab ->
        AlertDialog(
            onDismissRequest = { ui.removingTab = null },
            title = { Text("Remove “$tab”?") },
            text = { Text("The apps stay installed; only the tab goes away.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.tabStore.remove(tab)
                    ui.removingTab = null
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { ui.removingTab = null }) { Text("Cancel") } },
        )
    }}
