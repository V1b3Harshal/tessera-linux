// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import com.daryan.tessera.container.FsGrant
import com.daryan.tessera.container.PermissionManifest
import com.daryan.tessera.container.Permissions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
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
    val storage: Boolean = false,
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
        description = description.ifEmpty { command.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty() },
        category = if (advanced) ADVANCED_TAB else SHORTCUTS_TAB,
        icon = icon,
        exec = listOf("/bin/bash", "-lc", command),
        gui = window,
        packages = packages,
        cwd = startFolder.ifBlank { null },
        permissions = Permissions(
            network = true,
            display = window,
            audio = window,
            root = root,
            filesystem = listOfNotNull(
                if (storage || startFolder.startsWith(PHONE_DIR)) FsGrant(PHONE_PATH, PHONE_DIR) else null,
                tesseraDir?.takeIf { id == CLAUDE_CODE.id }?.let { FsGrant(it.path, TESSERA_DIR, readOnly = true) },
            ),
        ),
    )

    companion object {
        /** Where [com.daryan.tessera.container.Diagnostics] appears inside the container. */
        const val TESSERA_DIR = "/home/user/.tessera"

        /** Android's shared storage, and where a shortcut that asked for it finds it. */
        const val PHONE_PATH = "/storage/emulated/0"
        const val PHONE_DIR = "/home/user/Phone"

        /** A phone folder as the guest sees it, or null when it isn't phone storage. */
        fun guestFolder(androidPath: String?): String? = androidPath?.let { p ->
            when {
                p == PHONE_PATH -> PHONE_DIR
                p.startsWith("$PHONE_PATH/") -> PHONE_DIR + p.removePrefix(PHONE_PATH)
                else -> null
            }
        }

        fun isShortcut(app: PermissionManifest) = app.id.startsWith(ID_PREFIX)

        fun idOf(app: PermissionManifest) = app.id.removePrefix(ID_PREFIX)

        const val SOURCE_BUILT_IN = "built-in"
        const val SOURCE_DISCOVERED = "discovered"
        const val SOURCE_USER = "user"

        /** Helper binaries of the agent harnesses: installed next to the main command, not a second agent. */
        val ADVANCED_PROGRAMS = setOf("hermes-agent", "hermes-acp", "hermes-gateway", "hermes-cli", "opencode2")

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
         * Claude Code in a terminal. Installing is a Setup action ([AgentSpecs]), never a side
         * effect of opening the tile: a launcher that installs on every failed check can download
         * again and again. Before it starts, Tessera's notes about itself are added to
         * ~/CLAUDE.md, which Claude Code reads from the directory it runs in. Appended once, by a
         * marker, so an edited CLAUDE.md is never overwritten.
         */
        val CLAUDE_CODE = Shortcut(
            id = "claude-code",
            name = "Claude Code",
            command = """
                export PATH="${'$'}HOME/.local/bin:${'$'}PATH"
                if [ -f ~/.tessera/TESSERA.md ] && ! grep -q TESSERA-CONTEXT ~/CLAUDE.md 2>/dev/null; then
                  cat ~/.tessera/TESSERA.md >> ~/CLAUDE.md
                fi
                if ! command -v claude >/dev/null 2>&1; then
                  echo "Claude Code isn't installed. Open Tessera → Setup → Agents, then Install Claude Code."
                  exit 127
                fi
                exec claude
            """.trimIndent(),
            icon = "spark",
            packages = listOf("curl", "ca-certificates", "git"),
            description = "Anthropic's coding agent, in a terminal. Knows how Tessera works, and reads what just failed.",
            source = SOURCE_BUILT_IN,
            provides = "claude",
        )

        /** OpenCode in a terminal. Install it once from Setup → Agents; opening it never downloads. */
        val OPENCODE = Shortcut(
            id = "opencode",
            name = "OpenCode",
            command = """
                export PATH="${'$'}HOME/.opencode/bin:${'$'}HOME/.local/bin:${'$'}PATH"
                if ! command -v opencode >/dev/null 2>&1; then
                  echo "OpenCode isn't installed. Open Tessera → Setup → Agents, then Install OpenCode."
                  exit 127
                fi
                exec opencode
            """.trimIndent(),
            icon = "code",
            packages = listOf("curl", "ca-certificates", "git"),
            description = "OpenCode's coding agent, in a terminal. Install it once from Setup.",
            source = SOURCE_BUILT_IN,
            provides = "opencode",
        )

        /**
         * Hermes Agent, Nous Research's terminal agent. The official installer clones it into
         * ~/.hermes and puts the `hermes` wrapper in ~/.local/bin. Install it once from Setup.
         */
        val HERMES = Shortcut(
            id = "hermes",
            name = "Hermes Agent",
            command = """
                export PATH="${'$'}HOME/.local/bin:${'$'}PATH"
                if ! command -v hermes >/dev/null 2>&1; then
                  echo "Hermes Agent isn't installed. Open Tessera → Setup → Agents, then Install Hermes Agent."
                  exit 127
                fi
                exec hermes
            """.trimIndent(),
            icon = "spark",
            packages = listOf("curl", "ca-certificates", "git", "python3"),
            description = "Nous Research's agent, in a terminal. Install it once from Setup.",
            source = SOURCE_BUILT_IN,
            provides = "hermes",
        )

        /** The shortcuts a new install starts with. */
        val DEFAULTS = listOf(CLAUDE_CODE, OPENCODE, HERMES)
    }
}

