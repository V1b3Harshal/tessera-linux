// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.files.shellQuote
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/** An agent harness Tessera knows how to install and connect. */
data class AgentSpec(
    val id: String,
    val name: String,
    /** The executable on the guest's PATH. */
    val executable: String,
    /** The official installer, run only from Setup. */
    val installScript: String,
    /** The harness key in the bridge's config and detect(); "hermes", "opencode", "claude". */
    val harness: String,
    /** Extra packages the installer needs; installed like a shortcut's packages. */
    val packages: List<String> = listOf("curl", "ca-certificates", "git"),
)

/** What Setup remembers about an installed agent: the exact binary it verified, not a guess. */
@Serializable
data class AgentRecord(
    val path: String = "",
    val version: String = "",
    val home: String = "",
    val at: Long = 0,
)

data class AgentInstallState(
    val id: String,
    val name: String,
    /** null = not checked yet (Linux not ready). */
    val installed: Boolean? = null,
    val path: String? = null,
    val version: String? = null,
    val home: String? = null,
    val checkedAt: Long = 0,
    val detected: Boolean = false,
    val connected: Boolean = false,
    val verified: Boolean = false,
    val verifyError: String? = null,
    /** Hermes's optional provider check (`hermes doctor`), a warning rather than a failure. */
    val provider: String? = null,
    val busy: Boolean = false,
    /** When the current install or connect started, for an elapsed-time display. */
    val startedAt: Long = 0,
    /** What the current step is doing ("Installing packages", "Running the installer", ...). */
    val phase: String? = null,
    val log: String = "",
    val error: String? = null,
) {
    val status: String
        get() = when {
            busy -> "Working…"
            error != null -> "Failed"
            installed == true -> "Installed"
            installed == false -> "Not installed"
            else -> "Not checked"
        }
}

object AgentSpecs {
    val all = listOf(
        AgentSpec(
            id = "claude-code",
            name = "Claude Code",
            executable = "claude",
            installScript = "curl -fsSL https://claude.ai/install.sh | bash",
            harness = "claude",
        ),
        AgentSpec(
            id = "opencode",
            name = "OpenCode",
            executable = "opencode",
            installScript = "curl -fsSL https://opencode.ai/v2/install | bash",
            harness = "opencode",
        ),
        AgentSpec(
            id = "hermes",
            name = "Hermes Agent",
            executable = "hermes",
            installScript = "curl -fsSL https://hermes-agent.nousresearch.com/install.sh | bash",
            harness = "hermes",
            packages = listOf("curl", "ca-certificates", "git", "python3"),
        ),
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }
    fun byExecutable(name: String) = all.firstOrNull { it.executable == name }
}

/** Remembers verified installs, so the launcher doesn't decide from the current directory. */
class AgentStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val serializer = MapSerializer(String.serializer(), AgentRecord.serializer())

    fun load(): Map<String, AgentRecord> = runCatching {
        if (!file.isFile) emptyMap() else json.decodeFromString(serializer, file.readText())
    }.getOrDefault(emptyMap())

    fun save(id: String, record: AgentRecord) {
        runCatching {
            val next = load().toMutableMap().apply { put(id, record) }
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(serializer, next))
        }
    }
}

/**
 * Shell scripts for checking and verifying agents. Kept here (not in the ViewModel) so the
 * parsing and the commands are testable and one place to change.
 */
object AgentProbe {
    private const val PATH_PRELUDE =
        "export PATH=\"\$HOME/.local/bin:\$HOME/.opencode/bin:\$HOME/.bun/bin:\$PATH\""

    /** One shell for every agent: path, version, and whether its harness config exists. */
    fun script(specs: List<AgentSpec> = AgentSpecs.all): String = buildString {
        appendLine(PATH_PRELUDE)
        appendLine("echo \"HOME=\$HOME\"")
        for (spec in specs) {
            val exe = shellQuote(spec.executable)
            appendLine("p=\$(command -v $exe 2>/dev/null || true)")
            appendLine("echo \"${spec.id}.path=\$p\"")
            appendLine("if [ -n \"\$p\" ] && [ -x \"\$p\" ]; then")
            appendLine("  v=\$(timeout 20 \"\$p\" --version 2>&1 | head -n 1)")
            appendLine("  echo \"${spec.id}.version=\$v\"")
            appendLine("else")
            appendLine("  echo \"${spec.id}.version=\"")
            appendLine("fi")
        }
        for (spec in specs) {
            val harness = spec.harness
            when (harness) {
                "hermes" -> {
                    appendLine("[ -d \"\$HOME/.hermes\" ] && echo \"$harness.detected=1\" || echo \"$harness.detected=\"")
                    appendLine(
                        "if [ -f \"\$HOME/.hermes/config.yaml\" ] && grep -q 'tessera:begin' \"\$HOME/.hermes/config.yaml\" 2>/dev/null; then " +
                            "echo \"$harness.connected=1\"; else echo \"$harness.connected=\"; fi",
                    )
                }
                "opencode" -> {
                    appendLine("[ -d \"\$HOME/.config/opencode\" ] && echo \"$harness.detected=1\" || echo \"$harness.detected=\"")
                    appendLine(
                        "if [ -f \"\$HOME/.config/opencode/opencode.json\" ] && grep -q '\"tessera\"' \"\$HOME/.config/opencode/opencode.json\" 2>/dev/null; then " +
                            "echo \"$harness.connected=1\"; else echo \"$harness.connected=\"; fi",
                    )
                }
                "claude" -> {
                    appendLine("[ -d \"\$HOME/.claude\" ] || [ -f \"\$HOME/.claude.json\" ] && echo \"$harness.detected=1\" || echo \"$harness.detected=\"")
                    appendLine(
                        "if [ -f \"\$HOME/.claude.json\" ] && grep -q '\"tessera\"' \"\$HOME/.claude.json\" 2>/dev/null; then " +
                            "echo \"$harness.connected=1\"; else echo \"$harness.connected=\"; fi",
                    )
                }
            }
        }
    }

