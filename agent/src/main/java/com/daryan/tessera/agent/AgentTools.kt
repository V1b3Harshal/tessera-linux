// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.container.carryShortcutRoot
import com.daryan.tessera.core.FsGrant
import com.daryan.tessera.container.ContainerBackend
import com.daryan.tessera.container.DisplayServer
import com.daryan.tessera.container.HostProbe
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.core.Permissions
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.ui.labs.DebloatRunner
import com.daryan.tessera.ui.labs.IntentRunner
import com.daryan.tessera.ui.labs.Lab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.daryan.tessera.core.DisplayViewer

/**
 * The tools themselves. Each one wraps something the app already does; none reimplements a
 * feature, so an agent and the UI cannot drift apart.
 */
internal fun registerAgentTools(bridge: AgentBridge) {
    val registry = bridge.registry
    val container = bridge.container
    val context = bridge.context

    val add = ToolRegistrar(bridge)

    // ---- what this phone is ---------------------------------------------------------------

    add(
        "tessera.info",
        "tessera",
        "Phone and Tessera info",
        "Version, Android release, root/Shizuku state, backend mode, Linux install state and running sessions.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val probe = withContext(Dispatchers.IO) { HostProbe(container.paths).probe() }
        val privilege = Privilege.status(context, probe.su)
        val mode = runCatching {
            BackendMode.valueOf(
                context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                    .getString("backend_mode", null)!!,
            )
        }.getOrDefault(BackendMode.PROOT)
        val chroot = withContext(Dispatchers.IO) {
            probe.su?.let { HostProbe(container.paths).chrootInstalled(it) }
        }
        JSONObject()
            .put(
                "app",
                JSONObject()
                    .put("package", context.packageName)
                    .put("version", bridge.versionName())
                    .put("versionCode", bridge.versionCode()),
            )
            .put(
                "android",
                JSONObject()
                    .put("release", Build.VERSION.RELEASE)
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("device", Build.DEVICE)
                    .put("model", Build.MODEL)
                    .put("manufacturer", Build.MANUFACTURER)
                    .put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: ""),
            )
            .put(
                "privilege",
                JSONObject()
                    .put("su", probe.su ?: JSONObject.NULL)
                    .put("shizuku", privilege.shizuku.name.lowercase())
                    .put("shizukuLabel", privilege.shizuku.label)
                    .put("backend", privilege.backend ?: JSONObject.NULL),
            )
            .put("backendMode", mode.name)
            .put(
                "linux",
                JSONObject()
                    .put("prootInstalled", probe.prootRootfs)
                    .put("chrootInstalled", chroot ?: JSONObject.NULL)
                    .put("prootRoot", container.paths.prootRootfs.path)
                    .put("chrootRoot", container.paths.chrootRootfs.path),
            )
            .put(
                "sessions",
                JSONArray(container.sessions.sessions.value.map { it.session.id }),
            )
            .put(
                "bridge",
                JSONObject()
                    .put("guestDir", com.daryan.tessera.container.ContainerPaths.AGENT_GUEST)
                    .put("revision", registry.revision())
                    .put("tools", registry.size),
            )
    }

    add(
        "tessera.state",
        "tessera",
        "State snapshot",
        "Tessera's own snapshot of this phone: what is installed, which backends work, and what failed recently. Read it before changing anything.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ -> bridge.stateText() }

    add(
        "tessera.changelog",
        "tessera",
        "What changed",
        "Tools added, removed or changed since earlier runs of Tessera, newest first.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ -> bridge.changelog() }

    add(
        "tessera.config",
        "tessera",
        "Read agent settings",
        "Your switches: extra skill notes and disabled tools. The same files are editable from Tessera's Setup.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject()
            .put("config", bridge.config())
            .put("skill", bridge.userText("skill.md"))
            .put(
                "files",
                JSONObject()
                    .put("skill", File(bridge.dir, "skill.md").path)
                    .put("config", File(bridge.dir, "config.json").path),
            )
    }

    add(
        "tessera.configure",
        "tessera",
        "Change agent settings",
        "Writes extra skill notes or switches. Only the fields you send change. `disabledTools` hides tools from every harness. Reconnect or reinstall to apply skill text.",
        objectSchema(
            JSONObject()
                .put("skill", stringProperty("Extra notes appended to the generated skill. Empty clears them."))
                .put("disabledTools", stringProperty("JSON array of tool names to hide, e.g. [\"shell.device\"].")),
        ),
    ) { args, _ ->
        if (args.has("skill")) {
            File(bridge.dir, "skill.md").writeText(args.optString("skill"))
        }
        if (args.has("disabledTools")) {
            val config = bridge.config()
            config.put("disabledTools", JSONArray(args.optString("disabledTools")))
            File(bridge.dir, "config.json").writeText(config.toString(2))
        }
        // Connected MCP clients reload their list; skill text changes on the next install.
        bridge.toolsChanged()
        JSONObject()
            .put("ok", true)
            .put("config", bridge.config())
            .put("skill", bridge.userText("skill.md"))
    }

    // ---- Tessera's own settings ----------------------------------------------------------

    add(
        "settings.get",
        "tessera",
        "Read Tessera's settings",
        "Linux appearance (theming, light/dark, imported theme), the terminal's font, theme and size, whether Linux links open on the phone, hardware graphics, the GPU driver, Flathub flushing, and which apps are left unthemed.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val appearance = container.appearance.global.value
        val terminal = com.daryan.tessera.core.TerminalSettings.style.value
        JSONObject()
            .put(
                "appearance",
                JSONObject()
                    .put("enabled", appearance.enabled)
                    .put("colorMode", appearance.colorMode.name.lowercase())
                    .put("dynamicColor", appearance.dynamicColor)
                    .put("linuxTheme", appearance.linuxTheme ?: JSONObject.NULL),
            )
            .put(
                "terminal",
                JSONObject()
                    .put("font", terminal.font.name.lowercase())
                    .put("theme", terminal.theme.name.lowercase())
                    .put("sizeDp", terminal.sizeDp),
            )
            .put("androidLinks", container.sessions.androidLinks())
            .put("gpuEnabled", container.sessions.gpuEnabled())
            .put("gpuDriver", com.daryan.tessera.container.GpuDriver.selection.name.lowercase())
            .put("gpuAvailable", com.daryan.tessera.container.GpuDriver.anyNode())
            .put("flathubFsync", context.getSharedPreferences("launcher", Context.MODE_PRIVATE).getBoolean("flathub_fsync", true))
            .put("unthemed", JSONArray(container.appearance.unthemed.value.toList()))
    }

    add(
        "settings.set",
        "tessera",
        "Change Tessera's settings",
        "Writes only the fields you send. Appearance and terminal changes apply to new windows; androidLinks applies to apps launched from now on; gpuDriver takes effect the next time the GPU is set up.",
        objectSchema(
            JSONObject()
                .put("appearanceEnabled", booleanProperty("Theme Linux apps at all."))
                .put("colorMode", stringProperty("Light or dark for Linux apps.", listOf("system", "light", "dark")))
                .put("dynamicColor", booleanProperty("Use the wallpaper's colors (Android 12+)."))
                .put("linuxTheme", stringProperty("An imported theme's family, or an empty string for the phone's colors."))
                .put("terminalFont", stringProperty("The terminal's typeface.", listOf("jetbrains", "system")))
                .put("terminalTheme", stringProperty("The terminal's colours.", com.daryan.tessera.core.TerminalTheme.entries.map { it.name.lowercase() }))
                .put("terminalSizeDp", numberProperty("Terminal text size in dp, 9 to 22.", 13.0))
                .put("androidLinks", booleanProperty("Open web links tapped in Linux on the phone."))
                .put("gpuEnabled", booleanProperty("Give apps hardware graphics."))
                .put("gpuDriver", stringProperty("The hardware driver.", listOf("auto", "adreno", "mali")))
                .put("flathubFsync", booleanProperty("Flush each file during a Flathub install (safe, slow).")),
        ),
    ) { args, _ ->
        val changed = JSONArray()
        if (args.has("appearanceEnabled") || args.has("colorMode") || args.has("dynamicColor") || args.has("linuxTheme")) {
            val old = container.appearance.global.value
            val next = old.copy(
                enabled = if (args.has("appearanceEnabled")) args.optBoolean("appearanceEnabled") else old.enabled,
                colorMode = args.optionalString("colorMode")?.let {
                    com.daryan.tessera.container.ColorMode.entries.firstOrNull { mode -> mode.name.equals(it, true) }
                        ?: throw IllegalArgumentException("colorMode must be system, light or dark")
                } ?: old.colorMode,
                dynamicColor = if (args.has("dynamicColor")) args.optBoolean("dynamicColor") else old.dynamicColor,
                linuxTheme = if (args.has("linuxTheme")) args.optionalString("linuxTheme")?.takeIf { it.isNotBlank() } else old.linuxTheme,
            )
            container.appearance.setGlobal(next)
            changed.put("appearance")
        }
        if (args.has("terminalFont")) {
            val font = com.daryan.tessera.core.TerminalFont.entries.firstOrNull { it.name.equals(args.optString("terminalFont"), true) }
                ?: throw IllegalArgumentException("terminalFont must be jetbrains or system")
            com.daryan.tessera.core.TerminalSettings.setFont(context, font)
            changed.put("terminalFont")
        }
        if (args.has("terminalTheme")) {
            val theme = com.daryan.tessera.core.TerminalTheme.entries.firstOrNull { it.name.equals(args.optString("terminalTheme"), true) }
                ?: throw IllegalArgumentException("terminalTheme is not one of ${com.daryan.tessera.core.TerminalTheme.entries.joinToString()}")
            com.daryan.tessera.core.TerminalSettings.setTheme(context, theme)
            changed.put("terminalTheme")
        }
        if (args.has("terminalSizeDp")) {
            com.daryan.tessera.core.TerminalSettings.setSize(context, args.optDouble("terminalSizeDp", 13.0).toFloat())
            changed.put("terminalSizeDp")
        }
        if (args.has("androidLinks")) {
            container.sessions.setAndroidLinks(args.optBoolean("androidLinks"))
            changed.put("androidLinks")
        }
        if (args.has("gpuEnabled")) {
            container.sessions.setGpuEnabled(args.optBoolean("gpuEnabled"))
            changed.put("gpuEnabled")
        }
        if (args.has("gpuDriver")) {
            val kind = com.daryan.tessera.container.GpuDriverKind.entries.firstOrNull { it.name.equals(args.optString("gpuDriver"), true) }
                ?: throw IllegalArgumentException("gpuDriver must be auto, adreno or mali")
            com.daryan.tessera.container.GpuDriver.select(context, kind)
            changed.put("gpuDriver")
        }
        if (args.has("flathubFsync")) {
            context.getSharedPreferences("launcher", Context.MODE_PRIVATE).edit()
                .putBoolean("flathub_fsync", args.optBoolean("flathubFsync")).apply()
            changed.put("flathubFsync")
        }
        JSONObject().put("ok", true).put("changed", changed)
    }

    // ---- Linux apps -----------------------------------------------------------------------

    add(
        "apps.list",
        "apps",
        "List Linux apps",
        "Every app and shortcut Tessera can launch, with its permissions. Filter by category or a text query.",
        objectSchema(
            JSONObject()
                .put("category", stringProperty("Only this launcher category."))
                .put("query", stringProperty("Match in the name, id or description.")),
        ),
        readOnly = true,
    ) { args, _ ->
        val category = args.optionalString("category")
        val query = args.optionalString("query")?.lowercase()
        JSONArray().also { out ->
            bridge.apps()
                .filter { category == null || it.category == category }
                .filter {
                    query == null || listOf(it.name, it.id, it.description).any { text -> query in text.lowercase() }
                }
                .forEach { app ->
                    val effective = bridge.applyOverrides(app)
                    out.put(
                        JSONObject()
                            .put("id", app.id)
                            .put("name", app.name)
                            .put("description", app.description)
                            .put("category", app.category)
                            .put("gui", app.gui)
                            .put("desktop", app.desktop)
                            .put("exec", JSONArray(app.exec))
                            .put("packages", JSONArray(app.packages))
                            .put("permissions", permissionsJson(effective.permissions)),
                    )
                }
        }
    }

    add(
        "apps.launch",
        "apps",
        "Launch a Linux app",
        "Starts an app or shortcut from apps.list, exactly as its launcher icon would. Pass root to start this one session as root or user without changing the tile. Returns the session id to follow with sessions.log.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("The app id from apps.list."))
                .put("root", booleanProperty("Start this session as root (true) or the user (false), whatever the tile's saved choice is. Omit to use the saved identity.")),
            required = listOf("id"),
        ),
        // Launching is routine; launching as root, or a tile already saved as root, is not.
        escalates = { args ->
            val app = bridge.apps().firstOrNull { it.id == args.optString("id") }
            val savedRoot = app?.let { bridge.applyOverrides(it).permissions.root } ?: false
            escalationRequested(if (args.has("root")) args.optBoolean("root") else null, savedRoot)
        },
    ) { args, _ ->
        val id = args.requireString("id")
        val app = bridge.apps().firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("No app with id '$id'; call apps.list")
        val launch = bridge.applyOverrides(app).let { effective ->
            if (args.has("root")) effective.copy(permissions = effective.permissions.copy(root = args.optBoolean("root"))) else effective
        }
        bridge.launch(launch)
    }

    add(
        "apps.set_root",
        "apps",
        "Choose an app's root identity",
        "Sets whether an app or shortcut starts as root from now on. Root is a login of its own: /root, its own runtime and temp folders, and the user's harness config copied there once. The change applies to new sessions; running ones keep their identity. For one session only, use apps.launch or shortcuts.run with root instead.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("The app id from apps.list."))
                .put("root", booleanProperty("true to start as root, false to start as the user.")),
            required = listOf("id", "root"),
        ),
        destructive = true,
    ) { args, _ ->
        val id = args.requireString("id")
        val root = args.optBoolean("root")
        val app = bridge.apps().firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("No app with id '$id'; call apps.list")
        if (Shortcut.isShortcut(app)) {
            val shortcut = container.shortcuts.shortcuts.value.firstOrNull { it.id == Shortcut.idOf(app) }
                ?: throw IllegalArgumentException("No shortcut '$id'; call shortcuts.list")
            val saved = shortcut.copy(root = root)
            container.shortcuts.save(saved)
            container.permissions.carryShortcutRoot(saved)
        } else {
            val effective = bridge.applyOverrides(app).permissions
            val problems = container.permissions.set(app, effective.copy(root = root), app.permissions)
            if (problems.isNotEmpty()) throw IllegalArgumentException(problems.joinToString("; "))
        }
        val now = bridge.apps().firstOrNull { it.id == id }?.let { bridge.applyOverrides(it).permissions.root } ?: root
        JSONObject().put("ok", true).put("id", id).put("root", now).put("appliesTo", "new sessions")
    }

    add(
        "apps.info",
        "apps",
        "Inspect one app",
        "Everything apps.list knows about one app, plus its effective permissions after the user's overrides, and whether a session is running it now.",
        objectSchema(
            JSONObject().put("id", stringProperty("The app id from apps.list.")),
            required = listOf("id"),
        ),
        readOnly = true,
    ) { args, _ ->
        val id = args.requireString("id")
        val app = bridge.apps().firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("No app with id '$id'; call apps.list")
        val effective = bridge.applyOverrides(app)
        val running = container.sessions.sessions.value.filter { it.app.id == id }
        JSONObject()
            .put("id", app.id)
            .put("name", app.name)
            .put("description", app.description)
            .put("category", app.category)
            .put("gui", app.gui)
            .put("desktop", app.desktop)
            .put("exec", JSONArray(app.exec))
            .put("packages", JSONArray(app.packages))
            .put("permissions", permissionsJson(effective.permissions))
            .put("sessions", JSONArray(running.map { it.session.id }))
    }

    // ---- running sessions -----------------------------------------------------------------

    add(
        "sessions.list",
        "sessions",
        "List sessions",
        "Apps running now and recently ended, with their pids, backends and status.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONArray().also { out ->
            container.sessions.sessions.value.forEach { s ->
                out.put(
                    JSONObject()
                        .put("id", s.session.id)
                        .put("app", s.app.name)
                        .put("appId", s.app.id)
                        .put("backend", s.backend)
                        .put("root", s.app.permissions.root)
                        .put("pid", s.pid)
                        .put("running", s.running)
                        .put("status", s.statusLabel)
                        .put("title", s.title ?: JSONObject.NULL)
                        .put("exitCode", s.exitCode ?: JSONObject.NULL)
                        .put("windows", s.windows.windows.size),
                )
            }
        }
    }

    add(
        "sessions.log",
        "sessions",
        "Read a session's output",
        "The text an app printed. For a terminal app this is its screen; for a GUI app the end of its output. Use it to diagnose a launch that failed.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("The session id from sessions.list."))
                .put("tail", integerProperty("Last N lines (default 400, max 4000).", 400)),
            required = listOf("id"),
        ),
        readOnly = true,
    ) { args, _ ->
        val id = args.requireString("id")
        val session = container.sessions.byId(id)
            ?: throw IllegalArgumentException("No session $id; call sessions.list")
        val lines = args.optInt("tail", 400).coerceIn(1, 4000)
        val log = session.log
        JSONObject()
            .put("id", id)
            .put("app", session.app.name)
            .put("running", session.running)
            .put("status", session.statusLabel)
            .put("text", log.lines().takeLast(lines).joinToString("\n"))
    }

    add(
        "sessions.stop",
        "sessions",
        "Stop a session",
        "Ends a running app. The session is asked to stop first (SIGTERM) and killed after a couple of seconds if it hasn't exited; `force` kills it at once.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("The session id from sessions.list."))
                .put("force", booleanProperty("Kill immediately instead of asking the app to exit.", false)),
            required = listOf("id"),
        ),
        destructive = true,
    ) { args, _ ->
        val id = args.requireString("id")
        container.sessions.byId(id) ?: throw IllegalArgumentException("No session $id")
        val force = args.optBoolean("force", false)
        container.sessions.stop(id, force = force)
        JSONObject().put("stopped", id).put("force", force)
    }

    // ---- the visual display ---------------------------------------------------------------

    /** The active engine, and whether it grants root: what a display's scripts need to run. */
    suspend fun displayBackend(): Pair<ContainerBackend, Boolean> {
        val prefs = context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
        val mode = runCatching {
            BackendMode.valueOf(prefs.getString("backend_mode", null)!!)
        }.getOrDefault(BackendMode.PROOT)
        val probe = withContext(Dispatchers.IO) { HostProbe(container.paths).probe() }
        val backend = when (mode) {
            BackendMode.PROOT -> container.proot()
            BackendMode.CHROOT -> probe.su?.let { container.chroot(it) }
        } ?: throw IllegalStateException(
            "This phone's ${mode.label} backend is not ready; open Tessera and start an app once, then retry",
        )
        return backend to (mode != BackendMode.PROOT)
    }

    add(
        "sessions.window",
        "sessions",
        "Show a session's window",
        "Brings a running GUI session's display to the front in its Tessera window, or opens it if it was closed. For an agent that started a graphical app and wants the user to see it.",
        objectSchema(
            JSONObject().put("id", stringProperty("The session id from sessions.list; a GUI session (one without a terminal).")),
            required = listOf("id"),
        ),
    ) { args, _ ->
        val id = args.requireString("id")
        val session = container.sessions.byId(id)
            ?: throw IllegalArgumentException("No session $id; call sessions.list")
        if (!session.running) throw IllegalArgumentException("Session $id has ended")
        if (session.terminal != null) {
            throw IllegalArgumentException("Session $id is a terminal; open it with its app, not a window")
        }
        container.sessions.showWindow(id)
        JSONObject().put("shown", id).put("app", session.app.name)
    }

    /** The display registry plus real liveness, checked inside the container. */
    suspend fun displayStates(): List<DisplayServer.State> {
        val (backend, root) = displayBackend()
        return DisplayServer.status(container.paths) { script ->
            com.daryan.tessera.container.GuestShell.startOneShot(
                backend, container.paths, DisplayServer.SESSION, root = root, network = false,
            ).use { it.run(script) }
        }
    }

    /** A display by id, or the only one running; the id is what tools should pass. */
    suspend fun resolveDisplay(args: JSONObject): DisplayServer.State {
        val displays = displayStates()
        args.optionalString("id")?.let { id ->
            return displays.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("No display with id $id; call display.status")
        }
        return displays.singleOrNull()
            ?: throw IllegalArgumentException(
                if (displays.isEmpty()) "No display is running; call display.start first"
                else "More than one display is running; pass id (${displays.joinToString { it.id }})",
            )
    }

    add(
        "display.open",
        "display",
        "Open a screen in AVNC",
        "Hands a running display to AVNC, the phone's VNC viewer (com.gaurav.avnc), at vnc://127.0.0.1:<port>. Keyboard and pointer work there, and the screen stays on. Pass `id` from display.start/status; with one display running it opens that one. If AVNC is missing, its store page opens instead and the error says so.",
        objectSchema(
            JSONObject().put("id", stringProperty("Display id from display.start or display.status.")),
        ),
    ) { args, _ ->
        val state = resolveDisplay(args)
        if (!com.daryan.tessera.core.DisplayViewer.installed(context)) {
            com.daryan.tessera.core.DisplayViewer.install(context)
            throw IllegalStateException(
                "AVNC (com.gaurav.avnc) isn't installed; its store page is open. " +
                    "Install it, then call display.open again.",
            )
        }
        val url = com.daryan.tessera.core.DisplayViewer.uri(state.vnc, "Tessera :${state.display}")
        if (!com.daryan.tessera.core.DisplayViewer.open(context, state.vnc, "Tessera :${state.display}")) {
            throw IllegalStateException("AVNC did not open $url")
        }
        JSONObject().put("opened", true).put("viewer", "avnc").put("vnc", state.vnc).put("url", url)
    }

    add(
        "display.viewer",
        "display",
        "Check the screen viewer",
        "Whether AVNC (com.gaurav.avnc) is installed, its version, and the vnc:// address displays open at. Read-only; display.install opens its store page.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val version = com.daryan.tessera.core.DisplayViewer.version(context)
        JSONObject()
            .put("viewer", "avnc")
            .put("package", com.daryan.tessera.core.DisplayViewer.PACKAGE)
            .put("installed", version != null || com.daryan.tessera.core.DisplayViewer.installed(context))
            .put("version", version ?: JSONObject.NULL)
            .put("store", com.daryan.tessera.core.DisplayViewer.STORE)
    }

    add(
        "display.install",
        "display",
        "Install the screen viewer",
        "Opens AVNC's store page so the user can install it. Tessera can't install another app silently. Returns already=true when AVNC is installed; then display.open can use it.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        val installed = com.daryan.tessera.core.DisplayViewer.installed(context)
        if (!installed) com.daryan.tessera.core.DisplayViewer.install(context)
        JSONObject().put("already", installed).put("package", com.daryan.tessera.core.DisplayViewer.PACKAGE)
            .put("store", com.daryan.tessera.core.DisplayViewer.STORE)
    }

    add(
        "display.start",
        "display",
        "Start a Linux screen",
        "Starts a fresh Linux display: Xvfb picks a free X display and the app picks a free loopback VNC port for x11vnc, so nothing is hardcoded. It stays up until display.stop or the container ends, so GUI apps launched with the returned DISPLAY keep running when the viewer closes. Returns `id` (use this in every other display tool), the X display, the VNC port and the vnc:// URL for AVNC.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        val (backend, root) = displayBackend()
        val started = DisplayServer.start(backend, container.paths, root)
        JSONObject()
            .put("id", started.id)
            .put("display", ":${started.display}")
            .put("vnc", started.vnc)
            .put("url", DisplayServer.url(started.vnc))
            .put("open", "display.open with id ${started.id}, or the user opens it in Sessions")
    }

    add(
        "display.stop",
        "display",
        "Stop a Linux screen",
        "Ends a display: its x11vnc, the Xvfb screen, and every GUI program running on it. Pass `id` from display.start/status. The container itself keeps running.",
        objectSchema(
            JSONObject().put("id", stringProperty("Display id from display.start or display.status.")),
        ),
        destructive = true,
    ) { args, _ ->
        val state = resolveDisplay(args)
        val (backend, root) = displayBackend()
        DisplayServer.stop(backend, container.paths, root, state.id)
        JSONObject().put("stopped", state.id).put("vnc", state.vnc)
    }

    add(
        "display.status",
        "display",
        "List running displays",
        "Which displays are really up right now, with the id to use and the vnc:// URL AVNC opens. A display counts only when its Xvfb screen and x11vnc listener are alive; one with only some of them is listed under `stale` with the failed parts. An empty list means no display is running; start one with display.start.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val displays = runCatching { displayStates() }
            .getOrElse { throw IllegalStateException(it.message ?: "Could not read the display registry") }
        val ready = displays.filter { it.ready }
        JSONObject()
            .put("ids", JSONArray(ready.map { it.id }))
            .put("vnc", JSONArray(ready.map { it.vnc }))
            .put("urls", JSONArray(ready.map { DisplayServer.url(it.vnc) }))
            .put("displays", JSONArray(displays.map { it.json() }))
            .put("stale", JSONArray(displays.filter { it.stale }.map { it.json() }))
            .put(
                "viewer",
                JSONObject()
                    .put("package", com.daryan.tessera.core.DisplayViewer.PACKAGE)
                    .put("installed", com.daryan.tessera.core.DisplayViewer.installed(context))
                    .put("version", com.daryan.tessera.core.DisplayViewer.version(context) ?: JSONObject.NULL),
            )
    }

    add(
        "display.input",
        "display",
        "Type, tap and scroll on a screen",
        "Drives a running display the way a person would: click/tap at a point, type text, press a key combination, scroll, or drag. Use it to operate a GUI app the agent started, or to help the user when they ask. Coordinates are pixels on the display (default 1280x800). Requires xdotool in the container; tessera.doctor reports it and tessera.repair can install it.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("Display id; defaults to the only running display."))
                .put("action", stringProperty("What to do.", enum = listOf("tap", "type", "key", "scroll", "drag")))
                .put("x", integerProperty("X for tap, or drag start."))
                .put("y", integerProperty("Y for tap, or drag start."))
                .put("to_x", integerProperty("Drag end X."))
                .put("to_y", integerProperty("Drag end Y."))
                .put("text", stringProperty("Text to type."))
                .put("key", stringProperty("Key or combination, e.g. Return, ctrl+c, alt+Tab."))
                .put("amount", integerProperty("Scroll clicks; positive is up, negative down.", 3)),
            required = listOf("action"),
        ),
    ) { args, _ ->
        val state = resolveDisplay(args)
        val action = args.requireString("action")
        fun num(key: String): Int? = args.optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
        fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
        val command = when (action) {
            "tap" -> {
                val x = num("x") ?: throw IllegalArgumentException("x is required for tap")
                val y = num("y") ?: throw IllegalArgumentException("y is required for tap")
                "xdotool mousemove --sync $x $y click 1"
            }
            "type" -> {
                val text = args.optionalString("text") ?: throw IllegalArgumentException("text is required for type")
                require(text.length <= 4000) { "text is limited to 4000 characters per call" }
                "xdotool type --delay 12 -- ${q(text)}"
            }
            "key" -> {
                val key = args.optionalString("key") ?: throw IllegalArgumentException("key is required for key")
                require(key.matches(Regex("[A-Za-z0-9+_\\- ]{1,40}"))) { "key must look like ctrl+c or Return" }
                "xdotool key -- ${q(key)}"
            }
            "scroll" -> {
                val amount = num("amount") ?: 3
                require(amount != 0 && amount in -50..50) { "amount must be between -50 and 50" }
                val button = if (amount > 0) 4 else 5
                "xdotool click --repeat ${kotlin.math.abs(amount)} $button"
            }
            "drag" -> {
                val x = num("x") ?: throw IllegalArgumentException("x is required for drag")
                val y = num("y") ?: throw IllegalArgumentException("y is required for drag")
                val tx = num("to_x") ?: throw IllegalArgumentException("to_x is required for drag")
                val ty = num("to_y") ?: throw IllegalArgumentException("to_y is required for drag")
                "xdotool mousemove --sync $x $y mousedown 1 mousemove --sync $tx $ty mouseup 1"
            }
            else -> throw IllegalArgumentException("action must be tap, type, key, scroll or drag")
        }
        val (backend, root) = displayBackend()
        val script = """
            export PATH=/usr/sbin:/usr/bin:/sbin:/bin:/usr/local/bin
            export DISPLAY=:${state.display}
            if ! command -v xdotool >/dev/null 2>&1; then
              echo "xdotool is not installed; run tessera.repair with packages=true" >&2
              exit 127
            fi
            $command
        """.trimIndent()
        val result = com.daryan.tessera.container.GuestShell.startOneShot(
            backend, container.paths, DisplayServer.SESSION, root = root, network = false,
        ).use { it.run(script) }
        if (!result.ok) throw IllegalStateException(
            result.err.ifBlank { result.text }.trim().ifBlank { "Input failed" },
        )
        JSONObject()
            .put("display", state.id)
            .put("action", action)
            .put("output", result.text.trim())
    }

    registerFileTools(bridge)

    // ---- the phone itself -----------------------------------------------------------------

    add(
        "shell.device",
        "device",
        "Run a shell command on Android",
        "Runs a command as root (su) or with adb's identity (Shizuku). This is the escape hatch for anything no other tool covers: pm, settings, cmd, dumpsys, logcat, ip.",
        objectSchema(
            JSONObject()
                .put("command", stringProperty("The shell command, run with /system/bin/sh."))
                .put("timeoutMs", integerProperty("Give up after this long (default 120000).", 120_000)),
            required = listOf("command"),
        ),
        destructive = true,
    ) { args, _ ->
        val command = args.requireString("command")
        val timeout = args.optLong("timeoutMs", 120_000).coerceIn(1_000, 600_000)
        val su = bridge.su
        // A command that ran keeps returning its code and streams, whatever the exit; only the
        // cases where nothing ran (or it never finished) are errors, each with its own reason.
        val exec = when (val result = Lab.execResult(context, su, command, timeout)) {
            is Privilege.ExecResult.Exit -> result
            else -> throw IllegalStateException(
                Lab.failureMessage(result, timeout) ?: "Privileged command failed",
            )
        }
        JSONObject()
            .put("code", exec.code)
            .put("stdout", exec.out.take(200_000))
            .put("stderr", exec.err.take(20_000))
            .put("identity", if (su != null) "root" else "shizuku")
    }

    add(
        "device.settings.get",
        "device",
        "Read an Android setting",
        "Reads one key from the system, secure or global settings namespace.",
        objectSchema(
            JSONObject()
                .put("namespace", stringProperty("system, secure or global.", listOf("system", "secure", "global")))
                .put("key", stringProperty("The setting's key.")),
            required = listOf("namespace", "key"),
        ),
        readOnly = true,
    ) { args, _ ->
        val namespace = settingNamespace(args.requireString("namespace"))
        val key = args.requireString("key")
        JSONObject()
            .put("namespace", namespace)
            .put("key", key)
            .put("value", Lab.setting(context, bridge.su, namespace, key) ?: JSONObject.NULL)
    }

    add(
        "device.settings.put",
        "device",
        "Change an Android setting",
        "Writes one key in the system, secure or global settings namespace. Needs root or WRITE_SECURE_SETTINGS.",
        objectSchema(
            JSONObject()
                .put("namespace", stringProperty("system, secure or global.", listOf("system", "secure", "global")))
                .put("key", stringProperty("The setting's key."))
                .put("value", stringProperty("The new value.")),
            required = listOf("namespace", "key", "value"),
        ),
        destructive = true,
    ) { args, _ ->
        val namespace = settingNamespace(args.requireString("namespace"))
        val key = args.requireString("key")
        val value = args.requireString("value")
        val ok = Lab.putSetting(context, bridge.su, namespace, key, value)
        JSONObject().put("ok", ok).put("namespace", namespace).put("key", key).put("value", value)
    }

    add(
        "device.packages",
        "device",
        "List Android packages",
        "Installed package names, optionally only user-installed or only system apps.",
        objectSchema(
            JSONObject().put(
                "filter",
                stringProperty("all, user or system.", listOf("all", "user", "system")),
            ),
        ),
        readOnly = true,
    ) { args, _ ->
        val filter = args.optionalString("filter") ?: "all"
        val flag = when (filter) {
            "user" -> " -3"
            "system" -> " -s"
            else -> ""
        }
        val names = Lab.lines(context, bridge.su, "pm list packages$flag")
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
        JSONObject().put("filter", filter).put("count", names.size).put("packages", JSONArray(names))
    }






    // ---- permissions ----------------------------------------------------------------------

    add(
        "permissions.get",
        "permissions",
        "Read an app's permissions",
        "What a Linux app may touch right now, after the user's changes.",
        objectSchema(
            JSONObject().put("id", stringProperty("The app id from apps.list.")),
            required = listOf("id"),
        ),
        readOnly = true,
    ) { args, _ ->
        val id = args.requireString("id")
        val app = bridge.apps().firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("No app with id '$id'")
        JSONObject().put("id", id).put("name", app.name).put("permissions", permissionsJson(bridge.applyOverrides(app).permissions))
    }

    add(
        "permissions.set",
        "permissions",
        "Change an app's permissions",
        "Changes the permissions a Linux app launches with. Only the fields you send change. The same validation as the app's sheet applies.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("The app id from apps.list."))
                .put("network", booleanProperty("Reach the network."))
                .put("display", booleanProperty("Open windows (needed by GUI apps)."))
                .put("audio", booleanProperty("Play sound."))
                .put("microphone", booleanProperty("Record sound."))
                .put("root", booleanProperty("Run as root inside the container."))
                .put("usb", booleanProperty("All USB devices."))
                .put("drives", booleanProperty("USB drives and SD cards."))
                .put("adb", booleanProperty("Control this phone's adb."))
                .put("filesystem", stringProperty("JSON array of {path, mountAt, readOnly} grants."))
                .put("devices", stringProperty("JSON array of /dev paths.")),
            required = listOf("id"),
        ),
        destructive = true,
    ) { args, _ ->
        val id = args.requireString("id")
        val app = bridge.apps().firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("No app with id '$id'")
        val current = app.permissions
        val next = current.copy(
            network = args.optBoolean("network", current.network),
            display = args.optBoolean("display", current.display),
            audio = args.optBoolean("audio", current.audio),
            microphone = args.optBoolean("microphone", current.microphone),
            root = args.optBoolean("root", current.root),
            usb = args.optBoolean("usb", current.usb),
            drives = args.optBoolean("drives", current.drives),
            adb = args.optBoolean("adb", current.adb),
            filesystem = args.optString("filesystem").takeIf { it.isNotBlank() }?.let { text ->
                JSONArray(text).let { array ->
                    (0 until array.length()).map { i ->
                        val o = array.getJSONObject(i)
                        FsGrant(
                            path = o.requireString("path"),
                            mountAt = o.optString("mountAt").ifBlank { o.requireString("path") },
                            readOnly = o.optBoolean("readOnly", false),
                        ).canonical()
                    }
                }
            } ?: current.filesystem,
            devices = args.optString("devices").takeIf { it.isNotBlank() }?.let { text ->
                JSONArray(text).let { array -> (0 until array.length()).map { array.getString(it) } }
            } ?: current.devices,
        )
        val problems = container.permissions.set(app, next, current)
        if (problems.isNotEmpty()) JSONObject().put("ok", false).put("problems", JSONArray(problems))
        else JSONObject().put("ok", true).put("permissions", permissionsJson(next))
    }


    registerClipboardTools(bridge)
    registerIntentTools(bridge)
    registerHomeTools(bridge)
    registerShortcutTools(bridge)
    registerWebTools(bridge)
}


private fun permissionsJson(p: Permissions): JSONObject = JSONObject()
    .put("network", p.network)
    .put("display", p.display)
    .put("audio", p.audio)
    .put("microphone", p.microphone)
    .put("root", p.root)
    .put("usb", p.usb)
    .put("drives", p.drives)
    .put("adb", p.adb)
    .put(
        "filesystem",
        JSONArray().also { out ->
            p.filesystem.forEach { g ->
                out.put(JSONObject().put("path", g.path).put("mountAt", g.mountAt).put("readOnly", g.readOnly))
            }
        },
    )
    .put("devices", JSONArray(p.devices))

private fun settingNamespace(value: String): String =
    value.takeIf { it in setOf("system", "secure", "global") }
        ?: throw IllegalArgumentException("namespace must be system, secure or global")

private const val CHANNEL = "agent"
private val NOTIFICATION_ID = java.util.concurrent.atomic.AtomicInteger(4100)
