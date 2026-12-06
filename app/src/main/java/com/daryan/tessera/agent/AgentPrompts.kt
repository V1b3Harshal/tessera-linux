// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP prompts are the workflows an agent shouldn't have to invent: setup, a screen, a repair.
 * They only name tools that exist in this build, so a prompt can't drift from the registry.
 */
internal object AgentPrompts {
    data class Prompt(
        val name: String,
        val title: String,
        val description: String,
        val arguments: List<Pair<String, String>> = emptyList(),
        val text: (Map<String, String>) -> String,
    )

    fun all(): List<Prompt> = listOf(
        Prompt(
            "setup-harness",
            "Set up a harness",
            "Connect a coding agent (opencode, hermes, or any MCP client) to Tessera's tools, then prove it works.",
            listOf("harness" to "opencode, hermes, or another MCP client"),
        ) { args ->
            val harness = args["harness"].orEmpty().ifBlank { "the harness" }
            """
            Set up $harness against this phone, using Tessera's own tools instead of guessing paths.

            1. Call tessera.doctor. If any check fails, call tessera.repair (packages=true when xdotool is missing, system=true only if the user agrees to change Android settings), then tessera.doctor again.
               If the harness still lists old Tessera tools, call tessera.update_mcp: it refreshes the shim, skill and harness entries from this build without internet.
            2. In $harness, add a local stdio MCP server named tessera whose command is /run/tessera/tessera-mcp. Do not edit a config file by hand if the harness has a command for it (opencode mcp add, for example).
            3. Restart or reload $harness, then list its MCP servers. tessera must be connected, and its tools must include tessera.info, display.start and tessera.doctor.
            4. Call tessera.info and tessera.capabilities, and report the revision and tool count.
            If a step fails, call tessera.doctor and report the failing check id, its detail and its fix.
            """.trimIndent()
        },
        Prompt(
            "run-as-root",
            "Run as root",
            "Give a harness a real root login when it needs one, for now or from now on, without breaking the user's install.",
            listOf("app" to "the app or shortcut id that needs root"),
        ) { args ->
            val app = args["app"].orEmpty().ifBlank { "the app" }
            """
            Run $app as root in Tessera. Root is a login identity, not just uid 0 in the user's home.

            1. Find the id with apps.list or shortcuts.list. shortcuts.list reports the effective identity; sessions.list has root on every running session.
            2. One session only: apps.launch with id and root=true (or shortcuts.run with id and root=true). This leaves the tile's saved choice alone.
            3. From now on: apps.set_root with id and root=true. The next launch of that tile is root; running sessions keep their identity until restarted.
            4. Root sessions get /root, XDG_RUNTIME_DIR=/tmp/runtime-root and TMPDIR=/tmp/root. The first root session copies the user's harness config and auth once; code is shared, root and user sessions can run together. Do not chown the user's home to root: that is what this replaces.
            5. Each identity has its own config: changes made as root do not appear for the user, and the other way round. Say so when that matters.
            6. Go back with apps.set_root root=false, then relaunch. Do not run destructive commands as root without the user's explicit agreement.
            """.trimIndent()
        },
        Prompt(
            "give-me-a-screen",
            "Give an app a screen",
            "Start a display only when a human needs to watch or take over, run the GUI app on it, and hand it over.",
            listOf("app" to "the GUI program to run, or what the user should see"),
        ) { args ->
            val app = args["app"].orEmpty().ifBlank { "the GUI program" }
            """
            Give $app a screen on this phone. Displays are on demand: never assume a port or a display number.

            1. Call display.start. Keep the returned id and DISPLAY; the port is only for the URL.
            2. Run $app with DISPLAY set to that value, inside the container (a session terminal or files shell).
            3. Call display.open with the id so the user can see it, and tell them it is on screen.
            4. If the user asks you to operate it, call display.input with the same id: action=tap with x/y, action=type with text, action=key with a combination, action=scroll, or action=drag. If xdotool is missing, call tessera.repair with packages=true.
            5. When done, call display.stop with the id. Closing the window does not stop the screen; stopping the screen ends the app on it.
            """.trimIndent()
        },
        Prompt(
            "fix-my-setup",
            "Diagnose and repair",
            "Turn 'it keeps breaking' into a named failure, fix it, and prove the fix.",
        ) {
            """
            Something on this phone is broken. Diagnose it with evidence before changing anything.

            1. Call tessera.doctor and read every check: bridge files, /run/tessera inside Linux, displays, xdotool, opencode and hermes MCP entries, the opencode service record, and the phantom-process killer.
            2. For each fail, quote the check id and detail. If a harness server record names a dead PID, say so; that is why the next launch reports a port in use.
            3. Call tessera.repair. Add packages=true to install missing guest packages. Add system=true only with the user's agreement, because it changes an Android setting.
            4. Call tessera.doctor again. A repair is done only when the failed checks are ok.
            5. If something still fails, report the check id, the detail, and the exact command from its fix field. Do not reinstall Linux: a reinstall does not change the bridge, the namespaces or the ports.
            """.trimIndent()
        },
        Prompt(
            "browse-this-phone",
            "Browse and drive a page",
            "Open a web app or a Linux display as a tab, read it, and touch it like a person would.",
        ) { args ->
            """
            Drive a browser tab on this phone through Tessera's unified browser.

            1. tessera.info, then web.tabs to see what is open; web.open opens a URL from a shortcut or the address bar, web.new adds another tab.
            2. Use web.state and web.text first: they are cheap and say what the page is. web.html when you need structure, web.screenshot when layout matters.
            3. Act with web.tap (x/y in page coordinates), web.type, web.key, web.scroll and web.swipe; web.click by selector when the page has stable markup. Displays (noVNC) take the same tap/swipe/type calls.
            4. web.wait after an action that loads, then read again instead of assuming it worked. Keep the tab id from web.tabs for every call; web.select raises one.
            5. web.close when finished; closing the last tab ends the browser. A Linux display tab can close while its server keeps running.
            """.trimIndent()
        },
        Prompt(
            "run-a-gui-agent",
            "Let an agent drive a GUI",
            "Combine a display, input, files and apps so an agent can operate a desktop program end to end.",
        ) {
            """
            Operate a GUI program on this phone as if you were sitting in front of it.

            1. tessera.info for the backend and privilege state; tessera.doctor if anything looks off.
            2. display.start, then launch the program with the returned DISPLAY.
            3. display.open with the id so the user can watch; keep the id for every later call.
            4. Observe with display.status (ready means Xvfb, x11vnc and websockify are all alive) and act with display.input. Prefer keyboard shortcuts over pixel hunting; tap only at coordinates you can justify.
            5. Save work with files.* on Android paths, and read results back before reporting.
            6. display.stop with the id when finished, and say what you changed.
            """.trimIndent()
        },
    )

    fun list(): JSONArray = JSONArray(all().map { prompt ->
        JSONObject()
            .put("name", prompt.name)
            .put("title", prompt.title)
            .put("description", prompt.description)
            .put("arguments", JSONArray(prompt.arguments.map { (name, description) ->
                JSONObject().put("name", name).put("description", description).put("required", false)
            }))
    })

    fun get(name: String, args: JSONObject): JSONObject? {
        val prompt = all().firstOrNull { it.name == name } ?: return null
        val values = buildMap {
            args.keys().forEach { key -> put(key, args.optString(key)) }
        }
        return JSONObject()
            .put("description", prompt.description)
            .put("messages", JSONArray(listOf(
                JSONObject()
                    .put("role", "user")
                    .put("content", JSONObject().put("type", "text").put("text", prompt.text(values))),
            )))
    }
}