/**
 * [this] app (or shortcut) starting in [folder], with the storage it needs mounted: the phone's
 * shared storage at [Shortcut.PHONE_DIR], an SD card or USB drive at its own path. Null or blank
 * keeps the app's own choice.
 */
fun PermissionManifest.startingIn(folder: String?): PermissionManifest {
    if (folder.isNullOrBlank()) return this
    val phone = folder == Shortcut.PHONE_DIR || folder.startsWith("${Shortcut.PHONE_DIR}/")
    // Not the phone's own storage (an SD card or a USB drive): show it where it is.
    val drive = !phone && (folder == Shortcut.PHONE_PATH || folder.startsWith("${Shortcut.PHONE_PATH}/") ||
        folder.startsWith("/storage/") || folder.startsWith("/sdcard/"))
    val grant = when {
        phone && permissions.filesystem.none { it.mountAt == Shortcut.PHONE_DIR } ->
            FsGrant(Shortcut.PHONE_PATH, Shortcut.PHONE_DIR)
        drive && permissions.filesystem.none { it.path == folder } -> FsGrant(folder)
        else -> null
    }
    return copy(
        cwd = folder,
        permissions = permissions.copy(filesystem = listOfNotNull(grant) + permissions.filesystem),
    )
}

/** The user's shortcuts, in [file]; starts with the built-in agents. */
class ShortcutStore(private val file: File) {
    /** Marks that the built-ins have been offered, so a deleted one stays deleted. */
    private val defaultsMarker = File(file.parentFile, "shortcuts-defaults")

    private val _shortcuts = MutableStateFlow(load())
    val shortcuts: StateFlow<List<Shortcut>> = _shortcuts

    /** Adds [shortcut], or replaces the one with its id. */
    fun save(shortcut: Shortcut) = edit { list ->
        if (list.any { it.id == shortcut.id }) list.map { if (it.id == shortcut.id) shortcut else it } else list + shortcut
    }

    fun delete(id: String) = edit { list -> list.filterNot { it.id == id } }

    private fun edit(f: (List<Shortcut>) -> List<Shortcut>) {
        _shortcuts.update(f)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(SERIALIZER, _shortcuts.value))
            defaultsMarker.createNewFile()
        }
    }

    private fun load(): List<Shortcut> {
        if (!file.exists()) return Shortcut.DEFAULTS
        val stored = runCatching { json.decodeFromString(SERIALIZER, file.readText()) }.getOrDefault(emptyList())
        // Built-ins added in a later version join a store that predates them, once.
        val migrated = if (defaultsMarker.exists()) {
            stored
        } else {
            runCatching { defaultsMarker.createNewFile() }
            val ids = stored.map { it.id }.toSet()
            stored + Shortcut.DEFAULTS.filter { it.id !in ids }
        }
        val refreshed = migrated.map(::refreshed)
        val deduped = dedupe(refreshed)
        if (deduped != refreshed) {
            runCatching { file.writeText(json.encodeToString(SERIALIZER, deduped)) }
        }
        return deduped
    }

    /**
     * One tile per program. A scan that ran before the built-in agents stopped installing
     * themselves left a second `hermes` tile beside Hermes Agent, and a scan that ran twice
     * could add the same executable under another id. The built-in wins, and the first copy of
     * an executable wins; user-made shortcuts are left alone.
     */
    private fun dedupe(list: List<Shortcut>): List<Shortcut> {
        val builtIn = list.filter { it.source == Shortcut.SOURCE_BUILT_IN }
            .map { it.provides }.filter { it.isNotBlank() }.toSet()
        val seen = mutableSetOf<String>()
        return list.filter { s ->
            if (s.source != Shortcut.SOURCE_DISCOVERED) return@filter true
            val name = s.provides.ifBlank { s.name }
            if (name in builtIn) return@filter false
            val key = s.executablePath ?: s.id
            seen.add(key)
        }
    }

    /**
     * Migrates stored shortcuts to the current model. A built-in that still runs its official
     * installer is replaced by the launch-only version (installs belong in Setup now), keeping
     * the user's icon, window, root and folder choices. Old entries get their provenance filled
     * in, and helper binaries found on PATH move to the Advanced tab. A command the user rewrote
     * past recognition is left alone.
     */
    private fun refreshed(s: Shortcut): Shortcut {
        val builtIn = Shortcut.DEFAULTS.firstOrNull { it.id == s.id }
        if (builtIn != null) {
            val oldInstaller = when (s.id) {
                Shortcut.CLAUDE_CODE.id -> "claude.ai/install.sh" in s.command
                Shortcut.OPENCODE.id -> "opencode.ai/v2/install" in s.command
                Shortcut.HERMES.id -> "hermes-agent.nousresearch.com/install.sh" in s.command
                else -> false
            }
            if (oldInstaller) {
                return builtIn.copy(
                    window = s.window, root = s.root, icon = s.icon,
                    storage = s.storage, startFolder = s.startFolder,
                )
            }
            // Built-ins used to hard-code ~; the start folder is the launch's cwd now.
            return s.copy(
                command = s.command.replace("cd ~ && exec", "exec"),
                source = s.source.ifEmpty { builtIn.source },
                provides = s.provides.ifEmpty { builtIn.provides },
            )
        }
        if (s.source.isNotEmpty()) return s
        val discovered = s.command.trim().startsWith("'") && s.executablePath != null
        return s.copy(
            source = if (discovered) Shortcut.SOURCE_DISCOVERED else Shortcut.SOURCE_USER,
            advanced = s.advanced || Shortcut.isAdvancedProgram(s.name),
        )
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
        val SERIALIZER = ListSerializer(Shortcut.serializer())
    }
}
