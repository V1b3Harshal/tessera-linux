// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Setup is a feature, not a ritual: [tessera.doctor] says what is wrong with the bridge, the
 * guest and every harness, and [tessera.repair] fixes what it can without a reinstall.
 *
 * Everything inside Linux is inspected by a script running in the container, not by the app:
 * the app process cannot read /data/local/linux (SELinux), and the guest's own view is the one
 * that matters. The app still owns the bridge files and the display registry.
 */
internal fun registerAgentSetupTools(bridge: AgentBridge) {
    val registry = bridge.registry

    fun add(
        name: String,
        title: String,
        description: String,
        input: JSONObject,
        readOnly: Boolean = false,
        destructive: Boolean = !readOnly,
        handler: suspend (JSONObject, AgentCall) -> Any?,
    ) = registry.register(
        AgentTool(
            name, "setup", title, description, input,
            readOnly = readOnly, destructive = destructive, handler = handler,
        ),
    )


    add(
        "tessera.doctor",
        "Check the whole setup",
        "Checks the bridge socket, shim, token and revision; the phone profile and unavailable tools; voice text-to-speech engines, speech recognition and microphone permission; notification access; Display over other apps; inside Linux /run/tessera, xdotool, Node.js, Chromium, the browser helper, the generated skill and AGENTS.md note, the opencode and hermes MCP entries, the camoufox wrapper and the opencode service record; displays; and Android's phantom-process killer. Every failed check carries the fix, and tessera.repair applies them. Run this first when an agent, page, voice tool, automation rule or display misbehaves.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        AgentDoctor.run(bridge).toJson()
    }

    add(
        "tessera.repair",
        "Repair the setup",
        "Re-applies everything tessera.doctor checks: reinstalls the bridge shim and token, removes stale display and opencode service records, refreshes the generated skill and AGENTS.md note offline, reconciles the tessera MCP entry in opencode and hermes, updates the camoufox wrapper to use display ids, and with packages=true installs missing guest packages (xdotool and Node.js). Chromium is never installed here: browser.install adds it with approval. system=true disables Android's phantom-process killer. Idempotent: running it twice changes nothing the second time.",
        objectSchema(
            JSONObject()
                .put("packages", booleanProperty("Install missing guest packages (xdotool for display.input, nodejs for the browser helper).", false))
                .put("system", booleanProperty("Change Android settings that kill long-running services (needs root).", false)),
        ),
    ) { args, _ ->
        AgentDoctor.repair(
            bridge = bridge,
            packages = args.optBoolean("packages", false),
            system = args.optBoolean("system", false),
        )
    }

    add(
        "tessera.update_mcp",
        "Refresh the MCP wiring",
        "Updates the harness side of the bridge from this build, offline: rewrites the shim, token, revision and browser helper, runs `tessera-mcp install --force` inside Linux to regenerate the skill and AGENTS.md note, and reconciles the opencode and hermes entries. Nothing is downloaded. A running harness is notified to reload its tool list; start a new harness session to reload the model-facing instructions.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        val report = AgentDoctor.repair(bridge = bridge, packages = false, system = false)
        // Connected clients reload their tool list; the skill text is already on disk.
        bridge.toolsChanged()
        report
            .put("revision", registry.revision())
            .put("tools", registry.size)
            .put("reload", "Connected harnesses were told to reload their tool list. The tools and skill are now this build's; start a new harness session for updated instructions. No internet was used.")
    }

    add(
        "tessera.capabilities",
        "Everything this app can do",
        "The full capability list, grouped: every tool with its schema and annotations, every resource, and every prompt. Same data as tessera://capabilities, in one call, for an agent that wants to plan before it acts.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val hidden = bridge.hiddenTools()
        val resources = JSONArray(listOf(
            "tessera://capabilities", "tessera://state", "tessera://info",
            "tessera://profile", "tessera://apps", "tessera://changelog",
            "tessera://doctor",
        ))
        listAppCards(bridge).forEach { pkg -> resources.put("tessera://app/$pkg") }
        JSONObject()
            .put("revision", registry.revision())
            .put("tools", registry.toolsJson(hidden))
            .put("unavailable", unavailableJson(bridge.unavailableTools()))
            .put("resources", resources)
            .put("prompts", JSONArray(AgentPrompts.all().map { it.name }))
    }
}
