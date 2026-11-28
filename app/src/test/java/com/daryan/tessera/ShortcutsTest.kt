// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ShortcutsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `shortcuts become valid launcher apps`() {
        val m = Shortcut.CLAUDE_CODE.toManifest()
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
        assertTrue(plain.permissions.filesystem.isEmpty())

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

    @Test fun `store starts with the built-in agents and persists edits`() {
        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        assertEquals(listOf("claude-code", "opencode", "hermes"), store.shortcuts.value.map { it.id })
        assertTrue(store.shortcuts.value.all { it.toManifest().validate().isEmpty() })
        store.save(Shortcut("up", "Update", "sudo apt update"))
        store.delete("claude-code")
        assertEquals(listOf("opencode", "hermes", "up"), ShortcutStore(file).shortcuts.value.map { it.id })
    }

    @Test fun `built-in agents launch only and never install on open`() {
        val builtIns = Shortcut.DEFAULTS.filter { it.id in setOf("claude-code", "opencode", "hermes") }
        assertEquals(3, builtIns.size)
        builtIns.forEach { s ->
            assertFalse("${s.name} still downloads on launch", "install.sh" in s.command || "/install" in s.command)
            assertEquals(Shortcut.SOURCE_BUILT_IN, s.source)
            assertTrue(s.provides.isNotBlank())
            assertTrue("${s.name} should point at Setup", "Setup" in s.command)
        }
    }

    @Test fun `a stored built-in that still installs is migrated to launch only`() {
        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        store.save(Shortcut("hermes", "Hermes Agent", "curl -fsSL https://hermes-agent.nousresearch.com/install.sh | bash"))
        val reloaded = ShortcutStore(file).shortcuts.value.first { it.id == "hermes" }
        assertFalse(reloaded.command, "install.sh" in reloaded.command)
        assertEquals("hermes", reloaded.provides)
        assertEquals(Shortcut.SOURCE_BUILT_IN, reloaded.source)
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

    @Test fun `a discovered duplicate of a built-in is dropped and stays dropped`() {
        val file = File(tmp.root, "shortcuts.json")
        val store = ShortcutStore(file)
        val path = "/home/user/.local/bin/hermes"
        val duplicate = Shortcut(
            Shortcut.idForPath(path), "hermes", "'$path'",
            source = Shortcut.SOURCE_DISCOVERED, provides = "hermes",
        )
        store.save(duplicate)
        val names = ShortcutStore(file).shortcuts.value.map { it.name }
        assertEquals(1, names.count { it == "Hermes Agent" })
        assertFalse("hermes" in names)
        // The file itself was rewritten, so the duplicate doesn't come back on the next start.
        assertFalse(duplicate.id in file.readText())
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
