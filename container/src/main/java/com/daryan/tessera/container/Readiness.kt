// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import com.daryan.tessera.core.Permissions

/** How one part of the setup is doing. [WARN] is not a failure: optional integrations use it. */
enum class CheckState { OK, WARN, FAIL, UNKNOWN }

data class ReadinessCheck(
    val id: String,
    val label: String,
    val state: CheckState,
    val detail: String,
    /** Optional integrations are reported apart from what must work. */
    val optional: Boolean = false,
)

data class AgentSummary(
    val id: String,
    val name: String,
    val installed: Boolean?,
    val version: String?,
    val path: String? = null,
    val detected: Boolean,
    val connected: Boolean,
    val verified: Boolean,
    val error: String?,
)

/** Everything the snapshot needs, as plain values so it can be built and tested off-device. */
data class ReadinessInput(
    val at: Long,
    val version: String,
    val versionCode: Long,
    val revision: String,
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdk: Int,
    val abi: String,
    val fingerprint: String,
    val backend: String,
    val linuxInstalled: Boolean,
    val linuxDetail: String,
    val su: String?,
    val shizuku: String,
    val agentEnabled: Boolean,
    val toolCount: Int,
    /** Whether the app may read /sdcard, which the agent `files.*` tools use; null = not checked. */
    val storageAccess: Boolean? = null,
    /** How many launcher apps see the whole of Android's shared storage inside Linux. */
    val phoneStorageApps: Int = 0,
    val network: Boolean?,
    val snapshotError: String?,
    val agents: List<AgentSummary>,
    val optionalProvider: String? = null,
)

data class ReadinessSnapshot(
    val at: Long,
    val version: String,
    val versionCode: Long,
    val revision: String,
    val input: ReadinessInput,
    val checks: List<ReadinessCheck>,
) {
    /** Whether every required check passed. Optional integrations never make the app "not ready". */
    val ok get() = checks.none { it.state == CheckState.FAIL && !it.optional }

    /** Structured, for `tessera.state` and the agent bridge. */
    fun toJson(): String = buildJsonObject {
        put("ok", ok)
        put("timestamp", iso(at))
        put("at", at)
        put("version", version)
        put("versionCode", versionCode)
        put("revision", revision)
        put(
            "android",
            buildJsonObject {
                put("manufacturer", input.manufacturer)
                put("model", input.model)
                put("release", input.androidRelease)
                put("sdk", input.sdk)
                put("abi", input.abi)
                put("fingerprint", input.fingerprint)
            },
        )
        put("backend", input.backend)
        put(
            "engine",
            buildJsonObject {
                put("linuxInstalled", input.linuxInstalled)
                put("detail", input.linuxDetail)
            },
        )
        put(
            "privilege",
            buildJsonObject {
                put("su", input.su ?: "")
                put("shizuku", input.shizuku)
            },
        )
        put(
            "bridge",
            buildJsonObject {
                put("enabled", input.agentEnabled)
                put("tools", input.toolCount)
            },
        )
        put("network", input.network ?: false)
        put(
            "checks",
            buildJsonArray {
                checks.forEach { check ->
                    add(
                        buildJsonObject {
                            put("id", check.id)
                            put("label", check.label)
                            put("state", check.state.name.lowercase(Locale.US))
                            put("detail", check.detail)
                            put("optional", check.optional)
                        },
                    )
                }
            },
        )
    }.toString()

    /** Human-readable, written to state.md for a person reading the report. */
    fun toMarkdown(): String = buildString {
        appendLine("## Readiness")
        appendLine()
        checks.forEach { check ->
            val mark = when (check.state) {
                CheckState.OK -> "OK"
                CheckState.WARN -> "WARN"
                CheckState.FAIL -> "FAIL"
                CheckState.UNKNOWN -> "?"
            }
            append("- [$mark] ${check.label}: ${check.detail}${if (check.optional) " (optional)" else ""}")
            appendLine()
        }
    }

    companion object {
        fun iso(at: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(at))
    }
}

