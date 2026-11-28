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
import com.daryan.tessera.agent.AgentInstallState
import com.daryan.tessera.agent.AgentProbe
import com.daryan.tessera.agent.AgentTool
import com.daryan.tessera.agent.ApprovalDecision
import com.daryan.tessera.agent.ApprovalRequest
import com.daryan.tessera.agent.ToolAccess
import com.daryan.tessera.agent.AgentRecord
import com.daryan.tessera.agent.AgentSpec
import com.daryan.tessera.agent.AgentSpecs
import com.daryan.tessera.agent.AgentStore
import com.daryan.tessera.agent.trimLog
import com.daryan.tessera.container.AgentSummary
import com.daryan.tessera.container.Readiness
import com.daryan.tessera.container.ReadinessInput
import com.daryan.tessera.container.ReadinessSnapshot
import com.daryan.tessera.store.JobState
import kotlinx.coroutines.flow.update
import java.io.IOException
import com.daryan.tessera.container.ConfigStore
import com.daryan.tessera.container.FsGrant
import com.daryan.tessera.files.FileBrowser
import com.daryan.tessera.files.FilesEngine
import com.daryan.tessera.files.GuestFiles
import com.daryan.tessera.files.Program
import com.daryan.tessera.files.ProgramStore
import com.daryan.tessera.store.CatalogState
import com.daryan.tessera.store.Missing
import com.daryan.tessera.store.MissingPackages
import com.daryan.tessera.store.QueueAction
import com.daryan.tessera.store.QueueJob
import com.daryan.tessera.store.StoreApp
import com.daryan.tessera.store.StoreCatalog
import com.daryan.tessera.store.StoreRegistry
import com.daryan.tessera.store.StoreSource
import com.daryan.tessera.container.Flatpak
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
import com.daryan.tessera.container.ContainerMenu
import com.daryan.tessera.container.GuestRelease
import com.daryan.tessera.container.missingPackages
import com.daryan.tessera.store.CatalogSource
import com.daryan.tessera.container.ContainerBackend
import com.daryan.tessera.container.Droidspaces
import com.daryan.tessera.container.DroidspacesBackend
import com.daryan.tessera.container.DroidspacesContainer
import com.daryan.tessera.container.DroidspacesHost
import com.daryan.tessera.container.DirectConfigStore
import com.daryan.tessera.container.BASE_LIBRARIES
import com.daryan.tessera.container.GUI_HELPER_PACKAGES
import com.daryan.tessera.container.THEME_COMPANIONS
import com.daryan.tessera.container.DESKTOP_COMPANIONS
import com.daryan.tessera.container.ThemePack
import com.daryan.tessera.container.SuConfigStore
import com.daryan.tessera.container.Distro
import com.daryan.tessera.container.HostProbe
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.container.InstallState
import com.daryan.tessera.container.LinuxUpdate
import com.daryan.tessera.container.LinuxUpdateState
import com.daryan.tessera.container.PackageInstall
import com.daryan.tessera.container.PermissionManifest
import com.daryan.tessera.container.ProcessTree
import com.daryan.tessera.container.PhantomLimit
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.container.GpuDriver
import com.daryan.tessera.container.GpuDriverKind
import com.daryan.tessera.container.GpuFix
import com.daryan.tessera.container.PhoneAdb
import com.daryan.tessera.container.ProotBackend
import com.daryan.tessera.container.UsbBridge
import com.daryan.tessera.container.Permissions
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
import java.util.concurrent.atomic.AtomicBoolean

/** Where USB drives and SD cards appear in apps allowed to see them. */
private const val DRIVES = "/media/user"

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

enum class BackendMode(val label: String, val short: String) {
    PROOT("PRoot", "PRoot"),
    CHROOT("Chroot (root)", "Chroot"),
    /** A container the user made with Droidspaces; which one is [LauncherViewModel.selectContainer]'s. */
    DROIDSPACES("Droidspaces (root)", "Droidspaces"),
}

/** A launcher tab: either a category from the manifests or one the user made. */
data class LauncherTab(val title: String, val apps: List<PermissionManifest>, val custom: Boolean)

const val FAVORITES_TAB = "Favorites"

class LauncherViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as LauncherApplication).container
    val paths = container.paths
    private val probe = HostProbe(paths)
    val tabStore = TabStore(app)
    val homeLayout = HomeLayoutStore(app)
    val sessions = container.sessions
    val installState: StateFlow<InstallState> = container.installer.state

    private val prefs = app.getSharedPreferences("launcher", Context.MODE_PRIVATE)
    private val _mode = MutableStateFlow(
        runCatching { BackendMode.valueOf(prefs.getString(KEY_MODE, null)!!) }.getOrDefault(BackendMode.PROOT),
    )
    val mode: StateFlow<BackendMode> = _mode

    /** Apps that ship with the launcher. */
    private val bundled: List<PermissionManifest> = container.bundledApps

    /** Where the diagnostics appear inside a container that is granted them. */
    private fun shortcutManifest(s: Shortcut) = s.toManifest(container.diagnostics.dir)

    /** Bundled apps, those installed from the store and the user's shortcuts, wherever they're installed. */
    private val entries: StateFlow<List<PermissionManifest>> =
        combine(container.registry.userApps, container.shortcuts.shortcuts) { user, shortcuts ->
            bundled + user.filterNot { u -> bundled.any { it.id == u.id } } + shortcuts.map(::shortcutManifest)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, bundled + container.shortcuts.shortcuts.value.map(::shortcutManifest))

    /** Of [entries]' programs, those in the picked Droidspaces container; null outside that mode or until checked. */
    private val _containerPrograms = MutableStateFlow<Set<String>?>(null)

    /** What the picked Droidspaces container has, for its menu; null in the other modes, which list every entry. */
    private val containerMenu: StateFlow<ContainerMenu?> =
        combine(_mode, _containerPrograms, container.registry.installed, container.registry.flatpaks) { mode, programs, installed, flatpaks ->
            if (mode == BackendMode.DROIDSPACES) ContainerMenu(programs, installed, flatpaks) else null
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * The launcher's apps as their manifests describe them: [entries] plus the system's own menu
     * entries. A Droidspaces container lists only what it has, being the user's own system.
     */
    private val manifests: StateFlow<List<PermissionManifest>> =
        combine(entries, container.systemApps.apps, containerMenu) { all, system, menu ->
            val known = if (menu == null) all else all.filter(menu::has)
            known + newSystemApps(system, known)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, if (_mode.value == BackendMode.DROIDSPACES) emptyList() else entries.value)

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
        val status = _status.value ?: return
        // Each mode lists its own system's apps; chroot's is read through su.
        val su = status.su
        val dsRoot = droidspacesRoot(status)
        when {
            _mode.value == BackendMode.PROOT && status.prootRootfs ->
                viewModelScope.launch { container.systemApps.scan(paths.prootRootfs) }
            _mode.value == BackendMode.DROIDSPACES && su != null && dsRoot != null -> {
                val now = android.os.SystemClock.elapsedRealtime()
                if (!force && now - chrootScannedAt < 60_000) return
                chrootScannedAt = now
                viewModelScope.launch { container.systemApps.scanAsRoot(su, dsRoot, File(getApplication<Application>().cacheDir, "chroot-icons")) }
            }
            _mode.value == BackendMode.CHROOT && su != null && status.chrootRootfs == true -> {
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

    val catalog: StateFlow<CatalogState> = container.catalog.state
    val flathubCatalog: StateFlow<CatalogState> = container.flathub.state

    private val _storeSource = MutableStateFlow(
        runCatching { StoreSource.valueOf(app.getSharedPreferences("launcher", Context.MODE_PRIVATE).getString(KEY_STORE_SOURCE, null)!!) }
            .getOrDefault(StoreSource.DEBIAN),
    )
    /** Which store the Store tab shows. */
    val storeSource: StateFlow<StoreSource> = _storeSource

    private val _flathubReady = MutableStateFlow<Boolean?>(null)
    /** Whether Flathub is set up in the active container; null until checked. */
    val flathubReady: StateFlow<Boolean?> = _flathubReady

    /**
     * The Flathub apps installed from the store (they have launcher entries) whose files are in
     * the active container, by Flathub id.
     */
    val flathubInstalled: StateFlow<Set<String>> = combine(container.registry.userApps, container.registry.flatpaks) { list, present ->
        list.mapNotNull { it.flatpak?.app }.filter { present == null || it in present }.toSet()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _flathubFsync = MutableStateFlow(
        app.getSharedPreferences("launcher", Context.MODE_PRIVATE).getBoolean(KEY_FLATHUB_FSYNC, true),
    )
    /** Whether Flathub installs flush each file to storage: safe, and slow (PRoot above all). */
    val flathubFsync: StateFlow<Boolean> = _flathubFsync

    /** Tessera's stand-in for bubblewrap, which Flathub installs run in its place. */
    private val bwrapStandIn by lazy { getApplication<Application>().assets.open("flatpak/bwrap.sh").reader().use { it.readText() } }

    /** A Flathub install of [id], as the settings and the stand-in for bubblewrap have it. */
    private fun flathubInstallScript(id: String) = Flatpak.installScript(id, _flathubFsync.value, bwrapStandIn)

    fun setFlathubFsync(on: Boolean) {
        _flathubFsync.value = on
        prefs.edit().putBoolean(KEY_FLATHUB_FSYNC, on).apply()
    }

    fun setStoreSource(source: StoreSource) {
        _storeSource.value = source
        prefs.edit().putString(KEY_STORE_SOURCE, source.name).apply()
        openStore()
    }
    val installedPackages: StateFlow<Set<String>?> = container.registry.installed

    private val _status = MutableStateFlow<HostStatus?>(null)
    val status: StateFlow<HostStatus?> = _status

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

    /** A destructive agent call waiting for the user's answer, or null. */
    private val _agentApproval = MutableStateFlow<ApprovalRequest?>(null)
    val agentApproval: StateFlow<ApprovalRequest?> = _agentApproval

    /** Bumped whenever the permission policy changes, so the manager re-reads it. */
    private val _agentPermissionRevision = MutableStateFlow(0)
    val agentPermissionRevision: StateFlow<Int> = _agentPermissionRevision

    val agentPermissions get() = container.agent.permissions

    /** Every tool the bridge exposes, for the manager. */
    fun agentTools(): List<AgentTool> = container.agent.registry.all()

    fun answerAgentApproval(decision: ApprovalDecision) {
        val request = _agentApproval.value ?: return
        when (decision) {
            ApprovalDecision.SESSION -> agentPermissions.grantSession(request.tool)
            ApprovalDecision.ALWAYS -> agentPermissions.setAccess(request.tool, ToolAccess.ALLOW)
            else -> Unit
        }
        request.answer.complete(decision)
        _agentApproval.value = null
        _agentPermissionRevision.value++
    }

    fun setAgentToolAccess(tool: String, access: ToolAccess) {
        agentPermissions.setAccess(tool, access)
        _agentPermissionRevision.value++
    }

    fun setAgentAllowAll(on: Boolean) {
        agentPermissions.setAllowAll(on)
        _agentPermissionRevision.value++
    }

    fun clearAgentSessionGrants() {
        agentPermissions.clearSession()
        _agentPermissionRevision.value++
    }

    fun resetAgentPermissions() {
        agentPermissions.reset()
        _agentPermissionRevision.value++
    }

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
        val status = _status.value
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
            appendLine("- Engine: ${_mode.value.label}${if (status?.su != null) " (root available)" else " (no root)"}")
            appendLine("- Privilege: su ${status?.su ?: "not found"}, Shizuku ${privilege.value?.shizuku?.name?.lowercase() ?: "not checked"}")
            appendLine("- Debian installed: PRoot ${status?.prootRootfs}, chroot ${status?.chrootRootfs}")
            if (_mode.value == BackendMode.DROIDSPACES) {
                val c = status?.droidspacesSelected
                appendLine("- Droidspaces: ${status?.droidspacesBinary ?: "not found"}, container ${c?.name ?: "none picked"}" +
                    (c?.let { " (${if (it.running) "running" else "stopped"}, Tessera's folders ${if (it.bridged) "bound" else "not bound"}, net ${it.config.netMode}, Android storage ${it.config.androidStorage})" } ?: ""))
                if (c != null) {
                    appendLine("- Container system: ${c.release?.label ?: "unknown"}${if (!c.supported) " (not supported: not Debian or Ubuntu)" else ""}, " +
                        "launch tools missing: ${c.missingTools?.joinToString()?.ifEmpty { "none" } ?: "unknown"}")
                }
            }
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

    private val agentStore = AgentStore(File(paths.filesDir, "agents.json"))

    /** Installed state, version and path of each agent, as last verified inside Linux. */
    private val _agents = MutableStateFlow(
        AgentSpecs.all.map { AgentInstallState(id = it.id, name = it.name) },
    )
    val agents: StateFlow<List<AgentInstallState>> = _agents

    /** The agent a launcher entry starts, when it is one of [AgentSpecs]. */
    fun agentFor(app: PermissionManifest): AgentSpec? {
        if (!Shortcut.isShortcut(app)) return null
        val s = container.shortcuts.shortcuts.value.firstOrNull { Shortcut.idOf(app) == it.id } ?: return null
        return AgentSpecs.byId(s.id) ?: s.provides.takeIf { it.isNotBlank() }?.let(AgentSpecs::byExecutable)
    }

    /** Setup refreshes the snapshot and the agents on entry, as the audit asks. */
    fun onSetupOpened() {
        viewModelScope.launch {
            refreshDiagnostics()
            refreshAgents()
        }
    }

    /**
     * Writes state.json (the structured snapshot `tessera.state` returns) and state.md, and keeps
     * the checks Setup shows. Returns the snapshot, or null when Linux hasn't been probed yet.
     */
    suspend fun refreshDiagnostics(): ReadinessSnapshot? = withContext(Dispatchers.IO) {
        if (_status.value == null) return@withContext null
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
        val status = _status.value
        val context = getApplication<Application>()
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val versionCode = when {
            info == null -> 0L
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> info.longVersionCode
            else -> info.versionCode.toLong()
        }
        val (installed, detail) = linuxState(status)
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
                backend = _mode.value.label,
                linuxInstalled = installed,
                linuxDetail = detail,
                su = status?.su,
                shizuku = privilege.value?.shizuku?.name?.lowercase() ?: "not checked",
                agentEnabled = com.daryan.tessera.agent.AgentBridge.enabled(context),
                toolCount = container.agent.registry.size,
                network = isOnline(context),
                snapshotError = snapshotError,
                agents = _agents.value.map {
                    AgentSummary(
                        id = it.id, name = it.name, installed = it.installed, version = it.version,
                        path = it.path, detected = it.detected, connected = it.connected,
                        verified = it.verified, error = it.error,
                    )
                },
                optionalProvider = _agents.value.firstOrNull { it.id == "hermes" }?.provider,
            ),
        )
    }

    private fun linuxState(status: HostStatus?): Pair<Boolean, String> = when (_mode.value) {
        BackendMode.PROOT -> (status?.prootRootfs == true) to
            if (status?.prootRootfs == true) "Debian at ${paths.prootRootfs}"
            else "Not installed in app storage."
        BackendMode.CHROOT -> (status?.chrootRootfs == true) to when {
            status?.chrootRootfs == true -> "Debian at ${paths.chrootRootfs.path}"
            status?.su == null -> "Root access not found, so it couldn't be checked."
            else -> "Not installed at ${paths.chrootRootfs.path}."
        }
        BackendMode.DROIDSPACES -> {
            val c = status?.droidspacesSelected
            (c != null) to (
                c?.let { "${it.name} (${it.release?.label ?: "unknown"}, ${if (it.running) "running" else "stopped"})" }
                    ?: "No Droidspaces container picked."
                )
        }
    }

    private fun isOnline(context: Context): Boolean? = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return null
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrNull()

    /** Checks each agent's exact executable, version and HOME inside Linux, without installing. */
    fun refreshAgents() {
        viewModelScope.launch {
            val engine = filesEngine(_status.value, _mode.value)
            val backend = engine.backend
            if (backend == null) {
                val why = engine.blocker ?: "Linux isn't ready"
                _agents.update { list ->
                    list.map { it.copy(installed = null, checkedAt = System.currentTimeMillis(), error = why) }
                }
                return@launch
            }
            val result = runCatching {
                GuestFiles.start(backend, paths, emptyList(), root = false, "agent-probe").use { files ->
                    files.run(AgentProbe.script())
                }
            }
            val output = result.getOrNull()
            if (output == null || !output.ok) {
                val why = output?.err?.trim()?.lineSequence()?.lastOrNull { it.isNotBlank() }
                    ?: result.exceptionOrNull()?.message ?: "The Linux shell didn't answer"
                _agents.update { list ->
                    list.map { it.copy(installed = null, checkedAt = System.currentTimeMillis(), error = why) }
                }
                return@launch
            }
            val values = AgentProbe.parse(output.text)
            val now = System.currentTimeMillis()
            _agents.update { list ->
                list.map { s -> AgentSpecs.byId(s.id)?.let { AgentProbe.apply(s, it, values, now) } ?: s }
            }
            _agents.value.forEach { s ->
                if (s.installed == true) {
                    agentStore.save(s.id, AgentRecord(s.path.orEmpty(), s.version.orEmpty(), s.home.orEmpty(), now))
                }
            }
            refreshDiagnostics()
        }
    }

    /** Installs an agent from Setup: packages first, then its official installer, then a check. */
    fun installAgent(id: String) {
        val spec = AgentSpecs.byId(id) ?: return
        val engine = filesEngine(_status.value, _mode.value)
        val backend = engine.backend
        if (backend == null) {
            setAgentError(id, engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            updateAgent(id) {
                it.copy(busy = true, error = null, log = "", startedAt = System.currentTimeMillis(), phase = "Installing packages")
            }
            val packageError = runCatching { ensureAgentPackages(spec, backend) }
                .getOrElse { it.message ?: "Installing ${spec.packages.joinToString()} failed" }
            if (packageError != null) {
                setAgentError(id, packageError)
                return@launch
            }
            runAgentInstall(spec, backend)
        }
    }

    /**
     * Installs [spec]'s packages through the queue (apt needs root), waiting for it, and returns
     * the failure message if it failed. Packages already present are left alone.
     */
    private suspend fun ensureAgentPackages(spec: AgentSpec, backend: ContainerBackend): String? {
        val have = container.registry.installed.value
        if (have != null && spec.packages.all { it in have }) return null
        val jobs = container.queue.jobs
        if (jobs.value.none { it.active && it.packages == spec.packages }) {
            container.queue.enqueue(
                spec.name, spec.packages, QueueAction.INSTALL, null, backend,
                fallback = debianFallback(),
            ) {}
        }
        appendAgentLog(spec.id, "Installing ${spec.packages.joinToString()}…\n")
        val finished = jobs.first { list -> list.none { it.active } }
        val job = finished.lastOrNull { it.packages == spec.packages }
        return (job?.state as? JobState.Failed)?.let { "Installing ${spec.packages.joinToString()}: ${it.message}" }
    }

    private suspend fun runAgentInstall(spec: AgentSpec, backend: ContainerBackend) {
        updateAgent(spec.id) { it.copy(busy = true, error = null, phase = "Running the installer") }
        appendAgentLog(
            spec.id,
            "Running the official installer. On a phone this can take 10–20 minutes; " +
                "its output appears as it runs.\n",
        )
        val pending = StringBuilder()
        var lastFlush = 0L
        fun flush(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (pending.isEmpty() || (!force && now - lastFlush < 250)) return
            appendAgentLog(spec.id, pending.toString())
            pending.setLength(0)
            lastFlush = now
        }
        val result = runCatching {
            GuestFiles.start(
                backend, paths, emptyList(), root = false,
                sessionId = "agent-install-${spec.id}", network = true,
            ).use { files ->
                val install = files.runStreaming(
                    "export PATH=\"\$HOME/.local/bin:\$HOME/.opencode/bin:\$HOME/.bun/bin:\$PATH\"\n" +
                        spec.installScript,
                ) { line ->
                    pending.append(line)
                    flush()
                }
                flush(force = true)
                if (install.err.isNotBlank()) appendAgentLog(spec.id, install.err)
                if (!install.ok) {
                    throw IOException("The installer exited ${install.status}: " + lastLine(install.err.ifBlank { install.text }))
                }
                updateAgent(spec.id) { it.copy(phase = "Verifying the executable") }
                val verify = files.run(AgentProbe.verifyScript(spec))
                appendAgentLog(spec.id, verify.text + verify.err)
                if (!verify.ok) {
                    throw IOException("Installed, but ${spec.executable} isn't runnable: " + lastLine(verify.text.ifBlank { verify.err }))
                }
                val probe = files.run(AgentProbe.script())
                AgentProbe.parse(verify.text) to AgentProbe.parse(probe.text)
            }
        }
        result.onSuccess { (verified, parsed) ->
            val now = System.currentTimeMillis()
            updateAgent(spec.id) { s ->
                val next = AgentProbe.apply(s, spec, parsed, now)
                next.copy(
                    busy = false,
                    startedAt = 0,
                    phase = null,
                    installed = true,
                    path = verified["PATH"]?.ifBlank { null } ?: next.path,
                    home = verified["HOME"]?.ifBlank { null } ?: next.home,
                    version = verified["VERSION"]?.ifBlank { null } ?: next.version,
                    detected = true,
                    error = null,
                )
            }
            _agents.value.firstOrNull { it.id == spec.id }?.let { s ->
                agentStore.save(spec.id, AgentRecord(s.path.orEmpty(), s.version.orEmpty(), s.home.orEmpty(), now))
            }
            viewModelScope.launch { refreshDiagnostics() }
        }.onFailure { e ->
            setAgentError(spec.id, e.message ?: "Install failed")
        }
    }

    /**
     * Registers Tessera in [spec]'s harness config and verifies it. For Hermes this means
     * `tessera-mcp install`, then `hermes mcp list` and `hermes mcp test tessera`; both must pass.
     */
    fun connectAgent(id: String) {
        val spec = AgentSpecs.byId(id) ?: return
        val engine = filesEngine(_status.value, _mode.value)
        val backend = engine.backend
        if (backend == null) {
            setAgentError(id, engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            updateAgent(id) { it.copy(busy = true, error = null) }
            val result = runCatching {
                GuestFiles.start(
                    backend, paths, emptyList(), root = false,
                    sessionId = "agent-connect-${spec.id}",
                ).use { files ->
                    val r = files.run(AgentProbe.connectScript(spec.harness))
                    appendAgentLog(id, "$ python3 /run/tessera/tessera-mcp install\n" + r.text + r.err)
                    if (!r.ok) throw IOException("Connecting failed: " + lastLine(r.err.ifBlank { r.text }))
                    r.text
                }
            }
            result.onSuccess { out ->
                val values = AgentProbe.parse(out)
                val connected = out.lineSequence().any { it.trim() == "CONNECTED" }
                val testExit = values["TEST_EXIT"]?.toIntOrNull()
                val verified = when (spec.harness) {
                    "hermes" -> connected && testExit == 0
                    else -> connected
                }
                val provider = values["DOCTOR_EXIT"]?.let { exit ->
                    if (exit == "0") "hermes doctor: all checks passed."
                    else "hermes doctor exited $exit; an optional provider (OpenRouter) may not be configured."
                }
                updateAgent(id) {
                    it.copy(
                        busy = false,
                        connected = connected,
                        verified = verified,
                        detected = true,
                        provider = provider ?: it.provider,
                        error = when {
                            !connected -> "Tessera isn't in ${spec.name}'s MCP config."
                            !verified -> "The server entry is there, but ${spec.name}'s own test failed; see the log."
                            else -> null
                        },
                    )
                }
                viewModelScope.launch { refreshDiagnostics() }
            }.onFailure { e ->
                setAgentError(id, e.message ?: "Connect failed")
            }
        }
    }

    private fun lastLine(text: String): String =
        text.trim().lineSequence().lastOrNull { it.isNotBlank() } ?: "no output"

    private fun updateAgent(id: String, change: (AgentInstallState) -> AgentInstallState) {
        _agents.update { list -> list.map { if (it.id == id) change(it) else it } }
    }

    private fun appendAgentLog(id: String, text: String) {
        if (text.isBlank()) return
        updateAgent(id) { it.copy(log = trimLog(it.log + text)) }
    }

    private fun setAgentError(id: String, message: String) {
        updateAgent(id) { it.copy(busy = false, error = message, installed = it.installed ?: false) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { container.diagnostics.recordFailure("Agent $id", message) }
        }
    }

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
        // Destructive agent calls wait here until the dialog answers; closing the app denies.
        container.agent.approvalHook = { request ->
            _agentApproval.value = request
            // The dialog is only visible with the launcher on screen; a notification brings it
            // back when the call arrives while another app (or a terminal) is in front.
            if (!MainActivity.resumed) notifyAgentApproval(request)
            request.answer.await()
            _agentApproval.value = null
            cancelAgentApprovalNotification()
        }
    }

    private fun notifyAgentApproval(request: ApprovalRequest) {
        val app = getApplication<Application>()
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(AGENT_CHANNEL, "Agent", NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val open = PendingIntent.getActivity(
            app, 0,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(app, AGENT_CHANNEL)
        } else {
            Notification.Builder(app)
        }
        manager.notify(
            AGENT_APPROVAL_ID,
            builder
                .setSmallIcon(app.applicationInfo.icon)
                .setContentTitle("Approve ${request.title}?")
                .setContentText("An agent wants to change this phone")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .build(),
        )
    }

    private fun cancelAgentApprovalNotification() {
        getApplication<Application>().getSystemService(NotificationManager::class.java)
            ?.cancel(AGENT_APPROVAL_ID)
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

    init {
        // Which of the launcher's programs the picked Droidspaces container has, for its menu
        // ([containerMenu]): again when it, its packages or the launcher's entries change.
        viewModelScope.launch {
            var lastRoot: String? = null
            // Not while a check runs (status null): the menu would blink back to dpkg's view.
            combine(_mode, _status.filterNotNull(), entries, container.registry.installed) { mode, s, list, installed ->
                val su = s.su
                val root = s.droidspacesSelected?.hostRoot
                val query = if (mode != BackendMode.DROIDSPACES || su == null || root == null) null
                else Triple(su, root, ContainerMenu.programsOf(list))
                // With the packages, so an install asks again: the same programs in the same
                // container was no change, and an app just installed stayed out of the menu.
                query?.let { it to installed }
            }.distinctUntilChanged().collectLatest { asked ->
                val q = asked?.first
                // Only the programs of this container count; another's would show what isn't here.
                if (q?.second != lastRoot) _containerPrograms.value = null
                lastRoot = q?.second
                if (q == null) return@collectLatest
                val (su, root, programs) = q
                withContext(Dispatchers.IO) { DroidspacesHost(su).existing(root, programs) }?.let { _containerPrograms.value = it }
            }
        }
    }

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

    // ---- programs installed from a terminal ------------------------------------------------

    private val programStore by lazy { ProgramStore(File(paths.filesDir, "programs.json")) }
    private val scanningPrograms = AtomicBoolean(false)
    private val scanAgain = AtomicBoolean(false)

    private val _newPrograms = MutableStateFlow<List<Program>>(emptyList())

    /** Executables a terminal session left behind, for [NewProgramsDialog] to offer once. */
    val newPrograms: StateFlow<List<Program>> = _newPrograms

    /** Every executable on the guest's PATH, for the shortcut dialog's program picker. */
    suspend fun programs(): List<Program> = files.programs(filesEngine(_status.value, _mode.value))

    /**
     * Compares PATH with the last scan. [announce] offers what appeared since; without it the
     * scan only keeps the snapshot current (the picker and the first run use that).
     */
    fun scanPrograms(announce: Boolean = false) {
        if (!scanningPrograms.compareAndSet(false, true)) {
            // A terminal that closes while the first scan runs still gets its offer.
            if (announce) scanAgain.set(true)
            return
        }
        viewModelScope.launch {
            try {
                var list: List<Program>? = null
                // A scan can lose the race with a container still shutting down, or with su;
                // trying again is cheaper than making the user open another terminal.
                for (attempt in 0..2) {
                    val result = runCatching { programs() }
                    list = result.getOrNull()
                    if (list != null) break
                    if (attempt < 2) delay(4_000)
                }
                if (list != null) {
                    val known = container.shortcuts.shortcuts.value
                    val paths = known.mapNotNull { it.executablePath }.toSet()
                    val provided = known.map { it.provides }.filter { it.isNotBlank() }.toSet()
                    val fresh = programStore.fresh(list).filterNot { it.path in paths || it.name in provided }
                    if (announce && fresh.isNotEmpty()) _newPrograms.value = fresh
                }
            } finally {
                scanningPrograms.set(false)
                if (scanAgain.compareAndSet(true, false)) scanPrograms(announce = true)
            }
        }
    }

    fun dismissNewPrograms() { _newPrograms.value = emptyList() }

    /** Puts [programs] on the launcher, skipping ones already there, and clears the offer. */
    fun addPrograms(programs: List<Program>) {
        val existing = container.shortcuts.shortcuts.value
        val taken = existing.map { it.command.trim() }.toSet()
        val paths = existing.mapNotNull { it.executablePath }.toSet()
        val provided = existing.map { it.provides }.filter { it.isNotBlank() }.toSet()
        programs.filterNot { it.command in taken || it.path in paths || it.name in provided }.forEach { program ->
            saveShortcut(
                Shortcut(
                    // Stable per executable: scanning again updates the tile instead of adding one.
                    id = Shortcut.idForPath(program.path),
                    name = program.name,
                    command = program.command,
                    description = program.path,
                    source = Shortcut.SOURCE_DISCOVERED,
                    advanced = Shortcut.isAdvancedProgram(program.name),
                    provides = program.name,
                ),
            )
        }
        _newPrograms.value = emptyList()
    }

    init {
        // A terminal can install anything by its own means. When one closes, see what appeared
        // on PATH and offer it; nothing here knows which installer ran.
        viewModelScope.launch {
            val running = mutableSetOf<String>()
            sessions.sessions.collect { list ->
                val now = list.filter { it.running && it.terminal != null }.mapTo(mutableSetOf()) { it.session.id }
                val started = now - running
                // A terminal opened before the startup baseline landed: take it now, while the
                // user is still typing, so what they install is still new when the shell closes.
                if (started.isNotEmpty() && !programStore.hasSnapshot()) scanPrograms()
                if (running.isNotEmpty() && (running - now).isNotEmpty()) scanPrograms(announce = true)
                running.clear()
                running.addAll(now)
            }
        }
    }

    /** Finds the package with [missing] and installs it, in the queue; false when no system is ready. */
    fun installMissing(app: PermissionManifest, missing: Missing): Boolean {
        val backend = backend() ?: return false
        if (blocker(_status.value, _mode.value) != null) return false
        val store = configStore(_status.value, _mode.value)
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
        val su = _status.value?.su
        if (_mode.value == BackendMode.CHROOT && su != null) container.installer.start(distro, su)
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
            val store = configStore(_status.value, _mode.value) ?: return@launch
            val backend = backend() ?: return@launch
            if (container.registry.installed.value == null) container.registry.refreshInstalled(store)
            val installed = container.registry.installed.value ?: return@launch
            val pkg = com.daryan.tessera.container.COMPOSITOR_PACKAGE
            if (pkg in installed || container.queue.jobs.value.any { it.active && pkg in it.packages }) return@launch
            container.queue.enqueue("Compositor ($pkg)", listOf(pkg), QueueAction.INSTALL, null, backend, fallback = debianFallback()) {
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
        val su = _status.value?.su ?: return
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
        val su = _status.value?.su ?: return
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

    private val _linuxUpdate = MutableStateFlow(LinuxUpdateState())
    val linuxUpdate: StateFlow<LinuxUpdateState> = _linuxUpdate

    /** Why Debian packages can't be checked or upgraded right now, or null when they can. */
    private fun linuxUpdateBlocker(): String? = when {
        _linuxUpdate.value.running || _linuxUpdate.value.checking -> "A Linux update is already going"
        container.installer.state.value.running -> "Wait for Linux to finish installing, or cancel it"
        container.queue.jobs.value.any { it.active } -> "Wait for the installs to finish, or cancel them"
        sessions.sessions.value.any { it.running } -> "Close running Linux apps first, then update"
        else -> null
    }

    /** Asks apt what it would upgrade; changes nothing but apt's own lists. */
    fun checkLinuxUpdates() {
        linuxUpdateBlocker()?.let { _messages.trySend(it); return }
        val engine = filesEngine(_status.value, _mode.value)
        val backend = engine.backend ?: run {
            _messages.trySend(engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            _linuxUpdate.value = _linuxUpdate.value.copy(checking = true, error = null)
            try {
                val result = runLinuxUpdate(backend, LinuxUpdate.checkScript(), "linux-update-check")
                _linuxUpdate.value = if (result.ok) {
                    _linuxUpdate.value.copy(
                        checking = false,
                        count = LinuxUpdate.count(result.text),
                        error = null,
                        log = trimLog(result.text + result.err),
                        checkedAt = System.currentTimeMillis(),
                    )
                } else {
                    _linuxUpdate.value.copy(
                        checking = false,
                        error = lastLine(result.err.ifBlank { result.text }),
                        log = trimLog(result.text + result.err),
                        checkedAt = System.currentTimeMillis(),
                    )
                }
            } catch (e: Exception) {
                _linuxUpdate.value = _linuxUpdate.value.copy(
                    checking = false,
                    error = e.message ?: "Couldn't check for updates",
                )
            }
        }
    }

    /**
     * Upgrades every installed Debian package in place, keeping files, home folders and installed
     * apps. `upgrade` never removes a package, so a held-back one stays installed; the count is
     * rechecked afterwards and shown, rather than claiming more than apt did.
     */
    fun updateLinux() {
        linuxUpdateBlocker()?.let { _messages.trySend(it); return }
        val engine = filesEngine(_status.value, _mode.value)
        val backend = engine.backend ?: run {
            _messages.trySend(engine.blocker ?: "Linux isn't ready")
            return
        }
        viewModelScope.launch {
            _linuxUpdate.value = _linuxUpdate.value.copy(running = true, checking = false, error = null, log = "")
            try {
                val result = runLinuxUpdate(backend, LinuxUpdate.updateScript(), "linux-update")
                val log = result.text + result.err
                if (!result.ok) {
                    _linuxUpdate.value = _linuxUpdate.value.copy(
                        running = false,
                        error = lastLine(result.err.ifBlank { result.text }),
                        log = trimLog(log),
                        checkedAt = System.currentTimeMillis(),
                    )
                    return@launch
                }
                val after = runCatching { runLinuxUpdate(backend, LinuxUpdate.checkScript(), "linux-update-check") }.getOrNull()
                val left = if (after?.ok == true) LinuxUpdate.count(after.text) else 0
                _linuxUpdate.value = _linuxUpdate.value.copy(
                    running = false,
                    count = left,
                    error = null,
                    log = trimLog(log),
                    checkedAt = System.currentTimeMillis(),
                )
                _messages.send(
                    if (left > 0) "Linux updated; $left package(s) are held back because apt would have to remove something"
                    else "Linux packages are up to date",
                )
                refreshDiagnostics()
            } catch (e: Exception) {
                _linuxUpdate.value = _linuxUpdate.value.copy(
                    running = false,
                    error = e.message ?: "Couldn't update Linux",
                )
            }
        }
    }

    private suspend fun runLinuxUpdate(backend: ContainerBackend, script: String, sessionId: String) =
        GuestFiles.start(
            backend, container.paths, emptyList(),
            root = _mode.value != BackendMode.PROOT,
            sessionId = sessionId, network = true,
        ).use { it.run(script) }

    /** A backup or a restore of the Linux system under way: which, and how much of the file is through. */
    data class BackupProgress(val restoring: Boolean, val bytes: Long)

    private val _backup = MutableStateFlow<BackupProgress?>(null)
    val backup: StateFlow<BackupProgress?> = _backup

    /** Why the Linux system can't be backed up or restored right now, or null when it can. */
    private fun backupBlocker(): String? = when {
        _backup.value != null -> "A backup or restore is already going"
        _mode.value == BackendMode.DROIDSPACES -> "Droidspaces keeps its own backups of its containers"
        container.installer.state.value.running || container.queue.jobs.value.any { it.active } -> "Wait for what's installing to finish first"
        sessions.sessions.value.any { it.running } -> "Close the Linux apps that are open first: their files change while they run"
        _mode.value == BackendMode.CHROOT && _status.value?.su == null -> "Root access not found"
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
            val chroot = _mode.value == BackendMode.CHROOT
            val su = _status.value?.su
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

    /** Puts the backup at [uri] back as the active engine's Linux system, replacing PRoot mode's. */
    fun restoreLinux(uri: android.net.Uri) {
        val backups = com.daryan.tessera.container.LinuxBackup
        viewModelScope.launch {
            backupBlocker()?.let { return@launch failed(it) }
            val chroot = _mode.value == BackendMode.CHROOT
            val su = _status.value?.su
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
            if (problem != null) failed(problem.message ?: "The restore failed") else _messages.send("Linux is restored")
            // Whatever happened, the system isn't what it was: look again.
            container.baseLibrariesChecked.clear()
            container.guiHelpersChecked.clear()
            refresh()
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
            add(tab("All", apps))
            val favs = favorites.mapNotNull { byId[it] }
            if (favs.isNotEmpty()) add(tab(FAVORITES_TAB, favs))
            // Always there, even empty: it's where new shortcuts are made.
            add(tab(SHORTCUTS_TAB, apps.filter { it.category == SHORTCUTS_TAB }))
            apps.map { it.category }.filter { it != SHORTCUTS_TAB }.distinct().sorted().forEach { cat ->
                add(tab(cat, apps.filter { it.category == cat }))
            }
            custom.forEach { t ->
                add(tab(t.name, apps.filter { it.id in t.appIds }, custom = true))
            }
        }
    }

    /** Reads su and Shizuku again (Setup, and after Shizuku's allow prompt). */
    fun refreshPrivilege() {
        privilege.value = Privilege.status(getApplication(), _status.value?.su)
    }

    /** Shows Shizuku's allow prompt; the answer arrives through [shizukuPermission]. */
    fun allowShizuku() = Privilege.requestPermission()

    override fun onCleared() {
        runCatching { container.agent.approvalHook = null }
        _agentApproval.value?.answer?.complete(ApprovalDecision.DENY)
        _agentApproval.value = null
        Privilege.stop()
        runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuPermission) }
        runCatching { rikka.shizuku.Shizuku.removeBinderReceivedListener(shizukuBinder) }
        super.onCleared()
    }

    fun refresh() {
        viewModelScope.launch {
            _status.value = null
            val s = withContext(Dispatchers.IO) {
                probe.probe().let { found ->
                    // A reinstalled Tessera starts on PRoot with no memory of the system an earlier
                    // copy left under /data/local; and a system removed behind the app's back leaves
                    // the saved mode pointing at nothing. Ask where the system really is, then follow
                    // it, so the launcher's tiles agree with what Setup reports.
                    val su = found.su
                    val chrootWorthAsking = su != null && (
                        _mode.value == BackendMode.CHROOT ||
                            (_mode.value == BackendMode.PROOT && !found.prootRootfs)
                        )
                    val checked = found.copy(
                        phantomProcessLimit = PhantomLimit.lifted(getApplication(), su) != true,
                        // Only when it may matter: it takes su, which settled PRoot users shouldn't be asked for.
                        chrootRootfs = if (chrootWorthAsking) su?.let(probe::chrootInstalled) else null,
                    )
                    when {
                        _mode.value == BackendMode.PROOT && !checked.prootRootfs && checked.chrootRootfs == true -> adoptMode(BackendMode.CHROOT)
                        _mode.value == BackendMode.CHROOT && checked.chrootRootfs == false && checked.prootRootfs -> adoptMode(BackendMode.PROOT)
                    }
                    // Likewise Droidspaces: its containers are found through su.
                    if (_mode.value == BackendMode.DROIDSPACES && su != null) discoverDroidspaces(checked, su) else checked
                }
            }
            _status.value = s
            // Take the PATH baseline as soon as Linux is ready, before the first terminal can
            // install anything; otherwise that first session's tools would become the baseline.
            if (!programStore.hasSnapshot() && blocker(s, _mode.value) == null) scanPrograms()
            refreshPrivilege()
            // If Droidspaces is the persisted mode, bring its selected, already-prepared container
            // up automatically. Do this once per selected name per ViewModel lifetime: refresh()
            // runs for many reasons, and a failed start must not create a retry loop.
            maybeAutoStartDroidspaces(s)
            // su answered (chroot mode found or didn't find its system): root was granted, so
            // the task manager may use it in PRoot mode too, without a prompt nobody asked for.
            if ((s.chrootRootfs != null || s.droidspacesContainers != null) && !rootGranted) {
                rootGranted = true
                prefs.edit().putBoolean(KEY_ROOT_GRANTED, true).apply()
            }
            if (s.su == null && _mode.value != BackendMode.PROOT) _mode.value = BackendMode.PROOT
            // Chroot sessions an earlier run of the app left behind (an update, being killed):
            // once a run, before anything starts. Only root can see them.
            if (_mode.value != BackendMode.PROOT && s.su != null && !container.chrootSwept && sessions.sessions.value.none { it.running }) {
                container.chrootSwept = true
                withContext(Dispatchers.IO) { ProcessTree.killSessionAsRoot(s.su, null) }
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
            if (_mode.value == BackendMode.CHROOT && s.su != null && s.chrootRootfs == true && GpuDriver.available(getApplication())) {
                withContext(Dispatchers.IO) { GpuDriver.installAsRoot(getApplication(), paths.chrootRootfs, s.su) }
            }
            if (_mode.value == BackendMode.CHROOT && s.su != null && s.chrootRootfs == true && ThemePack.bundle.available(getApplication())) {
                withContext(Dispatchers.IO) { ThemePack.bundle.installAsRoot(getApplication(), paths.chrootRootfs, s.su) }
            }
            // A Droidspaces container Tessera was set up in: the same driver and theme files.
            val dsRoot = droidspacesRoot(s)
            if (dsRoot != null && s.su != null && GpuDriver.available(getApplication())) {
                withContext(Dispatchers.IO) { GpuDriver.installAsRoot(getApplication(), File(dsRoot), s.su) }
            }
            if (dsRoot != null && s.su != null && ThemePack.bundle.available(getApplication())) {
                withContext(Dispatchers.IO) { ThemePack.bundle.installAsRoot(getApplication(), File(dsRoot), s.su) }
            }
            addBaseLibraries()
            addMissingGuiHelpers()
            configStore(_status.value, _mode.value)?.let { container.registry.refreshInstalled(it) }
            scanSystemApps(force = true)
        }
    }

    /**
     * Queues the libraries apps expect ([BASE_LIBRARIES]) that the container lacks: right
     * after Linux is installed, and once for systems installed before them.
     */
    private suspend fun addBaseLibraries() {
        if (checkKey() in container.baseLibrariesChecked) return
        val store = configStore(_status.value, _mode.value) ?: return
        val backend = backend() ?: return
        container.registry.refreshInstalled(store)
        // Unread (no Linux yet, or dpkg's status unreadable): check again next time.
        val installed = container.registry.installed.value ?: return
        container.baseLibrariesChecked += checkKey()
        val missing = missingPackages(BASE_LIBRARIES, installed)
        if (missing.isEmpty()) return
        // Names are Debian 13's; what another release or a derivative lacks is skipped.
        container.queue.enqueue("Graphics and app libraries", missing, QueueAction.INSTALL, null, backend, optional = missing.toSet(), fallback = debianFallback()) {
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
        val store = configStore(_status.value, _mode.value) ?: return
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
        container.queue.enqueue("Sound, keyboard and theme helpers", missing, QueueAction.INSTALL, null, backend, optional = missing.toSet(), fallback = debianFallback()) {
            container.registry.refreshInstalled(store)
        }
    }

    // ---------------------------------------------------------------- Droidspaces

    private val _containerBusy = MutableStateFlow<String?>(null)

    // Prevent repeated refreshes from repeatedly trying to start a container that failed to start.
    // This resets with the ViewModel, so the persisted selection is auto-started on the next app launch.
    private val autoStartAttempted = mutableSetOf<String>()

    /** What the Droidspaces container is doing now ("Starting web"), while it does it. */
    val containerBusy: StateFlow<String?> = _containerBusy

    /** Where the running, set-up Droidspaces container's files are, as root sees them; null when there's no such. */
    private fun droidspacesRoot(status: HostStatus): String? =
        if (_mode.value == BackendMode.DROIDSPACES) status.droidspacesSelected?.takeIf { it.running && it.bridged }?.hostRoot else null

    /**
     * Whether installs may take what the system lacks from Debian 13 ([QueueJob.fallback]): a
     * Droidspaces container whose system Debian 13's packages fit ([GuestRelease.takesDebianFallback]).
     */
    private fun debianFallback(): Boolean =
        _mode.value == BackendMode.DROIDSPACES && _status.value?.droidspacesSelected?.release?.takesDebianFallback == true

    /** What the first-run checks of libraries and helpers are remembered under: per container in Droidspaces mode. */
    private fun checkKey(): String =
        if (_mode.value == BackendMode.DROIDSPACES) "DROIDSPACES:${_status.value?.droidspacesName}" else _mode.value.name

    /**
     * [status] with Droidspaces' containers found through [su]. The one the user picked stays
     * picked while it exists; with none picked, a single container is picked for them. Blocks.
     */
    private fun discoverDroidspaces(status: HostStatus, su: String): HostStatus {
        val host = DroidspacesHost(su)
        val binary = host.binary() ?: return status.copy(droidspacesContainers = emptyList(), droidspacesName = null)
        val found = host.containers(binary, Droidspaces.bridgeBinds(paths)) ?: return status.copy(droidspacesBinary = binary, droidspacesContainers = emptyList())
        val chosen = prefs.getString(KEY_DS_CONTAINER, null)
        val name = chosen?.takeIf { c -> found.any { it.name == c } } ?: found.singleOrNull()?.name
        if (name != null && name != chosen) prefs.edit().putString(KEY_DS_CONTAINER, name).apply()
        return status.copy(droidspacesBinary = binary, droidspacesContainers = found, droidspacesName = name)
    }

    private fun maybeAutoStartDroidspaces(status: HostStatus) {
        if (_mode.value != BackendMode.DROIDSPACES || status.su == null || status.droidspacesBinary == null) return
        val target = status.droidspacesSelected ?: return
        // Don't start an unprepared container: without Tessera's bridge binds it cannot launch apps.
        if (target.running || !target.bridged || !target.supported || _containerBusy.value != null) return
        if (!autoStartAttempted.add(target.name)) return
        startContainer()
    }

    /** Uses [name] for Linux apps in Droidspaces mode. Each container is its own system: it's checked, and what's installed in it. */
    fun selectContainer(name: String) {
        prefs.edit().putString(KEY_DS_CONTAINER, name).apply()
        _flathubReady.value = null
        refresh()
    }

    fun startContainer() = controlContainer("Starting") { host, binary, c -> host.start(binary, c.name) }

    /** Installs what Tessera's launch script needs in the picked, running container ([Droidspaces.LAUNCH_TOOLS]). */
    fun installContainerTools() = controlContainer("Installing util-linux in") { host, binary, c -> host.installLaunchTools(binary, c.name) }

    fun stopContainer() = controlContainer("Stopping") { host, binary, c -> host.stop(binary, c.name) }

    /**
     * Shares Tessera's folders into the picked container (its saved config) and restarts it if it
     * runs: Droidspaces binds folders when a container boots, not into a running one.
     */
    fun prepareContainer() = controlContainer("Setting up") { host, binary, c ->
        host.prepare(binary, c.name, Droidspaces.bridgeBinds(paths), restart = c.running)
    }

    private fun controlContainer(verb: String, action: (DroidspacesHost, String, DroidspacesContainer) -> DroidspacesHost.Result) {
        val s = _status.value ?: return
        val su = s.su
        val binary = s.droidspacesBinary
        val target = s.droidspacesSelected
        if (su == null || binary == null || target == null || _containerBusy.value != null) return
        viewModelScope.launch {
            _containerBusy.value = "$verb ${target.name}"
            val result = withContext(Dispatchers.IO) { action(DroidspacesHost(su), binary, target) }
            if (!result.ok) {
                failed("$verb ${target.name} failed: ${result.output.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: "Droidspaces gave no reason"}")
            }
            _containerBusy.value = null
            refresh()
        }
    }

    fun setMode(mode: BackendMode) {
        adoptMode(mode)
        // Each mode has its own system: check it, and what's installed in it.
        refresh()
    }

    /** Saves [mode] and forgets the last system's Flathub answer; callers still need a [refresh]. */
    private fun adoptMode(mode: BackendMode) {
        _mode.value = mode
        // Each mode's system has its own Flathub setup.
        _flathubReady.value = null
        prefs.edit().putString(KEY_MODE, mode.name).apply()
    }

    fun backend(mode: BackendMode = _mode.value): ContainerBackend? = when (mode) {
        BackendMode.PROOT -> container.proot()
        BackendMode.CHROOT -> _status.value?.su?.let { container.chroot(it) }
        BackendMode.DROIDSPACES -> _status.value?.let { s ->
            val target = s.droidspacesSelected
            val binary = s.droidspacesBinary
            // Only a running container that has Tessera's folders: apps start inside it.
            if (s.su != null && binary != null && target != null && target.running && target.bridged) {
                container.droidspaces(s.su, binary, target)
            } else null
        }
    }

    /** Why [mode] cannot launch apps yet, or null when it can. */
    fun blocker(status: HostStatus?, mode: BackendMode): String? = when {
        status == null -> "Checking the system"
        mode == BackendMode.PROOT && !status.prootBinary -> "PRoot isn't bundled in this build yet"
        mode == BackendMode.PROOT && !status.prootRootfs -> "No Linux system installed yet"
        mode == BackendMode.CHROOT && status.su == null -> "Root access not found"
        mode == BackendMode.CHROOT && status.chrootRootfs == false -> "No Linux system for chroot mode yet"
        mode == BackendMode.DROIDSPACES && status.su == null -> "Root access not found"
        mode == BackendMode.DROIDSPACES && status.droidspacesContainers == null -> "Checking Droidspaces"
        mode == BackendMode.DROIDSPACES && status.droidspacesBinary == null -> "Droidspaces isn't installed"
        mode == BackendMode.DROIDSPACES && status.droidspacesContainers?.isEmpty() == true -> "No Droidspaces containers found"
        mode == BackendMode.DROIDSPACES && status.droidspacesSelected == null -> "Pick a Droidspaces container in Setup"
        mode == BackendMode.DROIDSPACES && status.droidspacesSelected?.supported == false ->
            "Tessera can't use ${status.droidspacesSelected?.release?.label} containers yet; pick a Debian or Ubuntu one in Setup"
        mode == BackendMode.DROIDSPACES && status.droidspacesSelected?.bridged != true -> "Set the container up for Tessera in Setup"
        mode == BackendMode.DROIDSPACES && status.droidspacesSelected?.running != true -> "${status.droidspacesName} is stopped; start it in Setup"
        mode == BackendMode.DROIDSPACES && !status.droidspacesSelected?.missingTools.isNullOrEmpty() ->
            "${status.droidspacesName} lacks ${status.droidspacesSelected?.missingTools?.joinToString()}; install them in Setup"
        else -> null
    }

    /**
     * Whether [app] is installed in the container. Null when that can't be checked: chroot
     * rootfs isn't readable by the app, or the manifest names no packages.
     */
    fun installed(app: PermissionManifest, status: HostStatus?, mode: BackendMode): Boolean? = when {
        // A Flathub app's entry is shared by both engines; its files may be in the other's system.
        app.flatpak != null -> container.registry.flatpaks.value?.let { app.flatpak.app in it }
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

    /**
     * Where the side menu's config files are read and written for [mode], or null when that
     * container isn't available (PRoot rootfs not installed, or no root for chroot).
     */
    fun configStore(status: HostStatus?, mode: BackendMode): ConfigStore? = when {
        status == null -> null
        mode == BackendMode.PROOT && status.prootRootfs -> DirectConfigStore(paths.prootRootfs)
        mode == BackendMode.CHROOT && status.su != null -> SuConfigStore(status.su, paths.chrootRootfs.path)
        // The container's files as root sees them; its normal user is the app's own uid.
        mode == BackendMode.DROIDSPACES && status.su != null ->
            status.droidspacesSelected?.hostRoot?.let { SuConfigStore(status.su, it, android.os.Process.myUid()) }
        else -> null
    }

    /** Loads the store catalog for the active container's release, and what it has installed. */
    fun openStore(refresh: Boolean = false) {
        val store = configStore(_status.value, _mode.value)
        if (_storeSource.value == StoreSource.FLATHUB) {
            viewModelScope.launch {
                val ready = checkFlathub(store)
                if (ready) container.flathub.load(refresh)
            }
            return
        }
        viewModelScope.launch {
            // The catalog of the system apps install into: Debian's, or Ubuntu's for Ubuntu.
            val release = GuestRelease.parse(
                runCatching { store?.read("/etc/os-release") ?: store?.read("/usr/lib/os-release") }.getOrNull(),
            )
            val arch = StoreCatalog.debianArch(Build.SUPPORTED_ABIS.first())
            container.catalog.load(CatalogSource.forRelease(release, arch), arch, refresh)
            container.registry.refreshInstalled(store)
        }
    }

    fun storeIcon(app: StoreApp) =
        if (app.source == StoreSource.FLATHUB) container.flathub.iconFile(app) else container.catalog.iconFile(app)

    /** [app]'s icon, downloading it first for catalogs that don't pack them (Flathub's). */
    suspend fun loadStoreIcon(app: StoreApp): File? =
        if (app.source == StoreSource.FLATHUB) container.flathub.icon(app) else container.catalog.iconFile(app)

    /** What [app]'s jobs are called in the install queue's package lists. */
    fun storeJobKey(app: StoreApp) = if (app.source == StoreSource.FLATHUB) flatpakJob(app.id) else app.pkg

    /** Flathub's setup job, while it's waiting or running. */
    fun flathubSetupJob(jobs: List<QueueJob>) = jobs.lastOrNull { FLATHUB_SETUP in it.packages }

    /** Whether Flathub is set up in the active container (flatpak and its remote); also updates [flathubReady]. */
    private suspend fun checkFlathub(store: ConfigStore?): Boolean {
        val ready = store != null && Flatpak.isSetUp(runCatching { store.read(Flatpak.REPO_CONFIG) }.getOrNull())
        _flathubReady.value = ready
        return ready
    }

    /**
     * Sets Flathub up in the active container, once: flatpak, the Flathub remote and the GUI
     * helpers, in the install queue. Then its catalog loads. False when no container is ready.
     */
    fun setupFlathub(): Boolean {
        val backend = backend() ?: return false
        if (blocker(_status.value, _mode.value) != null) return false
        val store = configStore(_status.value, _mode.value)
        container.queue.enqueue(
            "Flathub", listOf(FLATHUB_SETUP), QueueAction.INSTALL, null, backend,
            script = Flatpak.setupScript(GUI_HELPER_PACKAGES),
        ) {
            if (checkFlathub(store)) container.flathub.load()
            container.registry.refreshInstalled(store)
        }
        return true
    }

    /** [app]'s screenshots, downloaded; empty when there are none. */
    suspend fun storeScreenshots(app: StoreApp): List<File> = container.screenshots.forApp(app)

    val queue: StateFlow<List<QueueJob>> = container.queue.jobs
    val showAppRequests = container.showAppRequests
    val launchRequests = container.launchRequests

    /**
     * Queues a store app's install; it runs in the background after any before it, and its
     * launcher entry is added when apt succeeds. False when no container is ready.
     */
    fun storeInstall(app: StoreApp): Boolean {
        val backend = backend() ?: return false
        if (blocker(_status.value, _mode.value) != null) return false
        val store = configStore(_status.value, _mode.value)
        if (app.source == StoreSource.FLATHUB) {
            if (!Flatpak.validId(app.id) || store == null) return false
            container.queue.enqueue(
                app.name, listOf(flatpakJob(app.id)), QueueAction.INSTALL, container.flathub.iconFile(app)?.path, backend,
                script = flathubInstallScript(app.id), flatpakApp = app.id,
            ) { container.registry.registerFlatpak(app, store, container.flathub.icon(app)) }
            return true
        }
        // The helpers are a nicety: one the system lacks mustn't stop the app's own install.
        container.queue.enqueue(
            app.name, listOf(app.pkg) + GUI_HELPER_PACKAGES, QueueAction.INSTALL,
            container.catalog.iconFile(app)?.path, backend, optional = GUI_HELPER_PACKAGES.toSet(), fallback = debianFallback(),
        ) { store?.let { container.registry.register(app, it) } }
        return true
    }

    fun storeUninstall(app: StoreApp): Boolean {
        val backend = backend() ?: return false
        val store = configStore(_status.value, _mode.value)
        if (app.source == StoreSource.FLATHUB) {
            if (!Flatpak.validId(app.id)) return false
            container.queue.enqueue(
                app.name, listOf(flatpakJob(app.id)), QueueAction.REMOVE, container.flathub.iconFile(app)?.path, backend,
                script = Flatpak.uninstallScript(app.id, _flathubFsync.value),
            ) { container.registry.unregister(StoreRegistry.idFor(app), store) }
            return true
        }
        container.queue.enqueue(app.name, listOf(app.pkg), QueueAction.REMOVE, container.catalog.iconFile(app)?.path, backend) {
            container.registry.unregister(app, store)
        }
        return true
    }

    /**
     * Queues removing a launcher app's packages. Store apps also leave the launcher; bundled
     * ones stay, offering Install again. False when there's nothing to remove.
     */
    fun uninstall(app: PermissionManifest): Boolean {
        app.flatpak?.let { ref ->
            val backend = backend() ?: return false
            val store = configStore(_status.value, _mode.value)
            if (!Flatpak.validId(ref.app)) return false
            container.queue.enqueue(
                app.name, listOf(flatpakJob(ref.app)), QueueAction.REMOVE, app.iconFile, backend,
                script = Flatpak.uninstallScript(ref.app, _flathubFsync.value),
            ) { container.registry.unregister(app.id, store) }
            return true
        }
        com.daryan.tessera.container.AppImages.dirOf(app)?.let { dir ->
            val backend = backend() ?: return false
            val store = configStore(_status.value, _mode.value)
            val slug = dir.substringAfterLast('/')
            container.queue.enqueue(
                app.name, listOf(appImageJob(slug)), QueueAction.REMOVE, app.iconFile, backend,
                script = com.daryan.tessera.container.AppImages.removeScript(slug),
            ) { container.registry.unregister(app.id, store) }
            return true
        }
        if (app.packages.isEmpty()) return false
        val backend = backend() ?: return false
        val store = configStore(_status.value, _mode.value)
        val fromStore = container.registry.isStoreApp(app.id)
        container.queue.enqueue(app.name, app.packages, QueueAction.REMOVE, app.iconFile, backend) {
            if (fromStore) container.registry.unregister(app.id, store) else container.registry.refreshInstalled(store)
            scanSystemApps(force = true)
        }
        return true
    }

    /**
     * Uninstalls an app found in the container's menus: its package is looked up from dpkg's
     * file lists first. False when there's no container or no owning package.
     */
    suspend fun uninstallSystemApp(app: PermissionManifest): Boolean {
        val su = _status.value?.su
        val dsRoot = _status.value?.let(::droidspacesRoot)
        val pkg = (
            when {
                _mode.value == BackendMode.CHROOT && su != null -> container.systemApps.packageOfAsRoot(app, su, paths.chrootRootfs.path)
                _mode.value == BackendMode.DROIDSPACES -> if (su != null && dsRoot != null) container.systemApps.packageOfAsRoot(app, su, dsRoot) else null
                else -> container.systemApps.packageOf(app, paths.prootRootfs)
            }
        ) ?: return false
        return uninstall(app.copy(packages = listOf(pkg)))
    }

    fun cancelJob(id: Int) = container.queue.cancel(id)

    fun clearFinishedJobs() = container.queue.clearFinished()

    fun retryJob(id: Int) = container.queue.retry(id)

    /** Queues the packages behind a launcher app that isn't installed yet. */
    fun install(app: PermissionManifest): Boolean {
        val backend = backend() ?: return false
        val store = configStore(_status.value, _mode.value)
        app.flatpak?.let { ref ->
            if (!Flatpak.validId(ref.app) || store == null) return false
            container.queue.enqueue(
                app.name, listOf(flatpakJob(ref.app)), QueueAction.INSTALL, app.iconFile, backend,
                script = flathubInstallScript(ref.app), flatpakApp = ref.app,
            ) { container.registry.reresolveFlatpak(app, store) }
            return true
        }
        val helpers = if (app.gui) GUI_HELPER_PACKAGES.filterNot { it in app.packages } else emptyList()
        container.queue.enqueue(app.name, app.packages + helpers, QueueAction.INSTALL, app.iconFile, backend, optional = helpers.toSet(), fallback = debianFallback()) {
            container.registry.refreshInstalled(store)
        }
        return true
    }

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

    /**
     * Opens a terminal in [dir]: the Terminal app's, or the root shell's when [root]. A folder
     * of the phone's storage is shared with it for the occasion.
     */
    fun terminalIn(dir: String, root: Boolean, onLaunched: (RunningSession) -> Unit) {
        val base = apps.value.firstOrNull { it.id == if (root) "root-shell" else "bash" } ?: return
        val grants = if (GuestFiles.onAndroid(dir)) base.permissions.filesystem + FsGrant(dir) else base.permissions.filesystem
        val app = base.copy(
            exec = listOf("/bin/bash", "-c", "cd \"\$1\" && exec /bin/bash -l", "bash", dir),
            permissions = base.permissions.copy(filesystem = grants),
        )
        launch(app, onLaunched)
    }

    /** The launcher's entry for a Linux app that opens files, so it runs with its own permissions. */
    fun linuxAppFor(desktopFile: String, entry: com.daryan.tessera.store.DesktopEntry): PermissionManifest? {
        val id = com.daryan.tessera.store.SystemApps.manifestFor(desktopFile, entry, null).id
        val program = entry.exec.firstOrNull()?.substringAfterLast('/')
        return apps.value.firstOrNull { it.id == id }
            ?: apps.value.firstOrNull { program != null && !com.daryan.tessera.Shortcut.isShortcut(it) && it.exec.firstOrNull()?.substringAfterLast('/') == program }
    }

    /** Starts [opener] on [path]; a folder of the phone's storage is shared with it for the occasion. */
    /** The app a Linux handler is: its launcher entry when it has one. */
    fun appFor(opener: com.daryan.tessera.ui.LinuxOpener): PermissionManifest =
        opener.app ?: com.daryan.tessera.store.SystemApps.manifestFor(opener.desktopFile, opener.entry, null)

    /** A running session of [app], which a second copy of it might not start beside. */
    fun runningCopy(app: PermissionManifest): RunningSession? =
        sessions.sessions.value.firstOrNull { it.running && sameApp(it.app, app) }

    /** What a [kind] widget can start, of what's installed. */
    fun widgetTargets(kind: WidgetKind): List<PermissionManifest> =
        widgetTargets(kind, apps.value) { installed(it, _status.value, _mode.value) }

    /** Every app "All apps" offers: what's installed, by name. */
    fun openableApps(): List<PermissionManifest> =
        openableApps(apps.value) { installed(it, _status.value, _mode.value) }

    /** Starts [base] with [args]: files, or an address, which needs no folder shared. */
    fun openInLinux(base: PermissionManifest, args: List<String>, onLaunched: (RunningSession) -> Unit) {
        val dirs = args.filter { it.startsWith("/") }.map { it.substringBeforeLast('/').ifEmpty { "/" } }.distinct()
        val grants = base.permissions.filesystem + dirs.filter { dir ->
            GuestFiles.onAndroid(dir) && base.permissions.filesystem.none { it.mountAt == dir }
        }.map { FsGrant(it) }
        launch(base.copy(exec = base.exec + args, permissions = base.permissions.copy(filesystem = grants)), onLaunched)
    }

    val sharedRequests = container.sharedRequests

    /**
     * Gets what another app shared ready to open: its files copied into Linux, and the Linux apps
     * that can take it. Throws, with a message for the user, when Linux can't take it.
     */
    suspend fun prepareShared(shared: com.daryan.tessera.files.SharedIn): com.daryan.tessera.ui.SharedReady {
        blocker(_status.value, _mode.value)?.let { throw java.io.IOException(it) }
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
    fun installDeb(entry: com.daryan.tessera.files.FileEntry, info: com.daryan.tessera.files.DebInfo) {
        viewModelScope.launch {
            val backend = backend()
            val problem = blocker(_status.value, _mode.value)
            if (backend == null || problem != null) {
                failed(problem ?: "Linux isn't ready")
                return@launch
            }
            val staged = runCatching { files.stageDeb(entry, info) }.getOrElse {
                failed(it.message ?: "Couldn't get ${entry.name} ready")
                return@launch
            }
            val store = configStore(_status.value, _mode.value)
            container.queue.enqueue(info.pkg, listOf(staged), QueueAction.INSTALL, null, backend) {
                files.removeStaged(staged)
                container.registry.refreshInstalled(store)
                scanSystemApps(force = true)
            }
            _messages.send("Installing ${info.pkg}; follow it under Installs")
        }
    }

    /** install.sh, which unpacks an AppImage in the install queue. */
    private val appImageInstaller by lazy { getApplication<Application>().assets.open("appimage/install.sh").reader().use { it.readText() } }

    /**
     * Queues installing the app in a .flatpak file from the Files tab (#24): flatpak installs it
     * with its runtime from Flathub, then it gets a launcher entry like a Flathub app.
     */
    fun installFlatpakBundle(entry: com.daryan.tessera.files.FileEntry, info: com.daryan.tessera.files.FlatpakBundleInfo) {
        viewModelScope.launch {
            val backend = backend()
            val problem = blocker(_status.value, _mode.value)
            val store = configStore(_status.value, _mode.value)
            if (backend == null || problem != null || store == null) {
                failed(problem ?: "Linux isn't ready")
                return@launch
            }
            if (!checkFlathub(store)) {
                failed("Set up Flathub first, in the Store: it brings flatpak, and the runtime this app needs comes from it")
                return@launch
            }
            val staged = runCatching { files.stage(entry, "${info.id}.flatpak") }.getOrElse {
                failed(it.message ?: "Couldn't get ${entry.name} ready")
                return@launch
            }
            container.queue.enqueue(
                info.id.substringAfterLast('.'), listOf(flatpakJob(info.id)), QueueAction.INSTALL, null, backend,
                script = Flatpak.bundleInstallScript(staged, info.id, _flathubFsync.value, bwrapStandIn), flatpakApp = info.id,
            ) {
                val desktop = files.readSmall(Flatpak.desktopFile(info.id))
                val icon = files.firstPng(Flatpak.iconCandidates(info.id))
                if (!container.registry.registerFlatpakBundle(info.id, store, desktop, icon)) {
                    failed("${info.id} was installed, but its files weren't found to add it to the launcher")
                }
            }
            _messages.send("Installing ${info.id}; follow it under Installs")
        }
    }

    /**
     * Queues adding an AppImage from the Files tab to the launcher (#9): unpacked once into
     * Linux, then an app like any other, with its own icon and permissions.
     */
    fun installAppImage(entry: com.daryan.tessera.files.FileEntry) {
        viewModelScope.launch {
            val backend = backend()
            val problem = blocker(_status.value, _mode.value)
            val store = configStore(_status.value, _mode.value)
            if (backend == null || problem != null || store == null) {
                failed(problem ?: "Linux isn't ready")
                return@launch
            }
            val images = com.daryan.tessera.container.AppImages
            val slug = images.slug(entry.name)
            val title = images.title(entry.name)
            val staged = runCatching { files.stage(entry, "$slug.AppImage") }.getOrElse {
                failed(it.message ?: "Couldn't get ${entry.name} ready")
                return@launch
            }
            container.queue.enqueue(
                title, listOf(appImageJob(slug)), QueueAction.INSTALL, null, backend,
                script = images.installScript(appImageInstaller, staged, slug),
            ) {
                val app = container.registry.registerAppImage(slug, title, store)
                _reopen.send(app)
            }
            _messages.send("Adding $title; follow it under Installs")
        }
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
        val usb = getApplication<Application>().getSystemService(android.hardware.usb.UsbManager::class.java)
        val plugged = usb?.deviceList?.values?.map { it.deviceName }.orEmpty().filter { it.startsWith(UsbBridge.USB_PATH) }
        return app.copy(permissions = app.permissions.copy(devices = (app.permissions.devices + plugged).distinct()))
    }

    /**
     * Turns on adb to this phone for [app] ([PhoneAdb]); where it listens, or null, said why,
     * when it can't be. The app opens either way.
     */
    private suspend fun phoneAdb(app: PermissionManifest, backend: ContainerBackend): String? {
        val su = _status.value?.su
        // Shizuku started as root can do what su does; started with adb it cannot restart adbd.
        val root = su != null || Privilege.status(getApplication(), su).shizuku == Privilege.ShizukuState.Root
        val problem = when {
            !root -> "needs root, or Shizuku running as root"
            backend is DroidspacesBackend -> "not available in Droidspaces containers yet"
            // A chroot app without network has a network of its own, and the phone isn't in it.
            backend is ChrootBackend && !app.permissions.network -> "needs the Network permission too"
            else -> null
        }
        if (problem != null) {
            failed("${app.name} can't control this phone: $problem")
            return null
        }
        val chroot = backend is ChrootBackend
        val result = withContext(Dispatchers.IO) {
            PhoneAdb.enable(getApplication(), su, if (chroot) paths.chrootRootfs else paths.prootRootfs, asRoot = chroot)
        }
        return when (result) {
            is PhoneAdb.Result.Ready -> result.address
            is PhoneAdb.Result.Failed -> null.also { failed("${app.name} can't control this phone: ${result.reason}") }
        }
    }

    /** Queues adb and fastboot when the container lacks them; apps that use them call this. */
    private suspend fun addAdbPackages() {
        val store = configStore(_status.value, _mode.value) ?: return
        val backend = backend() ?: return
        if (container.registry.installed.value == null) container.registry.refreshInstalled(store)
        val installed = container.registry.installed.value ?: return
        val missing = PhoneAdb.PACKAGES.filterNot { it in installed }
        if (missing.isEmpty() || container.queue.jobs.value.any { it.active && it.packages == missing }) return
        container.queue.enqueue("adb and fastboot", missing, QueueAction.INSTALL, null, backend, fallback = debianFallback()) {
            container.registry.refreshInstalled(store)
        }
        _messages.send("Installing adb and fastboot; follow it under Installs")
    }

    fun launch(app: PermissionManifest, onLaunched: (RunningSession) -> Unit) {
        val requested = app
        viewModelScope.launch {
            val backend = backend()
            val problem = blocker(_status.value, _mode.value)
            if (backend == null || problem != null) {
                failed(problem ?: "Backend unavailable")
                return@launch
            }
            val app = withDrives(requested).let { if (backend is ProotBackend) withPluggedInUsb(it) else it }
            // PRoot apps reach their USB devices through the bridge: open them first (this may
            // ask the user for each device's permission).
            val usb = if (backend is ProotBackend && app.permissions.devices.any { it.startsWith(UsbBridge.USB_PATH) }) {
                UsbBridge.open(getApplication(), app.permissions.devices).also { opened ->
                    if (opened.missing.isNotEmpty()) {
                        failed("${app.name}: couldn't open ${opened.missing.joinToString()} (unplugged, or permission refused)")
                    }
                }
            } else null
            if (backend is DroidspacesBackend) {
                val missing = backend.unreachableGrants(app)
                if (missing.isNotEmpty()) {
                    failed("${app.name} won't see ${missing.joinToString { it.mountAt }}: that isn't in the Droidspaces container (its Android storage option shares /storage/emulated/0)")
                }
            }
            if (app.permissions.adb || app.permissions.usb) addAdbPackages()
            val adb = if (app.permissions.adb) phoneAdb(app, backend) else null
            // Main thread: TerminalSession binds to the caller's Looper. Spawning is a quick fork.
            runCatching { sessions.launch(app, backend, usb, adb) }
                .onSuccess {
                    homeLayout.markUsed(app.id)
                    onLaunched(it)
                }
                .onFailure {
                    usb?.close()
                    failed("Couldn't start ${app.name}: ${it.message}")
                }
        }
    }

    /** Tells the user [message] and records it for diagnostics, so no failure shown is missing from a report. */
    private suspend fun failed(message: String) {
        withContext(Dispatchers.IO) { container.diagnostics.recordFailure("Shown to the user", message) }
        _messages.send(message)
    }

    private companion object {
        const val TAG = "Launcher"
        const val KEY_MODE = "backend_mode"
        const val KEY_DS_CONTAINER = "droidspaces_container"
        const val KEY_ROOT_GRANTED = "root_granted"
        const val KEY_STORE_SOURCE = "store_source"
        const val KEY_FLATHUB_FSYNC = "flathub_fsync"
        const val AGENT_CHANNEL = "agent"
        const val AGENT_APPROVAL_ID = 4300
        /** What stands for Flathub's setup and its apps in the install queue's package lists. */
        const val FLATHUB_SETUP = "flathub-setup"
        fun flatpakJob(id: String) = "flathub:$id"
        fun appImageJob(slug: String) = "appimage:$slug"
    }
}
