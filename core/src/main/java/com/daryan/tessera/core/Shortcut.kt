// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import kotlinx.serialization.Serializable
import java.io.File

const val SHORTCUTS_TAB = "Shortcuts"
/** Helper binaries (an agent's ACP server, its one-query runner) live here, apart from the main tiles. */
const val ADVANCED_TAB = "Advanced"
private const val ID_PREFIX = "shortcut-"

/** A command the user put on the launcher as an icon of its own. */
@Serializable
data class Shortcut(
    val id: String,
    val name: String,
    /** Run by bash as a login shell, so it sees the user's PATH and profile. */
    val command: String,
    /** In a window of its own (with a display) rather than a terminal. */
    val window: Boolean = false,
    val root: Boolean = false,
    /** Key into the launcher's icon set. */
    val icon: String = "terminal",
    /** Distro packages the command needs; offered for install like an app's. */
    val packages: List<String> = emptyList(),
    /** The phone's shared storage, at [PHONE_DIR] inside the container. */
    val storage: Boolean = true,
    /**
     * Where the command starts, as a guest path (/home/user/Phone/projects). Empty is the
     * user's home. Storage is mounted automatically when it lies under [PHONE_DIR].
     */
    val startFolder: String = "",
    /** Shown under the name; the command's first line when empty. */
    val description: String = "",
    /** Where it came from: [SOURCE_BUILT_IN], [SOURCE_DISCOVERED] or [SOURCE_USER]. */
    val source: String = "",
    /** A helper binary: shown on [ADVANCED_TAB], not among the main shortcuts. */
    val advanced: Boolean = false,
    /** The command this starts, for dedupe when a scan finds it again; empty for arbitrary commands. */
    val provides: String = "",
    /** A web UI this shortcut serves while it runs; null means none. */
    val web: WebUi? = null,
    /** What a tap opens: [KIND_COMMAND], [KIND_FOLDER], [KIND_FILE] or [KIND_URL]. */
    val kind: String = KIND_COMMAND,
    /** The folder, file or address [kind] opens; unused by commands. */
    val target: String = "",
) {
    /** The executable a shortcut starts, when its command is one quoted absolute path. */
    val executablePath: String?
        get() {
            val c = command.trim()
            if (c.startsWith("'") && c.endsWith("'") && !c.contains("'\\''")) return c.drop(1).dropLast(1)
            return c.takeIf { it.startsWith("/") && it.none(Char::isWhitespace) }
        }

    /** "Built in", "Found on Linux's PATH" or "Added by you", for the edit dialog. */
    val sourceLabel: String
        get() = when (source) {
            SOURCE_BUILT_IN -> "Built in"
            SOURCE_DISCOVERED -> "Found on Linux's PATH"
            else -> "Added by you"
        }

    /**
     * [tesseraDir]: where Tessera keeps its notes and the logs of sessions that just ended. Only
     * the Claude Code shortcut is shown them, read-only, so it can diagnose what the user sees.
     */
    fun toManifest(tesseraDir: File? = null) = PermissionManifest(
        id = ID_PREFIX + id,
        name = name,
        description = description.ifEmpty {
            when (kind) {
                KIND_FOLDER -> "Folder · $target"
                KIND_FILE -> "File · $target"
                KIND_URL -> target
                else -> command.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            }
        },
        category = if (advanced) ADVANCED_TAB else SHORTCUTS_TAB,
        icon = icon,
        // Tiles that open a folder, file or page are handled by the launcher; nothing to run.
        exec = if (kind == KIND_COMMAND) listOf("/bin/bash", "-lc", command) else listOf("/bin/true"),
        gui = window && kind == KIND_COMMAND,
        packages = packages,
        cwd = startFolder.ifBlank { null },
        permissions = Permissions(
            network = true,
            display = window && kind == KIND_COMMAND,
            audio = window && kind == KIND_COMMAND,
            root = root,
        ).let { if (storage || startFolder.startsWith(PHONE_DIR)) it.withPhoneStorage() else it },
        web = web.takeIf { kind == KIND_COMMAND },
    )

    companion object {
        /** Android's shared storage, and where a shortcut that asked for it finds it. */
        const val PHONE_PATH = PhoneStorage.ANDROID
        const val PHONE_DIR = PhoneStorage.GUEST

        /** A phone folder as the guest sees it, or null when it isn't phone storage. */
        fun guestFolder(androidPath: String?): String? = androidPath?.let { p ->
            when {
                p == PHONE_PATH -> PHONE_DIR
                p.startsWith("$PHONE_PATH/") -> PHONE_DIR + p.removePrefix(PHONE_PATH)
                else -> null
            }
        }

        /** The Android path for a picked phone folder, so Files' own browser can open it. */
        fun androidFolder(guest: String): String = when {
            guest == PHONE_DIR -> PHONE_PATH
            guest.startsWith("$PHONE_DIR/") -> PHONE_PATH + guest.removePrefix(PHONE_DIR)
            else -> guest
        }

        fun isShortcut(app: PermissionManifest) = app.id.startsWith(ID_PREFIX)

        fun idOf(app: PermissionManifest) = app.id.removePrefix(ID_PREFIX)

        const val KIND_COMMAND = "command"
        const val KIND_FOLDER = "folder"
        const val KIND_FILE = "file"
        const val KIND_URL = "url"

        /** An older Tessera had a tile that only opened a blank in-app tab; it is a page now. */
        const val LEGACY_KIND_BROWSER = "browser"

        /** The icon a new tile of [kind] starts with. */
        fun iconFor(kind: String) = when (kind) {
            KIND_FOLDER -> "folder"
            KIND_FILE -> "file"
            KIND_URL -> "globe"
            else -> "terminal"
        }

        const val SOURCE_BUILT_IN = "built-in"
        const val SOURCE_DISCOVERED = "discovered"
        const val SOURCE_USER = "user"

        /** Helper binaries of the agent harnesses: installed next to the main command, not a second agent. */
        val ADVANCED_PROGRAMS = setOf("hermes-agent", "hermes-acp", "hermes-gateway", "hermes-cli", "opencode2")
        /** The agent tiles earlier versions seeded; see [ShortcutStore.withoutLegacyAgent]. */
        val LEGACY_AGENT_IDS = setOf("claude-code", "opencode", "hermes")
        val LEGACY_INSTALLERS = setOf(
            "claude.ai/install.sh", "opencode.ai/v2/install", "hermes-agent.nousresearch.com/install.sh",
        )

        fun isAdvancedProgram(name: String) = name in ADVANCED_PROGRAMS

        /** A new shortcut's id from its name, unique among [taken]. */
        fun newId(name: String, taken: Collection<String>): String {
            val base = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "command" }
            return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }
        }

        /**
         * A stable id for a program found on PATH. The same executable always gets the same id,
         * so scanning again updates its tile instead of adding another.
         */
        fun idForPath(path: String): String {
            val slug = path.substringAfterLast('/').lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(32)
                .ifEmpty { "program" }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(path.toByteArray())
            return "program-$slug-" + digest.take(4).joinToString("") { "%02x".format(it) }
        }

        /**
         * A new install starts with no agent tiles. Agents are installed like any other Linux
         * program, in a terminal, and appear when the user adds a shortcut for them; Tessera
         * only connects them to its MCP server (Setup -> Agents (MCP)).
         */
        val DEFAULTS: List<Shortcut> = emptyList()
    }
}

