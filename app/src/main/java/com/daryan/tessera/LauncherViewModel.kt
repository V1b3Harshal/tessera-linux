// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.os.Build
import android.os.FileObserver
import com.daryan.tessera.agent.AgentTool
import com.daryan.tessera.agent.ApprovalDecision
import com.daryan.tessera.agent.ApprovalRequest
import com.daryan.tessera.agent.ToolAccess
import com.daryan.tessera.agent.trimLog
import com.daryan.tessera.container.Readiness
import com.daryan.tessera.container.WebPorts
import com.daryan.tessera.container.ReadinessInput
import com.daryan.tessera.container.ReadinessSnapshot
import com.daryan.tessera.container.store.JobState
import kotlinx.coroutines.flow.update
import java.io.IOException
import com.daryan.tessera.container.ConfigStore
import com.daryan.tessera.core.FsGrant
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.files.FilesEngine
import com.daryan.tessera.files.GuestFiles
import com.daryan.tessera.files.Program
import com.daryan.tessera.install.InstallCoordinator
import com.daryan.tessera.container.store.Missing
import com.daryan.tessera.container.store.MissingPackages
import com.daryan.tessera.container.store.QueueAction
import com.daryan.tessera.container.store.QueueJob
import com.daryan.tessera.container.store.StoreRegistry
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.daryan.tessera.container.ChrootBackend
import com.daryan.tessera.container.ChrootSetup
import com.daryan.tessera.container.GuestRelease
import com.daryan.tessera.container.missingPackages
import com.daryan.tessera.container.ContainerBackend
import com.daryan.tessera.container.DisplayServer
import com.daryan.tessera.container.BASE_LIBRARIES
import com.daryan.tessera.container.GUI_HELPER_PACKAGES
import com.daryan.tessera.container.THEME_COMPANIONS
import com.daryan.tessera.container.DESKTOP_COMPANIONS
import com.daryan.tessera.container.ThemePack
import com.daryan.tessera.container.Distro
import com.daryan.tessera.container.HostProbe
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.container.InstallState
import com.daryan.tessera.container.LinuxTools
import com.daryan.tessera.core.PackageInstall
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.ProcessTree
import com.daryan.tessera.container.PhantomLimit
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.container.GpuDriver
import com.daryan.tessera.container.GpuDriverKind
import com.daryan.tessera.container.GpuFix
import com.daryan.tessera.container.ProotBackend
import com.daryan.tessera.container.UsbBridge
import com.daryan.tessera.core.Permissions
import com.daryan.tessera.core.hasPhoneStorage
import com.daryan.tessera.core.withPhoneStorage
import com.daryan.tessera.container.RunningSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.daryan.tessera.agent.AgentFacade
import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.core.DesktopEntry
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.container.FlatpakBundleInfo
import com.daryan.tessera.container.CustomTab
import com.daryan.tessera.container.carryShortcutRoot

/** Created by app/src/main/assets/updater/tessera-update.sh; see [LauncherViewModel.restartPending]. */
private const val RESTART_MARKER = "restart-needed"

/**
 * The apps a file or link can be opened with, whatever its type: windowed apps that may be
 * installed ([installed] is null when that can't be told), by name. Not a whole desktop, nor
 * shortcuts and terminal apps, whose commands could run what's handed to them as a script.
 */
internal fun openableApps(apps: List<PermissionManifest>, installed: (PermissionManifest) -> Boolean?): List<PermissionManifest> =
    apps.filter { it.gui && !it.desktop && !Shortcut.isShortcut(it) && installed(it) != false }
        .sortedBy { it.name.lowercase() }

/** What a [kind] widget can start: apps for an App widget, shortcuts for a Quick command, by name. */
internal fun widgetTargets(kind: WidgetKind, apps: List<PermissionManifest>, installed: (PermissionManifest) -> Boolean?): List<PermissionManifest> =
    when (kind) {
        WidgetKind.APP -> apps.filter { !it.desktop && !Shortcut.isShortcut(it) && installed(it) != false }
        WidgetKind.COMMAND -> apps.filter { Shortcut.isShortcut(it) && installed(it) != false }
        WidgetKind.RUNNING, WidgetKind.STATS -> emptyList()
    }.sortedBy { it.name.lowercase() }

/** Programs that only start another, so two apps running one are not the same app. */
private val WRAPPERS = setOf("sh", "bash", "dash", "env", "python3", "python", "flatpak", "wine")

/**
 * Whether [a] and [b] are the same windowed program: Linux's own entry for Firefox ("Firefox ESR")
 * and the launcher's ("Firefox") have different ids, and share a profile all the same.
 */
internal fun sameApp(a: PermissionManifest, b: PermissionManifest): Boolean {
    if (!a.gui || !b.gui) return false
    if (a.id == b.id) return true
    val program = a.exec.firstOrNull()?.substringAfterLast('/') ?: return false
    return program !in WRAPPERS && program == b.exec.firstOrNull()?.substringAfterLast('/')
}

/** A launcher tab: either a category from the manifests or one the user made. */
data class LauncherTab(val title: String, val apps: List<PermissionManifest>, val custom: Boolean)

const val FAVORITES_TAB = "Favorites"

class LauncherViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as LauncherApplication).container
    val paths = container.paths
    private val probe = HostProbe(paths)
    val tabStore = container.tabStore
    val homeLayout = HomeLayoutStore(app)
    val sessions = container.sessions
    val installState: StateFlow<InstallState> = container.installer.state

    private val prefs = app.getSharedPreferences("launcher", Context.MODE_PRIVATE)

    /** The engine, and what the last probe found; see [HostState] for the rule between them. */
    internal val host = HostState(
        initial = runCatching { BackendMode.valueOf(prefs.getString(KEY_MODE, null)!!) }
            .getOrDefault(BackendMode.PROOT),
        userChose = prefs.getBoolean(KEY_MODE_CHOSEN, false),
    ) { mode, userChose ->
        prefs.edit().putString(KEY_MODE, mode.name).apply()
        // A pick is the user's; a followed mode is just us keeping up with what's installed.
        if (userChose) prefs.edit().putBoolean(KEY_MODE_CHOSEN, true).apply()
    }
    val mode: StateFlow<BackendMode> get() = host.mode

    /** Apps that ship with the launcher. */
    private val bundled: List<PermissionManifest> = container.bundledApps

    /** Where the diagnostics appear inside a container that is granted them. */
    private fun shortcutManifest(s: Shortcut) = s.toManifest(container.diagnostics.dir)

    /** Bundled apps, those installed from the store and the user's shortcuts, wherever they're installed. */
    private val entries: StateFlow<List<PermissionManifest>> =
        combine(container.registry.userApps, container.shortcuts.shortcuts) { user, shortcuts ->
            bundled + user.filterNot { u -> bundled.any { it.id == u.id } } + shortcuts.map(::shortcutManifest)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, bundled + container.shortcuts.shortcuts.value.map(::shortcutManifest))

    /** The launcher's apps as their manifests describe them: [entries] plus the system's own menu entries. */
    private val manifests: StateFlow<List<PermissionManifest>> =
        combine(entries, container.systemApps.apps) { all, system ->
            all + newSystemApps(system, all)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, entries.value)

    /**
     * The container's own menu entries, minus what the launcher lists already: same name, or
     * the same program (Firefox's desktop file next to the bundled Firefox entry).
     */
    private fun newSystemApps(system: List<PermissionManifest>, known: List<PermissionManifest>): List<PermissionManifest> {
        fun program(m: PermissionManifest) = m.exec.firstOrNull()?.substringAfterLast('/')
        val names = known.map { it.name.lowercase() }.toSet()
        val programs = known.mapNotNull(::program).toSet() + known.flatMap { it.packages }
        return system.filterNot { it.name.lowercase() in names || program(it) in programs }
    }

    /** When chroot's menus were last read: that takes su, so coming back doesn't always redo it. */
    private var chrootScannedAt = 0L

    /**
     * Re-reads the container's menu entries; done whenever the launcher comes back, at most once
     * a minute in chroot mode unless [force]d (after installs and removals).
     */
    fun scanSystemApps(force: Boolean = false) {
        val status = host.status.value ?: return
        // Each mode lists its own system's apps; chroot's is read through su.
        val su = status.su
        when {
            host.mode.value == BackendMode.PROOT && status.prootRootfs ->
                viewModelScope.launch { container.systemApps.scan(paths.prootRootfs) }
            host.mode.value == BackendMode.CHROOT && su != null && status.chrootRootfs == true -> {
                val now = android.os.SystemClock.elapsedRealtime()
                if (!force && now - chrootScannedAt < 60_000) return
                chrootScannedAt = now
                viewModelScope.launch { container.systemApps.scanAsRoot(su, paths.chrootRootfs.path, File(getApplication<Application>().cacheDir, "chroot-icons")) }
            }
            else -> container.systemApps.clear()
        }
    }

    val shortcuts: StateFlow<List<Shortcut>> = container.shortcuts.shortcuts

    /** Adds [shortcut], or saves changes to it; a new one gets an id from its name. */
    fun saveShortcut(shortcut: Shortcut) {
        val s = if (shortcut.id.isNotEmpty()) shortcut
        else shortcut.copy(id = Shortcut.newId(shortcut.name, container.shortcuts.shortcuts.value.map { it.id }))
        container.shortcuts.save(s)
        container.permissions.carryShortcutRoot(s)
    }

    fun deleteShortcut(app: PermissionManifest) {
        container.shortcuts.delete(Shortcut.idOf(app))
        container.permissions.reset(app.id)
        container.exec.reset(app.id)
    }

    /** [app] with the permissions and the command the user set, where they changed either. */
    private fun withOverrides(app: PermissionManifest) = container.exec.apply(container.permissions.apply(app))

    /** Every app, with the permissions and commands the user set where they changed any. */
    val apps: StateFlow<List<PermissionManifest>> =
        combine(manifests, container.permissions.overrides, container.exec.overrides) { list, _, _ ->
            list.map(::withOverrides)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, bundled.map(::withOverrides))

    /** How many launcher apps can see the whole of Android's shared storage. */
    val phoneStorageApps: StateFlow<Int> = apps
        .map { list -> list.count { it.permissions.hasPhoneStorage() } }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            bundled.count { it.permissions.hasPhoneStorage() },
        )

    /**
     * Gives every launcher app the whole of Android's shared storage, for apps like Hermes that
     * open photos by path. Returns how many changed; per-app switches can still narrow it later.
     */
    fun sharePhoneStorageWithAll(): Int {
        var changed = 0
        for (app in apps.value) {
            if (app.permissions.hasPhoneStorage()) continue
            if (setPermissions(app, app.permissions.withPhoneStorage()).isEmpty()) changed++
        }
        return changed
    }

    /** The permissions [appId]'s manifest asks for, before any change by the user. */
    fun defaultPermissions(appId: String): Permissions? =
        (manifests.value.firstOrNull { it.id == appId } ?: entries.value.firstOrNull { it.id == appId })?.permissions

    /** Changes [app]'s permissions from its next launch; returns what's wrong with them, if anything. */
    fun setPermissions(app: PermissionManifest, permissions: Permissions): List<String> =
        container.permissions.set(app, permissions, defaultPermissions(app.id) ?: app.permissions)

    fun resetPermissions(appId: String) = container.permissions.reset(appId)

    val permissionOverrides: StateFlow<Map<String, Permissions>> = container.permissions.overrides

    /** The command [appId]'s manifest asks for, before any change by the user. */
    fun defaultExec(appId: String): List<String>? =
        (manifests.value.firstOrNull { it.id == appId } ?: entries.value.firstOrNull { it.id == appId })?.exec

    /** Changes [app]'s command from its next launch; returns what's wrong with it, if anything. */
    fun setExec(app: PermissionManifest, exec: List<String>): List<String> =
        container.exec.set(app, exec, defaultExec(app.id) ?: app.exec)

    fun resetExec(appId: String) = container.exec.reset(appId)

    private val _flathubFsync = MutableStateFlow(
        app.getSharedPreferences("launcher", Context.MODE_PRIVATE).getBoolean(KEY_FLATHUB_FSYNC, true),
    )
    /** Whether Flathub installs flush each file to storage: safe, and slow (PRoot above all). */
    val flathubFsync: StateFlow<Boolean> = _flathubFsync

    /** Tessera's stand-in for bubblewrap, which Flathub installs run in its place. */
    private val bwrapStandIn by lazy { getApplication<Application>().assets.open("flatpak/bwrap.sh").reader().use { it.readText() } }

    private val installs by lazy {
        InstallCoordinator(
            container, paths, files, viewModelScope, host.status, host.mode,
            { _flathubFsync.value }, bwrapStandIn, ::failed, { _messages.trySend(it) },
            { scanSystemApps(force = it) },
        )
    }

    fun setFlathubFsync(on: Boolean) {
        _flathubFsync.value = on
        prefs.edit().putBoolean(KEY_FLATHUB_FSYNC, on).apply()
    }

    val installedPackages: StateFlow<Set<String>?> = container.registry.installed

    val status: StateFlow<HostStatus?> get() = host.status

    /**
     * What can run a command above the app's own identity: su, Shizuku (root or adb), or
     * neither. Features that need more than Android gives an app ask [Privilege].
     */
    val privilege = MutableStateFlow<Privilege.Status?>(null)
    private val shizukuPermission = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { _, _ -> refreshPrivilege() }
    private val shizukuBinder = rikka.shizuku.Shizuku.OnBinderReceivedListener { refreshPrivilege() }

    /** Whether su has worked here before (in chroot mode), so using it again asks nothing. */
    var rootGranted = prefs.getBoolean(KEY_ROOT_GRANTED, false)
        private set

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    /**
     * The file the updater leaves at /run/tessera when it replaced core libraries. It cannot
     * restart anything itself — a chroot has no init and no way to close the app's windows —
     * so it asks here instead, and [restartLinux] is the answer.
     */
    private val restartMarker = File(paths.agentGuestDir, RESTART_MARKER)

    private val _restartPending = MutableStateFlow(restartMarker.exists())
    val restartPending: StateFlow<Boolean> = _restartPending

    // Watched rather than polled: the updater runs in its own terminal, and the launcher is
    // behind it. A directory event for one name costs nothing while nothing happens.
    @Suppress("DEPRECATION")
    private val restartWatcher = object : FileObserver(paths.agentGuestDir.path, CREATE or DELETE or MOVED_TO) {
        override fun onEvent(event: Int, name: String?) {
            if (name != RESTART_MARKER) return
            _restartPending.value = restartMarker.exists()
        }
    }.also { it.startWatching() }

    /** Closes every Linux app, so the next one starts on the libraries the update installed. */
    fun restartLinux() {
        restartMarker.delete()
        _restartPending.value = false
        sessions.stopAll()
        viewModelScope.launch { _messages.send("Linux restarted: apps you open now use the update") }
    }

    private val agentFacade by lazy { AgentFacade(container.agent) }

    /** The shared assistant store, guest daemon runner and voice settings, for the UI. */
    val assistant get() = container.agent.assistant

    /** A destructive agent call waiting for the user's answer, or null. */
    val agentApproval: StateFlow<ApprovalRequest?> get() = agentFacade.approval

    /** Bumped whenever the permission policy changes, so the manager re-reads it. */
    val agentPermissionRevision: StateFlow<Int> get() = agentFacade.revision

    val agentPermissions get() = agentFacade.permissions

    /** Every tool the bridge exposes, for the manager. */
    fun agentTools(): List<AgentTool> = agentFacade.tools()

    fun answerAgentApproval(decision: ApprovalDecision) = agentFacade.answer(decision)

    fun setAgentToolAccess(tool: String, access: ToolAccess) = agentFacade.setToolAccess(tool, access)

    /** One answer for every destructive tool. */
    fun setAgentAllAccess(access: ToolAccess) = agentFacade.setAllAccess(access)

    /** Settings' switch: on means every destructive tool runs without asking. */
    fun setAgentAllowAll(on: Boolean) = agentFacade.setAllowAll(on)

    fun agentAllAllowed(): Boolean = agentFacade.allAllowed()

    fun clearAgentSessionGrants() = agentFacade.clearSessionGrants()

    fun resetAgentPermissions() = agentFacade.reset()

    /** The first-run introduction; also openable again from Setup. */
    private val _introSeen = MutableStateFlow(prefs.getBoolean(LauncherContainer.KEY_INTRO_SEEN, false))
    val introSeen: StateFlow<Boolean> = _introSeen

    fun setIntroSeen(seen: Boolean) {
        prefs.edit().putBoolean(LauncherContainer.KEY_INTRO_SEEN, seen).apply()
        _introSeen.value = seen
    }

    private val _lowPower = MutableStateFlow(prefs.getBoolean(LauncherContainer.KEY_LOW_POWER, false))

    /** Low power mode: Tessera's own screens without blur and other costly effects (#21). */
    val lowPower: StateFlow<Boolean> = _lowPower

    fun setLowPower(on: Boolean) {
        prefs.edit().putBoolean(LauncherContainer.KEY_LOW_POWER, on).apply()
        _lowPower.value = on
    }

    private val _androidLinks = MutableStateFlow(sessions.androidLinks())

    /** Whether web links Linux apps open go to Android's "Open with" (#17). */
    val androidLinks: StateFlow<Boolean> = _androidLinks

    fun setAndroidLinks(on: Boolean) {
        sessions.setAndroidLinks(on)
        _androidLinks.value = on
    }

    /** Whether a newer Tessera is out, and the check for it; see [UpdateChecker]. */
    val updates = container.updates

    private val _diagnosticsEnabled = MutableStateFlow(prefs.getBoolean(LauncherContainer.KEY_DIAGNOSTICS, true))

    /** Whether ended sessions are recorded for the user (and for whoever helps them). */
    val diagnosticsEnabled: StateFlow<Boolean> = _diagnosticsEnabled

    fun setDiagnosticsEnabled(on: Boolean) {
        prefs.edit().putBoolean(LauncherContainer.KEY_DIAGNOSTICS, on).apply()
        _diagnosticsEnabled.value = on
        // Off means gone, not just paused: these name the user's apps and folders.
        if (!on) viewModelScope.launch(Dispatchers.IO) { container.diagnostics.clear() }
    }

    /**
     * Everything an assistant needs to diagnose this phone, as Markdown: how Tessera works, how
     * it is set up here, and the sessions that ended most recently. For the clipboard, and
     * written where a container that was granted it can read the same thing.
     */
    suspend fun diagnosticsReport(): String = withContext(Dispatchers.IO) {
        val snapshot = refreshDiagnostics()
        val state = diagnosticsState() + "\n" + (snapshot?.toMarkdown() ?: "")
        container.diagnostics.writeState(state)
        container.diagnostics.report(state)
    }

    /** How this phone is set up, in the user's terms. */
    private fun diagnosticsState(): String {
        val status = host.status.value
        val apps = apps.value
        val context = getApplication<Application>()
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "unknown"
        return buildString {
            appendLine("## This phone")
            appendLine()
            appendLine("- Tessera $version")
            appendLine("- ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
            // Names the ROM (LineageOS, GrapheneOS, a beta), which can matter more than the version (#14).
            appendLine("- Build: ${android.os.Build.DISPLAY} (${android.os.Build.FINGERPRINT})")
            appendLine("- ABI: ${android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
            appendLine("- Engine: ${host.mode.value.label}${if (status?.su != null) " (root available)" else " (no root)"}")
            appendLine("- Privilege: su ${status?.su ?: "not found"}, Shizuku ${privilege.value?.shizuku?.name?.lowercase() ?: "not checked"}")
            appendLine("- Debian installed: PRoot ${status?.prootRootfs}, chroot ${status?.chrootRootfs}")
            appendLine("- PRoot binary present: ${status?.prootBinary}")
            appendLine("- Background process limit on: ${status?.phantomProcessLimit} (on means Android may kill apps in the background)")
            appendLine("- GPU: ${GpuDriver.describe(getApplication())}")
            appendLine("- GPU driver available: ${gpuAvailable()}, acceleration on: ${_gpuEnabled.value}")
            appendLine()
            appendLine("## Apps in the launcher (${apps.size})")
            appendLine()
            apps.forEach { a ->
                val overridden = if (a.id in container.permissions.overrides.value) " [permissions changed by the user]" else ""
                appendLine("- ${a.name} (`${a.id}`): `${a.exec.joinToString(" ")}`${if (a.gui) ", windowed" else ", terminal"}$overridden")
            }
        }
    }

    // ---- readiness, diagnostics and agents -------------------------------------------------

    /** The last state snapshot written; Setup shows its checks. */
    private val _readiness = MutableStateFlow<ReadinessSnapshot?>(null)
    val readiness: StateFlow<ReadinessSnapshot?> = _readiness

    /** When the last refresh ran, and why writing failed if it did. */
    private val _diagnosticsStatus = MutableStateFlow(DiagnosticsStatus())
    val diagnosticsStatus: StateFlow<DiagnosticsStatus> = _diagnosticsStatus

    data class DiagnosticsStatus(val at: Long = 0, val writing: Boolean = false, val error: String? = null)

    /** Setup refreshes the snapshot on entry. */
    fun onSetupOpened() {
        viewModelScope.launch { refreshDiagnostics() }
    }

    /**
     * Writes state.json (the structured snapshot `tessera.state` returns) and state.md, and keeps
     * the checks Setup shows. Returns the snapshot, or null when Linux hasn't been probed yet.
     */
    suspend fun refreshDiagnostics(): ReadinessSnapshot? = withContext(Dispatchers.IO) {
        if (host.status.value == null) return@withContext null
        _diagnosticsStatus.update { it.copy(writing = true, error = null) }
        val at = System.currentTimeMillis()
        var snapshot = buildReadiness(at, snapshotError = null)
        var failure = container.diagnostics.writeSnapshot(snapshot.toJson()).exceptionOrNull()?.message
        if (failure == null) {
            failure = container.diagnostics.writeState(diagnosticsState() + "\n" + snapshot.toMarkdown()).exceptionOrNull()?.message
        }
        // Say precisely what failed in the snapshot itself, so `tessera.state` explains it too.
        if (failure != null) snapshot = buildReadiness(at, snapshotError = failure)
        _readiness.value = snapshot
        _diagnosticsStatus.value = DiagnosticsStatus(at = at, error = failure)
        snapshot
    }

    private fun buildReadiness(at: Long, snapshotError: String?): ReadinessSnapshot {
        val status = host.status.value
        val context = getApplication<Application>()
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val versionCode = when {
            info == null -> 0L
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> info.longVersionCode
            else -> info.versionCode.toLong()
        }
        val (installed, detail) = host.linux(paths)
        return Readiness.build(
            ReadinessInput(
                at = at,
                version = info?.versionName ?: "unknown",
                versionCode = versionCode,
                revision = runCatching { container.agent.registry.revision() }.getOrDefault(""),
                manufacturer = Build.MANUFACTURER,
                model = Build.MODEL,
                androidRelease = Build.VERSION.RELEASE,
                sdk = Build.VERSION.SDK_INT,
                abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
                fingerprint = Build.FINGERPRINT,
                backend = host.mode.value.label,
                linuxInstalled = installed,
                linuxDetail = detail,
                su = status?.su,
                shizuku = privilege.value?.shizuku?.name?.lowercase() ?: "not checked",
                agentEnabled = com.daryan.tessera.agent.AgentBridge.enabled(context),
                toolCount = container.agent.registry.size,
                storageAccess = sharedStorageReadable(),
                phoneStorageApps = phoneStorageApps.value,
                network = isOnline(context),
                snapshotError = snapshotError,
                agents = emptyList(),
                optionalProvider = null,
            ),
        )
    }

    /** A denied listing returns null, which is how `files.*` finds out storage access is missing. */
    private fun sharedStorageReadable(): Boolean =
        runCatching { File("/sdcard").listFiles() != null }.getOrDefault(false)

    private fun isOnline(context: Context): Boolean? = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return null
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrNull()

    /**
     * One probe at a time. Setup, install completion and returning to the launcher all ask for
     * one, and two probes interleaved their su/chroot questions and overwrote each other's
     * answer; a request that arrives mid-probe has nothing new to learn.
     *
     * Declared up here because the [init] block below probes: a property declared under it is
     * still null when it runs.
     */
    private val refreshMutex = kotlinx.coroutines.sync.Mutex()

    init {
        refresh()
        // su and Shizuku, for Setup and for features that need more than the app's own identity.
        runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuPermission) }
        runCatching { rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(shizukuBinder) }
        refreshPrivilege()
        container.updates.check()
        viewModelScope.launch { apps.collect { container.launcherApps.value = it } }
        // Re-probe once an install finishes so Setup and the launch buttons update.
        viewModelScope.launch {
            installState.collect { if (it == InstallState.Done) refresh() }
        }
    }

    /** A Debian app that stopped, and what it said was missing; see [missingFor]. */
    data class MissingPrompt(val sessionId: String, val app: PermissionManifest, val missing: Missing)

    private val _missingPrompt = MutableStateFlow<MissingPrompt?>(null)
    /** The latest app to stop for want of something a package would bring, until dismissed. */
    val missingPrompt: StateFlow<MissingPrompt?> = _missingPrompt

    fun dismissMissingPrompt() { _missingPrompt.value = null }

    /**
     * What [s] said it couldn't find as it stopped, when a Debian package would bring it: windowed
     * apps that ended by themselves with an error, not Flathub's (their runtime brings what they
     * need) nor terminals (where "command not found" is just a typo).
     */
    fun missingFor(s: RunningSession): Missing? =
        if (s.running || s.endedBy != null || s.exitCode == 0 || s.terminal != null || s.app.flatpak != null) null
        else MissingPackages.find(s.output)

    private fun lastLine(text: String): String =
        text.trim().lineSequence().lastOrNull { it.isNotBlank() } ?: "no output"

    private val _reopen = Channel<PermissionManifest>(Channel.BUFFERED)
    /** Apps whose missing package was just installed, to offer opening again. */
    val reopen = _reopen.receiveAsFlow()

    init {
        // An app that stopped on its own, saying what it couldn't find: offer the package once.
        viewModelScope.launch {
            val seen = mutableSetOf<String>()
            sessions.sessions.collect { list ->
                list.filter { !it.running && seen.add(it.session.id) }.firstNotNullOfOrNull { s ->
                    missingFor(s)?.let { MissingPrompt(s.session.id, s.app, it) }
                }?.let { _missingPrompt.value = it }
            }
        }
    }

    /** Every executable on the guest's PATH, for the shortcut dialog's program picker. */
    suspend fun programs(): List<Program> = files.programs(filesEngine(host.status.value, host.mode.value))

    /** Finds the package with [missing] and installs it, in the queue; false when no system is ready. */
    fun installMissing(app: PermissionManifest, missing: Missing): Boolean {
        val backend = backend() ?: return false
        if (blocker(host.status.value, host.mode.value) != null) return false
        val store = configStore(host.status.value, host.mode.value)
        _missingPrompt.value = null
        container.queue.enqueue(
            "What ${app.name} needs: ${missing.label}", listOf("missing:${missing.pattern}"), QueueAction.INSTALL, app.iconFile, backend,
            script = MissingPackages.script(missing),
        ) {
            container.registry.refreshInstalled(store)
            _reopen.send(app)
        }
        return true
    }

    /** Installs Linux for the current mode: into app storage for PRoot, as root for chroot. */
    fun install(distro: Distro = Distro.DEBIAN) {
        val su = host.status.value?.su
        if (host.mode.value == BackendMode.CHROOT && su != null) container.installer.start(distro, su)
        else container.installer.start(distro)
    }

    fun cancelInstall() = container.installer.cancel()

    /** Whether this phone and build can use hardware graphics at all. */
    fun gpuAvailable() = GpuDriver.available(getApplication())

    /** Whether the phone exposes a GPU node, so Settings can offer the driver picker. */
    fun gpuNodePresent() = GpuDriver.anyNode()

    private val _gpuDriver = MutableStateFlow(GpuDriver.selection)
    /** The driver picked in Settings: Auto, Adreno (Turnip) or Mali (PanVK). */
    val gpuDriver: StateFlow<GpuDriverKind> = _gpuDriver

    fun setGpuDriver(kind: GpuDriverKind) {
        GpuDriver.select(getApplication(), kind)
        _gpuDriver.value = kind
        // The driver bundle may not be in the containers yet; the next start installs and uses it.
        _gpuApps.value++
    }

    private val _gpuEnabled = MutableStateFlow(sessions.gpuEnabled())
    val gpuEnabled: StateFlow<Boolean> = _gpuEnabled

    private val _gpuApps = MutableStateFlow(0)
    /** Bumped when an app's own GPU switch or fixes change, so sheets re-read them. */
    val gpuApps: StateFlow<Int> = _gpuApps

    /** [app]'s GPU acceleration, or null when it can't have any. */
    fun gpuFor(app: PermissionManifest): Boolean? =
        if (app.gui && gpuAvailable()) sessions.gpuFor(app.id) else null

    fun setGpuFor(app: PermissionManifest, on: Boolean) {
        sessions.setGpuFor(app.id, on)
        _gpuApps.value++
    }

    fun gpuFixesFor(app: PermissionManifest): Set<GpuFix> = sessions.gpuFixesFor(app.id)

    fun setGpuFix(app: PermissionManifest, fix: GpuFix, on: Boolean) {
        val fixes = sessions.gpuFixesFor(app.id)
        sessions.setGpuFixesFor(app.id, if (on) fixes + fix else fixes - fix)
        _gpuApps.value++
    }

    /** Whether [app] runs with a compositor, for windows with see-through parts (#23); null when it can't. */
    fun compositingFor(app: PermissionManifest): Boolean? =
        if (app.gui && !app.desktop) sessions.compositeFor(app.id) else null

    /** Turns [app]'s compositor on or off from its next start; the first time, its package is installed. */
    fun setCompositing(app: PermissionManifest, on: Boolean) {
        sessions.setCompositeFor(app.id, on)
        _gpuApps.value++
        if (!on) return
        viewModelScope.launch {
            val store = configStore(host.status.value, host.mode.value) ?: return@launch
            val backend = backend() ?: return@launch
            if (container.registry.installed.value == null) container.registry.refreshInstalled(store)
            val installed = container.registry.installed.value ?: return@launch
            val pkg = com.daryan.tessera.container.COMPOSITOR_PACKAGE
            if (pkg in installed || container.queue.jobs.value.any { it.active && pkg in it.packages }) return@launch
            container.queue.enqueue("Compositor ($pkg)", listOf(pkg), QueueAction.INSTALL, null, backend) {
                container.registry.refreshInstalled(store)
            }
            _messages.send("Installing the compositor; follow it under Installs")
        }
    }

    /** How Linux apps look; see docs/LOOK-AND-FEEL.md. */
    val appearance = container.appearance.global

    /** Changes how Linux apps look; running ones follow at once. */
    fun setAppearance(appearance: com.daryan.tessera.container.Appearance) {
        container.appearance.setGlobal(appearance)
        sessions.refreshThemes()
    }

    /** Linux themes the user imported. */
    val linuxThemes = container.linuxThemes.themes

    /**
     * Imports the Linux themes in the archive at [uri] and switches to the first, so Linux apps
     * and Tessera take it at once. Says what happened either way.
     */
    fun importTheme(uri: android.net.Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { container.linuxThemes.import(it) }
                        ?: error("Couldn't open that file")
                }
            }
            result.onSuccess { imported ->
                val families = imported.map { it.family }.distinct()
                setAppearance(container.appearance.global.value.copy(enabled = true, linuxTheme = families.first()))
                _messages.send("Imported ${families.joinToString()}" + if (imported.size > families.size) " (light and dark)" else "")
            }.onFailure { failed("Couldn't import: ${it.message}") }
        }
    }

    /** Removes an imported theme; back to the phone's colors if it was in use. */
    fun deleteTheme(family: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { container.linuxThemes.delete(family) }
            val look = container.appearance.global.value
            if (look.linuxTheme == family) setAppearance(look.copy(linuxTheme = null))
        }
    }

    /** Apps the user left out of theming. */
    val unthemed = container.appearance.unthemed

    fun setThemed(app: PermissionManifest, themed: Boolean) = container.appearance.setThemed(app.id, themed)

    fun setGpuEnabled(on: Boolean) {
        sessions.setGpuEnabled(on)
        _gpuEnabled.value = on
    }

    /** Lifts Android's background process limit through su, then checks again. */
    fun liftPhantomLimit() {
        val su = host.status.value?.su ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { PhantomLimit.lift(su) }
            if (!ok) failed("Couldn't change it; was root access refused?")
            refresh()
        }
    }

    private val _removingLinux = MutableStateFlow(false)
    /** Whether [removeChrootLinux] is deleting the system, which can take a while. */
    val removingLinux: StateFlow<Boolean> = _removingLinux

    /**
     * Deletes chroot mode's Linux system, its apps and their files, after closing what runs in it;
     * chroot mode's the one Android's uninstall can't clean up. [restoreLimit] also puts Android's
     * limit on background processes back.
     */
    fun removeChrootLinux(restoreLimit: Boolean) {
        val su = host.status.value?.su ?: return
        if (_removingLinux.value) return
        viewModelScope.launch {
            if (container.installer.state.value.running || container.queue.jobs.value.any { it.active }) {
                _messages.send("Wait for what's installing to finish, or cancel it, then remove Linux")
                return@launch
            }
            _removingLinux.value = true
            try {
                fun inChroot(s: RunningSession) = s.running && s.backend == ChrootBackend.NAME
                sessions.sessions.value.filter(::inChroot).forEach { sessions.stop(it.session.id) }
                kotlinx.coroutines.withTimeoutOrNull(5_000) {
                    sessions.sessions.first { list -> list.none(::inChroot) }
                }
                val problem = withContext(Dispatchers.IO) { ChrootSetup.remove(su, container.paths.chrootRootfs.path) }
                if (problem != null) {
                    failed(problem)
                    return@launch
                }
                val restored = !restoreLimit || withContext(Dispatchers.IO) { PhantomLimit.restore(su) }
                _messages.send(if (restored) "Linux is removed from chroot mode" else "Linux is removed, but Android's process limit couldn't be put back")
            } finally {
                _removingLinux.value = false
            }
            refresh()
        }
    }

    /** Runs one script in the container without opening a session, as root where the engine has it. */
    private suspend fun runInLinux(backend: ContainerBackend, script: String, sessionId: String) =
        GuestFiles.start(
            backend, container.paths, emptyList(),
            root = host.mode.value != BackendMode.PROOT,
            sessionId = sessionId, network = true,
        ).use { it.run(script) }

    /** What Setup knows about the optional Linux tools: versions, and an install under way. */
    data class LinuxToolState(
        val checking: Boolean = false,
        /** Id of the tool being installed or updated, while it is. */
        val installing: String? = null,
        val versions: Map<String, String> = emptyMap(),
        val error: String? = null,
        val log: String = "",
    )

    private val _linuxTools = MutableStateFlow(LinuxToolState())
    val linuxTools: StateFlow<LinuxToolState> = _linuxTools

    /** Why a tool can't be installed right now, or null when it can. */
    private fun linuxToolsBlocker(): String? = when {
        _linuxTools.value.installing != null -> "A tool is already installing"
        container.installer.state.value.running -> "Wait for Linux to finish installing, or cancel it"
        container.queue.jobs.value.any { it.active } -> "Wait for the installs to finish, or cancel them"
        else -> null
    }

    /** Asks each tool's version, so Setup can offer Install or Update. */
    fun refreshLinuxTools() {
        linuxToolsBlocker()?.let { message -> _messages.trySend(message); return }
        if (_linuxTools.value.checking) return
        val engine = filesEngine(host.status.value, host.mode.value)
        val backend = engine.backend ?: run {
            _messages.trySend(engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            _linuxTools.value = _linuxTools.value.copy(checking = true, error = null)
            val result = runCatching { runInLinux(backend, LinuxTools.checkScript(), "linux-tools-check") }
            _linuxTools.value = result.fold(
                onSuccess = { r ->
                    _linuxTools.value.copy(
                        checking = false,
                        versions = if (r.ok) LinuxTools.parse(r.text) else _linuxTools.value.versions,
                        error = if (r.ok) null else lastLine(r.err.ifBlank { r.text }),
                        log = trimLog(r.text + r.err),
                    )
                },
                onFailure = { e -> _linuxTools.value.copy(checking = false, error = e.message ?: "Couldn't check the tools") },
            )
        }
    }

    /** Installs [id], or updates it when [update]; the version list is refreshed afterwards. */
    fun installLinuxTool(id: String, update: Boolean = false) {
        linuxToolsBlocker()?.let { message -> _messages.trySend(message); return }
        val tool = LinuxTools.tool(id) ?: return
        val script = LinuxTools.installScript(id, update) ?: return
        val engine = filesEngine(host.status.value, host.mode.value)
        val backend = engine.backend ?: run {
            _messages.trySend(engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            _linuxTools.value = _linuxTools.value.copy(installing = id, error = null, log = "")
            val result = runCatching { runInLinux(backend, script, "linux-tools-$id") }
            val check = runCatching { runInLinux(backend, LinuxTools.checkScript(), "linux-tools-check") }.getOrNull()
            _linuxTools.value = result.fold(
                onSuccess = { r ->
                    _linuxTools.value.copy(
                        installing = null,
                        versions = if (check?.ok == true) LinuxTools.parse(check.text) else _linuxTools.value.versions,
                        error = if (r.ok) null else lastLine(r.err.ifBlank { r.text }),
                        log = trimLog(r.text + r.err),
                    )
                },
                onFailure = { e -> _linuxTools.value.copy(installing = null, error = e.message ?: "Couldn't install ${tool.name}") },
            )
            val failed = _linuxTools.value.error
            _messages.send(if (failed != null) "${tool.name}: $failed" else "${tool.name} is ready")
            if (failed == null) refreshDiagnostics()
        }
    }

    /** A display being stopped from Sessions; its button stays disabled meanwhile. */
    data class DisplayWork(val starting: Boolean = false, val stopping: String? = null)

    private val _displayWork = MutableStateFlow(DisplayWork())
    val displayWork: StateFlow<DisplayWork> = _displayWork

    /** Starts a fresh Linux screen, then hands it to [onReady] (Sessions opens it in AVNC). */
    fun startDisplay(onReady: (DisplayServer.Started) -> Unit = {}) {
        if (_displayWork.value.starting || _displayWork.value.stopping != null) return
        val engine = filesEngine(host.status.value, host.mode.value)
        val backend = engine.backend ?: run {
            _messages.trySend(engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            _displayWork.value = _displayWork.value.copy(starting = true)
            val result = runCatching {
                DisplayServer.start(backend, container.paths, root = host.mode.value != BackendMode.PROOT)
            }
            _displayWork.value = _displayWork.value.copy(starting = false)
            result.fold(
                onSuccess = onReady,
                onFailure = { _messages.send(it.message ?: "The display didn't start") },
            )
        }
    }

    /** Ends display [id] for good, and whatever app was running on that screen. */
    fun stopDisplay(id: String) {
        if (_displayWork.value.starting || _displayWork.value.stopping != null) return
        val engine = filesEngine(host.status.value, host.mode.value)
        val backend = engine.backend ?: run {
            _messages.trySend(engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            _displayWork.value = _displayWork.value.copy(stopping = id)
            val result = runCatching {
                DisplayServer.stop(backend, container.paths, root = host.mode.value != BackendMode.PROOT, id = id)
            }
            _displayWork.value = _displayWork.value.copy(stopping = null)
            result.fold(
                onSuccess = { _messages.send("Screen ended") },
                onFailure = { _messages.send(it.message ?: "The display didn't stop") },
            )
        }
    }

    /** The screens running now, for Sessions, from their VNC listeners; no guest shell. */
    suspend fun displays(): List<DisplayServer.State> =
        withContext(Dispatchers.IO) { DisplayServer.localStatus(container.paths) }

    /** A backup or a restore of the Linux system under way: which, and how much of the file is through. */
    data class BackupProgress(val restoring: Boolean, val bytes: Long)

    private val _backup = MutableStateFlow<BackupProgress?>(null)
    val backup: StateFlow<BackupProgress?> = _backup

    /** Why the Linux system can't be backed up or restored right now, or null when it can. */
    private fun backupBlocker(): String? = when {
        _backup.value != null -> "A backup or restore is already going"
        container.installer.state.value.running || container.queue.jobs.value.any { it.active } -> "Wait for what's installing to finish first"
        sessions.sessions.value.any { it.running } -> "Close the Linux apps that are open first: their files change while they run"
        host.mode.value == BackendMode.CHROOT && host.status.value?.su == null -> "Root access not found"
        else -> null
    }

    /**
     * Saves the active engine's Linux system, apps and home folder included, as a .tar.gz at
     * [uri] (#19); see [com.daryan.tessera.container.LinuxBackup].
     */
    fun backupLinux(uri: android.net.Uri) {
        val backups = com.daryan.tessera.container.LinuxBackup
        viewModelScope.launch {
            backupBlocker()?.let { return@launch failed(it) }
            val chroot = host.mode.value == BackendMode.CHROOT
            val su = host.status.value?.su
            _backup.value = BackupProgress(restoring = false, bytes = 0)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val out = getApplication<Application>().contentResolver.openOutputStream(uri) ?: error("Couldn't open that file")
                    out.use { o ->
                        val progress: (Long) -> Unit = { _backup.value = BackupProgress(false, it) }
                        if (chroot) backups.backupChroot(su!!, paths.chrootRootfs.path, o, progress)
                        else backups.backupProot(paths.prootRootfs, Build.SUPPORTED_ABIS.first(), o, progress)
                    }
                }
            }
            _backup.value = null
            result.onSuccess { _messages.send("Linux is backed up") }.onFailure {
                // What was written isn't a backup: not left lying about to be trusted later.
                runCatching { android.provider.DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, uri) }
                failed(it.message ?: "The backup failed")
            }
        }
    }

    /**
     * Puts the backup at [uri] back as Linux, whichever engine made it: the file says, so a chroot
     * backup restores on a fresh start without the user having to pick the right mode first.
     */
    fun restoreLinux(uri: android.net.Uri, after: (() -> Unit)? = null) {
        val backups = com.daryan.tessera.container.LinuxBackup
        viewModelScope.launch {
            backupBlocker()?.let { return@launch failed(it) }
            val app = getApplication<Application>()
            val engine = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.openInputStream(uri)?.use { backups.engineOf(it) } }.getOrNull()
            } ?: return@launch failed(
                "That file isn't a gzipped Tessera backup of a Linux system. Pick a .tar.gz made by Back up.",
            )
            val chroot = engine == "chroot"
            // A chroot backup needs root to unpack and to own the files afterwards.
            val su = if (chroot) host.status.value?.su else null
            if (chroot && su == null) {
                return@launch failed("That's a chroot backup, which needs root access (su or Shizuku) to restore.")
            }
            // Follow the backup, not the mode picked before it: the engine is the file's, not a choice.
            val wanted = if (chroot) BackendMode.CHROOT else BackendMode.PROOT
            if (host.mode.value != wanted) adoptMode(wanted)
            _backup.value = BackupProgress(restoring = true, bytes = 0)
            val problem = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = getApplication<Application>().contentResolver
                    val progress: (Long) -> Unit = { _backup.value = BackupProgress(true, it) }
                    val input = resolver.openInputStream(uri) ?: error("Couldn't open that file")
                    if (chroot) {
                        // Root reads it from the app's cache: it can't open what Android's picker hands over.
                        val copy = File(getApplication<Application>().cacheDir, "restore.tar.gz")
                        try {
                            var done = 0L
                            input.use { from ->
                                copy.outputStream().use { to ->
                                    val buf = ByteArray(1 shl 16)
                                    while (true) {
                                        val r = from.read(buf)
                                        if (r < 0) break
                                        to.write(buf, 0, r)
                                        done += r
                                        progress(done)
                                    }
                                }
                            }
                            backups.restoreChroot(su!!, paths.chrootRootfs.path, copy)?.let { error(it) }
                        } finally {
                            copy.delete()
                        }
                    } else {
                        input.use { backups.restoreProot(paths.prootRootfs, Build.SUPPORTED_ABIS.first(), it, progress) }
                    }
                }.exceptionOrNull()
            }
            _backup.value = null
            if (problem != null) {
                failed(problem.message ?: "The restore failed")
            } else {
                _messages.send("Linux is restored. Checking for updates…")
                container.baseLibrariesChecked.clear()
                container.guiHelpersChecked.clear()
                refresh()
                // The restored system is from whenever the backup was made: bring it up to date
                // through the one updater, once probing has seen it.
                if (after != null) {
                    delay(2_500)
                    after()
                }
            }
        }
    }

    /**
     * All, then Favorites (once there are any), the categories and the user's own tabs. Pinned
     * apps lead every tab, in the order they were pinned.
     */
    fun tabs(
        apps: List<PermissionManifest>,
        custom: List<CustomTab>,
        pinned: List<String> = emptyList(),
        favorites: List<String> = emptyList(),
        layout: HomeLayout = HomeLayout(),
    ): List<LauncherTab> {
        val apps = apps.filterNot { it.desktop }
        val byId = apps.associateBy { it.id }
        fun tab(title: String, list: List<PermissionManifest>, custom: Boolean = false) =
            LauncherTab(title, arrange(list, title, layout, pinned), custom)
        return buildList {
            // One home grid, plus only the groups the user made: no category chips by default.
            add(tab("Home", apps))
            custom.forEach { t ->
                add(tab(t.name, apps.filter { it.id in t.appIds }, custom = true))
            }
        }
    }

    /** Reads su and Shizuku again (Setup, and after Shizuku's allow prompt). */
    fun refreshPrivilege() {
        privilege.value = Privilege.status(getApplication(), host.status.value?.su)
    }

    /** Shows Shizuku's allow prompt; the answer arrives through [shizukuPermission]. */
    fun allowShizuku() = Privilege.requestPermission()

    override fun onCleared() {
        runCatching { restartWatcher.stopWatching() }
        Privilege.stop()
        runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuPermission) }
        runCatching { rikka.shizuku.Shizuku.removeBinderReceivedListener(shizukuBinder) }
        super.onCleared()
    }

    fun refresh() {
        if (!refreshMutex.tryLock()) return
        viewModelScope.launch {
            try {
            host.beginProbe()
            val s = withContext(Dispatchers.IO) {
                probe.probe().let { found ->
                    // A reinstalled Tessera starts on PRoot with no memory of the system an earlier
                    // copy left under /data/local; and a system removed behind the app's back leaves
                    // the saved mode pointing at nothing. Ask where the system really is, then follow
                    // it, so the launcher's tiles agree with what Setup reports.
                    val su = found.su
                    val chrootWorthAsking = su != null && (
                        host.mode.value == BackendMode.CHROOT ||
                            (host.mode.value == BackendMode.PROOT && !found.prootRootfs)
                        )
                    found.copy(
                        phantomProcessLimit = PhantomLimit.lifted(getApplication(), su) != true,
                        // Only when it may matter: it takes su, which settled PRoot users shouldn't be asked for.
                        chrootRootfs = if (chrootWorthAsking) su?.let(probe::chrootInstalled) else null,
                    )
                }
            }
            val su = s.su
            // Follows the engine that is really installed, unless the user picked one in Setup.
            host.observed(s)
            refreshPrivilege()
            // su answered (chroot mode found or didn't find its system): root was granted, so
            // the task manager may use it in PRoot mode too, without a prompt nobody asked for.
            if (s.chrootRootfs != null && !rootGranted) {
                rootGranted = true
                prefs.edit().putBoolean(KEY_ROOT_GRANTED, true).apply()
            }
            if (su == null && host.mode.value != BackendMode.PROOT) host.fallback(BackendMode.PROOT)
            // Chroot sessions an earlier run of the app left behind (an update, being killed):
            // once a run, before anything starts. Only root can see them.
            if (host.mode.value != BackendMode.PROOT && su != null && !container.chrootSwept && sessions.sessions.value.none { it.running }) {
                container.chrootSwept = true
                withContext(Dispatchers.IO) { ProcessTree.killSessionAsRoot(su, null) }
            }
            // Unpack the GPU driver ahead of launches (after Linux is installed, or an app update).
            if (s.prootRootfs && GpuDriver.available(getApplication())) {
                withContext(Dispatchers.IO) { GpuDriver.install(getApplication(), paths.prootRootfs) }
            }
            if (s.prootRootfs && UsbBridge.available(getApplication())) {
                withContext(Dispatchers.IO) { UsbBridge.install(getApplication(), paths.prootRootfs) }
            }
            if (s.prootRootfs && ThemePack.bundle.available(getApplication())) {
                withContext(Dispatchers.IO) { ThemePack.bundle.install(getApplication(), paths.prootRootfs) }
            }
            if (host.mode.value == BackendMode.CHROOT && su != null && s.chrootRootfs == true && GpuDriver.available(getApplication())) {
                withContext(Dispatchers.IO) { GpuDriver.installAsRoot(getApplication(), paths.chrootRootfs, su) }
            }
            if (host.mode.value == BackendMode.CHROOT && su != null && s.chrootRootfs == true && ThemePack.bundle.available(getApplication())) {
                withContext(Dispatchers.IO) { ThemePack.bundle.installAsRoot(getApplication(), paths.chrootRootfs, su) }
            }
            addBaseLibraries()
            addMissingGuiHelpers()
            configStore(host.status.value, host.mode.value)?.let { container.registry.refreshInstalled(it) }
            scanSystemApps(force = true)
            } finally {
                refreshMutex.unlock()
            }
        }
    }

    /**
     * Queues the libraries apps expect ([BASE_LIBRARIES]) that the container lacks: right
     * after Linux is installed, and once for systems installed before them.
     */
    private suspend fun addBaseLibraries() {
        if (checkKey() in container.baseLibrariesChecked) return
        val store = configStore(host.status.value, host.mode.value) ?: return
        val backend = backend() ?: return
        container.registry.refreshInstalled(store)
        // Unread (no Linux yet, or dpkg's status unreadable): check again next time.
        val installed = container.registry.installed.value ?: return
        container.baseLibrariesChecked += checkKey()
        val missing = missingPackages(BASE_LIBRARIES, installed)
        if (missing.isEmpty()) return
        // Names are Debian 13's; what another release or a derivative lacks is skipped.
        container.queue.enqueue("Graphics and app libraries", missing, QueueAction.INSTALL, null, backend, optional = missing.toSet()) {
            container.registry.refreshInstalled(store)
        }
    }

    /**
     * Containers set up before a GUI helper was added (the focus watcher's AT-SPI packages)
     * get it queued once: only where GUI apps are in use, i.e. the window manager is there.
     * Theme companions ([THEME_COMPANIONS]) of installed toolkits come along.
     */
    private suspend fun addMissingGuiHelpers() {
        if (checkKey() in container.guiHelpersChecked) return
        val store = configStore(host.status.value, host.mode.value) ?: return
        val backend = backend() ?: return
        container.guiHelpersChecked += checkKey()
        container.registry.refreshInstalled(store)
        val installed = container.registry.installed.value ?: return
        if ("matchbox-window-manager" !in installed) return
        // And what lets Qt and LibreOffice, where installed, follow the theme, and a desktop's
        // file manager.
        val companions = (THEME_COMPANIONS + DESKTOP_COMPANIONS).filterKeys { it in installed }.values.filterNot { it in installed }
        val missing = GUI_HELPER_PACKAGES.filterNot { it in installed } + companions
        if (missing.isEmpty()) return
        container.queue.enqueue("Sound, keyboard and theme helpers", missing, QueueAction.INSTALL, null, backend, optional = missing.toSet()) {
            container.registry.refreshInstalled(store)
        }
    }

    fun setMode(mode: BackendMode) {
        host.choose(mode)
        // Each mode has its own system: check it, and what's installed in it.
        refresh()
    }

    /** Saves [mode] without calling it the user's; callers still need a [refresh]. */
    private fun adoptMode(mode: BackendMode) = host.adopt(mode)

    fun backend(mode: BackendMode = host.mode.value): ContainerBackend? = installs.backend(mode)

    /** Why [mode] cannot launch apps yet, or null when it can. */
    fun blocker(status: HostStatus?, mode: BackendMode): String? = installs.blocker(status, mode)

    /**
     * Whether [app] is installed in the container. Null when that can't be checked: chroot
     * rootfs isn't readable by the app, or the manifest names no packages.
     */
    fun installed(app: PermissionManifest, status: HostStatus?, mode: BackendMode): Boolean? = when {
        // A Flathub app's entry is shared by both engines; its files may be in the other's system.
        app.flatpak != null -> app.flatpak?.let { flatpak ->
            container.registry.flatpaks.value?.let { flatpak.app in it }
        } ?: false
        // A shortcut's command is bash; what it needs is its packages.
        Shortcut.isShortcut(app) ->
            if (app.packages.isEmpty()) null
            else container.registry.installed.value?.let { have -> app.packages.all { it in have } }
        mode == BackendMode.PROOT && status?.prootRootfs == true -> PackageInstall.isInstalled(app, paths.prootRootfs)
        // Chroot mode has its own system, read through su: its dpkg status says what's there.
        mode != BackendMode.PROOT && app.packages.isNotEmpty() ->
            container.registry.installed.value?.let { have -> app.packages.all { it in have } }
        else -> null
    }

    /** What the first-run checks of libraries and helpers are remembered under. */
    private fun checkKey(): String = host.mode.value.name

    /**
     * Where the side menu's config files are read and written for [mode], or null when that
     * container isn't available (PRoot rootfs not installed, or no root for chroot).
     */
    fun configStore(status: HostStatus?, mode: BackendMode): ConfigStore? = installs.configStore(status, mode)

    val queue: StateFlow<List<QueueJob>> = container.queue.jobs
    val showAppRequests = container.showAppRequests
    val launchRequests = container.launchRequests

    /**
     * Queues removing a launcher app's packages. Store apps also leave the launcher; bundled
     * ones stay, offering Install again. False when there's nothing to remove.
     */
    fun uninstall(app: PermissionManifest): Boolean = installs.uninstall(app)

    /**
     * Uninstalls an app found in the container's menus: its package is looked up from dpkg's
     * file lists first. False when there's no container or no owning package.
     */
    suspend fun uninstallSystemApp(app: PermissionManifest): Boolean = installs.uninstallSystemApp(app)

    fun cancelJob(id: Int) = container.queue.cancel(id)

    fun clearFinishedJobs() = container.queue.clearFinished()

    fun retryJob(id: Int) = container.queue.retry(id)

    /** Queues the packages behind a launcher app that isn't installed yet. */
    fun install(app: PermissionManifest): Boolean = installs.install(app)

    /** The Files tab; it lives here so its folder, clipboard and running copies survive the screen. */
    val files = FileBrowser(app, viewModelScope, paths)

    /** Where the Files tab runs for [mode], or why it can't. */
    fun filesEngine(status: HostStatus?, mode: BackendMode): FilesEngine {
        val problem = blocker(status, mode)
        return FilesEngine(
            key = mode.name,
            backend = if (problem == null) backend(mode) else null,
            blocker = problem,
            realRoot = mode != BackendMode.PROOT && status?.su != null,
        )
    }

    /** Starts a terminal in [dir] (or the root shell) through [Launcher]. */
    fun terminalIn(dir: String, root: Boolean, onLaunched: (RunningSession) -> Unit) =
        launcher.terminalIn(dir, root, onLaunched)

    /** The launcher's entry for a Linux app that opens files, so it runs with its own permissions. */
    fun linuxAppFor(desktopFile: String, entry: com.daryan.tessera.core.DesktopEntry): PermissionManifest? {
        val id = com.daryan.tessera.container.store.SystemApps.manifestFor(desktopFile, entry, null).id
        val program = entry.exec.firstOrNull()?.substringAfterLast('/')
        return apps.value.firstOrNull { it.id == id }
            ?: apps.value.firstOrNull { program != null && !com.daryan.tessera.core.Shortcut.isShortcut(it) && it.exec.firstOrNull()?.substringAfterLast('/') == program }
    }

    /** Starts [opener] on [path]; a folder of the phone's storage is shared with it for the occasion. */
    /** The app a Linux handler is: its launcher entry when it has one. */
    fun appFor(opener: com.daryan.tessera.ui.LinuxOpener): PermissionManifest =
        opener.app ?: com.daryan.tessera.container.store.SystemApps.manifestFor(opener.desktopFile, opener.entry, null)

    /** A running session of [app], which a second copy of it might not start beside. */
    fun runningCopy(app: PermissionManifest): RunningSession? =
        sessions.sessions.value.firstOrNull { it.running && sameApp(it.app, app) }

    /** What a [kind] widget can start, of what's installed. */
    fun widgetTargets(kind: WidgetKind): List<PermissionManifest> =
        widgetTargets(kind, apps.value) { installed(it, host.status.value, host.mode.value) }

    /** Every app "All apps" offers: what's installed, by name. */
    fun openableApps(): List<PermissionManifest> =
        openableApps(apps.value) { installed(it, host.status.value, host.mode.value) }

    /** Starts [base] with [args]: files, or an address, which needs no folder shared. */
    fun openInLinux(base: PermissionManifest, args: List<String>, onLaunched: (RunningSession) -> Unit) =
        launcher.openInLinux(base, args, onLaunched)

    val sharedRequests = container.sharedRequests

    /**
     * Gets what another app shared ready to open: its files copied into Linux, and the Linux apps
     * that can take it. Throws, with a message for the user, when Linux can't take it.
     */
    suspend fun prepareShared(shared: com.daryan.tessera.files.SharedIn): com.daryan.tessera.ui.SharedReady {
        blocker(host.status.value, host.mode.value)?.let { throw java.io.IOException(it) }
        val paths = files.bringIn(shared)
        val first = (shared as? com.daryan.tessera.files.SharedIn.Files)?.uris?.first()
        val hint = when (shared) {
            is com.daryan.tessera.files.SharedIn.Link -> "x-scheme-handler/${shared.url.substringBefore(':').lowercase()}"
            is com.daryan.tessera.files.SharedIn.Text -> "text/plain"
            is com.daryan.tessera.files.SharedIn.Files -> first?.let(files::sharedType)
        }
        val openers = files.linuxHandlers(paths.firstOrNull().orEmpty(), hint).map { (file, entry) ->
            com.daryan.tessera.ui.LinuxOpener(file, entry, linuxAppFor(file, entry))
        }
        return when (shared) {
            is com.daryan.tessera.files.SharedIn.Link -> com.daryan.tessera.ui.SharedReady(shared.url, listOf(shared.url), openers, saved = false)
            else -> com.daryan.tessera.ui.SharedReady(
                if (paths.size == 1) paths[0].substringAfterLast('/') else "${paths.size} files",
                paths, openers, saved = true,
            )
        }
    }

    /** Queues installing a .deb from the Files tab, with whatever it depends on. */
    fun installDeb(entry: com.daryan.tessera.files.FileEntry, info: com.daryan.tessera.files.DebInfo) = installs.installDeb(entry, info)

    /** install.sh, which unpacks an AppImage in the install queue. */
    private val appImageInstaller by lazy { getApplication<Application>().assets.open("appimage/install.sh").reader().use { it.readText() } }

    /**
     * Queues installing the app in a .flatpak file from the Files tab (#24): flatpak installs it
     * with its runtime from Flathub, then it gets a launcher entry like a Flathub app.
     */
    fun installFlatpakBundle(entry: com.daryan.tessera.files.FileEntry, info: com.daryan.tessera.container.FlatpakBundleInfo) = installs.installFlatpakBundle(entry, info)

    /**
     * Queues adding an AppImage from the Files tab to the launcher (#9): unpacked once into
     * Linux, then an app like any other, with its own icon and permissions.
     */
    fun installAppImage(entry: com.daryan.tessera.files.FileEntry) = installs.installAppImage(entry, appImageInstaller, _reopen::send)

    /** Starts [app] through [Launcher]. */
    fun launch(app: PermissionManifest, reuse: Boolean = true, onLaunched: (RunningSession) -> Unit) =
        launcher.launch(app, reuse, onLaunched)

    fun launchWeb(app: PermissionManifest, onReady: (String) -> Unit) = launcher.launchWeb(app, onReady)

    fun openLinuxUpdater(onLaunched: (RunningSession) -> Unit) = launcher.openLinuxUpdater(onLaunched)

    /** Tells the user [message] and records it for diagnostics, so no failure shown is missing from a report. */
    private suspend fun failed(message: String) {
        withContext(Dispatchers.IO) { container.diagnostics.recordFailure("Shown to the user", message) }
        _messages.send(message)
    }

    private val launcher by lazy {
        Launcher(
            context = getApplication(),
            scope = viewModelScope,
            sessions = sessions,
            paths = paths,
            homeLayout = homeLayout,
            files = files,
            apps = { apps.value },
            backend = { backend() },
            blocker = { blocker(host.status.value, host.mode.value) },
            su = { host.status.value?.su },
            configStore = { configStore(host.status.value, host.mode.value) },
            registry = container.registry,
            queue = container.queue,
            fail = ::failed,
            say = { _messages.trySend(it) },
        )
    }

    private companion object {
        const val TAG = "Launcher"
        const val KEY_MODE = "backend_mode"
        const val KEY_MODE_CHOSEN = "backend_mode_chosen"
        const val KEY_ROOT_GRANTED = "root_granted"
        const val KEY_STORE_SOURCE = "store_source"
        const val KEY_FLATHUB_FSYNC = "flathub_fsync"
        const val AGENT_CHANNEL = "agent"
        const val AGENT_APPROVAL_ID = 4300
    }
}
