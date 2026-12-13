// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.platform.LocalContext
import com.daryan.tessera.HomeLayout
import com.daryan.tessera.LauncherTab
import com.daryan.tessera.LauncherViewModel
import com.daryan.tessera.TerminalActivity
import com.daryan.tessera.container.AppImages
import com.daryan.tessera.container.DisplayServer
import com.daryan.tessera.container.GuestProcess
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.RunningSession
import com.daryan.tessera.container.store.Missing
import com.daryan.tessera.container.store.SystemApps
import com.daryan.tessera.core.DisplayViewer
import com.daryan.tessera.core.Shortcut

/** The Apps tab: the pager of tabs, its tiles and widgets. */
@Composable
internal fun AppsDestination(
    vm: LauncherViewModel,
    ui: LauncherUi,
    tabs: List<LauncherTab>,
    pagerState: PagerState,
    padding: PaddingValues,
    apps: List<PermissionManifest>,
    sessions: State<List<RunningSession>>,
    pinned: List<String>,
    homeLayout: HomeLayout,
    onOpen: (PermissionManifest) -> Unit,
    onStart: (PermissionManifest) -> Unit,
    onMessage: (String) -> Unit,
    onUndo: (String, () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    AppsPager(
        tabs, pagerState, padding,
        onOpen = onOpen,
        pinned = pinned,
        onTogglePin = { vm.tabStore.togglePinned(it.id) },
        onEditShortcut = { app ->
            vm.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) }?.let {
                // The tile's effective identity may come from a permission override.
                ui.editingShortcut = it.copy(root = app.permissions.root)
            }
        },
        onNewShortcut = { ui.editingShortcut = Shortcut(id = "", name = "", command = "") },
        onUninstall = { app ->
            val shortcut = vm.shortcuts.value.firstOrNull { Shortcut.isShortcut(app) && it.id == Shortcut.idOf(app) }
            if (shortcut != null) {
                // Just the icon: the packages it needed may serve other things.
                vm.deleteShortcut(app)
                onUndo("Deleted ${app.name}") { vm.saveShortcut(shortcut) }
            // Flathub apps have no Debian packages, and were turned away here as part of the system.
            } else if (app.packages.isEmpty() && app.flatpak == null && !SystemApps.isSystemApp(app) &&
                !AppImages.isAppImage(app)
            ) {
                onMessage("${app.name} is part of the Linux system and can't be uninstalled")
            } else {
                ui.uninstallApp = app
            }
        },
        onEditExec = { ui.execApp = it },
        // Every windowed app has something there: compositing at the least.
        graphics = true,
        onGraphics = { ui.graphicsApp = it },
        layout = homeLayout,
        editing = ui.editingHome,
        onEditing = { ui.editingHome = it },
        onReorder = vm.homeLayout::setOrder,
        onHomeSettings = { ui.homeSettings = true },
        onIconColor = { ui.iconColorApp = it },
        onHide = { app ->
            vm.homeLayout.setHidden(app.id, true)
            onUndo("${app.name} is hidden") { vm.homeLayout.setHidden(app.id, false) }
        },
        onWidgets = { ui.addingWidget = true },
        widget = { widget, modifier ->
            HomeWidgetCard(
                widget = widget,
                running = sessions,
                target = widget.target?.let { t -> apps.firstOrNull { it.id == t.appId } },
                editing = ui.editingHome,
                onStart = onStart,
                onShowSession = { s ->
                    if (s.terminal != null) TerminalActivity.open(context, s.session.id) else vm.sessions.showWindow(s.session.id)
                },
                onResize = { vm.homeLayout.setWidgetWide(widget.id, !widget.wide) },
                onRemove = { vm.homeLayout.removeWidget(widget.id) },
                modifier = modifier,
            )
        },
    )
}

/** The Files tab, and the folder choice it makes for an app waiting to start in one. */
@Composable
internal fun FilesDestination(
    vm: LauncherViewModel,
    ui: LauncherUi,
    filesUi: FilesUi,
    padding: PaddingValues,
    onMessage: (String) -> Unit,
    onPickFolder: (String) -> Unit,
) {
    FilesScreen(
        vm.files, filesUi, padding,
        onMessage = onMessage,
        onOpenWith = { ui.folderOpenFor = it },
        pickFor = ui.pickingFor?.name,
        onPickFolder = onPickFolder,
        onCancelPick = { ui.pickingFor = null },
    )
}

/** The Sessions tab: what runs, what it printed, and the Linux screens on offer. */
@Composable
internal fun SessionsDestination(
    vm: LauncherViewModel,
    ui: LauncherUi,
    sessions: State<List<RunningSession>>,
    padding: PaddingValues,
    processes: List<GuestProcess>?,
    onEndProcess: (GuestProcess) -> Unit,
    displays: List<DisplayServer.State>,
    displayWork: LauncherViewModel.DisplayWork,
    viewerInstalled: Boolean?,
    installMissing: (PermissionManifest, Missing) -> Unit,
    onOpenScreen: (vnc: Int, display: Int) -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    SessionsScreen(
        sessions,
        padding,
        onOpen = { id ->
            // Terminal apps open in-app; GUI apps live in their own X11 window.
            val s = sessions.value.firstOrNull { it.session.id == id }
            when {
                s?.terminal != null -> TerminalActivity.open(context, id)
                s?.running == true -> vm.sessions.showWindow(id)
                // A GUI app that stopped: show what it printed.
                else -> ui.logSession = id
            }
        },
        onStop = vm.sessions::stop,
        onDismiss = vm.sessions::dismiss,
        processes = processes,
        onCloseAll = vm.sessions::stopAll,
        onEndProcess = onEndProcess,
        missingFor = vm::missingFor,
        onInstallMissing = installMissing,
        displays = displays,
        onOpenDisplay = { state -> onOpenScreen(state.vnc, state.display) },
        onStopDisplay = vm::stopDisplay,
        onNewDisplay = { vm.startDisplay { started -> onOpenScreen(started.vnc, started.display) } },
        displayStarting = displayWork.starting,
        displayStopping = displayWork.stopping,
        viewerInstalled = viewerInstalled,
        onInstallViewer = {
            if (!DisplayViewer.install(context)) {
                onMessage("No store answered; search for AVNC in your app store")
            }
        },
    )
}
