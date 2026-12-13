// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context
import com.daryan.tessera.container.store.InstallQueue
import com.daryan.tessera.container.store.StoreRegistry
import com.daryan.tessera.container.store.SystemApps
import com.daryan.tessera.core.PermissionManifest

/**
 * What the container graph offers the rest of the app: the session graph, the stores the
 * launcher and the agent share, and the two things only the app can do (its own activity, its
 * own visibility). `LauncherContainer` implements it, so the agent side never has to know the
 * launcher, and Android-started components can do without a constructor.
 */
interface ContainerHost {
    val paths: ContainerPaths
    val diagnostics: Diagnostics
    val appearance: AppearanceSettings
    val sessions: SessionManager
    val registry: StoreRegistry
    val installer: RootfsInstaller
    val queue: InstallQueue
    /** Apps that ship with the launcher. */
    val bundledApps: List<PermissionManifest>
    val shortcuts: ShortcutStore
    val tabStore: TabStore
    val systemApps: SystemApps
    val permissions: PermissionOverrides
    val exec: ExecOverrides

    /** Tessera is on screen: the approval prompt is drawn inside it when so, as a notification otherwise. */
    val visible: Boolean

    fun proot(): ContainerBackend
    fun chroot(su: String): ContainerBackend

    /**
     * Shows a waiting approval in the app's own activity, with a notification in case Android
     * refuses the background start; [title] names what is being asked about.
     */
    fun openApprovals(context: Context, title: String)

    /** Nothing is waiting any more: drop that notification. */
    fun closeApprovals(context: Context)
}

/**
 * The process's one graph. Android builds services and receivers by class name, so they can't
 * take it in a constructor; the app sets this when it starts. Null means the app never got that
 * far, and a component with nothing to do exits.
 */
object ContainerGraph {
    @Volatile
    var host: ContainerHost? = null
}
