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
import com.daryan.tessera.BackendMode
import com.daryan.tessera.Shortcut
import com.daryan.tessera.carryShortcutRoot
import com.daryan.tessera.container.FsGrant
import com.daryan.tessera.container.ContainerBackend
import com.daryan.tessera.container.DisplayServer
import com.daryan.tessera.container.HostProbe
import com.daryan.tessera.container.PermissionManifest
import com.daryan.tessera.container.Permissions
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.container.WebPorts
import com.daryan.tessera.ui.labs.DebloatRunner
import com.daryan.tessera.ui.labs.IntentRunner
import com.daryan.tessera.ui.labs.Lab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import android.util.Base64

/**
 * The tools themselves. Each one wraps something the app already does; none reimplements a
 * feature, so an agent and the UI cannot drift apart.
 */
internal fun registerAgentTools(bridge: AgentBridge) {
    val registry = bridge.registry
    val container = bridge.container
    val context = bridge.context

    fun add(
        name: String,
        group: String,
        title: String,
        description: String,
        input: JSONObject,
        readOnly: Boolean = false,
        destructive: Boolean = false,
        handler: suspend (JSONObject, AgentCall) -> Any?,
    ) = registry.register(AgentTool(name, group, title, description, input, readOnly, destructive, handler))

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
        val terminal = com.daryan.tessera.TerminalSettings.style.value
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
                .put("terminalTheme", stringProperty("The terminal's colours.", com.daryan.tessera.TerminalTheme.entries.map { it.name.lowercase() }))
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
            val font = com.daryan.tessera.TerminalFont.entries.firstOrNull { it.name.equals(args.optString("terminalFont"), true) }
                ?: throw IllegalArgumentException("terminalFont must be jetbrains or system")
            com.daryan.tessera.TerminalSettings.setFont(context, font)
            changed.put("terminalFont")
        }
        if (args.has("terminalTheme")) {
            val theme = com.daryan.tessera.TerminalTheme.entries.firstOrNull { it.name.equals(args.optString("terminalTheme"), true) }
                ?: throw IllegalArgumentException("terminalTheme is not one of ${com.daryan.tessera.TerminalTheme.entries.joinToString()}")
            com.daryan.tessera.TerminalSettings.setTheme(context, theme)
            changed.put("terminalTheme")
        }
        if (args.has("terminalSizeDp")) {
            com.daryan.tessera.TerminalSettings.setSize(context, args.optDouble("terminalSizeDp", 13.0).toFloat())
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
            com.daryan.tessera.files.GuestFiles.start(
                backend, container.paths, emptyList(), root = root,
                sessionId = DisplayServer.SESSION, network = false, freshTmp = false,
            ).use { it.run(script) }
        }
    }

    /** A display by id, by port, or the only one running; the id is what tools should pass. */
    suspend fun resolveDisplay(args: JSONObject): DisplayServer.State {
        val displays = displayStates()
        args.optionalString("id")?.let { id ->
            return displays.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("No display with id $id; call display.status")
        }
        args.optInt("port", -1).takeIf { it > 0 }?.let { port ->
            return displays.firstOrNull { it.port == port }
                ?: throw IllegalArgumentException("No display on port $port; call display.status")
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
        "Open the visual display",
        "Shows a Linux display as a browser tab: noVNC on this phone's loopback. Keyboard and pointer work there, and the screen stays on. Pass `id` from display.start/status, or `url` for another page; with one display running and neither given, it opens that one.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("Display id from display.start or display.status."))
                .put("url", stringProperty("Full noVNC URL, instead of an id."))
                .put("title", stringProperty("Window title; defaults to Display.")),
        ),
    ) { args, _ ->
        val url = args.optionalString("url")
            ?: DisplayServer.url(resolveDisplay(args).port)
        com.daryan.tessera.browser.WebSurfaceActivity.openDisplay(context, url, args.optionalString("title"))
        JSONObject().put("opened", true).put("url", url)
    }

    add(
        "display.start",
        "display",
        "Start a Linux screen",
        "Starts a fresh Linux display: Xvfb picks a free X display and the app picks free loopback ports for x11vnc and noVNC, so nothing is hardcoded. It stays up until display.stop or the container ends, so GUI apps launched with the returned DISPLAY keep running when the window closes. Returns `id` (use this in every other display tool), the X display, the port and the URL.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        val (backend, root) = displayBackend()
        val started = DisplayServer.start(backend, container.paths, root)
        JSONObject()
            .put("id", started.id)
            .put("port", started.port)
            .put("display", ":${started.display}")
            .put("vnc", started.vnc)
            .put("url", DisplayServer.url(started.port))
            .put("open", "display.open with id ${started.id}, or the user opens it in Sessions")
    }

    add(
        "display.stop",
        "display",
        "Stop a Linux screen",
        "Ends a display: its noVNC web server, x11vnc, the Xvfb screen, and every GUI program running on it. Pass `id` from display.start/status (or `port`). The container itself keeps running.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("Display id from display.start or display.status."))
                .put("port", integerProperty("Web port, if you don't have the id.")),
        ),
        destructive = true,
    ) { args, _ ->
        val state = resolveDisplay(args)
        val (backend, root) = displayBackend()
        DisplayServer.stop(backend, container.paths, root, state.id)
        JSONObject().put("stopped", state.id).put("port", state.port)
    }

    add(
        "display.status",
        "display",
        "List running displays",
        "Which displays are really up right now, with the id to use and the URL to open each. A display counts only when its Xvfb screen, x11vnc listener and websockify server are all alive; one with only some of them is listed under `stale` with the failed parts. An empty list means no display is running; start one with display.start.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val displays = runCatching { displayStates() }
            .getOrElse { throw IllegalStateException(it.message ?: "Could not read the display registry") }
        val ready = displays.filter { it.ready }
        JSONObject()
            .put("ids", JSONArray(ready.map { it.id }))
            .put("ports", JSONArray(ready.map { it.port }))
            .put("urls", JSONArray(ready.map { DisplayServer.url(it.port) }))
            .put("displays", JSONArray(displays.map { it.json() }))
            .put("stale", JSONArray(displays.filter { it.stale }.map { it.json() }))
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
        val result = com.daryan.tessera.files.GuestFiles.start(
            backend, container.paths, emptyList(), root = root,
            sessionId = DisplayServer.SESSION, network = false, freshTmp = false,
        ).use { it.run(script) }
        if (!result.ok) throw IllegalStateException(
            result.err.ifBlank { result.text }.trim().ifBlank { "Input failed" },
        )
        JSONObject()
            .put("display", state.id)
            .put("action", action)
            .put("output", result.text.trim())
    }

    // ---- files ----------------------------------------------------------------------------

    add(
        "files.list",
        "files",
        "List a phone folder",
        "Lists a folder in Android's shared storage (or Tessera's diagnostics folder). Paths are Android paths, not container paths.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute path, e.g. /sdcard/Download.", default = "/sdcard"))
                .put("limit", integerProperty("Maximum entries (default 200, max 2000).", 200)),
        ),
        readOnly = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.optionalString("path") ?: "/sdcard")
        if (!file.exists()) throw IllegalArgumentException("No such folder: ${file.path}")
        if (!file.isDirectory) throw IllegalArgumentException("Not a folder: ${file.path}")
        val limit = args.optInt("limit", 200).coerceIn(1, 2000)
        // listFiles() is null when Android denies the read. Returning an empty listing here
        // would look like an empty folder, so say what happened instead.
        val entries = (file.listFiles() ?: throw IllegalStateException(storageDenied("read", file.path)))
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
        JSONObject()
            .put("path", file.path)
            .put("count", entries.size)
            .put(
                "entries",
                JSONArray().also { out ->
                    entries.take(limit).forEach { f ->
                        out.put(
                            JSONObject()
                                .put("name", f.name)
                                .put("path", f.path)
                                .put("directory", f.isDirectory)
                                .put("size", if (f.isFile) f.length() else JSONObject.NULL)
                                .put("modified", f.lastModified()),
                        )
                    }
                },
            )
    }

    add(
        "files.read",
        "files",
        "Read a phone file",
        "Reads a file in Android's shared storage. Text by default; set base64 for binary.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("maxBytes", integerProperty("Read at most this many bytes (default 131072).", 131_072))
                .put("base64", booleanProperty("Return bytes as base64 instead of text.", false)),
            required = listOf("path"),
        ),
        readOnly = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        if (!file.isFile) throw IllegalArgumentException("Not a file: ${file.path}")
        val max = args.optInt("maxBytes", 131_072).coerceIn(1, 8_000_000)
        val bytes = try {
            file.inputStream().use { input ->
                val buffer = ByteArray(max)
                var read = 0
                while (read < max) {
                    val n = input.read(buffer, read, max - read)
                    if (n < 0) break
                    read += n
                }
                buffer.copyOf(read)
            }
        } catch (e: java.io.IOException) {
            throw IllegalStateException(
                if (!file.canRead()) storageDenied("read", file.path)
                else "Couldn't read ${file.path}: ${e.message}",
            )
        }
        val base64 = args.optBoolean("base64", false)
        JSONObject()
            .put("path", file.path)
            .put("size", file.length())
            .put("truncated", file.length() > bytes.size)
            .put(
                if (base64) "base64" else "text",
                if (base64) Base64.encodeToString(bytes, Base64.NO_WRAP)
                else bytes.toString(Charsets.UTF_8),
            )
    }

    add(
        "files.write",
        "files",
        "Write a phone file",
        "Writes a file in Android's shared storage, creating folders as needed. Text by default; set base64 for binary.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("content", stringProperty("The text or base64 content."))
                .put("base64", booleanProperty("Content is base64.", false))
                .put("append", booleanProperty("Append instead of replacing.", false)),
            required = listOf("path", "content"),
        ),
        destructive = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        // An empty string is content, not a missing argument: it truncates the file.
        val content = if (args.has("content")) args.optString("content")
        else throw IllegalArgumentException("content is required")
        val bytes = if (args.optBoolean("base64", false)) Base64.decode(content, Base64.DEFAULT)
        else content.toByteArray()
        withContext(Dispatchers.IO) {
            try {
                file.parentFile?.mkdirs()
                if (args.optBoolean("append", false)) file.appendBytes(bytes) else file.writeBytes(bytes)
            } catch (e: java.io.IOException) {
                throw IllegalStateException(storageDenied("write", file.path))
            }
        }
        JSONObject().put("path", file.path).put("bytes", bytes.size)
    }

    add(
        "files.stat",
        "files",
        "Inspect a phone path",
        "Type, size, timestamps, permissions and symlink target for one path in shared storage.",
        objectSchema(
            JSONObject().put("path", stringProperty("Absolute Android path.")),
            required = listOf("path"),
        ),
        readOnly = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        JSONObject()
            .put("path", file.path)
            .put("exists", file.exists())
            .put("type", when {
                file.isDirectory -> "directory"
                file.isFile -> "file"
                file.exists() -> "other"
                else -> "missing"
            })
            .put("size", if (file.exists()) file.length() else JSONObject.NULL)
            .put("modified", if (file.exists()) file.lastModified() else JSONObject.NULL)
            .put("readable", file.canRead())
            .put("writable", file.canWrite())
            .put("symlink", if (java.nio.file.Files.isSymbolicLink(file.toPath())) file.canonicalPath else JSONObject.NULL)
    }

    add(
        "files.delete",
        "files",
        "Delete a phone path",
        "Deletes a file or folder in shared storage. A folder needs recursive=true, so a typo can't empty a directory.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("recursive", booleanProperty("Delete a folder and everything in it.", false)),
            required = listOf("path"),
        ),
        destructive = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        if (!file.exists()) throw IllegalArgumentException("Nothing at ${file.path}")
        if (file.isDirectory && !args.optBoolean("recursive", false)) {
            throw IllegalArgumentException("${file.path} is a folder; pass recursive=true")
        }
        val deleted = withContext(Dispatchers.IO) { file.deleteRecursively() }
        if (!deleted) throw IllegalStateException(storageDenied("delete", file.path))
        JSONObject().put("deleted", file.path)
    }

    add(
        "files.move",
        "files",
        "Move or rename a phone path",
        "Moves a file or folder inside shared storage, creating the destination's parents. Fails instead of overwriting unless overwrite=true.",
        objectSchema(
            JSONObject()
                .put("from", stringProperty("Absolute source path."))
                .put("to", stringProperty("Absolute destination path."))
                .put("overwrite", booleanProperty("Replace the destination if it exists.", false)),
            required = listOf("from", "to"),
        ),
        destructive = true,
    ) { args, _ ->
        val from = allowedFile(bridge, args.requireString("from"))
        val to = allowedFile(bridge, args.requireString("to"))
        if (!from.exists()) throw IllegalArgumentException("Nothing at ${from.path}")
        if (to.exists() && !args.optBoolean("overwrite", false)) {
            throw IllegalArgumentException("${to.path} exists; pass overwrite=true")
        }
        withContext(Dispatchers.IO) {
            to.parentFile?.mkdirs()
            if (to.exists()) to.deleteRecursively()
            if (!from.renameTo(to)) {
                from.copyRecursively(to, overwrite = true)
                from.deleteRecursively()
            }
        }
        JSONObject().put("from", from.path).put("to", to.path)
    }

    add(
        "files.search",
        "files",
        "Find files by name",
        "Walks shared storage (or one folder) and returns paths whose name contains the query. Case-insensitive; stops at limit.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Folder to start from.", default = "/sdcard"))
                .put("query", stringProperty("Text to find in the name."))
                .put("maxDepth", integerProperty("How deep to walk (default 6).", 6))
                .put("limit", integerProperty("Maximum results (default 100, max 500).", 100)),
            required = listOf("query"),
        ),
        readOnly = true,
    ) { args, _ ->
        val start = allowedFile(bridge, args.optionalString("path") ?: "/sdcard")
        val query = args.requireString("query").lowercase()
        val depth = args.optInt("maxDepth", 6).coerceIn(1, 20)
        val limit = args.optInt("limit", 100).coerceIn(1, 500)
        val found = JSONArray()
        withContext(Dispatchers.IO) {
            fun walk(dir: File, level: Int) {
                if (found.length() >= limit || level > depth) return
                val children = runCatching { dir.listFiles() }.getOrNull() ?: return
                for (child in children) {
                    if (found.length() >= limit) return
                    if (child.name.lowercase().contains(query)) {
                        found.put(
                            JSONObject()
                                .put("path", child.path)
                                .put("directory", child.isDirectory)
                                .put("size", if (child.isFile) child.length() else JSONObject.NULL),
                        )
                    }
                    if (child.isDirectory && !child.name.startsWith(".")) walk(child, level + 1)
                }
            }
            walk(start, 1)
        }
        JSONObject().put("path", start.path).put("query", query).put("count", found.length()).put("results", found)
    }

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
        val exec = Privilege.exec(context, su, command, timeout)
            ?: throw IllegalStateException(
                "No root or Shizuku access. Enable su, or start Shizuku and allow Tessera in Setup.",
            )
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

    // ---- Labs -----------------------------------------------------------------------------

    add(
        "intents.run",
        "labs",
        "Run Android intents",
        "Runs a batch of activities or broadcasts, one per line (or a JSON array), and returns each result. Same format as Labs → Batch.",
        objectSchema(
            JSONObject().put("batch", stringProperty("The batch text. Omit to use Labs' saved labs/intents.json.")),
        ),
    ) { args, _ -> IntentRunner.run(context, args.optionalString("batch")) }

    add(
        "debloat.run",
        "labs",
        "Debloat Android packages",
        "Applies a debloat plan, one `action package` per line (or a JSON array), and returns each step's result. Same format as Labs → Debloat.",
        objectSchema(
            JSONObject().put("plan", stringProperty("The plan text. Omit to use Labs' saved labs/debloat.txt.")),
        ),
        destructive = true,
    ) { args, _ -> DebloatRunner.run(context, args.optionalString("plan")) }

    // ---- the user's attention -------------------------------------------------------------

    add(
        "clipboard.get",
        "ui",
        "Read the clipboard",
        "The phone's current clipboard text. Android may hide it while Tessera is in the background.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        JSONObject().put("text", text ?: JSONObject.NULL)
    }

    add(
        "clipboard.set",
        "ui",
        "Set the clipboard",
        "Puts text on the phone's clipboard.",
        objectSchema(
            JSONObject().put("text", stringProperty("What to copy.")),
            required = listOf("text"),
        ),
    ) { args, _ ->
        val text = args.requireString("text")
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Tessera", text))
        JSONObject().put("copied", text.length)
    }

    add(
        "notifications.post",
        "ui",
        "Show a notification",
        "Shows a notification from Tessera: a result the user should see without switching back to the terminal.",
        objectSchema(
            JSONObject()
                .put("title", stringProperty("Notification title."))
                .put("message", stringProperty("Body text.")),
            required = listOf("title", "message"),
        ),
    ) { args, _ ->
        val title = args.requireString("title")
        val message = args.requireString("message")
        val manager = context.getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Agent", NotificationManager.IMPORTANCE_DEFAULT),
            )
            android.app.Notification.Builder(context, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(android.app.Notification.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID.incrementAndGet(), notification)
        JSONObject().put("shown", true)
    }

    add(
        "open.url",
        "ui",
        "Open a link",
        "Opens a URL in the phone's browser (or the app that handles it).",
        objectSchema(
            JSONObject().put("url", stringProperty("An http, https or other URI.")),
            required = listOf("url"),
        ),
    ) { args, _ ->
        val url = args.requireString("url")
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        JSONObject().put("opened", url)
    }

    add(
        "ui.state",
        "ui",
        "Read the launcher",
        "What the launcher last showed: its tab, the folder open in Files, and how many files are selected. Only meaningful while Tessera's launcher is in front.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject()
            .put("tab", com.daryan.tessera.ui.UiRequests.visibleTab ?: JSONObject.NULL)
            .put("filesPath", com.daryan.tessera.ui.UiRequests.filesPath ?: JSONObject.NULL)
            .put("filesSelection", com.daryan.tessera.ui.UiRequests.filesSelection)
    }

    add(
        "ui.tab",
        "ui",
        "Open a launcher tab",
        "Switches Tessera's launcher to Apps, Files, Sessions, Labs or Setup. Applied when the launcher is shown.",
        objectSchema(
            JSONObject().put(
                "tab",
                stringProperty("The tab.", listOf("apps", "files", "sessions", "labs", "setup")),
            ),
            required = listOf("tab"),
        ),
    ) { args, _ ->
        val name = args.requireString("tab").uppercase()
        val surface = runCatching { com.daryan.tessera.ui.UiRequests.Surface.valueOf(name) }.getOrNull()
            ?: throw IllegalArgumentException("tab must be apps, files, sessions, labs or setup")
        com.daryan.tessera.ui.UiRequests.ask(com.daryan.tessera.ui.UiRequests.Request.Tab(surface))
        JSONObject().put("queued", true).put("tab", surface.name.lowercase())
    }

    add(
        "ui.files.open",
        "ui",
        "Show a folder in Files",
        "Switches to the Files tab and opens a folder, Android or Linux, exactly as tapping it would. Omit path to just show the tab.",
        objectSchema(
            JSONObject().put("path", stringProperty("Absolute path, e.g. /sdcard/Download or /home/user.")),
        ),
    ) { args, _ ->
        val path = args.optionalString("path")
        if (path != null) {
            if (path.isBlank() || !path.startsWith("/")) throw IllegalArgumentException("Path must be absolute")
            com.daryan.tessera.ui.UiRequests.ask(com.daryan.tessera.ui.UiRequests.Request.OpenFolder(path))
        } else {
            com.daryan.tessera.ui.UiRequests.ask(
                com.daryan.tessera.ui.UiRequests.Request.Tab(com.daryan.tessera.ui.UiRequests.Surface.FILES),
            )
        }
        JSONObject().put("queued", true).put("path", path ?: JSONObject.NULL)
    }

    add(
        "ui.settings",
        "ui",
        "Open Settings",
        "Shows or closes Tessera's Settings sheet in the launcher.",
        objectSchema(
            JSONObject().put("open", booleanProperty("Open it (default true).", true)),
        ),
    ) { args, _ ->
        val open = args.optBoolean("open", true)
        com.daryan.tessera.ui.UiRequests.ask(com.daryan.tessera.ui.UiRequests.Request.Settings(open))
        JSONObject().put("queued", true).put("open", open)
    }

    add(
        "ui.menu",
        "ui",
        "Open the side menu",
        "Opens or closes the launcher's navigation drawer: terminal and browser, the MCP switch, privilege, Settings and Setup.",
        objectSchema(
            JSONObject().put("open", booleanProperty("Open it (default true).", true)),
        ),
    ) { args, _ ->
        val open = args.optBoolean("open", true)
        com.daryan.tessera.ui.UiRequests.ask(com.daryan.tessera.ui.UiRequests.Request.Menu(open))
        JSONObject().put("queued", true).put("open", open)
    }

    // ---- the launcher's home --------------------------------------------------------------

    add(
        "home.tabs",
        "ui",
        "Read the home layout",
        "The tabs the user made (name and apps in each), plus the apps pinned to every tab and the ones in Favorites. The built-in tabs are not listed; see apps.list for every app id.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val store = container.tabStore
        JSONObject()
            .put("tabs", JSONArray(store.tabs.value.map { tab ->
                JSONObject().put("name", tab.name).put("apps", JSONArray(tab.appIds))
            }))
            .put("pinned", JSONArray(store.pinned.value))
            .put("favorites", JSONArray(store.favorites.value))
    }

    add(
        "home.tabs.save",
        "ui",
        "Save a home tab",
        "Creates a home tab, or replaces the apps in one with the same name. Names are unique and blank names are ignored. Use apps.list for ids.",
        objectSchema(
            JSONObject()
                .put("name", stringProperty("The tab's name."))
                .put("apps", arrayProperty("App ids in this tab; an empty list leaves it empty.")),
            required = listOf("name", "apps"),
        ),
    ) { args, _ ->
        val name = args.requireString("name").trim()
        if (name.isEmpty()) throw IllegalArgumentException("name is empty")
        val array = args.optJSONArray("apps") ?: throw IllegalArgumentException("apps must be an array")
        val ids = (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        container.tabStore.save(name, ids)
        JSONObject().put("ok", true).put("name", name).put("apps", JSONArray(ids))
    }

    add(
        "home.tabs.delete",
        "ui",
        "Delete a home tab",
        "Removes one of the tabs the user made. The apps themselves are untouched.",
        objectSchema(
            JSONObject().put("name", stringProperty("The tab name from home.tabs.")),
            required = listOf("name"),
        ),
        destructive = true,
    ) { args, _ ->
        val name = args.requireString("name")
        container.tabStore.remove(name)
        JSONObject().put("ok", true).put("name", name)
    }

    add(
        "home.pin",
        "ui",
        "Pin apps to every tab",
        "Replaces the pinned app list, so the chosen apps sit at the top of every home tab. An empty list unpins everything.",
        objectSchema(JSONObject().put("apps", arrayProperty("App ids to pin; empty clears the list."))),
    ) { args, _ ->
        val array = args.optJSONArray("apps") ?: throw IllegalArgumentException("apps must be an array")
        val ids = (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        container.tabStore.setPinned(ids)
        JSONObject().put("ok", true).put("pinned", JSONArray(ids))
    }

    add(
        "home.favorite",
        "ui",
        "Choose Favorites",
        "Replaces the apps in the Favorites tab. An empty list empties it.",
        objectSchema(JSONObject().put("apps", arrayProperty("App ids to favorite; empty clears the list."))),
    ) { args, _ ->
        val array = args.optJSONArray("apps") ?: throw IllegalArgumentException("apps must be an array")
        val ids = (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        container.tabStore.setFavorites(ids)
        JSONObject().put("ok", true).put("favorites", JSONArray(ids))
    }

    // ---- permissions and shortcuts --------------------------------------------------------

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
                        )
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

    add(
        "shortcuts.list",
        "shortcuts",
        "List shortcuts",
        "Commands the user put on the launcher, with their window/root flags.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONArray().also { out ->
            container.shortcuts.shortcuts.value.forEach { s ->
                out.put(
                    JSONObject()
                        .put("id", s.id)
                        .put("name", s.name)
                        .put("description", s.description)
                        .put("command", s.command)
                        .put("kind", s.kind)
                        .put("target", s.target)
                        .put("window", s.window)
                        // The effective identity: a permission override may set root too.
                        .put("root", container.permissions.apply(s.toManifest()).permissions.root)
                        .put(
                            "web",
                            s.web?.let {
                                JSONObject()
                                    .put("port", it.port)
                                    .put("path", it.path)
                                    .put("startCommand", it.startCommand)
                                    .put("auth", it.auth)
                            } ?: JSONObject.NULL,
                        ),
                )
            }
        }
    }

    add(
        "shortcuts.save",
        "shortcuts",
        "Add or change a launcher icon",
        "Puts a command on the launcher as its own icon, or edits one. Use this after installing something in a terminal (npm, bun, curl, brew, pnpm, …): pass the executable as `command`. Omit `id` to add a new icon; its id is derived from the name (\"Probe\" becomes \"probe\"). Pass an id from shortcuts.list to change that shortcut; an unknown id adds a shortcut with that id.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("Shortcut id to change, or the id for a new shortcut. Omit to derive it from the name."))
                .put("name", stringProperty("Name shown under the icon."))
                .put("command", stringProperty("Shell command to run, e.g. `bun` or `'/opt/app/run'`. Required for kind command."))
                .put("kind", stringProperty("What the tile opens: command, folder, file, url or browser.", listOf("command", "folder", "file", "url", "browser"), default = "command"))
                .put("target", stringProperty("Folder path, file path or address, for kinds folder, file and url."))
                .put("window", booleanProperty("Run in a window with a display (a GUI program) instead of a terminal.", false))
                .put("root", booleanProperty("Run as root inside the container.", false))
                .put("icon", stringProperty("Icon key.", listOf("terminal", "code", "globe", "monitor", "folder", "spark"), default = "terminal"))
                .put("packages", stringProperty("JSON array of Debian packages the command needs, e.g. [\"git\"]."))
                .put("storage", booleanProperty("Mount the phone's shared storage at /home/user/Phone.", true))
                .put("startFolder", stringProperty("Guest folder to start in; empty is the home folder."))
                .put("description", stringProperty("Text shown under the name."))
                .put("web", stringProperty("JSON object for a command that serves a local UI, e.g. {\"port\":0,\"path\":\"/\"}; its tile then opens that page as a browser tab instead of a terminal.")),
            required = listOf("name"),
        ),
    ) { args, _ ->
        val id = args.optionalString("id")
        val existing = id?.let { wanted -> container.shortcuts.shortcuts.value.firstOrNull { it.id == wanted } }
        val name = args.optionalString("name") ?: existing?.name ?: throw IllegalArgumentException("name is required")
        val kind = args.optionalString("kind") ?: existing?.kind ?: Shortcut.KIND_COMMAND
        val target = args.optionalString("target") ?: existing?.target.orEmpty()
        val command = when {
            kind != Shortcut.KIND_COMMAND -> args.optionalString("command") ?: existing?.command.orEmpty()
            else -> args.optionalString("command") ?: existing?.command ?: throw IllegalArgumentException("command is required")
        }
        if (kind in setOf(Shortcut.KIND_FOLDER, Shortcut.KIND_FILE, Shortcut.KIND_URL) && target.isBlank()) {
            throw IllegalArgumentException("target is required for kind $kind")
        }
        val packages = args.optString("packages").takeIf { it.isNotBlank() }
            ?.let { text -> JSONArray(text).let { array -> (0 until array.length()).map { array.getString(it) } } }
            ?: existing?.packages ?: emptyList()
        val web = args.optionalString("web")?.takeIf { it.isNotBlank() }?.let { raw ->
            val o = JSONObject(raw)
            com.daryan.tessera.container.WebUi(
                port = o.optInt("port", 0).coerceIn(0, 65_535),
                path = o.optString("path", "/").let { if (it.startsWith("/")) it else "/$it" },
                startCommand = o.optString("startCommand", ""),
                auth = o.optString("auth", "none"),
                username = o.optString("username", ""),
                password = o.optString("password", ""),
            ).also { it.validate().firstOrNull()?.let { problem -> throw IllegalArgumentException(problem) } }
        } ?: existing?.web
        val shortcut = Shortcut(
            // An unknown id is the new shortcut's id, so a guess creates instead of failing.
            id = existing?.id ?: id.orEmpty(),
            name = name,
            command = command,
            kind = kind,
            target = target,
            window = if (args.has("window")) args.optBoolean("window") else existing?.window ?: false,
            root = if (args.has("root")) args.optBoolean("root") else existing?.root ?: false,
            icon = args.optionalString("icon") ?: existing?.icon ?: "terminal",
            packages = packages,
            storage = if (args.has("storage")) args.optBoolean("storage") else existing?.storage ?: true,
            startFolder = args.optionalString("startFolder") ?: existing?.startFolder.orEmpty(),
            description = args.optionalString("description") ?: existing?.description.orEmpty(),
            web = web,
        )
        val saved = if (shortcut.id.isNotEmpty()) shortcut
        else shortcut.copy(id = Shortcut.newId(name, container.shortcuts.shortcuts.value.map { it.id }))
        container.shortcuts.save(saved)
        container.permissions.carryShortcutRoot(saved)
        JSONObject().put("ok", true).put("id", saved.id).put("shortcut", shortcutJson(saved))
    }

    add(
        "shortcuts.delete",
        "shortcuts",
        "Remove a launcher icon",
        "Removes a shortcut the user added. Built-in app entries are not shortcuts; use apps.list.",
        objectSchema(
            JSONObject().put("id", stringProperty("The shortcut id from shortcuts.list.")),
            required = listOf("id"),
        ),
    ) { args, _ ->
        val id = args.requireString("id")
        if (container.shortcuts.shortcuts.value.none { it.id == id }) {
            throw IllegalArgumentException("No shortcut '$id'; call shortcuts.list")
        }
        container.shortcuts.delete(id)
        JSONObject().put("ok", true)
    }

    add(
        "shortcuts.run",
        "shortcuts",
        "Run a shortcut",
        "Starts one of the user's shortcuts exactly as its icon does. Pass root to start this one session as root or user without changing the tile.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("The shortcut id from shortcuts.list."))
                .put("root", booleanProperty("Start this session as root (true) or the user (false). Omit to use the saved identity.")),
            required = listOf("id"),
        ),
    ) { args, _ ->
        val id = args.requireString("id")
        val shortcut = container.shortcuts.shortcuts.value.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("No shortcut '$id'; call shortcuts.list")
        val manifest = shortcut.toManifest(container.diagnostics.dir)
        val launch = bridge.applyOverrides(manifest).let { effective ->
            if (args.has("root")) effective.copy(permissions = effective.permissions.copy(root = args.optBoolean("root"))) else effective
        }
        bridge.launch(launch)
    }

    // ---- web UIs --------------------------------------------------------------------------

    /** The tab a tool means: the one it named, or the active one. */
    suspend fun webSurface(args: JSONObject): com.daryan.tessera.browser.WebBrowser.Surface =
        com.daryan.tessera.browser.WebBrowser.surface(args.optionalString("tab")?.takeIf { it.isNotBlank() })

    /** Waits for a tab the activity is still creating; a null [id] means it was the first. */
    suspend fun webOpened(id: String?): com.daryan.tessera.browser.WebBrowser.Surface {
        if (id != null) return com.daryan.tessera.browser.WebBrowser.awaitSurface(id)
        val deadline = System.currentTimeMillis() + 6_000
        while (!com.daryan.tessera.browser.WebBrowser.isOpen() && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(80)
        }
        if (!com.daryan.tessera.browser.WebBrowser.isOpen()) throw IllegalStateException("The browser screen didn't open")
        return com.daryan.tessera.browser.WebBrowser.surface()
    }

    fun tabProperty(builder: JSONObject): JSONObject =
        builder.put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))

    /** X11 keysyms for the names a person would use; a single character is its own keysym. */
    fun keysym(name: String): Int {
        val key = name.trim().lowercase()
        val named = when (key) {
            "enter", "return" -> 0xFF0D
            "tab" -> 0xFF09
            "escape", "esc" -> 0xFF1B
            "backspace" -> 0xFF08
            "delete", "del" -> 0xFFFF
            "space" -> 0x20
            "left" -> 0xFF51
            "up" -> 0xFF52
            "right" -> 0xFF53
            "down" -> 0xFF54
            "home" -> 0xFF50
            "end" -> 0xFF57
            "pageup", "page_up" -> 0xFF55
            "pagedown", "page_down" -> 0xFF56
            "insert" -> 0xFF63
            else -> null
        }
        return named ?: key.singleOrNull()?.code
            ?: throw IllegalArgumentException("Unknown key '$name'; use a character or one of enter, tab, esc, backspace, delete, space, arrows, home, end, pageup, pagedown")
    }

    add(
        "web.list",
        "web",
        "List web UIs",
        "Loopback ports running apps are listening on, with the URL each one's web page is at. Ports are random per run, so ask here instead of assuming one.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONArray().also { out ->
            container.sessions.sessions.value.filter { it.running && it.app.permissions.network }.forEach { s ->
                val ports = runCatching { WebPorts.forSession(s.session.id, s.pid, WebPorts.suFor(s.backend)) }.getOrDefault(emptyList())
                if (ports.isEmpty()) return@forEach
                val path = s.app.web?.path?.takeIf { it.isNotBlank() } ?: "/"
                val suffix = if (path.startsWith("/")) path else "/$path"
                out.put(
                    JSONObject()
                        .put("session", s.session.id)
                        .put("app", s.app.name)
                        .put("appId", s.app.id)
                        .put("ports", JSONArray(ports))
                        .put("urls", JSONArray(ports.map { "http://127.0.0.1:$it$suffix" })),
                )
            }
        }
    }

    add(
        "web.tabs",
        "web",
        "List open tabs",
        "The tabs in the browser window: a web UI or a Linux display each, with the id every other web.* tool takes. The active one is what the user sees.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val tabs = JSONArray()
        com.daryan.tessera.browser.WebBrowser.all().forEach { surface ->
            tabs.put(
                JSONObject()
                    .put("id", surface.id)
                    .put("kind", surface.kind)
                    .put("title", surface.title())
                    .put("url", com.daryan.tessera.browser.WebBrowser.onView(surface) { it.view.url })
                    .put("active", surface.id == com.daryan.tessera.browser.WebBrowser.activeId())
                    .put("zoom", runCatching { surface.zoomNow() }.getOrDefault(1f)),
            )
        }
        JSONObject()
            .put("active", com.daryan.tessera.browser.WebBrowser.activeId() ?: JSONObject.NULL)
            .put("tabs", tabs)
    }

    add(
        "web.history",
        "web",
        "Browser history",
        "The pages Tessera's browser loaded, newest first, or clears them. The address bar shows the same list while typing.",
        objectSchema(
            JSONObject().put("action", stringProperty("list (default) or clear.", listOf("list", "clear"), "list")),
        ),
    ) { args, _ ->
        val action = args.optString("action", "list").lowercase()
        when (action) {
            "list" -> JSONObject().put("history", JSONArray(com.daryan.tessera.browser.BrowserHistory.list(context)))
            "clear" -> {
                com.daryan.tessera.browser.BrowserHistory.clear(context)
                JSONObject().put("ok", true).put("history", JSONArray())
            }
            else -> throw IllegalArgumentException("action must be list or clear")
        }
    }

    add(
        "web.open",
        "web",
        "Open an app's web UI",
        "Shows a running app's web page in a new tab. Without a port, uses the first loopback port the app is listening on.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("Session id from sessions.list, or app id. Defaults to the only running app with a web UI."))
                .put("port", integerProperty("Loopback port, when more than one is listening.", 0)),
        ),
    ) { args, _ ->
        val id = args.optionalString("id")
        val candidates = container.sessions.sessions.value.filter { it.running && it.app.permissions.network }
        val session = (id?.let { key -> candidates.firstOrNull { it.session.id == key || it.app.id == key } })
            ?: candidates.singleOrNull()
            ?: throw IllegalArgumentException("Name the session or app id; call web.list")
        val ports = runCatching { WebPorts.forSession(session.session.id, session.pid, WebPorts.suFor(session.backend)) }.getOrDefault(emptyList())
        val port = args.optInt("port", 0).takeIf { it > 0 }
            ?: ports.firstOrNull()
            ?: throw IllegalArgumentException("${session.app.name} isn't listening on a loopback port yet")
        val path = session.app.web?.path?.takeIf { it.isNotBlank() } ?: "/"
        val url = "http://127.0.0.1:$port" + if (path.startsWith("/")) path else "/$path"
        val tab = com.daryan.tessera.browser.WebSurfaceActivity.openWeb(
            context,
            url,
            session.app.name,
            session.app.web?.username?.takeIf { it.isNotBlank() },
            session.app.web?.password?.takeIf { it.isNotBlank() },
        )
        val surface = webOpened(tab)
        JSONObject().put("ok", true).put("tab", surface.id).put("url", url)
    }

    add(
        "web.new",
        "web",
        "Open a tab",
        "Adds a tab to the browser window and loads a URL in it, or leaves it blank. Use this to keep a harness UI open while another tab drives a different one.",
        objectSchema(
            JSONObject()
                .put("url", stringProperty("Full http(s) URL; omit for a blank tab."))
                .put("title", stringProperty("Tab title until the page sets one."))
                .put("wait", booleanProperty("Wait for the page to finish loading (default true).", true)),
        ),
    ) { args, _ ->
        val url = args.optionalString("url")?.takeIf { it.isNotBlank() } ?: "about:blank"
        val tab = com.daryan.tessera.browser.WebSurfaceActivity.openWeb(
            context,
            url,
            args.optionalString("title") ?: "New tab",
        )
        val surface = webOpened(tab)
        if (url != "about:blank" && args.optBoolean("wait", true)) {
            com.daryan.tessera.browser.WebBrowser.awaitReady(surface)
        }
        browserState(surface.id)
    }

    add(
        "web.navigate",
        "web",
        "Open a URL in Tessera's browser",
        "Shows a page in the in-app browser, opening the screen if it isn't up. With id (a session or app id) and an optional port, it builds the app's loopback URL instead. Waits for the page by default.",
        tabProperty(
            objectSchema(
                JSONObject()
                    .put("url", stringProperty("Full http(s) URL. Omit to use a running app's loopback URL."))
                    .put("id", stringProperty("Session id from sessions.list, or app id, for a loopback URL."))
                    .put("port", integerProperty("Loopback port, when more than one is listening.", 0))
                    .put("newTab", booleanProperty("Open in a new tab instead of the chosen one.", false))
                    .put("wait", booleanProperty("Wait for the page to finish loading (default true).", true)),
            ),
        ),
    ) { args, _ ->
        val direct = args.optionalString("url")?.takeIf { it.isNotBlank() }
        val target = direct ?: run {
            val id = args.optionalString("id")
            val candidates = container.sessions.sessions.value.filter { it.running && it.app.permissions.network }
            val session = (id?.let { key -> candidates.firstOrNull { it.session.id == key || it.app.id == key } })
                ?: candidates.singleOrNull()
                ?: throw IllegalArgumentException("Pass a url, or name a running session/app id; call web.list")
            val ports = runCatching { WebPorts.forSession(session.session.id, session.pid, WebPorts.suFor(session.backend)) }.getOrDefault(emptyList())
            val port = args.optInt("port", 0).takeIf { it > 0 }
                ?: ports.firstOrNull()
                ?: throw IllegalArgumentException("${session.app.name} isn't listening on a loopback port yet")
            val path = session.app.web?.path?.takeIf { it.isNotBlank() } ?: "/"
            "http://127.0.0.1:$port" + if (path.startsWith("/")) path else "/$path"
        }
        val wait = args.optBoolean("wait", true)
        val fresh = args.optBoolean("newTab", false) || !com.daryan.tessera.browser.WebBrowser.isOpen()
        if (fresh) {
            val tab = com.daryan.tessera.browser.WebSurfaceActivity.openWeb(context, target, "Web")
            val surface = webOpened(tab)
            // The new screen already loads this URL; don't load it twice.
            if (wait) com.daryan.tessera.browser.WebBrowser.awaitReady(surface)
            return@add browserState(surface.id)
        }
        val surface = webSurface(args)
        val before = com.daryan.tessera.browser.WebBrowser.onView(surface) { s ->
            if (s.view.url == target) s.view.reload() else s.view.loadUrl(target)
            s.loads
        }
        if (wait) com.daryan.tessera.browser.WebBrowser.awaitLoad(surface, before)
        browserState(surface.id)
    }

    add(
        "web.select",
        "web",
        "Switch tab",
        "Makes a tab the visible one, so the user sees what the agent is driving.",
        objectSchema(
            JSONObject().put("tab", stringProperty("Tab id from web.tabs.")),
            required = listOf("tab"),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        surface.activate()
        com.daryan.tessera.browser.WebBrowser.activate(surface.id)
        kotlinx.coroutines.delay(80)
        browserState(surface.id)
    }

    add(
        "web.state",
        "web",
        "Read the browser",
        "The tab's URL, title, load state, scroll position, zoom and whether back/forward are possible.",
        objectSchema(JSONObject().put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))),
        readOnly = true,
    ) { args, _ -> browserState(args.optionalString("tab")) }

    add(
        "web.back",
        "web",
        "Go back",
        "Steps back through the tab's history and waits for the page.",
        objectSchema(JSONObject().put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))),
    ) { args, _ ->
        val surface = webSurface(args)
        val before = com.daryan.tessera.browser.WebBrowser.onView(surface) { s ->
            if (!s.view.canGoBack()) throw IllegalStateException("Already at the first page")
            s.view.goBack()
            s.loads
        }
        com.daryan.tessera.browser.WebBrowser.awaitLoad(surface, before)
        browserState(surface.id)
    }

    add(
        "web.forward",
        "web",
        "Go forward",
        "Steps forward through the tab's history and waits for the page.",
        objectSchema(JSONObject().put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))),
    ) { args, _ ->
        val surface = webSurface(args)
        val before = com.daryan.tessera.browser.WebBrowser.onView(surface) { s ->
            if (!s.view.canGoForward()) throw IllegalStateException("Already at the last page")
            s.view.goForward()
            s.loads
        }
        com.daryan.tessera.browser.WebBrowser.awaitLoad(surface, before)
        browserState(surface.id)
    }

    add(
        "web.reload",
        "web",
        "Reload the page",
        "Reloads the tab's page and waits for it.",
        objectSchema(JSONObject().put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))),
    ) { args, _ ->
        val surface = webSurface(args)
        val before = com.daryan.tessera.browser.WebBrowser.onView(surface) { s ->
            s.view.reload()
            s.loads
        }
        com.daryan.tessera.browser.WebBrowser.awaitLoad(surface, before)
        browserState(surface.id)
    }

    add(
        "web.stop",
        "web",
        "Stop loading",
        "Stops the page that is loading.",
        objectSchema(JSONObject().put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))),
    ) { args, _ ->
        val surface = webSurface(args)
        com.daryan.tessera.browser.WebBrowser.onView(surface) { it.view.stopLoading() }
        browserState(surface.id)
    }

    add(
        "web.close",
        "web",
        "Close a tab",
        "Closes a tab, or the browser window when it was the last one. The app whose page it showed keeps running.",
        objectSchema(JSONObject().put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))),
    ) { args, _ ->
        val surface = webSurface(args)
        val id = surface.id
        val remaining = com.daryan.tessera.browser.WebBrowser.all().count { it.id != id }
        surface.close()
        if (remaining == 0) {
            JSONObject().put("closed", id).put("open", false)
        } else {
            kotlinx.coroutines.delay(150)
            browserState()
        }
    }

    add(
        "web.zoom",
        "web",
        "Zoom a tab",
        "Sets a tab's zoom: `fit` returns to fit, `scale` sets the multiplier, `by` multiplies the current one. Displays zoom through noVNC's own scale, so taps still land on the right pixel and one-finger drag pans when zoomed; web pages use the page zoom.",
        objectSchema(
            JSONObject()
                .put("fit", booleanProperty("Reset to fit (1×).", false))
                .put("scale", numberProperty("Zoom multiplier relative to fit; 1 is fit, 2 is twice as large."))
                .put("by", numberProperty("Multiply the current zoom, e.g. 1.25 for one step in."))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val scale = args.optDouble("scale", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
        val by = args.optDouble("by", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
        val fit = args.optBoolean("fit", false)
        if (scale == null && by == null && !fit) {
            throw IllegalArgumentException("Pass fit, scale or by")
        }
        surface.zoomTo(scale, by, fit)
        browserState(surface.id)
    }

    add(
        "web.text",
        "web",
        "Read the page's text",
        "The visible text of the page, or of the first element matching selector. Useful for reading a harness's dashboard.",
        objectSchema(
            JSONObject()
                .put("selector", stringProperty("CSS selector. Defaults to the whole body."))
                .put("maxLength", integerProperty("Truncate after this many characters (default 20000).", 20_000))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
        ),
        readOnly = true,
    ) { args, _ ->
        val surface = webSurface(args)
        val selector = args.optionalString("selector")?.takeIf { it.isNotBlank() }
        val max = args.optInt("maxLength", 20_000).coerceIn(1, 1_000_000)
        val target = selector?.let { "document.querySelector(${JSONObject.quote(it)})" } ?: "document.body"
        val js = "(() => { const e = $target; if (!e) return null; return (e.innerText ?? e.textContent ?? '').slice(0, $max); })()"
        val text = com.daryan.tessera.browser.WebBrowser.eval(js, surface) as? String
            ?: throw IllegalArgumentException("Nothing matches ${selector ?: "the page"}")
        JSONObject().put("tab", surface.id).put("selector", selector ?: "body").put("text", text)
    }

    add(
        "web.html",
        "web",
        "Read the page's HTML",
        "The HTML of the page, or of the first element matching selector.",
        objectSchema(
            JSONObject()
                .put("selector", stringProperty("CSS selector. Defaults to the whole document."))
                .put("maxLength", integerProperty("Truncate after this many characters (default 200000).", 200_000))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
        ),
        readOnly = true,
    ) { args, _ ->
        val surface = webSurface(args)
        val selector = args.optionalString("selector")?.takeIf { it.isNotBlank() }
        val max = args.optInt("maxLength", 200_000).coerceIn(1, 2_000_000)
        val target = selector?.let { "document.querySelector(${JSONObject.quote(it)})" } ?: "document.documentElement"
        val js = "(() => { const e = $target; if (!e) return null; return (e.outerHTML ?? '').slice(0, $max); })()"
        val html = com.daryan.tessera.browser.WebBrowser.eval(js, surface) as? String
            ?: throw IllegalArgumentException("Nothing matches ${selector ?: "the page"}")
        JSONObject().put("tab", surface.id).put("selector", selector ?: "document").put("html", html)
    }

    add(
        "web.click",
        "web",
        "Click an element",
        "Clicks the first element matching a CSS selector, scrolling it into view first.",
        objectSchema(
            JSONObject()
                .put("selector", stringProperty("CSS selector, e.g. `button[type=submit]`."))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
            required = listOf("selector"),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val selector = args.requireString("selector")
        val js = """
            (() => {
              const e = document.querySelector(${JSONObject.quote(selector)});
              if (!e) return false;
              e.scrollIntoView({block: 'center', inline: 'center'});
              e.click();
              return true;
            })()
        """.trimIndent()
        if (com.daryan.tessera.browser.WebBrowser.eval(js, surface) != true) {
            throw IllegalArgumentException("Nothing matches $selector")
        }
        JSONObject().put("tab", surface.id).put("clicked", selector)
    }

    add(
        "web.tap",
        "web",
        "Tap like a finger",
        "Taps at view pixels (the same space as web.screenshot), or at the centre of a selector. A tap on a display clicks that point in Linux and raises the keyboard; holdMs makes it a long-press. Unlike web.click this goes through the real touch pipeline, so canvas UIs (noVNC) and gesture handlers see a human tap.",
        objectSchema(
            JSONObject()
                .put("x", numberProperty("View X in pixels, with y."))
                .put("y", numberProperty("View Y in pixels, with x."))
                .put("selector", stringProperty("Tap an element's centre instead of x/y."))
                .put("holdMs", integerProperty("Hold this long for a long-press (default 40).", 40))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val x: Float
        val y: Float
        val selector = args.optionalString("selector")?.takeIf { it.isNotBlank() }
        if (selector != null) {
            val rect = com.daryan.tessera.browser.WebBrowser.eval(
                """(() => { const e = document.querySelector(${JSONObject.quote(selector)}); if (!e) return null;
                   const r = e.getBoundingClientRect(); return {x: r.left + r.width / 2, y: r.top + r.height / 2}; })()""",
                surface,
            ) as? JSONObject ?: throw IllegalArgumentException("Nothing matches $selector")
            x = rect.optDouble("x").toFloat()
            y = rect.optDouble("y").toFloat()
        } else {
            if (!args.has("x") || !args.has("y")) throw IllegalArgumentException("Pass x and y, or a selector")
            x = args.optDouble("x", 0.0).toFloat()
            y = args.optDouble("y", 0.0).toFloat()
        }
        val hold = args.optInt("holdMs", 40).coerceIn(0, 5_000).toLong()
        com.daryan.tessera.browser.WebBrowser.tap(surface, x, y, hold)
        JSONObject().put("tab", surface.id).put("x", x).put("y", y).put("heldMs", hold)
    }

    add(
        "web.swipe",
        "web",
        "Swipe like a finger",
        "Drags one finger between two view points. A page scrolls or drags; a display pans when zoomed and sends the drag to Linux otherwise. Use it for pull-to-refresh, sliders and canvas gestures that the selector tools cannot reach.",
        objectSchema(
            JSONObject()
                .put("from_x", numberProperty("Start X in view pixels."))
                .put("from_y", numberProperty("Start Y in view pixels."))
                .put("to_x", numberProperty("End X in view pixels."))
                .put("to_y", numberProperty("End Y in view pixels."))
                .put("durationMs", integerProperty("How long the gesture takes (default 240).", 240))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
            required = listOf("from_x", "from_y", "to_x", "to_y"),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val duration = args.optInt("durationMs", 240).coerceIn(1, 10_000).toLong()
        com.daryan.tessera.browser.WebBrowser.swipe(
            surface,
            args.optDouble("from_x", 0.0).toFloat(),
            args.optDouble("from_y", 0.0).toFloat(),
            args.optDouble("to_x", 0.0).toFloat(),
            args.optDouble("to_y", 0.0).toFloat(),
            duration,
        )
        JSONObject().put("tab", surface.id).put("swiped", true).put("durationMs", duration)
    }

    add(
        "web.type",
        "web",
        "Type like a keyboard",
        "Types text into a selector, or into whatever is focused. On a display it sends X11 keysyms through noVNC, so a Linux app receives it exactly as from a keyboard. On a web page it focuses the element, inserts the text and fires input/change; submit presses Enter or submits the form.",
        objectSchema(
            JSONObject()
                .put("selector", stringProperty("CSS selector of the input, textarea or contenteditable. Defaults to the focused element."))
                .put("text", stringProperty("What to type."))
                .put("submit", booleanProperty("Press Enter, or submit the form (default false).", false))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
            required = listOf("text"),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val text = args.requireString("text")
        val submit = args.optBoolean("submit", false)
        if (surface.kind == "display") {
            val typed = com.daryan.tessera.browser.WebBrowser.eval(
                "(() => { const i = window.__tesseraInput; return i ? i.type(${JSONObject.quote(text)}) : 0; })()",
                surface,
            ) as? Number ?: 0
            if (typed.toInt() != text.length) throw IllegalStateException("The display isn't ready for input yet")
            if (submit) com.daryan.tessera.browser.WebBrowser.eval("window.__tesseraInput&&__tesseraInput.press(65293)", surface)
            return@add JSONObject()
                .put("tab", surface.id)
                .put("typed", text.length)
                .put("submitted", submit)
        }
        val selector = args.optionalString("selector")?.takeIf { it.isNotBlank() }
        val target = selector?.let { "document.querySelector(${JSONObject.quote(it)})" } ?: "document.activeElement"
        val js = """
            (() => {
              const e = $target;
              if (!e || e === document.body || e === document.documentElement) return "missing";
              e.focus();
              const text = ${JSONObject.quote(text)};
              if (e.isContentEditable) {
                document.execCommand('insertText', false, text);
                if (e.textContent !== text && !e.textContent?.includes(text)) e.textContent = text;
              } else if (e instanceof HTMLInputElement || e instanceof HTMLTextAreaElement) {
                const proto = e instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
                if (setter) setter.call(e, text); else e.value = text;
              } else {
                return "missing";
              }
              e.dispatchEvent(new Event('input', {bubbles: true}));
              e.dispatchEvent(new Event('change', {bubbles: true}));
              if ($submit) {
                if (e.form && e.form.requestSubmit) e.form.requestSubmit();
                else e.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true}));
              }
              return "typed";
            })()
        """.trimIndent()
        if (com.daryan.tessera.browser.WebBrowser.eval(js, surface) != "typed") {
            throw IllegalArgumentException(
                if (selector != null) "Nothing matches $selector" else "Nothing is focused; pass a selector",
            )
        }
        JSONObject().put("tab", surface.id).put("typed", selector ?: "focused").put("length", text.length).put("submitted", submit)
    }

    add(
        "web.key",
        "web",
        "Press a key",
        "Presses one key, as a keyboard would: a character, or enter/tab/esc/backspace/delete/space/arrows/home/end/pageup/pagedown. On a display it goes through noVNC to Linux; on a web page it reaches the focused element and types printable characters.",
        objectSchema(
            JSONObject()
                .put("key", stringProperty("Key name or a single character, e.g. enter, tab, esc, a, /."))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
            required = listOf("key"),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val name = args.requireString("key")
        val code = keysym(name)
        if (surface.kind == "display") {
            val sent = com.daryan.tessera.browser.WebBrowser.eval(
                "window.__tesseraInput&&__tesseraInput.press($code)||0",
                surface,
            ) as? Number ?: 0
            if (sent.toInt() != 1) throw IllegalStateException("The display isn't ready for input yet")
            return@add JSONObject().put("tab", surface.id).put("key", name).put("keysym", code)
        }
        val webKey = when (name.trim().lowercase()) {
            "enter", "return" -> "Enter"
            "tab" -> "Tab"
            "escape", "esc" -> "Escape"
            "backspace" -> "Backspace"
            "delete", "del" -> "Delete"
            "space" -> " "
            "left" -> "ArrowLeft"
            "up" -> "ArrowUp"
            "right" -> "ArrowRight"
            "down" -> "ArrowDown"
            "home" -> "Home"
            "end" -> "End"
            "pageup", "page_up" -> "PageUp"
            "pagedown", "page_down" -> "PageDown"
            else -> name
        }
        val js = """
            (() => {
              const e = document.activeElement || document.body;
              const key = ${JSONObject.quote(webKey)};
              e.dispatchEvent(new KeyboardEvent('keydown', {key, bubbles: true, cancelable: true}));
              if (key.length === 1 && (e.isContentEditable || e instanceof HTMLInputElement || e instanceof HTMLTextAreaElement)) {
                document.execCommand('insertText', false, key);
                e.dispatchEvent(new Event('input', {bubbles: true}));
              }
              e.dispatchEvent(new KeyboardEvent('keyup', {key, bubbles: true, cancelable: true}));
              return true;
            })()
        """.trimIndent()
        com.daryan.tessera.browser.WebBrowser.eval(js, surface)
        JSONObject().put("tab", surface.id).put("key", webKey)
    }

    add(
        "web.eval",
        "web",
        "Run JavaScript in the page",
        "Evaluates JavaScript in the open page and returns its value. The escape hatch for anything the other web.* tools don't cover.",
        objectSchema(
            JSONObject()
                .put("script", stringProperty("JavaScript expression or IIFE."))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
            required = listOf("script"),
        ),
        destructive = true,
    ) { args, _ ->
        val surface = webSurface(args)
        val value = com.daryan.tessera.browser.WebBrowser.eval(args.requireString("script"), surface)
        JSONObject().put("tab", surface.id).put("result", value ?: JSONObject.NULL)
    }

    add(
        "web.wait",
        "web",
        "Wait for an element",
        "Waits until a CSS selector appears (or disappears, with gone=true), then returns. Fails after the timeout.",
        objectSchema(
            JSONObject()
                .put("selector", stringProperty("CSS selector."))
                .put("gone", booleanProperty("Wait for it to disappear instead.", false))
                .put("timeoutMs", integerProperty("Give up after this long (default 10000).", 10_000))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
            required = listOf("selector"),
        ),
        readOnly = true,
    ) { args, _ ->
        val surface = webSurface(args)
        val selector = args.requireString("selector")
        val gone = args.optBoolean("gone", false)
        val timeout = args.optLong("timeoutMs", 10_000).coerceIn(100, 120_000)
        val quoted = JSONObject.quote(selector)
        val start = System.currentTimeMillis()
        val deadline = start + timeout
        while (System.currentTimeMillis() < deadline) {
            val found = com.daryan.tessera.browser.WebBrowser.eval("!!document.querySelector($quoted)", surface) == true
            if (found != gone) return@add JSONObject()
                .put("tab", surface.id)
                .put("selector", selector)
                .put("gone", gone)
                .put("waitedMs", System.currentTimeMillis() - start)
            kotlinx.coroutines.delay(100)
        }
        throw IllegalStateException(
            if (gone) "$selector is still there after ${timeout}ms" else "Nothing matching $selector after ${timeout}ms",
        )
    }

    add(
        "web.scroll",
        "web",
        "Scroll the page",
        "Scrolls the page to a position, or by a delta with by=true.",
        objectSchema(
            JSONObject()
                .put("x", integerProperty("Horizontal position or delta.", 0))
                .put("y", integerProperty("Vertical position or delta.", 0))
                .put("by", booleanProperty("Scroll by this much instead of to it.", false))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val x = args.optInt("x", 0)
        val y = args.optInt("y", 0)
        val by = args.optBoolean("by", false)
        val js = if (by) "window.scrollBy($x, $y); true" else "window.scrollTo($x, $y); true"
        com.daryan.tessera.browser.WebBrowser.eval(js, surface)
        browserState(surface.id)
    }

    add(
        "web.cookies",
        "web",
        "Read or set cookies",
        "Reads the browser's cookies for a URL, or sets one when `set` is passed. Harness dashboards often keep their login in a cookie.",
        objectSchema(
            JSONObject()
                .put("url", stringProperty("Page URL; defaults to the open page."))
                .put("set", stringProperty("A `name=value` cookie to set, instead of reading."))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
        ),
    ) { args, _ ->
        val surface = webSurface(args)
        val url = args.optionalString("url")?.takeIf { it.isNotBlank() }
            ?: com.daryan.tessera.browser.WebBrowser.onView(surface) { it.view.url }
        val set = args.optionalString("set")
        if (set != null) {
            android.webkit.CookieManager.getInstance().setCookie(url, set)
            android.webkit.CookieManager.getInstance().flush()
            JSONObject().put("url", url).put("set", true)
        } else {
            JSONObject().put("url", url).put("cookies", android.webkit.CookieManager.getInstance().getCookie(url) ?: "")
        }
    }

    add(
        "web.console",
        "web",
        "Read the page's console",
        "Messages the page logged (console.log and friends), newest last. Set clear=true to empty the buffer after reading.",
        objectSchema(
            JSONObject()
                .put("clear", booleanProperty("Empty the buffer after reading.", false))
                .put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab.")),
        ),
        readOnly = true,
    ) { args, _ ->
        val surface = webSurface(args)
        val lines = surface.consoleLines()
        if (args.optBoolean("clear", false)) surface.clearConsole()
        JSONObject().put("tab", surface.id).put("count", lines.size).put("lines", JSONArray(lines))
    }

    add(
        "web.screenshot",
        "web",
        "Screenshot the browser",
        "Saves a PNG of the visible page into Tessera's diagnostics folder and returns its path, so the agent can look at the UI it is driving.",
        objectSchema(JSONObject().put("tab", stringProperty("Tab id from web.tabs; defaults to the active tab."))),
        readOnly = true,
    ) { args, _ ->
        val surface = webSurface(args)
        val bitmap = com.daryan.tessera.browser.WebBrowser.screenshot(surface)
        val file = java.io.File(bridge.container.diagnostics.dir, "web-${System.currentTimeMillis()}.png")
        withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        val width = bitmap.width
        val height = bitmap.height
        bitmap.recycle()
        JSONObject()
            .put("tab", surface.id)
            .put("path", file.path)
            .put("width", width)
            .put("height", height)
            .put("bytes", file.length())
    }

    // ---- other Android devices ------------------------------------------------------------

    add(
        "devices.list",
        "devices",
        "List remote devices",
        "Other Android devices this phone can drive with the guest's adb: saved ones, plus what adb reports connected now. Pair a wireless device once with devices.pair; its key stays in Linux.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val connected = container.remoteDevices.connected()
        val state = container.remoteDevices.state.value
        JSONObject()
            .put("ok", connected.ok)
            .put(
                "devices",
                JSONArray().also { out ->
                    state.devices.forEach { d ->
                        out.put(
                            JSONObject()
                                .put("serial", d.serial)
                                .put("name", d.name)
                                .put("address", d.address)
                                .put("transport", d.transport)
                                .put("lastSeen", d.lastSeen),
                        )
                    }
                },
            )
            .put("default", state.default ?: JSONObject.NULL)
            .put("adb", connected.text)
    }

    add(
        "devices.pair",
        "devices",
        "Pair a wireless device",
        "Pairs with Android's Wireless debugging using the code the other phone shows, then connects. The pairing port and the connect port are different: pass both when you have them.",
        objectSchema(
            JSONObject()
                .put("host", stringProperty("The other phone's IP address."))
                .put("pairingPort", integerProperty("Port under 'Pair device with pairing code'."))
                .put("code", stringProperty("The six-digit pairing code."))
                .put("connectPort", integerProperty("Port under 'Wireless debugging', when it differs from the pairing port.", 0)),
            required = listOf("host", "pairingPort", "code"),
        ),
    ) { args, _ ->
        val host = args.requireString("host")
        val pairingPort = args.optInt("pairingPort", 0)
        if (pairingPort !in 1..65535) throw IllegalArgumentException("pairingPort is required")
        val code = args.requireString("code")
        val connectPort = args.optInt("connectPort", 0)
        val result = container.remoteDevices.pair(host, pairingPort, code, connectPort)
        JSONObject().put("ok", result.ok).put("output", result.text)
    }

    add(
        "devices.connect",
        "devices",
        "Connect to a device",
        "Connects to a wireless device that was already paired, or reconnects one Tessera knows.",
        objectSchema(
            JSONObject()
                .put("serial", stringProperty("Saved serial, host:port, or the device's IP."))
                .put("port", integerProperty("Port, when only the IP was given.", 0)),
            required = listOf("serial"),
        ),
    ) { args, _ ->
        val serial = args.requireString("serial")
        val port = args.optInt("port", 0)
        val (host, resolved) = if (port > 0 && ':' !in serial) serial to port
        else serial.substringBefore(':') to (serial.substringAfter(':', "").toIntOrNull() ?: 5555)
        val result = container.remoteDevices.connect(host, resolved)
        JSONObject().put("ok", result.ok).put("output", result.text)
    }

    add(
        "devices.disconnect",
        "devices",
        "Disconnect a device",
        "Ends adb's connection to a wireless device. The pairing stays, so devices.connect brings it back.",
        objectSchema(
            JSONObject().put("serial", stringProperty("Serial or host:port from devices.list.")),
            required = listOf("serial"),
        ),
    ) { args, _ ->
        val result = container.remoteDevices.disconnect(args.requireString("serial"))
        JSONObject().put("ok", result.ok).put("output", result.text)
    }

    add(
        "devices.default",
        "devices",
        "Choose the default device",
        "Sets which device devices.adb uses when it doesn't name one.",
        objectSchema(
            JSONObject().put("serial", stringProperty("Serial from devices.list; blank clears it.")),
        ),
    ) { args, _ ->
        val serial = args.optionalString("serial")
        if (serial != null && container.remoteDevices.state.value.devices.none { it.serial == serial }) {
            throw IllegalArgumentException("Unknown device '$serial'; call devices.list")
        }
        container.remoteDevices.setDefault(serial)
        JSONObject().put("ok", true).put("default", serial ?: JSONObject.NULL)
    }

    add(
        "devices.adb",
        "devices",
        "Run adb on a device",
        "Runs any adb command against a remote device, e.g. [\"shell\", \"pm\", \"list\", \"packages\"]. This is as powerful as a USB cable: installing, uninstalling, reading data.",
        objectSchema(
            JSONObject()
                .put("serial", stringProperty("Device serial from devices.list; defaults to the default or only device."))
                .put("args", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
                    .put("description", "adb arguments, without the adb binary or -s.")),
            required = listOf("args"),
        ),
        destructive = true,
    ) { args, _ ->
        val array = args.optJSONArray("args") ?: throw IllegalArgumentException("args must be an array")
        val argv = (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        if (argv.isEmpty()) throw IllegalArgumentException("args is empty")
        val serial = args.optionalString("serial") ?: container.remoteDevices.serial()
        val full = if (serial != null) listOf("-s", serial) + argv else argv
        val result = container.remoteDevices.adb(full)
        JSONObject().put("ok", result.ok).put("output", result.text)
    }
}

private fun shortcutJson(s: Shortcut): JSONObject = JSONObject()
    .put("id", s.id)
    .put("name", s.name)
    .put("description", s.description)
    .put("command", s.command)
    .put("kind", s.kind)
    .put("target", s.target)
    .put("window", s.window)
    .put("root", s.root)
    .put("icon", s.icon)
    .put("packages", JSONArray(s.packages))
    .put("storage", s.storage)
    .put("startFolder", s.startFolder)
    .put(
        "web",
        s.web?.let {
            JSONObject().put("port", it.port).put("path", it.path).put("startCommand", it.startCommand).put("auth", it.auth)
        } ?: JSONObject.NULL,
    )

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

/** The in-app browser's state, in the shape every web.* tool returns. */
private suspend fun browserState(tab: String? = null): JSONObject {
    val surface = com.daryan.tessera.browser.WebBrowser.surface(tab?.takeIf { it.isNotBlank() })
    val page = com.daryan.tessera.browser.WebBrowser.state(surface)
    val nav = com.daryan.tessera.browser.WebBrowser.onView(surface) { it.view.canGoBack() to it.view.canGoForward() }
    return JSONObject()
        .put("open", true)
        .put("tab", surface.id)
        .put("kind", surface.kind)
        .put("zoom", page["zoom"] ?: 1f)
        .put("url", page["url"] ?: JSONObject.NULL)
        .put("title", page["title"] ?: surface.title())
        .put("ready", page["ready"] ?: JSONObject.NULL)
        .put("canGoBack", nav.first)
        .put("canGoForward", nav.second)
        .put("scrollX", page["scrollX"] ?: 0)
        .put("scrollY", page["scrollY"] ?: 0)
        .put("width", page["width"] ?: 0)
        .put("height", page["height"] ?: 0)
}

/** Resolves [path] and refuses anything outside the folders agents may touch. */
private fun allowedFile(bridge: AgentBridge, path: String): File {
    val file = File(path)
    if (!file.isAbsolute) throw IllegalArgumentException("Path must be absolute: $path")
    val canonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
    val roots = listOf(
        "/sdcard",
        "/storage/emulated/0",
        "/storage/self/primary",
        bridge.container.diagnostics.dir.path,
    ).map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
    val allowed = roots.any { root -> canonical.path == root || canonical.path.startsWith("$root/") }
    if (!allowed) throw IllegalArgumentException("Outside shared storage: $path")
    return canonical
}

/** One message for a denied shared-storage call, saying where access is granted. */
private fun storageDenied(action: String, path: String): String =
    "storage_permission_denied: Tessera can't $action $path. " +
        "Grant storage access in Settings › Apps › Tessera › Permissions › Files and media."

private const val CHANNEL = "agent"
private val NOTIFICATION_ID = java.util.concurrent.atomic.AtomicInteger(4100)
