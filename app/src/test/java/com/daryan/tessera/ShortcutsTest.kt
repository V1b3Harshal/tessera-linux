// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import com.daryan.tessera.container.PermissionOverrides
import com.daryan.tessera.core.Permissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import com.daryan.tessera.core.ADVANCED_TAB
import com.daryan.tessera.core.Shortcut
import com.daryan.tessera.container.ShortcutStore
import com.daryan.tessera.container.carryShortcutRoot
import com.daryan.tessera.container.startingIn

class ShortcutsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `shortcuts become valid launcher apps`() {
        val m = Shortcut("claude-code", "Claude Code", "claude").toManifest()
        assertEquals(emptyList<String>(), m.validate())
        assertEquals(listOf("/bin/bash", "-lc"), m.exec.take(2))
        assertTrue(Shortcut.isShortcut(m))
        assertEquals("claude-code", Shortcut.idOf(m))
        val window = Shortcut("x", "X", "xeyes", window = true).toManifest()
        assertEquals(emptyList<String>(), window.validate())
        assertTrue(window.gui && window.permissions.display)
    }

    @Test fun `ids are slugs, unique`() {
        assertEquals("update-system", Shortcut.newId("Update system!", emptyList()))
        assertEquals("update-system-2", Shortcut.newId("Update system", listOf("update-system")))
        assertEquals("command", Shortcut.newId("!!!", emptyList()))
    }

    @Test fun `start folder is the working directory and brings phone storage`() {
        val dir = Shortcut.PHONE_DIR + "/projects/app"
        val m = Shortcut("p", "Project", "opencode", startFolder = dir).toManifest()
        assertEquals(emptyList<String>(), m.validate())
        assertEquals(dir, m.cwd)
        assertTrue(m.permissions.filesystem.any { it.mountAt == Shortcut.PHONE_DIR })

        val plain = Shortcut("q", "Plain", "opencode").toManifest()
        assertEquals(null, plain.cwd)
        // Phone storage comes with every shortcut unless it's turned off.
        assertTrue(plain.permissions.filesystem.any { it.mountAt == Shortcut.PHONE_DIR })
        val noStorage = Shortcut("r", "No storage", "opencode", storage = false).toManifest()
        assertTrue(noStorage.permissions.filesystem.isEmpty())

        assertEquals(Shortcut.PHONE_DIR + "/x", Shortcut.guestFolder(Shortcut.PHONE_PATH + "/x"))
        assertEquals(null, Shortcut.guestFolder("/sdcard/x"))
        val oneOff = plain.startingIn(Shortcut.PHONE_DIR + "/run")
        assertEquals(Shortcut.PHONE_DIR + "/run", oneOff.cwd)
        assertTrue(oneOff.permissions.filesystem.any { it.mountAt == Shortcut.PHONE_DIR })

        // An SD card or USB drive is shown where it is, not under Phone.
        val sd = "/storage/1A2B-3C4D/Projects"
        val drive = plain.startingIn(sd)
        assertEquals(sd, drive.cwd)
        assertTrue(drive.permissions.filesystem.any { it.path == sd })
        assertEquals(1, drive.permissions.filesystem.count { it.path == sd })
    }

    @Test fun `the root switch reaches a saved permission override`() {
        val permissions = PermissionOverrides(File(tmp.root, "permissions.json"))
        val shortcut = Shortcut("h", "Hermes", "hermes", root = true)
        val manifest = shortcut.toManifest()
        // What the app stores when the user changes a permission by hand.
        permissions.set(manifest, Permissions(network = true, audio = true), manifest.permissions)
        assertFalse(permissions.apply(manifest).permissions.root)
        permissions.carryShortcutRoot(shortcut)
        assertTrue(permissions.apply(manifest).permissions.root)
        // Other choices in the override survive the switch.
        assertTrue(permissions.apply(manifest).permissions.audio)
    }

    @Test fun `a new store starts empty and persists edits`() {
        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        assertEquals(emptyList<String>(), store.shortcuts.value.map { it.id })
        store.save(Shortcut("up", "Update", "sudo apt update"))
        assertEquals(listOf("up"), ShortcutStore(file).shortcuts.value.map { it.id })
        store.delete("up")
        assertEquals(emptyList<String>(), ShortcutStore(file).shortcuts.value.map { it.id })
    }

    @Test fun `old agent tiles are removed and edited ones kept`() {
        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        store.save(
            Shortcut(
                "hermes", "Hermes Agent",
                "curl -fsSL https://hermes-agent.nousresearch.com/install.sh | bash",
                source = Shortcut.SOURCE_BUILT_IN,
            ),
        )
        store.save(
            Shortcut(
                "opencode", "My OpenCode", "exec opencode --model x",
                source = Shortcut.SOURCE_BUILT_IN,
            ),
        )
        val reloaded = ShortcutStore(file).shortcuts.value
        assertEquals(listOf("opencode"), reloaded.map { it.id })
        assertEquals(Shortcut.SOURCE_USER, reloaded.single().source)
    }

    @Test fun `discovered programs get a stable id and provenance`() {
        val a = Shortcut.idForPath("/usr/bin/htop")
        val b = Shortcut.idForPath("/usr/bin/htop")
        val c = Shortcut.idForPath("/usr/local/bin/htop")
        assertEquals(a, b)
        assertTrue(a.startsWith("program-htop-"))
        assertTrue(a != c)

        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        store.save(Shortcut(a, "htop", "'/usr/bin/htop'", source = Shortcut.SOURCE_DISCOVERED))
        // Saving the same id updates the entry rather than adding a second one.
        store.save(Shortcut(a, "htop", "'/usr/bin/htop'", source = Shortcut.SOURCE_DISCOVERED, description = "changed"))
        val stored = store.shortcuts.value.filter { it.id == a }
        assertEquals(1, stored.size)
        assertEquals("changed", stored.single().description)
        assertEquals(Shortcut.SOURCE_DISCOVERED, stored.single().source)
    }

    @Test fun `one tile per executable among discovered programs`() {
        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        val path = "/usr/bin/htop"
        store.save(Shortcut("program-a", "htop", "'$path'", source = Shortcut.SOURCE_DISCOVERED))
        store.save(Shortcut("program-b", "htop", "'$path'", source = Shortcut.SOURCE_DISCOVERED))
        val htop = ShortcutStore(file).shortcuts.value.filter { it.executablePath == path }
        assertEquals(1, htop.size)
    }

    @Test fun `helper binaries are advanced and old entries gain provenance`() {
        assertTrue(Shortcut.isAdvancedProgram("hermes-agent"))
        assertTrue(Shortcut.isAdvancedProgram("hermes-acp"))
        assertFalse(Shortcut.isAdvancedProgram("hermes"))

        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        store.save(Shortcut("old-agent", "hermes-agent", "'/home/user/.local/bin/hermes-agent'"))
        val migrated = ShortcutStore(file).shortcuts.value.first { it.id == "old-agent" }
        assertEquals(Shortcut.SOURCE_DISCOVERED, migrated.source)
        assertTrue(migrated.advanced)
        assertEquals(ADVANCED_TAB, migrated.toManifest().category)
    }
}
