// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.core.CompanionCatalog
import com.daryan.tessera.core.ShellApp
import com.daryan.tessera.core.WebLinks
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.container.WebPorts
import org.json.JSONArray
import org.json.JSONObject

internal fun registerWebTools(bridge: AgentBridge) {
    val container = bridge.container
    val context = bridge.context
    val add = ToolRegistrar(bridge)

    // ---- pages in the phone's browser -----------------------------------------------------

    add(
        "web.list",
        "web",
        "List web UIs",
        "Loopback ports running apps are listening on, with the URL each one's web page is at. Ports are random per run, so ask here instead of assuming one. Open one with web.open; it goes to the phone's browser.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONArray().also { out ->
            container.sessions.sessions.value.filter { it.running && it.app.permissions.network }.forEach { session ->
                val ports = runCatching {
                    WebPorts.forSession(session.session.id, session.pid, WebPorts.suFor(session.backend))
                }.getOrDefault(emptyList())
                if (ports.isEmpty()) return@forEach
                out.put(
                    JSONObject()
                        .put("session", session.session.id)
                        .put("app", session.app.name)
                        .put("appId", session.app.id)
                        .put("ports", JSONArray(ports))
                        .put("urls", JSONArray(ports.map { WebLinks.loopback(session.app, it) })),
                )
            }
        }
    }

    add(
        "web.open",
        "web",
        "Open a page in the phone's browser",
        "Opens a URL in whatever browser the phone uses, or a running app's loopback web UI with id (a session or app id) and an optional port. Tessera has no browser of its own, so nothing here can be driven afterwards: for a page an agent must read or click, use the camoufox MCP server.",
        objectSchema(
            JSONObject()
                .put("url", stringProperty("Full http(s) URL. Omit to use a running app's loopback URL."))
                .put("id", stringProperty("Session id from sessions.list, or app id, for a loopback URL."))
                .put("port", integerProperty("Loopback port, when more than one is listening.", 0)),
        ),
    ) { args, _ ->
        val direct = args.optionalString("url")?.takeIf { it.isNotBlank() }
        val url = direct ?: run {
            val id = args.optionalString("id")
            val candidates = container.sessions.sessions.value.filter { it.running && it.app.permissions.network }
            val session = (id?.let { key -> candidates.firstOrNull { it.session.id == key || it.app.id == key } })
                ?: candidates.singleOrNull()
                ?: throw IllegalArgumentException("Pass a url, or name a running session/app id; call web.list")
            val ports = runCatching {
                WebPorts.forSession(session.session.id, session.pid, WebPorts.suFor(session.backend))
            }.getOrDefault(emptyList())
            val port = args.optInt("port", 0).takeIf { it > 0 }
                ?: ports.firstOrNull()
                ?: throw IllegalArgumentException("${session.app.name} isn't listening on a loopback port yet")
            WebLinks.loopback(session.app, port)
        }
        if (!WebLinks.open(context, url)) throw IllegalStateException("No browser on this phone could open $url")
        JSONObject().put("opened", true).put("url", WebLinks.normalized(url))
    }

    // ---- the shell the user drives --------------------------------------------------------

    add(
        "shell.status",
        "shell",
        "Check the shell app",
        "Whether aShellYou (in.hridayan.ashell) is installed, its version, and what Tessera can run by itself. aShellYou handles local ADB and root shells, OTG and wireless debugging, fastboot, logcat and port forwarding for a shell the user drives; shell.device runs a command Tessera runs itself. Read-only; shell.install opens its page.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val status = Privilege.status(context, bridge.su)
        val app = CompanionCatalog.shellApp
        val version = ShellApp.version(context)
        val expected = app?.upstream?.version
        JSONObject()
            .put("app", "ashellyou")
            .put("package", ShellApp.packageName())
            .put("installed", ShellApp.installed(context))
            .put("version", version ?: JSONObject.NULL)
            .put("expectedVersion", expected ?: JSONObject.NULL)
            .put(
                "versionMatches",
                if (expected == null || version == null) JSONObject.NULL else CompanionCatalog.sameVersion(version, expected),
            )
            .put("store", ShellApp.store())
            .put("tesseraIdentity", status.backend ?: JSONObject.NULL)
            .put(
                "screens",
                JSONArray(
                    ShellApp.screens().map { (id, label) ->
                        JSONObject()
                            .put("id", id)
                            .put("label", label)
                            .put(
                                "action",
                                app?.screens?.firstOrNull { it.id == id }?.action ?: JSONObject.NULL,
                            )
                    },
                ),
            )
            .put("links", JSONArray(app?.links.orEmpty()))
            .put("upstream", JSONObject().put("repo", app?.upstream?.repo ?: JSONObject.NULL)
                .put("commit", app?.upstream?.commit ?: JSONObject.NULL)
                .put("version", expected ?: JSONObject.NULL))
    }

    add(
        "shell.open",
        "shell",
        "Open a shell in aShellYou",
        "Opens aShellYou, the phone's ADB and root shell app: its local shell, or one of its screens (shell, logcat, ports, ai). With `command`, the command is put in aShellYou's input and NOT run; the user presses run. aShellYou must be started fresh for the text to land. If aShellYou is missing, its page opens instead and the error says so.",
        objectSchema(
            JSONObject()
                .put("command", stringProperty("Command to place in aShellYou's input, without running it."))
                .put(
                    "screen",
                    stringProperty(
                        "Which aShellYou screen; the list comes from the synced catalogue.",
                        ShellApp.screens().map { it.first },
                        "shell",
                    ),
                ),
        ),
    ) { args, _ ->
        val command = args.optionalString("command")?.trim()?.takeIf { it.isNotEmpty() }
        val known = ShellApp.screens().map { it.first }
        val screen = args.optString("screen", "shell").takeIf { it in known } ?: "shell"
        if (!ShellApp.installed(context)) {
            ShellApp.install(context)
            throw IllegalStateException(
                "aShellYou (${ShellApp.PACKAGE}) isn't installed; its page is open. " +
                    "Install it, then call shell.open again.",
            )
        }
        val opened = if (command != null) ShellApp.open(context, command) else ShellApp.openScreen(context, screen)
        if (!opened) throw IllegalStateException("aShellYou did not open")
        JSONObject()
            .put("opened", true)
            .put("app", "ashellyou")
            .put("screen", if (command != null) "shell" else screen)
            .put("command", command ?: JSONObject.NULL)
            .put("prefilled", command != null)
    }

    add(
        "shell.install",
        "shell",
        "Install the shell app",
        "Opens aShellYou's page so the user can install it; Tessera can't install another app silently. Returns already=true when it is installed, and then shell.open can use it.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        val installed = ShellApp.installed(context)
        if (!installed) ShellApp.install(context)
        JSONObject()
            .put("already", installed)
            .put("package", ShellApp.PACKAGE)
            .put("store", ShellApp.STORE)
    }
}
