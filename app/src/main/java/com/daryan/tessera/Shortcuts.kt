// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import com.daryan.tessera.container.FsGrant
import com.daryan.tessera.container.PermissionManifest
import com.daryan.tessera.container.PermissionOverrides
import com.daryan.tessera.container.Permissions
import com.daryan.tessera.container.PhoneStorage
import com.daryan.tessera.container.WebUi
import com.daryan.tessera.container.withPhoneStorage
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

/**
 * Carries a shortcut's "Run as root" switch into the user's permission override for it: an
 * override replaces the manifest's whole Permissions, so without this the switch would be
 * ignored once the user changed any permission of the tile.
 */
fun PermissionOverrides.carryShortcutRoot(shortcut: Shortcut) {
    val manifest = shortcut.toManifest()
    val override = overrides.value[manifest.id] ?: return
    if (override.root != manifest.permissions.root) {
        set(manifest, override.copy(root = manifest.permissions.root), manifest.permissions)
    }
}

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
    val extra = when {
        phone -> permissions.withPhoneStorage().filesystem.filterNot { it in permissions.filesystem }
        drive && permissions.filesystem.none { it.path == folder } -> listOf(FsGrant(folder))
        else -> emptyList()
    }
    return copy(
        cwd = folder,
        permissions = permissions.copy(filesystem = extra + permissions.filesystem),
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

    /** A tile saved by the version with a built-in browser becomes a plain web page tile. */
    private fun withoutLegacyBrowser(shortcut: Shortcut): Shortcut =
        if (shortcut.kind == Shortcut.LEGACY_KIND_BROWSER) shortcut.copy(kind = Shortcut.KIND_URL, target = WebLinks.HOME) else shortcut

    private fun load(): List<Shortcut> {
        if (!file.exists()) return emptyList()
        val stored = runCatching { json.decodeFromString(SERIALIZER, file.readText()) }.getOrDefault(emptyList())
        val kept = stored.mapNotNull(::withoutLegacyAgent).map(::withoutLegacyBrowser)
        val refreshed = kept.map(::refreshed)
        val deduped = dedupe(refreshed)
        if (deduped != stored) {
            runCatching { file.writeText(json.encodeToString(SERIALIZER, deduped)) }
        }
        return deduped
    }

    /**
     * Drops the old built-in Claude Code, OpenCode and Hermes tiles. They existed to launch a
     * hardcoded installer; agents are ordinary Linux programs now, so a tile is the user's
     * choice. A tile the user rewrote is kept, as their own shortcut.
     */
    private fun withoutLegacyAgent(s: Shortcut): Shortcut? {
        if (s.source != Shortcut.SOURCE_BUILT_IN || s.id !in Shortcut.LEGACY_AGENT_IDS) return s
        val untouched = Shortcut.LEGACY_INSTALLERS.any { it in s.command } ||
            "Open Tessera → Setup → Agents" in s.command
        return if (untouched) null else s.copy(source = Shortcut.SOURCE_USER)
    }

    /** One tile per discovered executable; user-made shortcuts are left alone. */
    private fun dedupe(list: List<Shortcut>): List<Shortcut> {
        val seen = mutableSetOf<String>()
        return list.filter { s ->
            if (s.source != Shortcut.SOURCE_DISCOVERED) return@filter true
            val key = s.executablePath ?: s.id
            seen.add(key)
        }
    }

    /**
     * Migrates stored shortcuts to the current model: old entries get their provenance filled
     * in, and helper binaries found on PATH move to the Advanced tab. A command the user wrote
     * is left alone.
     */
    private fun refreshed(s: Shortcut): Shortcut {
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
