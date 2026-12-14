// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.content.Context
import com.daryan.tessera.container.ChrootBackend
import com.daryan.tessera.container.ConfigStore
import com.daryan.tessera.container.ContainerBackend
import com.daryan.tessera.container.ContainerPaths
import com.daryan.tessera.core.FsGrant
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.PhoneAdb
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.container.ProotBackend
import com.daryan.tessera.container.RunningSession
import com.daryan.tessera.container.SessionManager
import com.daryan.tessera.container.UsbBridge
import com.daryan.tessera.container.WebPorts
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.files.GuestFiles
import com.daryan.tessera.container.store.QueueAction
import com.daryan.tessera.container.store.StoreRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Starting an app: which engine it runs on, what it may reach while it runs, and what a second
 * tap does.
 *
 * Each launch is a small policy on top of [SessionManager.launch]: reuse the session that is
 * already running, add the drives and USB devices plugged in right now, turn on adb when the app
 * asked for it, and say what went wrong when any of that fails. Keeping it out of the view model
 * makes the policy readable in one place; the wiring comes in as lambdas, so it makes no choice
 * of its own about what is installed.
 */
internal class Launcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sessions: SessionManager,
    private val paths: ContainerPaths,
    private val homeLayout: HomeLayoutStore,
    private val files: FileBrowser,
    /** Every app the launcher can start, by the user's overrides. */
    private val apps: () -> List<PermissionManifest>,
    /** The engine for the mode in use, or null when there isn't one. */
    private val backend: () -> ContainerBackend?,
    /** Why the mode in use can't start anything, or null. */
    private val blocker: () -> String?,
    private val su: () -> String?,
    private val configStore: () -> ConfigStore?,
    private val registry: StoreRegistry,
    private val queue: com.daryan.tessera.container.store.InstallQueue,
    /** A failure the user has to see; it is recorded for diagnostics too. */
    private val fail: suspend (String) -> Unit,
    /** A passing message with nothing to report. */
    private val say: (String) -> Unit,
) {
    fun launch(app: PermissionManifest, reuse: Boolean = true, onLaunched: (RunningSession) -> Unit) {
        val requested = app
        scope.launch {
            // One live session per app: tapping its tile again switches to what's running,
            // instead of adding another terminal to Recents. "New session" passes reuse = false.
            if (reuse) {
                val existing = sessions.sessions.value.firstOrNull {
                    it.app.id == requested.id && it.running
                }
                if (existing != null) {
                    if (existing.terminal == null) sessions.showWindow(existing.session.id)
                    onLaunched(existing)
                    return@launch
                }
            }
            val engine = backend()
            val problem = blocker()
            if (engine == null || problem != null) {
                fail(problem ?: "Backend unavailable")
                return@launch
            }
            val app = withDrives(requested).let { if (engine is ProotBackend) withPluggedInUsb(it) else it }
            // PRoot apps reach their USB devices through the bridge: open them first (this may
            // ask the user for each device's permission).
            val usb = if (engine is ProotBackend && app.permissions.devices.any { it.startsWith(UsbBridge.USB_PATH) }) {
                UsbBridge.open(context, app.permissions.devices).also { opened ->
                    if (opened.missing.isNotEmpty()) {
                        fail("${app.name}: couldn't open ${opened.missing.joinToString()} (unplugged, or permission refused)")
                    }
                }
            } else null
            if (app.permissions.adb || app.permissions.usb) addAdbPackages()
            val adb = if (app.permissions.adb) phoneAdb(app, engine) else null
            // Main thread: TerminalSession binds to the caller's Looper. Spawning is a quick fork.
            runCatching { sessions.launch(app, engine, usb, adb) }
                .onSuccess {
                    homeLayout.markUsed(app.id)
                    onLaunched(it)
                }
                .onFailure {
                    usb?.close()
                    fail("Couldn't start ${app.name}: ${it.message}")
                }
        }
    }

    /**
     * Runs a command whose work is a local web UI: the session starts in the background like any
     * terminal, and [onReady] gets the loopback URL once the server answers. Tapping the tile then
     * opens that page in the phone's browser instead of a terminal, the same as on a PC.
     */
    fun launchWeb(app: PermissionManifest, onReady: (String) -> Unit) {
        // A shortcut's own command is the server; a separate start command wins when it has one.
        val server = app.web?.startCommand?.takeIf { it.isNotBlank() }
            ?.let { app.copy(exec = listOf("/bin/bash", "-lc", it)) } ?: app
        launch(server) { started ->
            scope.launch {
                val url = awaitWebUrl(app, started)
                if (url != null) onReady(url) else fail("${app.name} didn't answer on its web port; see Sessions for its output")
            }
        }
    }

    /** Polls the shortcut's own listeners (or its fixed port) until one accepts a connection. */
    private suspend fun awaitWebUrl(app: PermissionManifest, started: RunningSession): String? {
        val web = app.web ?: return null
        val suffix = web.path.takeIf { it.isNotBlank() }?.let { if (it.startsWith("/")) it else "/$it" } ?: "/"
        val deadline = System.currentTimeMillis() + 30_000
        // Back off: a server that needs seconds to bind shouldn't be connected to twice a second.
        var waitMs = 200L
        while (System.currentTimeMillis() < deadline) {
            val discovered = runCatching {
                WebPorts.forSession(started.session.id, started.pid, WebPorts.suFor(started.backend))
            }.getOrDefault(emptyList())
            val candidates = when {
                web.port <= 0 -> discovered
                discovered.isEmpty() -> listOf(web.port)
                else -> listOf(web.port).filter { it in discovered }
            }
            val port = candidates.firstOrNull { answers(it) }
            if (port != null) return "http://127.0.0.1:$port$suffix"
            kotlinx.coroutines.delay(waitMs)
            waitMs = (waitMs * 2).coerceAtMost(2_000)
        }
        return null
    }

    private suspend fun answers(port: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            java.net.Socket().use {
                it.connect(java.net.InetSocketAddress("127.0.0.1", port), 250)
                true
            }
        }.getOrDefault(false)
    }

    /** Starts [base] with [args]: files, or an address, which needs no folder shared. */
    fun openInLinux(base: PermissionManifest, args: List<String>, onLaunched: (RunningSession) -> Unit) {
        val dirs = args.filter { it.startsWith("/") }.map { it.substringBeforeLast('/').ifEmpty { "/" } }.distinct()
        val grants = base.permissions.filesystem + dirs.filter { dir ->
            GuestFiles.onAndroid(dir) && base.permissions.filesystem.none { it.mountAt == dir }
        }.map { FsGrant(it) }
        launch(base.copy(exec = base.exec + args, permissions = base.permissions.copy(filesystem = grants)), onLaunched = onLaunched)
    }

    /**
     * Opens a terminal in [dir]: the Terminal app's, or the root shell's when [root]. A folder
     * of the phone's storage is shared with it for the occasion.
     */
    fun terminalIn(dir: String, root: Boolean, onLaunched: (RunningSession) -> Unit) {
        val base = apps().firstOrNull { it.id == if (root) "root-shell" else "bash" } ?: return
        val grants = if (GuestFiles.onAndroid(dir)) base.permissions.filesystem + FsGrant(dir) else base.permissions.filesystem
        val app = base.copy(
            exec = listOf("/bin/bash", "-c", "cd \"\$1\" && exec /bin/bash -l", "bash", dir),
            permissions = base.permissions.copy(filesystem = grants),
        )
        launch(app, onLaunched = onLaunched)
    }

    /**
     * Opens the numeric updater menu in a real terminal, as root inside the container. It can
     * check, update, repair and clean without the user remembering apt's flags.
     */
    fun openLinuxUpdater(onLaunched: (RunningSession) -> Unit) {
        val base = apps().firstOrNull { it.id == "root-shell" } ?: run {
            say("The root shell isn't available")
            return
        }
        // The updater is a shell script in assets, not a Kotlin string: it is the one part of
        // the app that runs on the other side of the boundary, and it reads like what it is.
        val script = runCatching {
            context.assets.open("updater/tessera-update.sh").bufferedReader().use { it.readText() }
        }.getOrNull() ?: run {
            say("The updater is missing from this build")
            return
        }
        val app = base.copy(
            id = "linux-updater",
            name = "Linux updater",
            description = "Update, repair and clean Debian packages",
            exec = listOf("/bin/bash", "-lc", script),
        )
        launch(app, reuse = false, onLaunched = onLaunched)
    }

    /**
     * [app] with the drives plugged in right now shared at /media/user/<name>, when it may see
     * drives; Android has already mounted them, so they're folders like any other.
     */
    private fun withDrives(app: PermissionManifest): PermissionManifest {
        if (!app.permissions.drives) return app
        files.refreshVolumes()
        val taken = mutableSetOf<String>()
        val grants = files.storage.filterNot { it.primary }.map { v ->
            var name = v.title.replace('/', '_').filterNot { it.isISOControl() }.trim().ifEmpty { v.path.substringAfterLast('/') }
            if (!taken.add(name)) name = "$name (${v.path.substringAfterLast('/')})".also { taken += it }
            FsGrant(v.path, "$DRIVES/$name", readOnly = v.readOnly)
        }
        val keep = app.permissions.filesystem.filterNot { it.mountAt.startsWith("$DRIVES/") }
        return app.copy(permissions = app.permissions.copy(filesystem = keep + grants))
    }

    /**
     * PRoot's take on all USB devices: those plugged in now, opened through the bridge like any
     * listed device. Chroot shares the whole folder instead (enter.sh).
     */
    private fun withPluggedInUsb(app: PermissionManifest): PermissionManifest {
        if (!app.permissions.usb) return app
        val usb = context.getSystemService(android.hardware.usb.UsbManager::class.java)
        val plugged = usb?.deviceList?.values?.map { it.deviceName }.orEmpty().filter { it.startsWith(UsbBridge.USB_PATH) }
        return app.copy(permissions = app.permissions.copy(devices = (app.permissions.devices + plugged).distinct()))
    }

    /**
     * Turns on adb to this phone for [app] ([PhoneAdb]); where it listens, or null, said why,
     * when it can't be. The app opens either way.
     */
    private suspend fun phoneAdb(app: PermissionManifest, engine: ContainerBackend): String? {
        val suPath = su()
        // Shizuku started as root can do what su does; started with adb it cannot restart adbd.
        val root = suPath != null || Privilege.status(context, suPath).shizuku == Privilege.ShizukuState.Root
        val problem = when {
            !root -> "needs root, or Shizuku running as root"
            // A chroot app without network has a network of its own, and the phone isn't in it.
            engine is ChrootBackend && !app.permissions.network -> "needs the Network permission too"
            else -> null
        }
        if (problem != null) {
            fail("${app.name} can't control this phone: $problem")
            return null
        }
        val chroot = engine is ChrootBackend
        val result = withContext(Dispatchers.IO) {
            PhoneAdb.enable(context, suPath, if (chroot) paths.chrootRootfs else paths.prootRootfs, asRoot = chroot)
        }
        return when (result) {
            is PhoneAdb.Result.Ready -> result.address
            is PhoneAdb.Result.Failed -> null.also { fail("${app.name} can't control this phone: ${result.reason}") }
        }
    }

    /** Queues adb and fastboot when the container lacks them; apps that use them call this. */
    private suspend fun addAdbPackages() {
        val store = configStore() ?: return
        val engine = backend() ?: return
        if (registry.installed.value == null) registry.refreshInstalled(store)
        val installed = registry.installed.value ?: return
        val missing = PhoneAdb.PACKAGES.filterNot { it in installed }
        if (missing.isEmpty() || queue.jobs.value.any { it.active && it.packages == missing }) return
        queue.enqueue("adb and fastboot", missing, QueueAction.INSTALL, null, engine) {
            registry.refreshInstalled(store)
        }
        say("Installing adb and fastboot; follow it under Installs")
    }
}

/** Where USB drives and SD cards appear in apps allowed to see them. */
private const val DRIVES = "/media/user"
