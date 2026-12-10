// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Every tool this build exposes, keyed by name.
 *
 * The registry is the only source of truth: MCP's `tools/list`, the generated skill, the
 * capability resource and the plain `tessera tools` command all read it. Nothing downstream
 * carries a list of features, so adding one is a single [register] call.
 */
class AgentRegistry {
    private val tools = LinkedHashMap<String, AgentTool>()

    /** Changes whenever the set of tools or their descriptions changes; agents watch it. */
    @Volatile
    private var cachedRevision: String? = null

    @Synchronized
    fun register(tool: AgentTool) {
        require(tool.name.matches(NAME)) { "bad tool name ${tool.name}" }
        tools[tool.name] = tool
        cachedRevision = null
    }

    @Synchronized
    fun register(vararg more: AgentTool) = more.forEach(::register)

    @Synchronized
    fun all(): List<AgentTool> = tools.values.toList()

    @Synchronized
    fun get(name: String): AgentTool? = tools[name]

    val size: Int get() = synchronized(this) { tools.size }

    /** A short hash of what an agent can do; identical across restarts, different on change. */
    fun revision(): String {
        cachedRevision?.let { return it }
        val canonical = all().sortedBy { it.name }.joinToString("\n") { tool ->
            "${tool.name}\u0000${tool.title}\u0000${tool.description}\u0000${tool.input}"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }.also { cachedRevision = it }
    }

    /** MCP's tool objects, plus the group and title this app uses for presentation. */
    fun toolsJson(disabled: Set<String> = emptySet()): JSONArray = JSONArray().also { array ->
        all().filterNot { it.name in disabled }.forEach { tool ->
            array.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("inputSchema", tool.input)
                    .put("group", tool.group)
                    .put("title", tool.title)
                    .put(
                        "annotations",
                        JSONObject()
                            .put("title", tool.title)
                            .put("readOnlyHint", tool.readOnly)
                            .put("destructiveHint", tool.destructive)
                            .put("idempotentHint", tool.readOnly || !tool.destructive)
                            .put("openWorldHint", true),
                    ),
            )
        }
    }

    fun manifest(disabled: Set<String> = emptySet()): JSONObject = JSONObject()
        .put("revision", revision())
        .put("tools", toolsJson(disabled))

    /** What the model is told before it calls anything: derived, so it cannot go stale. */
    fun instructions(extra: String = "", disabled: Set<String> = emptySet()): String = buildString {
        appendLine("# Tessera")
        appendLine()
        appendLine(
            "You are on an Android phone. Tessera runs Debian apps and agent harnesses in a " +
                "Linux container, and these tools let you act on the phone itself: launch its " +
                "apps, read its sessions and files, run shell commands as root or adb, and use " +
                "Labs (intents, debloating, package control).",
        )
        appendLine()
        appendLine("Rules that keep you out of trouble:")
        appendLine("- Read `tessera.state` before changing anything; it says what this phone has.")
        appendLine("- Prefer the narrowest tool. `shell.device` runs as root: use it when nothing else fits.")
        appendLine("- Tools marked destructive change the phone. Say what you will do first.")
        appendLine("- Paths in `files.*` are Android paths, not container paths.")
        appendLine("- `display.open` hands a Linux screen to AVNC; `web.open` opens a page in the phone's browser and cannot be driven afterwards. `ui.*` moves the launcher, so the user sees what you do.")
        appendLine("- `shell.device` runs a command yourself; `shell.open` hands one to aShellYou, the phone's shell app, for the user to run, and reaches its logcat, port forwarding and AI screens. Tessera does not drive other devices: aShellYou pairs with them over OTG or wireless debugging.")
        appendLine("- The tool list can change when Tessera updates; call `tessera tools` for the live set.")
        appendLine()
        appendLine("Tool groups:")
        all().filterNot { it.name in disabled }.groupBy { it.group }.toSortedMap().forEach { (group, list) ->
            appendLine("- $group: ${list.joinToString { it.name }}")
        }
        val own = extra.trim()
        if (own.isNotEmpty()) {
            appendLine()
            appendLine("## Rules from this phone's user")
            appendLine()
            appendLine(own)
        }
    }

    private companion object {
        val NAME = Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9_]*)+")
    }
}
