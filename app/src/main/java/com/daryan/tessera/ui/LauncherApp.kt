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
import com.daryan.tessera.ui.labs.LabsScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.chrisbanes.haze.blur.materials.HazeMaterials
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import com.daryan.tessera.BackendMode
import com.daryan.tessera.LauncherViewModel
import com.daryan.tessera.TerminalActivity
import com.daryan.tessera.container.ConfigFile
import com.daryan.tessera.container.PermissionManifest
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.files.shellQuote
import com.daryan.tessera.Shortcut
import com.daryan.tessera.startingIn
import com.daryan.tessera.store.SystemApps
import kotlinx.coroutines.launch

/** What's waiting on the user: [app] should open [args], and session [sessionId] already runs it. */
private class AlreadyOpen(val app: PermissionManifest, val args: List<String>, val sessionId: String)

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
    val sessions by vm.sessions.sessions.collectAsStateWithLifecycle()
    val install by vm.installState.collectAsStateWithLifecycle()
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
    var updateLater by remember { mutableStateOf(false) }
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
    // Customizing the home screen: dragging icons, its settings, and one app's icon color.
    var editingHome by remember { mutableStateOf(false) }
    var homeSettings by remember { mutableStateOf(false) }
    var iconColorApp by remember { mutableStateOf<PermissionManifest?>(null) }
    var addingWidget by remember { mutableStateOf(false) }

    var destination by rememberSaveable { mutableStateOf(Destination.Apps) }
    var openApp by remember { mutableStateOf<PermissionManifest?>(null) }
    /** Several loopback ports found for one app: ask which web UI to open. */
    var webChoice by remember { mutableStateOf<Pair<PermissionManifest, List<Int>>?>(null) }
    var addingTab by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var removingTab by remember { mutableStateOf<String?>(null) }

    var openConfig by remember { mutableStateOf<ConfigFile?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    var mcpOn by remember { mutableStateOf(com.daryan.tessera.agent.AgentBridge.enabled(context)) }
    /** One switch: on turns on the bridge and lets every tool run without asking. */
    val setMcp: (Boolean) -> Unit = { on ->
        mcpOn = on
        com.daryan.tessera.agent.AgentBridge.setEnabled(context, on)
        val agent = (context.applicationContext as? com.daryan.tessera.LauncherApplication)?.container?.agent
        if (on) {
            vm.setAgentAllowAll(true)
            agent?.start()
        } else {
            agent?.stop()
        }
    }
    var logSession by remember { mutableStateOf<String?>(null) }
    /** The Sessions title bar's Logs, opened on the newest session. */
    var showLogs by remember { mutableStateOf(false) }
    var uninstallApp by remember { mutableStateOf<PermissionManifest?>(null) }
    /** An apt install waiting for the user's yes: it changes the Linux system. */
    var confirmInstall by remember { mutableStateOf<PermissionManifest?>(null) }
    var editingShortcut by remember { mutableStateOf<Shortcut?>(null) }
    /** A tile whose agent isn't installed: offer Setup's install, never a download here. */
    var graphicsApp by remember { mutableStateOf<PermissionManifest?>(null) }
    var execApp by remember { mutableStateOf<PermissionManifest?>(null) }
    var showSettings by remember { mutableStateOf(false) }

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
            openApp = null
            com.daryan.tessera.WebLinks.open(context, url)
        }
        if (tile?.kind == Shortcut.KIND_URL && tile.target.isNotBlank()) {
            openPage(tile.target)
        } else if (tile?.kind == Shortcut.KIND_FOLDER || tile?.kind == Shortcut.KIND_FILE) {
            openApp = null
            val folder = if (tile.kind == Shortcut.KIND_FILE) tile.target.substringBeforeLast('/') else tile.target
            filesUi.goTo = Shortcut.androidFolder(folder)
            destination = Destination.Files
        } else if (Shortcut.isShortcut(app) && app.web != null) {
            // A command that serves a local UI runs in the background; the page is what you came for.
            vm.launchWeb(app) { url -> openPage(url) }
        } else {
            vm.launch(app) { started ->
                openApp = null
                destination = Destination.Sessions
                if (started.terminal != null) TerminalActivity.open(context, started.session.id)
            }
        }
    }
    /** Starts another copy of [app], even when one is already running. */
    val newSessionApp: (PermissionManifest) -> Unit = { app ->
        vm.launch(app, reuse = false) { started ->
            openApp = null
            destination = Destination.Sessions
            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
        }
    }
    /** Opens [app]'s web UI at [port] in the phone's browser. */
    fun openWeb(app: PermissionManifest, port: Int) {
        com.daryan.tessera.WebLinks.open(context, com.daryan.tessera.WebLinks.loopback(app, port))
    }
    // Apps granted shared-storage folders need Android's storage permission first. Launch
    // either way: if it's denied, the folder is simply empty inside the container.
    var pendingLaunch by remember { mutableStateOf<PermissionManifest?>(null) }
    val linuxThemes by vm.linuxThemes.collectAsStateWithLifecycle()
    // Any file: theme archives come as .tar.xz, .tar.gz or .zip, with types phones rarely know.
    val themePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importTheme)
    }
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
        pendingLaunch?.let(launchApp)
        pendingLaunch = null
    }
    val phoneStorageApps by vm.phoneStorageApps.collectAsStateWithLifecycle()
    val storageGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
        PackageManager.PERMISSION_GRANTED
    val phoneStorageRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.sharePhoneStorageWithAll()
    }
    val storagePromptPrefs = remember { context.getSharedPreferences("launcher", Context.MODE_PRIVATE) }
    var showStoragePrompt by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(introSeen, storageGranted, phoneStorageApps) {
        if (introSeen && phoneStorageApps == 0 && !storagePromptPrefs.getBoolean("phone-storage-prompt", false)) {
            showStoragePrompt = true
        }
    }
    fun sharePhoneStorage() {
        storagePromptPrefs.edit().putBoolean("phone-storage-prompt", true).apply()
        showStoragePrompt = false
        if (storageGranted) {
            vm.sharePhoneStorageWithAll()
        } else {
            phoneStorageRequest.launch(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            )
        }
    }
    val startApp: (PermissionManifest) -> Unit = { app ->
        val tile = if (Shortcut.isShortcut(app)) vm.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) } else null
        if (tile != null && tile.kind != Shortcut.KIND_COMMAND) {
            // Tiles that open a page or a folder need no Linux start and no Android permission.
            launchApp(app)
        } else {
        val storage = app.permissions.drives ||
            app.permissions.filesystem.any { it.path.startsWith("/storage") || it.path.startsWith("/sdcard") }
        fun has(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        // Android's own permissions the app's need, asked together: storage for shared folders,
        // the microphone for apps that may record.
        val wanted = buildList {
            if (storage && !has(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (app.permissions.microphone && app.permissions.audio && !has(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
        }
        if (wanted.isNotEmpty()) {
            pendingLaunch = app
            storageRequest.launch(wanted.toTypedArray())
        } else {
            launchApp(app)
        }
        }
    }

    // A tile that opens a page or a folder needs no options sheet: it just opens.
    val openTile: (PermissionManifest) -> Unit = { app ->
        val tile = if (Shortcut.isShortcut(app)) vm.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) } else null
        if (tile != null && tile.kind != Shortcut.KIND_COMMAND) startApp(app) else openApp = app
    }

    // A terminal app waiting for the folder to start in; the Files tab chooses it, with the
    // folder actions it already has (new folder, rename, bookmarks).
    var pickingFor by remember { mutableStateOf<PermissionManifest?>(null) }
    // Leaving the Files tab gives up a folder choice made for a launch.
    LaunchedEffect(destination) { if (destination != Destination.Files) pickingFor = null }


    // An X11 window's Permissions tile asks for an app's sheet.
    val requestedApp by vm.showAppRequests.collectAsStateWithLifecycle()
    LaunchedEffect(requestedApp, apps) {
        val id = requestedApp ?: return@LaunchedEffect
        apps.firstOrNull { it.id == id }?.let { openApp = it; destination = Destination.Apps }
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
    // which outlive a switch to PRoot mode).
    val monitorSu = if (mode != BackendMode.PROOT || vm.rootGranted) status?.su else null
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val processes by androidx.compose.runtime.produceState<List<com.daryan.tessera.container.GuestProcess>?>(null, destination, monitorSu, lifecycle) {
        value = null
        if (destination != Destination.Sessions) return@produceState
        // Only while it's on screen: a launcher left in the background kept sampling, as root.
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            com.daryan.tessera.container.ProcessMonitor(monitorSu).watch().collect { value = it }
        }
    }
    val messageScope = rememberCoroutineScope()
    val filesMessage: (String) -> Unit = { m -> messageScope.launch { snackbar.showSnackbar(m) } }
    val terminalHere: (String) -> Unit = { dir ->
        vm.terminalIn(dir, vm.files.root) { started ->
            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
        }
    }
    // A folder from the Files tab, waiting for the app to run in it.
    var folderOpenFor by remember { mutableStateOf<String?>(null) }
    folderOpenFor?.let { folder ->
        // Android's storage is the same folder as /home/user/Phone inside, and mounting it follows.
        val guest = Shortcut.guestFolder(folder) ?: folder
        val terminals = apps.filter { !it.gui }
        AlertDialog(
            onDismissRequest = { folderOpenFor = null },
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
                                    folderOpenFor = null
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
            confirmButton = { TextButton(onClick = { folderOpenFor = null }) { Text("Cancel") } },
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
        if (com.daryan.tessera.DisplayViewer.open(context, vnc, "Tessera :$display")) return
        com.daryan.tessera.DisplayViewer.install(context)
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
                is UiRequests.Request.Settings -> showSettings = request.open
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
    val installMissing: (PermissionManifest, com.daryan.tessera.store.Missing) -> Unit = { app, missing ->
        val ok = vm.installMissing(app, missing)
        scope.launch { snackbar.showSnackbar(if (ok) "Looking for ${missing.label}; follow it under Installs" else blocker ?: "Linux isn't ready yet") }
    }
    val running = sessions.count { it.exitCode == null }
    // Linux screens are theirs to open in AVNC; sample them only while Sessions is visible and
    // the app is in front, so a launcher left in the background does no wakeups or probes.
    val displays by androidx.compose.runtime.produceState<List<com.daryan.tessera.container.DisplayServer.State>>(
        emptyList(), destination, displayWork.starting, displayWork.stopping, lifecycle,
    ) {
        if (destination != Destination.Sessions) return@produceState
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                value = vm.displays()
                kotlinx.coroutines.delay(2_000)
            }
        }
    }
    val viewerInstalled by androidx.compose.runtime.produceState<Boolean?>(null, destination, lifecycle) {
        if (destination != Destination.Sessions) return@produceState
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            value = com.daryan.tessera.DisplayViewer.installed(context)
        }
    }
    val config = LocalConfiguration.current
    val shortScreen = config.screenHeightDp < 480

    val store = vm.configStore(status, mode)
    // "Install from a file": to the Files tab's Downloads, where tapping a .deb, a .flatpak or
    // an AppImage offers to install it.
    val installFromFile: () -> Unit = {
        showQueue = false
        showSettings = false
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
                    running = running,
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
                    settings = closing { showSettings = true },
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
                        onOpenWith = { folderOpenFor = it },
                        realRoot = mode != BackendMode.PROOT,
                        onAddToApps = { entry ->
                            editingShortcut = Shortcut(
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
                        QueueStrip(queue, onOpenQueue = { showQueue = true })
                    }
                }
                return@topBar
            }
            Column(Modifier.frosted(lowPower, hazeState, glass, MaterialTheme.colorScheme.surface)) {
                val title = @Composable { Text(destination.title) }
                val subtitle = @Composable {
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
                            IconButton(onClick = { openApp = desktop }) { Icon(LauncherIcons.Desktop, desktop.name) }
                        }
                        Box {
                            IconButton(onClick = { addMenu = true }) { Icon(Icons.Rounded.Add, "Add to home") }
                            DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("New shortcut") },
                                    leadingIcon = { Icon(Icons.Rounded.Add, null) },
                                    onClick = { addMenu = false; editingShortcut = Shortcut(id = "", name = "", command = "") },
                                )
                                DropdownMenuItem(
                                    text = { Text("New group tab") },
                                    leadingIcon = { Icon(Icons.Rounded.Add, null) },
                                    onClick = { addMenu = false; addingTab = true },
                                )
                            }
                        }
                    }
                    // What sessions printed, moved off their cards.
                    if (destination == Destination.Sessions) {
                        IconButton(onClick = { showLogs = true }) { Icon(LauncherIcons.Terminal, "Logs") }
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
                    QueueStrip(queue, onOpenQueue = { showQueue = true })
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
                        onAdd = { addingTab = true },
                        onRemove = { removingTab = it },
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
                    if (d == Destination.Sessions && running > 0) Badge { Text("$running") }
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
                Destination.Apps -> AppsPager(
                    tabs, pagerState, padding,
                    onOpen = openTile,
                    pinned = pinned,
                    onTogglePin = { vm.tabStore.togglePinned(it.id) },
                    onEditShortcut = { app ->
                        vm.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) }?.let {
                            // The tile's effective identity may come from a permission override.
                            editingShortcut = it.copy(root = app.permissions.root)
                        }
                    },
                    onNewShortcut = { editingShortcut = Shortcut(id = "", name = "", command = "") },
                    onUninstall = { app ->
                        val shortcut = vm.shortcuts.value.firstOrNull { Shortcut.isShortcut(app) && it.id == Shortcut.idOf(app) }
                        if (shortcut != null) {
                            // Just the icon: the packages it needed may serve other things.
                            vm.deleteShortcut(app)
                            scope.launch {
                                val undo = snackbar.showSnackbar("Deleted ${app.name}", actionLabel = "Undo", duration = SnackbarDuration.Short)
                                if (undo == SnackbarResult.ActionPerformed) vm.saveShortcut(shortcut)
                            }
                        // Flathub apps have no Debian packages, and were turned away here as part of the system.
                        } else if (app.packages.isEmpty() && app.flatpak == null && !SystemApps.isSystemApp(app) &&
                            !com.daryan.tessera.container.AppImages.isAppImage(app)
                        ) {
                            scope.launch { snackbar.showSnackbar("${app.name} is part of the Linux system and can't be uninstalled") }
                        } else {
                            uninstallApp = app
                        }
                    },
                    onEditExec = { execApp = it },
                    // Every windowed app has something there: compositing at the least.
                    graphics = true,
                    onGraphics = { graphicsApp = it },
                    layout = homeLayout,
                    editing = editingHome,
                    onEditing = { editingHome = it },
                    onReorder = vm.homeLayout::setOrder,
                    onHomeSettings = { homeSettings = true },
                    onIconColor = { iconColorApp = it },
                    onHide = { app ->
                        vm.homeLayout.setHidden(app.id, true)
                        scope.launch {
                            val undo = snackbar.showSnackbar("${app.name} is hidden", actionLabel = "Undo", duration = SnackbarDuration.Short)
                            if (undo == SnackbarResult.ActionPerformed) vm.homeLayout.setHidden(app.id, false)
                        }
                    },
                    onWidgets = { addingWidget = true },
                    widget = { widget, modifier ->
                        HomeWidgetCard(
                            widget = widget,
                            running = sessions,
                            target = widget.target?.let { t -> apps.firstOrNull { it.id == t.appId } },
                            editing = editingHome,
                            onStart = startApp,
                            onShowSession = { s ->
                                if (s.terminal != null) TerminalActivity.open(context, s.session.id) else vm.sessions.showWindow(s.session.id)
                            },
                            onResize = { vm.homeLayout.setWidgetWide(widget.id, !widget.wide) },
                            onRemove = { vm.homeLayout.removeWidget(widget.id) },
                            modifier = modifier,
                        )
                    },
                )
                Destination.Files -> FilesScreen(
                    vm.files, filesUi, padding,
                    onMessage = filesMessage,
                    onOpenWith = { folderOpenFor = it },
                    pickFor = pickingFor?.name,
                    onPickFolder = { dir ->
                        val app = pickingFor
                        if (app != null && dir != FileBrowser.PLACES) {
                            pickingFor = null
                            // Android's storage is /home/user/Phone inside; mounting it follows.
                            val guest = Shortcut.guestFolder(dir) ?: dir
                            scope.launch {
                                // A folder Files made as root belongs to root; a non-root app can't write there.
                                if (!app.permissions.root) vm.files.handOver(guest)
                                startApp(app.startingIn(guest))
                            }
                        }
                    },
                    onCancelPick = { pickingFor = null },
                )
                Destination.Sessions -> SessionsScreen(
                    sessions,
                    padding,
                    onOpen = { id ->
                        // Terminal apps open in-app; GUI apps live in their own X11 window.
                        val s = sessions.firstOrNull { it.session.id == id }
                        when {
                            s?.terminal != null -> TerminalActivity.open(context, id)
                            s?.running == true -> vm.sessions.showWindow(id)
                            // A GUI app that stopped: show what it printed.
                            else -> logSession = id
                        }
                    },
                    onStop = vm.sessions::stop,
                    onDismiss = vm.sessions::dismiss,
                    processes = processes,
                    onCloseAll = vm.sessions::stopAll,
                    onEndProcess = { p -> scope.launch { com.daryan.tessera.container.ProcessMonitor.end(p.pid, p.uid, monitorSu) } },
                    missingFor = vm::missingFor,
                    onInstallMissing = installMissing,
                    displays = displays,
                    onOpenDisplay = { state -> openScreen(state.vnc, state.display) },
                    onStopDisplay = vm::stopDisplay,
                    onNewDisplay = { vm.startDisplay { started -> openScreen(started.vnc, started.display) } },
                    displayStarting = displayWork.starting,
                    displayStopping = displayWork.stopping,
                    viewerInstalled = viewerInstalled,
                    onInstallViewer = {
                        if (!com.daryan.tessera.DisplayViewer.install(context)) {
                            scope.launch { snackbar.showSnackbar("No store answered; search for AVNC in your app store") }
                        }
                    },
                )
                Destination.Labs -> LabsScreen(
                    padding = padding,
                    privilege = privilege,
                    onGrantShizuku = vm::allowShizuku,
                    onOpenSetup = { destination = Destination.Setup },
                )
                Destination.Setup -> SetupScreen(
                    status = status,
                    mode = mode,
                    install = install,
                    padding = padding,
                    onMode = vm::setMode,
                    onRefresh = vm::refresh,
                    onInstall = { vm.install() },
                    onCancelInstall = vm::cancelInstall,
                    onLiftPhantomLimit = vm::liftPhantomLimit,
                    removingLinux = removingLinux,
                    onRemoveLinux = vm::removeChrootLinux,
                    onOpenLinuxUpdater = {
                        vm.openLinuxUpdater { started ->
                            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
                        }
                    },
                    linuxTools = linuxTools,
                    onRefreshLinuxTools = vm::refreshLinuxTools,
                    onInstallLinuxTool = vm::installLinuxTool,
                    diagnosticsEnabled = diagnosticsEnabled,
                    onDiagnostics = vm::setDiagnosticsEnabled,
                    onCopyDiagnostics = {
                        scope.launch {
                            val report = vm.diagnosticsReport()
                            context.getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(android.content.ClipData.newPlainText("Tessera diagnostics", report))
                            snackbar.showSnackbar("Diagnostics copied, ready to paste")
                        }
                    },
                    onShowIntro = { vm.setIntroSeen(false) },
                    phoneStorageApps = phoneStorageApps,
                    storagePermission = storageGranted,
                    onSharePhoneStorage = { vm.sharePhoneStorageWithAll() },
                    onRequestStoragePermission = {
                        phoneStorageRequest.launch(
                            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                        )
                    },
                    readiness = readiness,
                    diagnosticsStatus = diagnosticsStatus,
                    onRefreshDiagnostics = { scope.launch { vm.refreshDiagnostics() } },
                    backup = backupProgress,
                    onBackup = {
                        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date())
                        backupSaver.launch("tessera-linux-${mode.short.lowercase()}-$day.tar.gz")
                    },
                    onRestore = restoreChosen,
                    onPickFile = { backupPicker.launch(arrayOf("*/*")) },
                    mcp = mcpOn,
                    onMcp = setMcp,
                    privilege = privilege,
                    onAllowShizuku = vm::allowShizuku,
                )
            }
        }
    }
    }

    AnimatedVisibility(
        visible = showSettings,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        SettingsScreen(
            filesUnavailable = when {
                store != null -> null
                mode == BackendMode.CHROOT -> "Root access is needed to edit the chroot container"
                else -> "Install Linux in Setup to edit its files"
            },
            onOpenFile = { openConfig = it },
            flathubFsync = flathubFsync,
            onFlathubFsync = vm::setFlathubFsync,
            activeInstalls = queue.count { it.active },
            onOpenQueue = { showQueue = true },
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
            runningSessions = running,
            onStopAll = vm.sessions::stopAll,
            androidLinks = androidLinks,
            onAndroidLinks = vm::setAndroidLinks,
            updates = updates,
            currentVersion = vm.updates.current,
            onUpdateChecks = vm.updates::setEnabled,
            onCheckUpdates = { vm.updates.check(force = true) },
            onOpenUpdate = { updates.available?.let { openLink(it.url) } },
            onClose = { showSettings = false },
        )
    } }

    agentApproval?.let { request ->
        AgentApprovalDialog(request = request, onAnswer = vm::answerAgentApproval)
    }

    updates.available?.takeIf { updates.announce && !updateLater }?.let { release ->
        UpdateDialog(
            release = release,
            current = vm.updates.current,
            onGet = { updateLater = true; openLink(release.url) },
            onLater = { updateLater = true },
            onSkip = { vm.updates.skip(release.version) },
        )
    }

    graphicsApp?.let { app ->
        // Read again whenever a switch changes (gpuApps), so the dialog follows them.
        val gpu = remember(app.id, gpuApps, gpuEnabled, mode) { vm.gpuFor(app) }
        val fixes = remember(app.id, gpuApps) { vm.gpuFixesFor(app) }
        val unthemed by vm.unthemed.collectAsStateWithLifecycle()
        val themed = (app.id !in unthemed).takeIf { appearance.enabled }
        val compositing = remember(app.id, gpuApps) { vm.compositingFor(app) }
        if (gpu == null && themed == null && compositing == null) graphicsApp = null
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
            onDismiss = { graphicsApp = null },
        )
    }

    execApp?.let { app ->
        ExecDialog(
            appName = app.name,
            // From the apps list, so it is already the user's command where they changed it.
            exec = app.exec,
            default = vm.defaultExec(app.id) ?: app.exec,
            onSave = { vm.setExec(app, it) },
            onReset = { vm.resetExec(app.id) },
            onDismiss = { execApp = null },
        )
    }

    confirmInstall?.let { app ->
        AlertDialog(
            onDismissRequest = { confirmInstall = null },
            title = { Text("Install ${app.name}?") },
            text = {
                Text(
                    "This runs apt inside Linux and changes your Linux system: " +
                        app.packages.joinToString() + ". It downloads from the internet, and you can follow it under Installs.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmInstall = null
                    if (vm.install(app)) {
                        openApp = null
                        scope.launch { snackbar.showSnackbar("${app.name} added to installs") }
                    }
                }) { Text("Install") }
            },
            dismissButton = { TextButton(onClick = { confirmInstall = null }) { Text("Cancel") } },
        )
    }

    editingShortcut?.let { s ->
        ShortcutDialog(
            s,
            browser = vm.files,
            onDismiss = { editingShortcut = null },
            onSave = { vm.saveShortcut(it); editingShortcut = null },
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
            confirmButton = { TextButton(onClick = { installMissing(prompt.app, prompt.missing) }) { Text("Find and install") } },
            dismissButton = {
                TextButton(onClick = { vm.dismissMissingPrompt(); logSession = prompt.sessionId }) { Text("Show log") }
            },
        )
    }

    uninstallApp?.let { app ->
        AlertDialog(
            onDismissRequest = { uninstallApp = null },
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
                            snackbar.showSnackbar(if (queued) "Removing ${app.name}" else "Couldn't tell which package ${app.name} came from")
                        }
                        uninstallApp = null
                        return@TextButton
                    } else vm.uninstall(app)
                    uninstallApp = null
                    scope.launch { snackbar.showSnackbar(if (ok) "Removing ${app.name}" else "Install Linux first") }
                }) { Text("Uninstall") }
            },
            dismissButton = { TextButton(onClick = { uninstallApp = null }) { Text("Cancel") } },
        )
    }

    if (showLogs || logSession != null) {
        SessionLogSheet(sessions, initial = logSession, onDismiss = { logSession = null; showLogs = false })
    }

    AnimatedVisibility(
        visible = showQueue,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        InstallsScreen(
            jobs = queue,
            onCancel = vm::cancelJob,
            onRetry = vm::retryJob,
            onClearFinished = vm::clearFinishedJobs,
            onInstallFile = installFromFile,
            onClose = { showQueue = false },
        )
    } }

    // Config editor slides up over the launcher, like a full-screen sheet.
    val editing = openConfig
    AnimatedVisibility(
        visible = editing != null && store != null,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
    ) { PageShown {
        val shown = remember { mutableStateOf(editing) }
        if (editing != null) shown.value = editing
        val file = shown.value
        if (file != null && store != null) {
            ConfigEditor(file, store, engine = mode.label, onClose = { openConfig = null })
        }
    } }

    FilesDialogs(vm.files, filesUi, onMessage = filesMessage)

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

    webChoice?.let { (app, ports) ->
        AlertDialog(
            onDismissRequest = { webChoice = null },
            title = { Text("${app.name} web UI") },
            text = {
                Column {
                    Text("More than one loopback port is listening. Pick the web UI:")
                    ports.forEach { port ->
                        TextButton(onClick = { webChoice = null; openWeb(app, port) }) {
                            Text("http://127.0.0.1:$port")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { webChoice = null }) { Text("Cancel") } },
        )
    }

    // Arranging ends with the Back button, or on leaving the home screen.
    androidx.activity.compose.BackHandler(enabled = editingHome) { editingHome = false }
    LaunchedEffect(destination) { if (destination != Destination.Apps) editingHome = false }
    if (homeSettings) {
        HomeSettingsSheet(
            layout = homeLayout,
            store = vm.homeLayout,
            apps = apps,
            onEditLayout = { editingHome = true },
            onWidgets = { addingWidget = true },
            onDismiss = { homeSettings = false },
        )
    }
    if (addingWidget) {
        // To the tab that's showing, which is where the sheet was opened from.
        val tabTitle = tabs.getOrNull(pagerState.currentPage)?.title ?: tabs.first().title
        WidgetsSheet(
            tab = tabTitle,
            targets = vm::widgetTargets,
            onAddHere = { kind, target -> vm.homeLayout.addWidget(kind, tabTitle, target) },
            onDismiss = { addingWidget = false },
        )
    }
    iconColorApp?.let { app -> key(app.id) {
        IconColorSheet(
            app = app,
            current = homeLayout.iconColors[app.id],
            onPick = { vm.homeLayout.setIconColor(app.id, it) },
            onDismiss = { iconColorApp = null },
        )
    } }

    // Opening something in an app: one that's already open is asked about first, as a second copy
    // may refuse to start (Firefox's profile is taken) and only the user can say to close the first.
    var alreadyOpen by remember { mutableStateOf<AlreadyOpen?>(null) }
    val startWith: (PermissionManifest, List<String>) -> Unit = { app, args ->
        vm.openInLinux(app, args) { started ->
            if (started.terminal != null) TerminalActivity.open(context, started.session.id)
        }
    }
    val openWith: (PermissionManifest, List<String>) -> Unit = { app, args ->
        val running = vm.runningCopy(app)
        if (running != null) alreadyOpen = AlreadyOpen(app, args, running.session.id) else startWith(app, args)
    }
    alreadyOpen?.let { open ->
        AlertDialog(
            onDismissRequest = { alreadyOpen = null },
            title = { Text("${open.app.name} is already open") },
            text = { Text("Close it and open this instead? Unsaved work in it will be lost. Some apps can run a second copy, but others, like Firefox, can't.") },
            confirmButton = {
                TextButton(onClick = {
                    alreadyOpen = null
                    vm.sessions.restart(open.sessionId, null) { startWith(open.app, open.args) }
                }) { Text("Close it and open this") }
            },
            dismissButton = {
                TextButton(onClick = { alreadyOpen = null }) { Text("Cancel") }
                TextButton(onClick = {
                    alreadyOpen = null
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
            onMessage = filesMessage,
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
    apps.firstOrNull { it.id == openApp?.id }?.let { app -> key(app.id) {
        val live = sessions.firstOrNull { it.app.id == app.id && it.running }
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
                    openApp = null
                    if (it.terminal != null) TerminalActivity.open(context, it.session.id)
                    else vm.sessions.showWindow(it.session.id)
                }
            },
            onNewSession = { newSessionApp(app) },
            onOpenWeb = { ports ->
                val only = ports.singleOrNull()
                if (only != null) openWeb(app, only) else webChoice = app to ports
            },
            // One desktop at a time: opening it again goes back to the one running.
            onLaunch = {
                val runningDesktop = if (app.desktop) sessions.firstOrNull { it.app.id == app.id && it.running } else null
                if (runningDesktop != null) {
                    openApp = null
                    vm.sessions.showWindow(runningDesktop.session.id)
                } else startApp(app)
            },
            onLaunchIn = if (!app.gui &&
                vm.shortcuts.value.firstOrNull { Shortcut.isShortcut(app) && it.id == Shortcut.idOf(app) }
                    ?.kind.let { it == null || it == Shortcut.KIND_COMMAND }
            ) ({
                pickingFor = app
                openApp = null
                destination = Destination.Files
            }) else null,
            onInstall = { confirmInstall = app },
            // Only if it's still this app's sheet that's open.
            onDismiss = { if (openApp?.id == app.id) openApp = null },
            permissionsChanged = app.id in permissionOverrides,
            onPermissions = { vm.setPermissions(app, it) },
            onResetPermissions = { vm.resetPermissions(app.id) },
            gpu = remember(app.id, gpuApps, gpuEnabled, mode) { vm.gpuFor(app) },
            onGpu = { vm.setGpuFor(app, it) },
            extras = if (app.desktop) ({ DesktopSheetNotes(running = sessions.any { it.app.id == app.id && it.running }) }) else null,
        )
    } }

    if (addingTab) {
        var name by remember { mutableStateOf("") }
        var query by remember { mutableStateOf("") }
        var picked by remember { mutableStateOf(setOf<String>()) }
        AlertDialog(
            onDismissRequest = { addingTab = false },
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
                    addingTab = false
                    scope.launch { pagerState.animateScrollToPage(tabs.size) }
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { addingTab = false }) { Text("Cancel") } },
        )
    }

    removingTab?.let { tab ->
        AlertDialog(
            onDismissRequest = { removingTab = null },
            title = { Text("Remove “$tab”?") },
            text = { Text("The apps stay installed; only the tab goes away.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.tabStore.remove(tab)
                    removingTab = null
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { removingTab = null }) { Text("Cancel") } },
        )
    }
}
