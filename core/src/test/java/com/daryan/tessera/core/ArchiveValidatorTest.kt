// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Where a store's archive may unpack: never outside the root it was unpacked into. */
class ArchiveValidatorTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `a path inside the root resolves inside it`() {
        val root = temporary.newFolder("root")
        assertEquals(
            File(root, "usr/bin/ls").canonicalFile,
            ArchiveValidator.resolveInside(root, "usr/bin/ls"),
        )
        assertEquals(root.canonicalFile, ArchiveValidator.resolveInside(root, "."))
        // Its own traversal that stays inside is still inside.
        assertEquals(
            File(root, "usr/bin/ls").canonicalFile,
            ArchiveValidator.resolveInside(root, "usr/../usr/bin/ls"),
        )
    }

    @Test
    fun `a path that climbs out is refused`() {
        val root = temporary.newFolder("root")
        assertThrows(IllegalStateException::class.java) { ArchiveValidator.resolveInside(root, "../etc/passwd") }
        assertThrows(IllegalStateException::class.java) { ArchiveValidator.resolveInside(root, "usr/../../etc/shadow") }
    }

    @Test
    fun `a path written as absolute still lands inside the root`() {
        val root = temporary.newFolder("root")
        // File(root, "/etc/passwd") is the root's own etc/passwd, not the system's.
        assertEquals(
            File(root, "etc/passwd").canonicalFile,
            ArchiveValidator.resolveInside(root, "/etc/passwd"),
        )
    }

    @Test
    fun `a sibling with the root's name as a prefix is not inside it`() {
        val root = temporary.newFolder("root")
        assertThrows(IllegalStateException::class.java) { ArchiveValidator.resolveInside(root, "../root-evil/x") }
    }

    @Test
    fun `an empty file holds nothing unsafe, so it passes`() {
        val empty = temporary.newFile("empty.tar")
        ArchiveValidator.validate(empty)
    }

    @Test
    fun `a file that is not a tar is refused, not unpacked`() {
        val garbage = temporary.newFile("garbage.tar").apply { writeText("not a tar archive") }
        assertThrows(IOException::class.java) { ArchiveValidator.validate(garbage) }
    }
}
