// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * The PRoot swap: a failed install must cost the user nothing, because the alternative is a
 * reinstall of their Linux - and everything they put in it.
 *
 * A tree is built here by hand rather than by PRoot, but with the property that makes the swap
 * hard: a symlink whose target is the *absolute* path of a file inside the tree, which is what
 * `--link2symlink` writes.
 */
class StagedRootfsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val marker = "installed"

    private fun root() = temporaryFolder.newFolder("rootfs")

    /**
     * A tree that looks like PRoot built it: [tree], holding files and a symlink whose target is
     * the absolute path inside [installedAt] - the path the tree was built at, which is what
     * `--link2symlink` writes and what makes a finished tree impossible to move.
     */
    private fun system(tree: File, name: String, installedAt: File = tree): File {
        tree.mkdirs()
        File(tree, "usr/bin").mkdirs()
        File(tree, "usr/bin/$name").writeText(name)
        File(tree, marker).writeText(name)
        Files.createSymbolicLink(
            File(tree, "usr/bin/$name-link").toPath(),
            File(installedAt, "usr/bin/$name").toPath(),
        )
        return tree
    }

    private fun linkResolves(root: File): String = File(root, "usr/bin/env-link").readText()

    @Test
    fun `a failed rebuild puts the old system back where its links expect it`() = runBlocking {
        val root = system(root(), "env")
        val failed = IllegalStateException("tar died")

        val thrown = runCatching {
            StagedRootfs.rebuild(root, stamp = 1, remove = { it.deleteRecursively() }) {
                // PRoot extracts into the real path, so a partial tree lands there first.
                File(root, "usr/bin").mkdirs()
                File(root, "usr/bin/new").writeText("half")
                throw failed
            }
        }.exceptionOrNull()

        assertTrue("the build's own failure is what the caller sees, got $thrown", thrown === failed)
        assertEquals("env", linkResolves(root))
        assertTrue("the old marker survives", StagedRootfs.installed(root, marker))
        assertEquals("no half-built file", false, File(root, "usr/bin/new").exists())
        assertTrue("nothing left beside it", StagedRootfs.leftovers(root).isEmpty())
    }

    @Test
    fun `cancellation is a failure too`() = runBlocking {
        val root = system(root(), "env")

        runCatching { StagedRootfs.rebuild(root, stamp = 1, remove = { it.deleteRecursively() }) { throw kotlinx.coroutines.CancellationException("stopped") } }

        assertEquals("env", linkResolves(root))
        assertTrue(StagedRootfs.leftovers(root).isEmpty())
    }

    @Test
    fun `a successful rebuild replaces the old system and keeps nothing of it`() = runBlocking {
        val root = system(root(), "old")

        val result = StagedRootfs.rebuild(root, stamp = 1, remove = { it.deleteRecursively() }) { dir ->
            system(dir, "env")
            "done"
        }

        assertEquals("done", result)
        assertEquals("env", linkResolves(root))
        assertFalse("the replaced file is gone", File(root, "usr/bin/old").exists())
        assertTrue("the old tree is not kept around eating storage", StagedRootfs.leftovers(root).isEmpty())
    }

    @Test
    fun `a first install has nothing to put back`() = runBlocking {
        val root = File(temporaryFolder.root, "rootfs")

        runCatching { StagedRootfs.rebuild(root, stamp = 1, remove = { it.deleteRecursively() }) { throw IllegalStateException("no network") } }

        assertFalse("a failed first install leaves no tree at all", root.exists())
        assertTrue(StagedRootfs.leftovers(root).isEmpty())
    }

    @Test
    fun `a crash between the renames is undone on the next start`() {
        // What a process killed mid-install leaves: the old system aside, a partial tree in place.
        val root = root()
        val aside = StagedRootfs.aside(root, 1)
        // Built at the real path, then moved aside by the swap that never finished.
        system(aside, "env", installedAt = root)
        root.mkdirs()
        File(root, "usr/bin").mkdirs()
        File(root, "usr/bin/half").writeText("half")

        assertTrue("recovery did something the caller must know about", StagedRootfs.recover(root, marker) { it.deleteRecursively() })

        assertEquals("env", linkResolves(root))
        assertEquals("env", File(root, marker).readText())
        assertFalse(File(root, "usr/bin/half").exists())
        assertTrue(StagedRootfs.leftovers(root).isEmpty())
    }

    @Test
    fun `a crash after the new tree was finished keeps the new tree`() {
        val root = system(root(), "new")
        val stale = StagedRootfs.aside(root, 1)
        system(stale, "old", installedAt = root)

        assertFalse("nothing to restore", StagedRootfs.recover(root, marker) { it.deleteRecursively() })

        assertEquals("new", File(root, marker).readText())
        assertTrue("the stale tree is just disk space now", StagedRootfs.leftovers(root).isEmpty())
    }

    @Test
    fun `the newest of several leftovers is the one restored`() {
        val root = root()
        listOf(1L, 3L, 2L).forEach { stamp ->
            val aside = StagedRootfs.aside(root, stamp)
            system(aside, "env", installedAt = root)
            File(aside, marker).writeText("gen$stamp")
        }

        StagedRootfs.recover(root, marker) { it.deleteRecursively() }

        // Stamps are epoch milliseconds, so the largest is the last swap.
        assertEquals("gen3", File(root, marker).readText())
        assertTrue(StagedRootfs.leftovers(root).isEmpty())
    }
}
