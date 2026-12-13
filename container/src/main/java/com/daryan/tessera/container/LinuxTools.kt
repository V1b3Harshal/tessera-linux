// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

/**
 * A command-line tool Setup can install for the user, and how to tell whether it is there.
 * The one-liners all run inside the container, so they use its package manager and its HOME.
 */
data class LinuxTool(
    val id: String,
    val name: String,
    val description: String,
    /** Executable to look for. */
    val binary: String,
    /** Prints the installed version on one line. */
    val version: String,
    /** Installs it, or upgrades an old one. */
    val install: String,
    /** Upgrades it in place; defaults to [install]. */
    val update: String = install,
)

/**
 * The tools most Linux installers ask for: the ones that made a fresh container tedious.
 * Installing one never removes anything else; Homebrew is the only heavy one (it needs a
 * compiler toolchain first), so it is listed last.
 */
object LinuxTools {
    private const val PRELUDE = "export LC_ALL=C DEBIAN_FRONTEND=noninteractive\n" +
        "export PATH=/home/user/.bun/bin:/home/user/.local/bin:/home/linuxbrew/.linuxbrew/bin:/root/.bun/bin:${'$'}PATH\n"

    val TOOLS = listOf(
        LinuxTool(
            "curl", "curl", "Downloads things; most install scripts use it.",
            "curl", "curl --version | head -n1 | cut -d' ' -f2",
            "apt-get install -y curl",
        ),
        LinuxTool(
            "git", "git", "Clones and updates source and dotfiles.",
            "git", "git --version | cut -d' ' -f3",
            "apt-get install -y git",
        ),
        LinuxTool(
            "node", "Node.js", "JavaScript runtime with npm, for npx and CLI agents.",
            "node", "node --version",
            "apt-get install -y nodejs npm",
        ),
        LinuxTool(
            "bun", "Bun", "Fast JavaScript runtime, package manager and test runner.",
            "bun", "bun --version",
            "curl -fsSL https://bun.sh/install | bash",
            "bun upgrade",
        ),
        LinuxTool(
            "pnpm", "pnpm", "Disk-efficient package manager for Node projects.",
            "pnpm", "pnpm --version",
            "npm install -g pnpm",
            "npm install -g pnpm@latest",
        ),
        LinuxTool(
            "uv", "uv", "Python package, project and tool manager.",
            "uv", "uv --version | cut -d' ' -f2",
            "curl -LsSf https://astral.sh/uv/install.sh | sh",
            "uv self update",
        ),
        LinuxTool(
            "fastfetch", "fastfetch", "System information at a glance.",
            "fastfetch", "fastfetch --version | head -n1 | cut -d' ' -f2",
            "apt-get install -y fastfetch",
        ),
        LinuxTool(
            "brew", "Homebrew", "Linuxbrew packages, and some formulae Debian doesn't have.",
            "brew", "brew --version | head -n1 | cut -d' ' -f2",
            "apt-get install -y build-essential procps curl file git && " +
                "NONINTERACTIVE=1 /bin/bash -c \"${'$'}(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)\"",
            "brew update && brew upgrade",
        ),
    )

    fun tool(id: String): LinuxTool? = TOOLS.firstOrNull { it.id == id }

    /** One `id|version` line per installed tool, and nothing for the others. */
    fun checkScript(): String = PRELUDE + TOOLS.joinToString("\n") { t ->
        """if command -v ${t.binary} >/dev/null 2>&1; then printf '%s|%s\n' ${t.id} "${'$'}(${t.version} 2>/dev/null | head -n1)"; fi"""
    }

    /** Installs or upgrades [id]; null when there is no such tool. */
    fun installScript(id: String, update: Boolean = false): String? {
        val tool = tool(id) ?: return null
        return PRELUDE + """
            apt-get update -qq || true
            ${if (update) tool.update else tool.install}
            echo TOOL_DONE
        """.trimIndent()
    }

    /** [checkScript]'s output as id to version. */
    fun parse(output: String): Map<String, String> = output.lineSequence()
        .mapNotNull { line ->
            val bar = line.indexOf('|')
            if (bar <= 0) null else line.substring(0, bar).trim() to line.substring(bar + 1).trim()
        }
        .filter { (id, version) -> version.isNotEmpty() && tool(id) != null }
        .toMap()
}