    /** Checks the exact executable and prints its path, HOME and version; non-zero when unusable. */
    fun verifyScript(spec: AgentSpec): String = buildString {
        appendLine(PATH_PRELUDE)
        appendLine("p=\$(command -v ${shellQuote(spec.executable)} 2>/dev/null || true)")
        appendLine("if [ -z \"\$p\" ]; then echo 'NOT_FOUND'; exit 127; fi")
        appendLine("if [ ! -x \"\$p\" ]; then echo \"NOT_EXECUTABLE:\$p\"; exit 126; fi")
        appendLine("echo \"PATH=\$p\"")
        appendLine("echo \"HOME=\$HOME\"")
        appendLine("echo \"VERSION=\$(timeout 20 \"\$p\" --version 2>&1 | head -n 1)\"")
    }

    /** Installs the bridge's harness configs, then verifies the named harness where the CLI supports it. */
    fun connectScript(harness: String): String = buildString {
        appendLine(PATH_PRELUDE)
        appendLine("python3 /run/tessera/tessera-mcp install 2>&1")
        appendLine("echo \"INSTALL_EXIT=\$?\"")
        when (harness) {
            "hermes" -> {
                appendLine("if command -v hermes >/dev/null 2>&1; then")
                appendLine("  echo '--- hermes mcp list ---'")
                appendLine("  hermes mcp list 2>&1 | head -n 40")
                appendLine("  echo '--- hermes mcp test tessera ---'")
                appendLine("  hermes mcp test tessera 2>&1 | head -n 60")
                appendLine("  echo \"TEST_EXIT=\$?\"")
                appendLine("  echo CONNECTED")
                appendLine("else echo 'NOT_INSTALLED'; echo NOT_CONNECTED; fi")
            }
            "opencode" -> appendLine(
                "if grep -q '\"tessera\"' \"\$HOME/.config/opencode/opencode.json\" 2>/dev/null; " +
                    "then echo CONNECTED; else echo NOT_CONNECTED; fi",
            )
            "claude" -> appendLine(
                "if grep -q '\"tessera\"' \"\$HOME/.claude.json\" 2>/dev/null; " +
                    "then echo CONNECTED; else echo NOT_CONNECTED; fi",
            )
            else -> appendLine("echo CONNECTED")
        }
    }

    /** Hermes's optional provider check: run after Connect, so it never delays it. */
    fun doctorScript(harness: String): String = buildString {
        appendLine(PATH_PRELUDE)
        if (harness == "hermes") {
            appendLine("hermes doctor >/dev/null 2>&1")
            appendLine("echo \"DOCTOR_EXIT=\$?\"")
        }
    }

    /** Parses the `key=value` lines [script] prints. */
    fun parse(output: String): Map<String, String> = output.lineSequence().mapNotNull { line ->
        val i = line.indexOf('=')
        if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
    }.toMap()

    /** Fills an [AgentInstallState] from the parsed probe output. */
    fun apply(state: AgentInstallState, spec: AgentSpec, values: Map<String, String>, now: Long): AgentInstallState {
        val path = values["${spec.id}.path"].orEmpty()
        val version = values["${spec.id}.version"].orEmpty()
        val installed = path.isNotBlank()
        val harness = spec.harness
        return state.copy(
            installed = installed,
            path = path.ifBlank { null },
            version = version.ifBlank { null },
            home = values["HOME"]?.ifBlank { null },
            checkedAt = now,
            detected = values["$harness.detected"] == "1" || installed,
            connected = values["$harness.connected"] == "1",
            error = null,
        )
    }
}

/** Cuts installer output to what Setup can show without holding a whole build log. */
fun trimLog(text: String, limit: Int = 16_000): String =
    if (text.length <= limit) text else "… " + text.takeLast(limit)