/** Builds the readiness checks from [ReadinessInput]; no Android classes, so it is unit-testable. */
object Readiness {
    fun build(input: ReadinessInput): ReadinessSnapshot {
        val checks = buildList {
            add(
                when {
                    !input.agentEnabled -> ReadinessCheck(
                        "bridge", "Agent bridge", CheckState.WARN,
                        "Turned off in Setup; agents inside Linux can't call Tessera.",
                    )
                    input.toolCount <= 0 -> ReadinessCheck(
                        "bridge", "Agent bridge", CheckState.FAIL,
                        "On, but it exposes no tools. Reopen Tessera or check the agent log.",
                    )
                    else -> ReadinessCheck(
                        "bridge", "Agent bridge", CheckState.OK,
                        "On, ${input.toolCount} tools, revision ${input.revision.ifEmpty { "unknown" }}.",
                    )
                },
            )
            add(
                ReadinessCheck(
                    "linux", "Linux engine",
                    if (input.linuxInstalled) CheckState.OK else CheckState.FAIL,
                    "${input.backend}: ${input.linuxDetail}",
                ),
            )
            add(
                ReadinessCheck(
                    "terminal", "Terminal",
                    if (input.linuxInstalled) CheckState.OK else CheckState.FAIL,
                    if (input.linuxInstalled) "Bash is part of the Linux system."
                    else "Install Linux in Setup before opening a terminal.",
                ),
            )
            add(
                when {
                    input.phoneStorageApps > 0 -> ReadinessCheck(
                        "phone-storage", "Phone storage in Linux", CheckState.OK,
                        "${input.phoneStorageApps} app${if (input.phoneStorageApps == 1) "" else "s"} see the phone's files at /home/user/Phone.",
                    )
                    input.storageAccess == false -> ReadinessCheck(
                        "phone-storage", "Phone storage in Linux", CheckState.WARN,
                        "No app shares phone storage yet, and Tessera can't read /sdcard. Grant storage access first.",
                    )
                    else -> ReadinessCheck(
                        "phone-storage", "Phone storage in Linux", CheckState.WARN,
                        "No app shares phone storage, so agents like Hermes can't open photos by path. Share it in Setup.",
                    )
                },
            )
            add(
                when (input.storageAccess) {
                    true -> ReadinessCheck("storage", "Storage access", CheckState.OK, "Shared storage is readable; the agent file tools work.")
                    false -> ReadinessCheck(
                        "storage", "Storage access", CheckState.WARN,
                        "Tessera can't read /sdcard, so the agent `files.*` tools will fail. " +
                            "Grant storage access in Settings › Apps › Tessera › Permissions.",
                    )
                    null -> ReadinessCheck("storage", "Storage access", CheckState.UNKNOWN, "Not checked.")
                },
            )
            add(
                when (input.network) {
                    true -> ReadinessCheck("network", "Network", CheckState.OK, "Online.")
                    false -> ReadinessCheck(
                        "network", "Network", CheckState.WARN,
                        "Offline; installing agents and packages needs a connection.",
                    )
                    null -> ReadinessCheck("network", "Network", CheckState.UNKNOWN, "Not checked.")
                },
            )
            add(
                when {
                    input.toolCount > 0 -> ReadinessCheck("mcp-tools", "MCP tools", CheckState.OK, "${input.toolCount} tools exposed.")
                    input.agentEnabled -> ReadinessCheck("mcp-tools", "MCP tools", CheckState.FAIL, "No tools registered.")
                    else -> ReadinessCheck("mcp-tools", "MCP tools", CheckState.WARN, "Bridge is off.", optional = true)
                },
            )
            add(
                if (input.snapshotError == null) {
                    ReadinessCheck("state-snapshot", "State snapshot", CheckState.OK, "Written ${ReadinessSnapshot.iso(input.at)}.")
                } else {
                    ReadinessCheck(
                        "state-snapshot", "State snapshot", CheckState.FAIL,
                        "Couldn't write it: ${input.snapshotError}",
                    )
                },
            )
            input.agents.forEach { agent ->
                val state = when {
                    agent.error != null -> CheckState.WARN
                    agent.installed == true && (agent.connected || agent.verified) -> CheckState.OK
                    agent.installed == true -> CheckState.WARN
                    agent.detected -> CheckState.WARN
                    else -> CheckState.WARN
                }
                val version = agent.version.orEmpty()
                val shown = version.removePrefix(agent.name).trim().ifBlank { version }
                val detail = when {
                    agent.error != null -> "${agent.name}: ${agent.error}"
                    agent.installed == true && (agent.connected || agent.verified) ->
                        "${agent.name} ${shown.ifBlank { "installed" }} — connected" +
                            (agent.path?.let { " at $it" } ?: "")
                    agent.installed == true -> "${agent.name} installed, not connected to Tessera yet."
                    agent.detected -> "${agent.name} detected, not installed by Tessera."
                    agent.installed == null -> "${agent.name} not checked yet (optional)."
                    else -> "${agent.name} isn't installed (optional)."
                }
                add(
                    ReadinessCheck(
                        "agent-${agent.id}", agent.name, state, detail,
                        optional = true,
                    ),
                )
            }
            input.optionalProvider?.let {
                add(ReadinessCheck("optional-provider", "Optional provider", CheckState.WARN, it, optional = true))
            }
        }
        return ReadinessSnapshot(
            at = input.at,
            version = input.version,
            versionCode = input.versionCode,
            revision = input.revision,
            input = input,
            checks = checks,
        )
    }
}
