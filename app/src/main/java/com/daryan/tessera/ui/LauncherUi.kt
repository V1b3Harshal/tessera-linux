// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.container.ConfigFile
import com.daryan.tessera.core.PermissionManifest

/** What's waiting on the user: [app] should open [args], and session [sessionId] already runs it. */
internal class AlreadyOpen(val app: PermissionManifest, val args: List<String>, val sessionId: String)

/**
 * Everything the launcher holds between taps: which sheet, dialog or editor is up, and the choices
 * halfway through a launch. Kept out of [LauncherApp] so the destinations and dialogs can share it
 * without threading a setter through every signature.
 */
internal class LauncherUi {
    /** The app whose sheet is open. */
    var openApp: PermissionManifest? by mutableStateOf(null)

    /** Several loopback ports found for one app: ask which web UI to open. */
    var webChoice: Pair<PermissionManifest, List<Int>>? by mutableStateOf(null)

    /** The new-tab dialog, and the top bar's add menu. */
    var addingTab: Boolean by mutableStateOf(false)
    var addMenu: Boolean by mutableStateOf(false)
    var removingTab: String? by mutableStateOf(null)

    /** A system file in the config editor, and the install queue as a full page. */
    var openConfig: ConfigFile? by mutableStateOf(null)
    var showQueue: Boolean by mutableStateOf(false)

    /** The Sessions tab's Logs, opened on the newest session or on [logSession]. */
    var showLogs: Boolean by mutableStateOf(false)
    var logSession: String? by mutableStateOf(null)

    /** Dialogs that stand between an app and its place on disk. */
    var uninstallApp: PermissionManifest? by mutableStateOf(null)
    var confirmInstall: PermissionManifest? by mutableStateOf(null)
    var editingShortcut: Shortcut? by mutableStateOf(null)

    /** An app's graphics fixes and its command. */
    var graphicsApp: PermissionManifest? by mutableStateOf(null)
    var execApp: PermissionManifest? by mutableStateOf(null)

    var showSettings: Boolean by mutableStateOf(false)

    /** Settings, Health check: the doctor's answers with a Repair button. */
    var showDoctor: Boolean by mutableStateOf(false)

    /** Settings, Agent permissions: Allow, Ask or Deny for each destructive tool, or all at once. */
    var showAgentPermissions: Boolean by mutableStateOf(false)

    /** Settings, Assistants & voice: the human face of the shared assistant store. */
    var showAssistantSettings: Boolean by mutableStateOf(false)

    /** Customizing the home screen: dragging icons, its settings, and one app's icon color. */
    var editingHome: Boolean by mutableStateOf(false)
    var homeSettings: Boolean by mutableStateOf(false)
    var iconColorApp: PermissionManifest? by mutableStateOf(null)
    var addingWidget: Boolean by mutableStateOf(false)

    /** An app waiting for Android's storage permission before it starts. */
    var pendingLaunch: PermissionManifest? by mutableStateOf(null)

    /** A terminal app waiting for the folder to start in; the Files tab chooses it. */
    var pickingFor: PermissionManifest? by mutableStateOf(null)

    /** A folder from the Files tab, waiting for the app to run in it. */
    var folderOpenFor: String? by mutableStateOf(null)

    /** The update notice, put off until the launcher is opened again. */
    var updateLater: Boolean by mutableStateOf(false)

    /** The updater's restart, put off until the launcher is opened again. */
    var restartLater: Boolean by mutableStateOf(false)

    /** Opening a file in an app already running that app. */
    var alreadyOpen: AlreadyOpen? by mutableStateOf(null)
}
