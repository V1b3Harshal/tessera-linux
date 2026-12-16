@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.Badge
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.rounded.Add
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.daryan.tessera.core.UiRequests
import com.daryan.tessera.ui.labs.LabsScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.chrisbanes.haze.blur.materials.HazeMaterials
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.LauncherViewModel
import com.daryan.tessera.TerminalActivity
import com.daryan.tessera.container.ConfigFile
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.core.shellQuote
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.container.startingIn
import com.daryan.tessera.container.store.SystemApps
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import com.daryan.tessera.core.Permissions
import com.daryan.tessera.core.DisplayViewer
import com.daryan.tessera.core.WebLinks

enum class Destination(val label: String, val title: String, val icon: ImageVector) {
    Apps("Apps", "Linux", LauncherIcons.Apps),
    Files("Files", "Files", LauncherIcons.Folder),
    Sessions("Sessions", "Sessions", LauncherIcons.Terminal),
    Labs("Labs", "Labs", LauncherIcons.Lab),
    Setup("Setup", "Setup", Icons.Rounded.Settings),
}

@Composable
fun LauncherApp(vm: LauncherViewModel = viewModel()) {
    val introSeen by vm.introSeen.collectAsStateWithLifecycle()
    // Before anything else on a first run: the launcher behind it has nothing in it yet.
    if (!introSeen) {
        IntroScreen(onDone = { vm.setIntroSeen(true) })
        return
    }
    val status by vm.status.collectAsStateWithLifecycle()
    val privilege by vm.privilege.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val customTabs by vm.tabStore.tabs.collectAsStateWithLifecycle()
    // Held, not read: reading the list here would recompose the whole launcher on every line an
    // app prints, for a dock badge and two subtitles. Each surface that draws it reads it itself.
    val sessions = vm.sessions.sessions.collectAsStateWithLifecycle()
    val install by vm.installState.collectAsStateWithLifecycle()
    val shortcuts by vm.shortcuts.collectAsStateWithLifecycle()
    val removingLinux by vm.removingLinux.collectAsStateWithLifecycle()
    val apps by vm.apps.collectAsStateWithLifecycle()
    // Apps installed from a terminal while the launcher was away show up when it's back.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        vm.scanSystemApps()
        // Returning from Shizuku's installer or start screen should update the Setup card.
        vm.refreshPrivilege()
        // At most once a day, however often the launcher comes back.
        vm.updates.check()
    }
    val context = LocalContext.current
    val updates by vm.updates.state.collectAsStateWithLifecycle()
    /** The update notice, put off until the launcher is opened again. */
    val openLink: (String) -> Unit = { url ->
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
    val pinned by vm.tabStore.pinned.collectAsStateWithLifecycle()
    val permissionOverrides by vm.permissionOverrides.collectAsStateWithLifecycle()
    val gpuEnabled by vm.gpuEnabled.collectAsStateWithLifecycle()
    val gpuDriver by vm.gpuDriver.collectAsStateWithLifecycle()
    val appearance by vm.appearance.collectAsStateWithLifecycle()
    val diagnosticsEnabled by vm.diagnosticsEnabled.collectAsStateWithLifecycle()
    val readiness by vm.readiness.collectAsStateWithLifecycle()
    val diagnosticsStatus by vm.diagnosticsStatus.collectAsStateWithLifecycle()
    val linuxTools by vm.linuxTools.collectAsStateWithLifecycle()
    val displayWork by vm.displayWork.collectAsStateWithLifecycle()
    val agentApproval by vm.agentApproval.collectAsStateWithLifecycle()
    val agentPermissionRevision by vm.agentPermissionRevision.collectAsStateWithLifecycle()
    val gpuApps by vm.gpuApps.collectAsStateWithLifecycle()
    // Phones that have the GPU driver (see LauncherViewModel.gpuFor).
    val gpuGraphics = remember(gpuDriver) { vm.gpuAvailable() }
    val favorites by vm.tabStore.favorites.collectAsStateWithLifecycle()
    val homeLayout by vm.homeLayout.layout.collectAsStateWithLifecycle()
    val tabs = remember(apps, customTabs, pinned, favorites, homeLayout) { vm.tabs(apps, customTabs, pinned, favorites, homeLayout) }
    var destination by rememberSaveable { mutableStateOf(Destination.Apps) }
    var mcpOn by remember { mutableStateOf(com.daryan.tessera.agent.AgentBridge.enabled(context)) }
    /** Turning it on exposes the guest to Tessera's tools; approvals still apply per tool. */
    val setMcp: (Boolean) -> Unit = { on ->
        mcpOn = on
        com.daryan.tessera.agent.AgentBridge.setEnabled(context, on)
        val agent = (context.applicationContext as? com.daryan.tessera.LauncherApplication)?.container?.agent
        if (on) {
            agent?.start()
        } else {
            agent?.stop()
        }
    }
    // Every sheet, dialog and half-finished choice the screens below share.
    val ui = remember { LauncherUi() }
    val filesUi = remember { FilesUi() }
    /** The Apps tab's search: a pill in its bar, opening to full-screen results. */
    val appSearch = rememberSearchBarState()
    val appQuery = rememberTextFieldState()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val flathubFsync by vm.flathubFsync.collectAsStateWithLifecycle()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val launchApp: (PermissionManifest) -> Unit = { app ->
        val tile = if (Shortcut.isShortcut(app)) vm.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) } else null
        fun openPage(url: String) {
            ui.openApp = null
            com.daryan.tessera.core.WebLinks.open(context, url)
        }
        if (tile?.kind == Shortcut.KIND_URL && tile.target.isNotBlank()) {
            openPage(tile.target)
        } else if (tile?.kind == Shortcut.KIND_FOLDER || tile?.kind == Shortcut.KIND_FILE) {
            ui.openApp = null
            val folder = if (tile.kind == Shortcut.KIND_FILE) tile.target.substringBeforeLast('/') else tile.target
            filesUi.goTo = Shortcut.androidFolder(folder)
            destination = Destination.Files
        } else if (Shortcut.isShortcut(app) && app.web != null) {
            // A command that serves a local UI runs in the background; the page is what you came for.
            vm.launchWeb(app) { url -> openPage(url) }
        } else {
            vm.launch(app) { started ->
                ui.openApp = null
                destination = Destination.Sessions
                if (started.terminal != null) TerminalActivity.open(context, started.session.id)
            }
        }
    }
    // Apps granted shared-storage folders need Android's storage permission first. Launch
    // either way: if it's denied, the folder is simply empty inside the container.
    val linuxThemes by vm.linuxThemes.collectAsStateWithLifecycle()
    // The Linux system's backup: saved and picked through Android's own file screens.
    val backupProgress by vm.backup.collectAsStateWithLifecycle()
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
    val storageRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ui.pendingLaunch?.let(launchApp)
        ui.pendingLaunch = null
    }
    val phoneStorageApps by vm.phoneStorageApps.collectAsStateWithLifecycle()
    val storageGranted = com.daryan.tessera.files.StorageAccess.readable(context)
    val phoneStorageRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.sharePhoneStorageWithAll()
    }
    val startApp: (PermissionManifest) -> Unit = { app ->
        val tile = if (Shortcut.isShortcut(app)) vm.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) } else null
        if (tile != null && tile.kind != Shortcut.KIND_COMMAND) {
            // Tiles that open a page or a folder need no Linux start and no Android permission.
            launchApp(app)
        } else {
        val storage = app.permissions.drives ||
            app.permissions.filesystem.any { it.path.startsWith("/storage") || it.path.startsWith("/sdcard") }
        fun has(permission: String) = com.daryan.tessera.files.StorageAccess.granted(context, permission)
        // Android's own permissions the app's need, asked together: storage for shared folders,
        // the microphone for apps that may record.
        val wanted = buildList {
            if (storage && !com.daryan.tessera.files.StorageAccess.writable(context)) addAll(com.daryan.tessera.files.StorageAccess.all())
            if (app.permissions.microphone && app.permissions.audio && !has(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
        }
        if (wanted.isNotEmpty()) {
            ui.pendingLaunch = app
            storageRequest.launch(wanted.toTypedArray())
        } else {
            launchApp(app)
        }
        }
    }

    /** Opening a file or a shared item in Linux, from the dialogs. */
    val startInLinux: (PermissionManifest, List<String>) -> Unit = { app, args ->
        vm.openInLinux(app, args) { started ->
            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
        }
    }

    // A tile that opens a page or a folder needs no options sheet: it just opens.
    val openTile: (PermissionManifest) -> Unit = { app ->
        val tile = if (Shortcut.isShortcut(app)) vm.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) } else null
        if (tile != null && tile.kind != Shortcut.KIND_COMMAND) startApp(app) else ui.openApp = app
    }

    // A terminal app waiting for the folder to start in; the Files tab chooses it, with the
    // folder actions it already has (new folder, rename, bookmarks).
    // Leaving the Files tab gives up a folder choice made for a launch.
    LaunchedEffect(destination) { if (destination != Destination.Files) ui.pickingFor = null }


    // An X11 window's Permissions tile asks for an app's sheet.
    val requestedApp by vm.showAppRequests.collectAsStateWithLifecycle()
    LaunchedEffect(requestedApp, apps) {
        val id = requestedApp ?: return@LaunchedEffect
        apps.firstOrNull { it.id == id }?.let { ui.openApp = it; destination = Destination.Apps }
        vm.showAppRequests.value = null
    }

    LaunchedEffect(destination, status) {
        // Setup is where diagnostics run: opening it writes the snapshot the audit asks for.
        if (destination == Destination.Setup && status != null) vm.onSetupOpened()
    }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }
    // Once what an app was missing is installed: open it again from here.
    LaunchedEffect(Unit) {
        vm.reopen.collect { app ->
            val r = snackbar.showSnackbar("${app.name} has what it was missing now", actionLabel = "Open", duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) startApp(app)
        }
    }
    val missingPrompt by vm.missingPrompt.collectAsStateWithLifecycle()
    // The Files tab follows the engine: PRoot's system or chroot's, once it's usable.
    LaunchedEffect(status, mode) { vm.files.useEngine(vm.filesEngine(status, mode)) }
    // Search belongs to the Apps tab; leaving it closes the search.
    LaunchedEffect(destination) { if (destination != Destination.Apps) appSearch.snapTo(0f) }
    val appResults = remember(apps, appQuery.text) { searchApps(apps, appQuery.text.toString()) }
    // The task manager samples only while Sessions is on screen. It reads as root wherever root
    // has been granted, to see what runs as root (chroot apps, and Tessera's own root helpers,
    // which outlive a switch to PRoot mode). The last sample outlives the tab, so coming back
    // shows numbers at once instead of "Measuring…", and the monitor outlives it too, so the
    // root reader is kept rather than asked for again on every visit.
    val monitorSu = if (mode != BackendMode.PROOT || vm.rootGranted) status?.su else null
    val processSamples = remember { mutableStateOf<List<com.daryan.tessera.container.GuestProcess>?>(null) }
    val monitor = remember(monitorSu) { com.daryan.tessera.container.ProcessMonitor(monitorSu) }
    androidx.compose.runtime.DisposableEffect(monitor) { onDispose { monitor.close() } }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val linuxRunning = runningCount(sessions) > 0
    LaunchedEffect(destination, monitor, lifecycle, linuxRunning) {
        if (destination != Destination.Sessions) return@LaunchedEffect
        // Only while it's on screen: a launcher left in the background kept sampling, as root.
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            if (linuxRunning) {
                monitor.watch().collect { processSamples.value = it }
            } else {
                // Nothing is running: two samples say what the helpers are and then the tab
                // goes quiet, instead of re-reading the phone every ten seconds for numbers
                // that cannot change. A session starting restarts this effect.
                monitor.watch().take(2).collect { processSamples.value = it }
            }
        }
    }
    val processes by processSamples
    val messageScope = rememberCoroutineScope()
    val filesMessage: (String) -> Unit = { m -> messageScope.launch { snackbar.showSnackbar(m) } }
    /** A passing message with an Undo, for the things a tap can take back. */
    val undo: (String, () -> Unit) -> Unit = { text, again ->
        messageScope.launch {
            if (snackbar.showSnackbar(text, actionLabel = "Undo", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) again()
        }
    }
    /** The folder an app waiting to start in got from the Files tab. */
    val pickForLaunch: (String) -> Unit = { dir ->
        val app = ui.pickingFor
        if (app != null && dir != FileBrowser.PLACES) {
            ui.pickingFor = null
            // Android's storage is /home/user/Phone inside; mounting it follows.
            val guest = Shortcut.guestFolder(dir) ?: dir
            messageScope.launch {
                // A folder Files made as root belongs to root; a non-root app can't write there.
                if (!app.permissions.root) vm.files.handOver(guest)
                startApp(app.startingIn(guest))
            }
        }
    }
    val terminalHere: (String) -> Unit = { dir ->
        vm.terminalIn(dir, vm.files.root) { started ->
            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
        }
    }
    // A folder from the Files tab, waiting for the app to run in it.
    ui.folderOpenFor?.let { folder ->
        // Android's storage is the same folder as /home/user/Phone inside, and mounting it follows.
        val guest = Shortcut.guestFolder(folder) ?: folder
        val terminals = apps.filter { !it.gui }
        AlertDialog(
            onDismissRequest = { ui.folderOpenFor = null },
            title = { Text("Open this folder in") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        guest,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    terminals.forEach { app ->
                        Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    ui.folderOpenFor = null
                                    messageScope.launch {
                                        if (!app.permissions.root) vm.files.handOver(guest)
                                        startApp(app.startingIn(guest))
                                    }
                                }
                                .padding(vertical = 12.dp, horizontal = 4.dp),
                        ) {
                            AppGlyph(app, 24.dp, MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Text(app.name, maxLines = 1)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { ui.folderOpenFor = null }) { Text("Cancel") } },
        )
    }

    // An app's icon on the phone's home screen asks for it to start, once Linux is checked.
    val launchRequest by vm.launchRequests.collectAsStateWithLifecycle()
    LaunchedEffect(launchRequest, apps, status) {
        val id = launchRequest ?: return@LaunchedEffect
        if (status == null || apps.isEmpty()) return@LaunchedEffect
        vm.launchRequests.value = null
        val app = apps.firstOrNull { it.id == id }
        if (app != null) startApp(app) else snackbar.showSnackbar("That app isn't installed anymore")
    }

    val hazeState = rememberHazeState()
    val lowPower by vm.lowPower.collectAsStateWithLifecycle()
    val androidLinks by vm.androidLinks.collectAsStateWithLifecycle()
    val glass = HazeMaterials.thin(MaterialTheme.colorScheme.surfaceContainer)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val pagerState = rememberPagerState { tabs.size }
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme

    /** Hands a Linux screen to AVNC; when it is missing, opens its store page instead. */
    fun openScreen(vnc: Int, display: Int) {
        if (com.daryan.tessera.core.DisplayViewer.open(context, vnc, "Tessera :$display")) return
        com.daryan.tessera.core.DisplayViewer.install(context)
        scope.launch {
            snackbar.showSnackbar("Install AVNC to see this screen, then tap it again", duration = SnackbarDuration.Long)
        }
    }

    // Requests from the MCP bridge (ui.tab, ui.files.open, …): applied to the same state a tap
    // changes, once the launcher is the screen in front.
    LaunchedEffect(Unit) {
        UiRequests.requests.collect { request ->
            when (request) {
                is UiRequests.Request.Tab -> Destination.entries
                    .firstOrNull { it.name.equals(request.surface.name, ignoreCase = true) }
                    ?.let { destination = it }
                is UiRequests.Request.OpenFolder -> {
                    destination = Destination.Files
                    filesUi.goTo = request.path
                }
                is UiRequests.Request.Settings -> ui.showSettings = request.open
                is UiRequests.Request.Menu -> scope.launch { if (request.open) drawerState.open() else drawerState.close() }
                null -> {}
            }
            if (request != null) UiRequests.clear()
        }
    }
    LaunchedEffect(destination) { UiRequests.visibleTab = destination.name }
    LaunchedEffect(vm.files.dir) { UiRequests.filesPath = vm.files.dir }
    LaunchedEffect(vm.files.selection) { UiRequests.filesSelection = vm.files.selection.size }
    val blocker = vm.blocker(status, mode)
    val installMissing: (PermissionManifest, com.daryan.tessera.container.store.Missing) -> Unit = { app, missing ->
        val ok = vm.installMissing(app, missing)
        scope.launch { snackbar.showSnackbar(if (ok) "Looking for ${missing.label}; follow it under Installs" else blocker ?: "Linux isn't ready yet") }
    }
    // Linux screens are theirs to open in AVNC; sample them only while Sessions is visible and
    // the app is in front, so a launcher left in the background does no wakeups or probes.
    val displays by androidx.compose.runtime.produceState<List<com.daryan.tessera.container.DisplayServer.State>>(
        emptyList(), destination, displayWork.starting, displayWork.stopping, lifecycle,
    ) {
        if (destination != Destination.Sessions) return@produceState
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                value = vm.displays()
                kotlinx.coroutines.delay(5_000)
            }
        }
    }
    val viewerInstalled by androidx.compose.runtime.produceState<Boolean?>(null, destination, lifecycle) {
        if (destination != Destination.Sessions) return@produceState
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            value = com.daryan.tessera.core.DisplayViewer.installed(context)
        }
    }
    val config = LocalConfiguration.current
    val shortScreen = config.screenHeightDp < 480

    val store = vm.configStore(status, mode)
    // "Install from a file": to the Files tab's Downloads, where tapping a .deb, a .flatpak or
    // an AppImage offers to install it.
    val installFromFile: () -> Unit = {
        ui.showQueue = false
        ui.showSettings = false
        destination = Destination.Files
        filesUi.goTo = com.daryan.tessera.files.FileBrowser.DOWNLOADS
        scope.launch { snackbar.showSnackbar("Tap a .deb, .flatpak or AppImage file to install it", duration = SnackbarDuration.Long) }
    }
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            // Every action closes the menu first, then does its thing.
            fun closing(action: () -> Unit): () -> Unit = { scope.launch { drawerState.close() }; action() }
            fun launchById(id: String) {
                val app = apps.firstOrNull { it.id == id }
                if (app != null) startApp(app) else scope.launch { snackbar.showSnackbar("That app isn't installed") }
            }
            val linuxInstalled = status?.let { st ->
                when (mode) {
                    BackendMode.CHROOT -> st.chrootRootfs == true
                    else -> st.prootRootfs
                }
            } == true
            SideMenu(
                status = MenuStatus(
                    mode = mode,
                    blocker = blocker.takeIf { status != null },
                    running = runningCount(sessions),
                    linuxInstalled = linuxInstalled,
                    mcp = mcpOn,
                    privilege = privilege,
                    update = updates.available?.version,
                ),
                actions = MenuActions(
                    terminal = closing { launchById("bash") },
                    rootShell = closing { launchById("root-shell") },
                    mcp = setMcp,
                    shizuku = closing {
                        when (privilege?.shizuku) {
                            com.daryan.tessera.container.Privilege.ShizukuState.Absent ->
                                com.daryan.tessera.container.Privilege.openInstall(context)
                            com.daryan.tessera.container.Privilege.ShizukuState.NeedsPermission -> vm.allowShizuku()
                            else -> com.daryan.tessera.container.Privilege.openApp(context)
                        }
                    },
                    requestRoot = closing { vm.refresh() },
                    updateLinux = closing {
                        vm.openLinuxUpdater { started ->
                            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
                        }
                    },
                    setup = closing { destination = Destination.Setup },
                    settings = closing { ui.showSettings = true },
                    update = closing { updates.available?.let { openLink(it.url) } },
                ),
            )
        },
    ) {
    // Only where the large title bar is there to collapse: without it the scroll behavior never
    // learns how far it may go, and takes every scroll up for itself (the Apps tab's grid froze).
    val collapsingBar = destination != Destination.Apps && destination != Destination.Files && !shortScreen
    Scaffold(
        modifier = if (collapsingBar) Modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else Modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = topBar@{
            if (destination == Destination.Files) {
                Column(Modifier.frosted(lowPower, hazeState, glass, MaterialTheme.colorScheme.surface)) {
                    FilesTopBar(
                        b = vm.files,
                        ui = filesUi,
                        onMenu = { scope.launch { drawerState.open() } },
                        onMessage = filesMessage,
                        onTerminalHere = terminalHere,
                        onOpenWith = { ui.folderOpenFor = it },
                        realRoot = mode != BackendMode.PROOT,
                        onAddToApps = { entry ->
                            ui.editingShortcut = Shortcut(
                                id = "",
                                name = entry.name,
                                command = shellQuote(entry.path),
                                description = entry.path,
                            )
                        },
                    )
                    AnimatedVisibility(
                        visible = queue.any { it.active },
                        enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
                        exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                    ) {
                        QueueStrip(queue, onOpenQueue = { ui.showQueue = true })
                    }
                }
                return@topBar
            }
            Column(Modifier.frosted(lowPower, hazeState, glass, MaterialTheme.colorScheme.surface)) {
                val title = @Composable { Text(destination.title) }
                val subtitle = @Composable {
                    // The count is only in this lambda, so only this line follows the sessions.
                    val running = runningCount(sessions)
                    Text(
                        when (destination) {
                            Destination.Apps -> "${mode.label} · ${apps.size} apps"
                            Destination.Files -> ""
                            Destination.Sessions -> when {
                                running == 0 && displays.isEmpty() -> "Nothing running"
                                running == 0 -> "${displays.size} ${if (displays.size == 1) "screen" else "screens"}"
                                displays.isEmpty() -> "$running running"
                                else -> "$running Linux · ${displays.size} ${if (displays.size == 1) "screen" else "screens"}"
                            }
                            Destination.Labs -> privilege?.backend?.let { "The phone's switches, through $it" }
                                ?: "Needs Shizuku or root"
                            Destination.Setup -> blocker ?: "Ready to launch apps"
                        },
                    )
                }
                val menuButton = @Composable {
                    IconButton(onClick = { scope.launch { drawerState.open() } }) {
                        Icon(Icons.Rounded.Menu, "Configuration")
                    }
                }
                val barColors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent,
                )
                // Every install and removal, with apt's output.
                val actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
                    // Where search used to be: the desktop, which opens its sheet like any app.
                    if (destination == Destination.Apps) {
                        apps.firstOrNull { it.desktop }?.let { desktop ->
                            IconButton(onClick = { ui.openApp = desktop }) { Icon(LauncherIcons.Desktop, desktop.name) }
                        }
                        Box {
                            IconButton(onClick = { ui.addMenu = true }) { Icon(Icons.Rounded.Add, "Add to home") }
                            DropdownMenu(expanded = ui.addMenu, onDismissRequest = { ui.addMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("New shortcut") },
                                    leadingIcon = { Icon(Icons.Rounded.Add, null) },
                                    onClick = { ui.addMenu = false; ui.editingShortcut = Shortcut(id = "", name = "", command = "") },
                                )
                                DropdownMenuItem(
                                    text = { Text("New group tab") },
                                    leadingIcon = { Icon(Icons.Rounded.Add, null) },
                                    onClick = { ui.addMenu = false; ui.addingTab = true },
                                )
                            }
                        }
                    }
                    // What sessions printed, moved off their cards.
                    if (destination == Destination.Sessions) {
                        IconButton(onClick = { ui.showLogs = true }) { Icon(LauncherIcons.Terminal, "Logs") }
                    }
                }
                if (destination == Destination.Apps) {
                    AppsSearchBar(
                        state = appSearch,
                        query = appQuery,
                        count = apps.size,
                        results = appResults,
                        onOpen = openTile,
                        navigationIcon = menuButton,
                        actions = actions,
                    )
                } else if (shortScreen) {
                    // The large flexible bar would eat half a landscape screen; go compact there.
                    TopAppBar(title = title, subtitle = subtitle, navigationIcon = menuButton, actions = actions, colors = barColors)
                } else {
                    LargeFlexibleTopAppBar(
                        title = title,
                        subtitle = subtitle,
                        navigationIcon = menuButton,
                        actions = actions,
                        colors = barColors,
                        scrollBehavior = scrollBehavior,
                    )
                }
                AnimatedVisibility(
                    visible = queue.any { it.active },
                    enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
                    exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                ) {
                    QueueStrip(queue, onOpenQueue = { ui.showQueue = true })
                }
                AnimatedVisibility(
                    visible = destination == Destination.Apps && customTabs.isNotEmpty(),
                    enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
                    exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                ) {
                    TabPills(
                        tabs = tabs,
                        selected = pagerState.targetPage,
                        onSelect = { i -> scope.launch { pagerState.animateScrollToPage(i, animationSpec = motion.defaultSpatialSpec()) } },
                        onAdd = { ui.addingTab = true },
                        onRemove = { ui.removingTab = it },
                    )
                }
            }
        },
        bottomBar = {
            FloatingDock(
                selected = destination,
                onSelect = { destination = it },
                hazeState = hazeState,
                glass = HazeMaterials.regular(MaterialTheme.colorScheme.surfaceContainerHigh),
                lowPower = lowPower,
                badge = { d ->
                    if (d == Destination.Sessions) {
                        val running = runningCount(sessions)
                        if (running > 0) Badge { Text("$running") }
                    }
                    if (d == Destination.Setup && blocker != null && status != null) Badge()
                },
            )
        },
    ) { padding ->
        AnimatedContent(
            targetState = destination,
            // Nothing blurs in low power mode, so nothing needs recording to blur from.
            modifier = if (lowPower) Modifier.fillMaxSize() else Modifier.fillMaxSize().hazeSource(hazeState),
            transitionSpec = {
                if (lowPower) fadeIn(motion.fastEffectsSpec()).togetherWith(fadeOut(motion.fastEffectsSpec()))
                else (fadeIn(motion.defaultEffectsSpec()) + scaleIn(motion.defaultSpatialSpec(), initialScale = 0.94f))
                    .togetherWith(fadeOut(motion.fastEffectsSpec()))
            },
            label = "destination",
        ) { d ->
            when (d) {
                Destination.Apps -> AppsDestination(
                    vm, ui, tabs, pagerState, padding, apps, sessions, pinned, homeLayout,
                    onOpen = openTile,
                    onStart = startApp,
                    onMessage = filesMessage,
                    onUndo = undo,
                )
                Destination.Files -> FilesDestination(vm, ui, filesUi, padding, filesMessage, pickForLaunch)
                Destination.Sessions -> SessionsDestination(
                    vm, ui, sessions, padding, processes,
                    onEndProcess = { p -> scope.launch { com.daryan.tessera.container.ProcessMonitor.end(p.pid, p.uid, monitorSu) } },
                    displays = displays, displayWork = displayWork,
                    viewerInstalled = viewerInstalled,
                    installMissing = installMissing,
                    onOpenScreen = ::openScreen,
                    onMessage = filesMessage,
                )
                Destination.Labs -> LabsScreen(
                    padding = padding,
                    privilege = privilege,
                    onGrantShizuku = vm::allowShizuku,
                    onOpenSetup = { destination = Destination.Setup },
                )
                Destination.Setup -> SetupScreen(
                    state = SetupState(
                        status = status,
                        mode = mode,
                        install = install,
                        removingLinux = removingLinux,
                        linuxTools = linuxTools,
                        diagnosticsEnabled = diagnosticsEnabled,
                        readiness = readiness,
                        diagnosticsStatus = diagnosticsStatus,
                        mcp = mcpOn,
                        backup = backupProgress,
                        privilege = privilege,
                        phoneStorageApps = phoneStorageApps,
                        storagePermission = storageGranted,
                    ),
                    actions = SetupActions(
                        onMode = vm::setMode,
                        onRefresh = vm::refresh,
                        onInstall = { vm.install() },
                        onCancelInstall = vm::cancelInstall,
                        onLiftPhantomLimit = vm::liftPhantomLimit,
                        onRemoveLinux = vm::removeChrootLinux,
                        onOpenLinuxUpdater = {
                            vm.openLinuxUpdater { started ->
                                if (started.terminal != null) TerminalActivity.open(context, started.session.id)
                            }
                        },
                        onRefreshLinuxTools = vm::refreshLinuxTools,
                        onInstallLinuxTool = vm::installLinuxTool,
                        onDiagnostics = vm::setDiagnosticsEnabled,
                        onCopyDiagnostics = {
                            scope.launch {
                                val report = vm.diagnosticsReport()
                                context.getSystemService(android.content.ClipboardManager::class.java)
                                    .setPrimaryClip(android.content.ClipData.newPlainText("Tessera diagnostics", report))
                                snackbar.showSnackbar("Diagnostics copied, ready to paste")
                            }
                        },
                        onRefreshDiagnostics = { scope.launch { vm.refreshDiagnostics() } },
                        onMcp = setMcp,
                        onShowIntro = { vm.setIntroSeen(false) },
                        onBackup = {
                            val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date())
                            backupSaver.launch("tessera-linux-${mode.short.lowercase()}-$day.tar.gz")
                        },
                        onRestore = restoreChosen,
                        onPickFile = { backupPicker.launch(arrayOf("*/*")) },
                        onAllowShizuku = vm::allowShizuku,
                        onSharePhoneStorage = { vm.sharePhoneStorageWithAll() },
                        onRequestStoragePermission = {
                            phoneStorageRequest.launch(
                                com.daryan.tessera.files.StorageAccess.all(),
                            )
                        },
                    ),
                    padding = padding,
                )
            }
        }
    }
    }

    LauncherDialogs(
        vm, ui, destination, { destination = it },
        apps, tabs, pagerState, filesUi, sessions, status, mode, blocker, store, queue, updates,
        agentApproval, flathubFsync, gpuEnabled, gpuDriver, appearance, linuxThemes, androidLinks,
        backupProgress, phoneStorageApps, storageGranted,
        onStart = startApp,
        onOpenInLinux = startInLinux,
        onInstallMissing = installMissing,
        onOpenLink = openLink,
        onMessage = filesMessage,
    )

}

/**
 * The number of sessions still running. A function of the State rather than a value hoisted to the
 * launcher root: whoever draws the number subscribes, and nobody else does.
 */
@Composable
internal fun runningCount(sessions: androidx.compose.runtime.State<List<com.daryan.tessera.container.RunningSession>>): Int =
    sessions.value.count { it.exitCode == null }
