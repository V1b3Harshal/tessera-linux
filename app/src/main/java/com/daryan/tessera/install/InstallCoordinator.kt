// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.install

import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.LauncherContainer
import com.daryan.tessera.container.AppImages
import com.daryan.tessera.container.ConfigStore
import com.daryan.tessera.container.ContainerBackend
import com.daryan.tessera.container.ContainerPaths
import com.daryan.tessera.container.DirectConfigStore
import com.daryan.tessera.container.Flatpak
import com.daryan.tessera.container.GUI_HELPER_PACKAGES
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.SuConfigStore
import com.daryan.tessera.files.DebInfo
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.files.FileEntry
import com.daryan.tessera.container.FlatpakBundleInfo
import com.daryan.tessera.container.store.QueueAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class InstallCoordinator(
    private val container: LauncherContainer,
    private val paths: ContainerPaths,
    private val files: FileBrowser,
    private val scope: CoroutineScope,
    private val status: StateFlow<HostStatus?>,
    private val mode: StateFlow<BackendMode>,
    private val fsync: () -> Boolean,
    private val bwrap: String,
    private val failed: suspend (String) -> Unit,
    private val message: (String) -> Unit,
    private val refreshApps: suspend (Boolean) -> Unit,
) {
    fun backend(mode: BackendMode = this.mode.value): ContainerBackend? = when (mode) {
        BackendMode.PROOT -> container.proot()
        BackendMode.CHROOT -> status.value?.su?.let { container.chroot(it) }
    }

    fun blocker(status: HostStatus?, mode: BackendMode): String? = when {
        status == null -> "Checking the system"
        mode == BackendMode.PROOT && !status.prootBinary -> "PRoot isn't bundled in this build yet"
        mode == BackendMode.PROOT && !status.prootRootfs -> "No Linux system installed yet"
        mode == BackendMode.CHROOT && status.su == null -> "Root access not found"
        mode == BackendMode.CHROOT && status.chrootRootfs == false -> "No Linux system for chroot mode yet"
        else -> null
    }

    fun configStore(status: HostStatus?, mode: BackendMode): ConfigStore? = when {
        status == null -> null
        mode == BackendMode.PROOT && status.prootRootfs -> DirectConfigStore(paths.prootRootfs)
        mode == BackendMode.CHROOT -> status.su?.let { SuConfigStore(it, paths.chrootRootfs.path) }
        else -> null
    }

    suspend fun checkFlathub(store: ConfigStore?): Boolean =
        store != null && Flatpak.isSetUp(runCatching { store.read(Flatpak.REPO_CONFIG) }.getOrNull())

    fun setupFlathub(backend: ContainerBackend, store: ConfigStore?): Boolean {
        container.queue.enqueue(
            "Flathub", listOf(FLATHUB_SETUP), QueueAction.INSTALL, null, backend,
            script = Flatpak.setupScript(GUI_HELPER_PACKAGES),
        ) {
            checkFlathub(store)
            container.registry.refreshInstalled(store)
        }
        return true
    }

    fun uninstall(app: PermissionManifest): Boolean {
        app.flatpak?.let { ref ->
            val backend = backend() ?: return false
            val store = configStore(status.value, mode.value)
            if (!Flatpak.validId(ref.app)) return false
            container.queue.enqueue(
                app.name, listOf(flatpakJob(ref.app)), QueueAction.REMOVE, app.iconFile, backend,
                script = Flatpak.uninstallScript(ref.app, fsync()),
            ) { container.registry.unregister(app.id, store) }
            return true
        }
        AppImages.dirOf(app)?.let { dir ->
            val backend = backend() ?: return false
            val store = configStore(status.value, mode.value)
            val slug = dir.substringAfterLast('/')
            container.queue.enqueue(
                app.name, listOf(appImageJob(slug)), QueueAction.REMOVE, app.iconFile, backend,
                script = AppImages.removeScript(slug),
            ) { container.registry.unregister(app.id, store) }
            return true
        }
        if (app.packages.isEmpty()) return false
        val backend = backend() ?: return false
        val store = configStore(status.value, mode.value)
        val fromStore = container.registry.isStoreApp(app.id)
        container.queue.enqueue(app.name, app.packages, QueueAction.REMOVE, app.iconFile, backend) {
            if (fromStore) container.registry.unregister(app.id, store) else container.registry.refreshInstalled(store)
            refreshApps(true)
        }
        return true
    }

    suspend fun uninstallSystemApp(app: PermissionManifest): Boolean {
        val su = status.value?.su
        val pkg = (
            when {
                mode.value == BackendMode.CHROOT && su != null -> container.systemApps.packageOfAsRoot(app, su, paths.chrootRootfs.path)
                else -> container.systemApps.packageOf(app, paths.prootRootfs)
            }
        ) ?: return false
        return uninstall(app.copy(packages = listOf(pkg)))
    }

    fun install(app: PermissionManifest): Boolean {
        val backend = backend() ?: return false
        val store = configStore(status.value, mode.value)
        app.flatpak?.let { ref ->
            if (!Flatpak.validId(ref.app) || store == null) return false
            container.queue.enqueue(
                app.name, listOf(flatpakJob(ref.app)), QueueAction.INSTALL, app.iconFile, backend,
                script = Flatpak.installScript(ref.app, fsync(), bwrap), flatpakApp = ref.app,
            ) { container.registry.reresolveFlatpak(app, store) }
            return true
        }
        val helpers = if (app.gui) GUI_HELPER_PACKAGES.filterNot { it in app.packages } else emptyList()
        container.queue.enqueue(app.name, app.packages + helpers, QueueAction.INSTALL, app.iconFile, backend, optional = helpers.toSet()) {
            container.registry.refreshInstalled(store)
        }
        return true
    }

    fun installDeb(entry: FileEntry, info: DebInfo) {
        scope.launch {
            val backend = backend()
            val problem = blocker(status.value, mode.value)
            if (backend == null || problem != null) {
                failed(problem ?: "Linux isn't ready")
                return@launch
            }
            val staged = runCatching { files.stageDeb(entry, info) }.getOrElse {
                failed(it.message ?: "Couldn't get ${entry.name} ready")
                return@launch
            }
            val store = configStore(status.value, mode.value)
            container.queue.enqueue(info.pkg, listOf(staged), QueueAction.INSTALL, null, backend) {
                files.removeStaged(staged)
                container.registry.refreshInstalled(store)
                refreshApps(true)
            }
            message("Installing ${info.pkg}; follow it under Installs")
        }
    }

    fun installFlatpakBundle(entry: FileEntry, info: FlatpakBundleInfo) {
        scope.launch {
            val backend = backend()
            val problem = blocker(status.value, mode.value)
            val store = configStore(status.value, mode.value)
            if (backend == null || problem != null || store == null) {
                failed(problem ?: "Linux isn't ready")
                return@launch
            }
            // Flatpak and its remote come first; the queue runs them before the bundle.
            if (!checkFlathub(store)) setupFlathub(backend, store)
            val staged = runCatching { files.stage(entry, "${info.id}.flatpak") }.getOrElse {
                failed(it.message ?: "Couldn't get ${entry.name} ready")
                return@launch
            }
            container.queue.enqueue(
                info.id.substringAfterLast('.'), listOf(flatpakJob(info.id)), QueueAction.INSTALL, null, backend,
                script = Flatpak.bundleInstallScript(staged, info.id, fsync(), bwrap), flatpakApp = info.id,
            ) {
                val desktop = files.readSmall(Flatpak.desktopFile(info.id))
                val icon = files.firstPng(Flatpak.iconCandidates(info.id))
                if (!container.registry.registerFlatpakBundle(info.id, store, desktop, icon)) {
                    failed("${info.id} was installed, but its files weren't found to add it to the launcher")
                }
            }
            message("Installing ${info.id}; follow it under Installs")
        }
    }

    fun installAppImage(entry: FileEntry, installer: String, reopen: suspend (PermissionManifest) -> Unit) {
        scope.launch {
            val backend = backend()
            val problem = blocker(status.value, mode.value)
            val store = configStore(status.value, mode.value)
            if (backend == null || problem != null || store == null) {
                failed(problem ?: "Linux isn't ready")
                return@launch
            }
            val images = AppImages
            val slug = images.slug(entry.name)
            val title = images.title(entry.name)
            val staged = runCatching { files.stage(entry, "$slug.AppImage") }.getOrElse {
                failed(it.message ?: "Couldn't get ${entry.name} ready")
                return@launch
            }
            container.queue.enqueue(
                title, listOf(appImageJob(slug)), QueueAction.INSTALL, null, backend,
                script = images.installScript(installer, staged, slug),
            ) {
                val app = container.registry.registerAppImage(slug, title, store)
                reopen(app)
            }
            message("Adding $title; follow it under Installs")
        }
    }

    private companion object {
        const val FLATHUB_SETUP = "flathub-setup"
        fun flatpakJob(id: String) = "flathub:$id"
        fun appImageJob(slug: String) = "appimage:$slug"
    }
}
