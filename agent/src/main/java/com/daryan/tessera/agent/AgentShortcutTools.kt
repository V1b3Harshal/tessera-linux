// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.container.carryShortcutRoot
import org.json.JSONArray
import org.json.JSONObject
import com.daryan.tessera.core.WebUi

/** The commands the user put on the launcher. */
internal fun registerShortcutTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val container = bridge.container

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
        // A saved root shortcut is an elevation the user later launches; approving the write
        // keeps an agent from silently turning one of their icons into a root runner.
        escalates = { args ->
            escalationRequested(
                if (args.has("root")) args.optBoolean("root") else null,
                args.optString("id").takeIf { it.isNotBlank() }
                    ?.let { wanted -> container.shortcuts.shortcuts.value.firstOrNull { it.id == wanted }?.root } ?: false,
            )
        },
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
            com.daryan.tessera.core.WebUi(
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
        // Same rule as apps.launch: a one-session or saved root identity is an elevation.
        escalates = { args ->
            val shortcut = container.shortcuts.shortcuts.value.firstOrNull { it.id == args.optString("id") }
            val savedRoot = shortcut?.let { container.permissions.apply(it.toManifest()).permissions.root } ?: false
            escalationRequested(if (args.has("root")) args.optBoolean("root") else null, savedRoot)
        },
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
