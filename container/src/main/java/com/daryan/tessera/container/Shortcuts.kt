// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import com.daryan.tessera.core.FsGrant
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.PermissionOverrides
import com.daryan.tessera.core.Permissions
import com.daryan.tessera.core.PhoneStorage
import com.daryan.tessera.core.WebUi
import com.daryan.tessera.core.withPhoneStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.core.WebLinks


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
